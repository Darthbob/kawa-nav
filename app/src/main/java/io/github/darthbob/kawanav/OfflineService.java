package io.github.darthbob.kawanav;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

import java.io.File;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Downloads the Geofabrik extract of a state / country ({@link #EXTRA_REGION}), converts it with
 * {@link PbfImporter} into the tiles {@link CurveEngine} reads and records the region in
 * {@link OfflineRegions}. Downloading a region again updates it.
 */
public class OfflineService extends Service {

    public static final String EXTRA_REGION = "offline_region"; // Geofabrik id, e.g. "bayern"

    private static final String CHANNEL = "offline";
    private static final int NOTIFICATION_ID = 3;

    private static volatile boolean cancel;
    /** Set when the system stopped the download for running too long, so the rider is told why. */
    private static volatile boolean timedOut;
    private Thread worker;

    public static void startRegion(Context c, String regionId) {
        c.startForegroundService(new Intent(c, OfflineService.class).putExtra(EXTRA_REGION, regionId));
    }

    public static void stop(Context c) {
        cancel = true;
    }

    /**
     * Where a region is downloaded and converted. Not the cache folder: Android empties that whenever the
     * phone runs low on storage, also while it is in use, and took a 1.7 GB extract away halfway through
     * its conversion. No backup either: the files are gone once the region is converted.
     */
    static File workDir(Context c) {
        return new File(c.getNoBackupFilesDir(), "geofabrik");
    }

    /**
     * Clears what downloads left behind, since Android no longer does: the files of a download cancelled or
     * failed more than a day ago (a newer one is continued or reused when the region is downloaded again),
     * and the cache folder of earlier versions. From {@link KawaApp}, off the main thread.
     */
    static void clearLeftovers(Context c) {
        deleteTree(new File(c.getCacheDir(), "geofabrik")); // up to 1.5.2
        File[] fs = workDir(c).listFiles();
        if (fs == null || Hub.offlineRunning) return;
        long old = System.currentTimeMillis() - 24 * 3600_000L;
        for (File f : fs) {
            if (f.lastModified() < old) {
                Logger.log("Offline: removing a leftover download file, " + f.getName());
                deleteTree(f);
            }
        }
    }

    private static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File x : fs) deleteTree(x);
        f.delete();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Logger.init(this);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, Lang.t(R.string.offline_channel), NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION_ID, notification(Lang.t(R.string.nav_starting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String region = intent == null ? null : intent.getStringExtra(EXTRA_REGION);
        if (region == null || worker != null) return START_NOT_STICKY;
        cancel = false;
        timedOut = false;
        Hub.offlineRunning = true;
        // keep the CPU on with the screen off: converting a state takes a few minutes
        android.os.PowerManager.WakeLock wl = getSystemService(android.os.PowerManager.class)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "KawaNav:offline");
        wl.acquire(3 * 3600_000L);
        worker = new Thread(() -> {
            try {
                runRegion(region);
            } catch (PbfImporter.CancelledException e) {
                status(timedOut ? Lang.t(R.string.offline_stopped)
                        : Lang.t(R.string.offline_cancelled));
                Logger.log(timedOut ? "Offline download stopped by the system (foreground service timeout)"
                        : "Offline download cancelled");
            } catch (Throwable e) {
                status(Lang.t(R.string.offline_failed, e instanceof OutOfMemoryError ? Lang.t(R.string.offline_too_large) : e.getMessage()));
                Logger.log("Offline download failed: " + e);
            } finally {
                if (wl.isHeld()) wl.release();
                Hub.offlineRunning = false;
                stopSelf();
            }
        }, "offline-download");
        worker.start();
        return START_NOT_STICKY;
    }

    /**
     * Android 15+ (this app targets 36) gives a {@code dataSync} foreground service six hours in any
     * twenty-four and then calls this; if the service is not stopped within a few seconds the system
     * throws and the app goes down with a crash. A region that takes that long cannot be downloaded
     * anyway, so the worker is cancelled and its own {@code finally} does the clearing up: the wake
     * lock released, {@code Hub.offlineRunning} cleared, the notification closed.
     *
     * <p>Declared without {@code @Override}: {@code Service.onTimeout(int, int)} only exists from API
     * 35, while this builds against 33 locally, and the annotation would not compile there. The
     * signature matches, so the system's virtual call lands here on the versions that have it.
     */
    public void onTimeout(int startId, int fgsType) {
        Logger.log("Offline download stopped by Android: the dataSync foreground service ran too long");
        timedOut = true;
        cancel = true;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        cancel = true;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void runRegion(String id) throws Exception {
        Geofabrik.Region r = null;
        status(Lang.t(R.string.offline_loading_list));
        for (Geofabrik.Region x : Geofabrik.regions(this)) if (x.id.equals(id)) r = x;
        if (r == null) throw new Exception("unknown region " + id);
        String label = r.name;
        Logger.log("Offline region: " + r.label() + " from " + r.pbfUrl);
        File dir = workDir(this);
        dir.mkdirs();
        // a Geofabrik id can contain "/" (us/alabama): folded for the file names, see OfflineRegions.safeKey
        String key = OfflineRegions.safeKey(id);
        File poly = new File(dir, key + ".poly");
        // one Progress for both downloads: the border file is small, but it is a network round-trip
        // too, and Cancel has to be seen there rather than only once the big file starts
        Geofabrik.Progress progress = new Geofabrik.Progress() {
            @Override
            public void bytes(long done, long total) {
                status(Lang.t(R.string.offline_downloading, label, done / 1e6, total / 1e6));
            }

            @Override
            public boolean cancelled() {
                return cancel;
            }
        };
        Geofabrik.download(r.polyUrl(), poly, progress);
        File pbf = new File(dir, key + ".osm.pbf");
        long[] head = Geofabrik.head(r.pbfUrl);
        long size = head[0];
        long dataDate = head[1] > 0 ? head[1] : System.currentTimeMillis();
        // the file plus temporary files while converting (the file is deleted before the tiles are written)
        long free = dir.getUsableSpace() + (pbf.exists() ? pbf.length() : 0)
                + new File(pbf.getPath() + ".part").length();
        if (size > 0 && free < size * 1.25 + 500e6) {
            throw new Exception(Lang.t(R.string.offline_no_space,
                    label, (size * 1.25 + 500e6) / 1e9, free / 1e9));
        }
        long t0 = System.currentTimeMillis();
        // a complete file from a cancelled conversion today is reused
        if (!pbf.exists() || System.currentTimeMillis() - pbf.lastModified() > 12 * 3600_000L) {
            Geofabrik.download(r.pbfUrl, pbf, progress);
        }
        Logger.log(String.format(Locale.ROOT, "Offline region: %.0f MB downloaded in %d s", pbf.length() / 1e6,
                (System.currentTimeMillis() - t0) / 1000));
        long t1 = System.currentTimeMillis();
        RoadStore store = new RoadStore(this);
        HazardStore hazardStore = new HazardStore(this);
        Set<String> tiles = new HashSet<>();
        store.record(tiles);
        Set<String> hazardTiles = new HashSet<>();
        hazardStore.record(hazardTiles);
        int[] res;
        int cameras = 0;
        PbfImporter.Polygon polygon = PbfImporter.Polygon.read(poly);
        OfflineRegions regionsBefore = new OfflineRegions(this, store, hazardStore);
        PbfImporter importer = new PbfImporter(pbf, polygon, store, new File(dir, "tmp"), new PbfImporter.Progress() {
            @Override
            public void status(String s) {
                OfflineService.this.status(label + ": " + s);
            }

            @Override
            public boolean cancelled() {
                return cancel;
            }
        });
        try {
            res = importer.deleteWhenRead().routingTo(regionsBefore.routingDir(id)).run();
            RoutingData.changed();
            regionsBefore.keepBorder(id, poly);
        } finally {
            if (!cancel) {
                pbf.delete(); // converted (or broken): the next run downloads a fresh one
                poly.delete();
            }
        }
        if (!cancel) {
            // speed cameras, from the same extract: a few small tiles, only where there is one
            status(Lang.t(R.string.offline_cameras, label));
            int[] hz = hazardStore.write(polygon, importer.cameras());
            cameras = hz[0];
        }
        OfflineRegions regions = new OfflineRegions(this, store, hazardStore);
        regions.save(id, r.label(), r.pbfUrl, dataDate, tiles, !cancel, hazardTiles);
        String msg = Lang.t(R.string.offline_done,
                label, res[0], res[1], res[2], cameras, importer.graphSize()[0], regions.bytes(tiles) / 1e6,
                (System.currentTimeMillis() - t1) / 1000);
        status(msg);
        Logger.log("Offline region " + msg);
    }

    private void status(String s) {
        Hub.offlineStatus = s;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(s));
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(Lang.t(R.string.offline_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }
}
