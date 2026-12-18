package io.github.darthbob.kawanav;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Turn-by-turn navigation along {@link Hub#route}: follows the GPS with a {@link Navigator}, publishes
 * the next maneuver in {@link Hub#nav} (the bridge sends it to the dash, the screens show it), speaks
 * the instructions in the phone's language and computes a new route when the rider leaves this one.
 * Runs as a location foreground service, so it goes on with the screen off and without the bike.
 */
@SuppressLint("MissingPermission") // the planner asks for the location permission before starting
public class NavService extends Service implements LocationListener {

    private static final String CHANNEL = "navigation";
    private static final int NOTIFICATION_ID = 5;
    private static final String ACTION_STOP = "io.github.darthbob.kawanav.NAV_STOP";
    private static final String ACTION_SAY = "io.github.darthbob.kawanav.NAV_SAY";
    private static final String ACTION_SKIP = "io.github.darthbob.kawanav.NAV_SKIP";
    /** How far ahead the screen shows how winding the route is. */
    static final double CURVES_AHEAD_M = 15_000;
    /** After a failed new route, the next try waits this long. */
    private static final long REROUTE_RETRY_MS = 15_000;
    private static final double LOOKAHEAD_M = 3000;
    private static final double MIN_SPEED_FOR_BEARING = 2.0;
    /** From this speed (m/s) the ride counts as moving, for the arrival's distance and average. */
    private static final double MIN_SPEED_MOVING = 1.5;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "nav-route"));
    private Navigator navigator;
    private RouteGraph graph;
    private CurveSound voice;
    private NavText text;
    private boolean rerouting;
    private long rerouteFailedAt;
    private Location lastBearingFix;
    private double heading = Double.NaN;
    private String lastNotification = "";
    // the ride so far, for the arrival
    private long startedAt;
    private double riddenM;
    private long movingMs;
    private Location lastMoveFix;

    public static void start(Context c) {
        c.startForegroundService(new Intent(c, NavService.class));
    }

    public static void stop(Context c) {
        c.startService(new Intent(c, NavService.class).setAction(ACTION_STOP));
    }

    /** Says the next maneuver now, also with the voice off (the rider asked for it). */
    public static void sayNext(Context c) {
        if (running()) c.startService(new Intent(c, NavService.class).setAction(ACTION_SAY));
    }

    /** Leaves out the next via point: a new route to the points after it. */
    public static void skipVia(Context c) {
        if (running()) c.startService(new Intent(c, NavService.class).setAction(ACTION_SKIP));
    }

    public static boolean running() {
        return Hub.nav != null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Logger.init(this);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, Lang.t(R.string.settings_section_navigation), NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION_ID, notification(Lang.t(R.string.nav_starting_navigation)), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Logger.log("Navigation stopped by the rider");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SAY.equals(intent.getAction())) {
            // only while navigating: never starts a navigation (after arriving, the flag stays a while)
            if (navigator != null) say(navigator.repeat(), true);
            else if (Hub.nav == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SKIP.equals(intent.getAction())) {
            if (navigator != null) skipVia();
            else if (Hub.nav == null) stopSelf();
            return START_NOT_STICKY;
        }
        Route route = Hub.route;
        if (route == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            graph = RoutingData.graph(this);
        } catch (Exception e) {
            Logger.log("Navigation: routing data unreadable: " + e);
            stopSelf();
            return START_NOT_STICKY;
        }
        text = NavText.current();
        navigator = new Navigator(graph, route, text, leftHand(), Hub.prefs(this).getBoolean(Hub.KEY_IMPERIAL, false));
        Hub.nav = new Hub.Nav(KawaProtocol.TURN_NONE, -1, text.action(navigator.maneuvers().get(0)), route.length,
                route.time, Navigator.State.NAVIGATING);
        Hub.navArrival = null;
        startedAt = System.currentTimeMillis();
        riddenM = 0;
        movingMs = 0;
        lastMoveFix = null;
        if (Hub.prefs(this).getBoolean(Hub.KEY_NAV_VOICE, true) && voice == null) voice = new CurveSound(this);
        ((LocationManager) getSystemService(Context.LOCATION_SERVICE))
                .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
        Logger.log(String.format(Locale.ROOT, "Navigation started: %.1f km, %s, %d maneuvers", route.length / 1000,
                route.profile.kind, navigator.maneuvers().size()));
        return START_NOT_STICKY;
    }

    private boolean leftHand() {
        return Hub.prefs(this).getBoolean(Hub.KEY_LEFT_HAND, false);
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (navigator == null) return;
        // GPS only: a Wi-Fi or cell position (the planner's quick start) is tens of metres off and has no
        // speed or heading; the navigation would follow the wrong road and announce turns at the wrong place
        if (!LocationManager.GPS_PROVIDER.equals(loc.getProvider())) return;
        Hub.lastFix = loc;
        updateHeading(loc);
        if (lastMoveFix != null && loc.hasSpeed() && loc.getSpeed() >= MIN_SPEED_MOVING) {
            riddenM += lastMoveFix.distanceTo(loc);
            movingMs += Math.max(0, Math.min(5_000, loc.getTime() - lastMoveFix.getTime()));
        }
        lastMoveFix = loc;
        Hub.navHeading = heading;
        Navigator.Update u = navigator.onFix(loc.getLatitude(), loc.getLongitude(), heading,
                loc.hasSpeed() ? loc.getSpeed() : 0);
        String shown = u.state == Navigator.State.ARRIVED ? text.action(navigator.maneuvers().get(navigator.maneuvers().size() - 1))
                : u.state == Navigator.State.OFF_ROUTE ? text.recalculating()
                : u.next == null ? "" : text.upcoming(u.next);
        Hub.Nav nav = new Hub.Nav(u.turn(), u.state == Navigator.State.ARRIVED ? 0 : (int) Math.round(u.toNext), shown,
                u.remaining, u.remainingTime, u.state);
        nav.maneuvers = navigator.maneuvers();
        nav.progressM = navigator.progress();
        if (u.state == Navigator.State.NAVIGATING) {
            nav.curves = navigator.curvesAhead(CURVES_AHEAD_M);
            nav.road = navigator.road();
            nav.limitKmh = navigator.speedLimit();
            Instructions.Maneuver then = navigator.then(u.next);
            if (then != null) {
                nav.thenTurn = then.turn;
                nav.thenText = text.thenShown(then);
            }
        }
        Hub.nav = nav;
        Hub.navAhead = u.state == Navigator.State.NAVIGATING ? navigator.pathAhead(LOOKAHEAD_M) : null;
        Hub.navRoundabouts = navigator.roundaboutsAhead(LOOKAHEAD_M);
        if (u.say != null) say(u.say);
        boolean imperial = Hub.prefs(this).getBoolean(Hub.KEY_IMPERIAL, false);
        String note = u.state != Navigator.State.NAVIGATING || u.next == null ? shown
                : text.distance(u.toNext, imperial) + " · " + shown + " · " + NavText.shown(u.remaining, imperial);
        if (!note.equals(lastNotification)) {
            lastNotification = note;
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(note));
        }
        if (u.state == Navigator.State.OFF_ROUTE) reroute(loc, navigator.targets());
        if (u.state == Navigator.State.ARRIVED) {
            Hub.navArrival = new Hub.Arrival(shown, riddenM, System.currentTimeMillis() - startedAt, movingMs);
            Logger.log(String.format(Locale.ROOT, "Navigation: arrived, %.1f km in %s", riddenM / 1000,
                    NavText.duration(movingMs / 1000.0)));
            main.postDelayed(this::stopSelf, 20_000);
            navigator = null;
        }
    }

    private void say(String s) {
        say(s, false);
    }

    /**
     * Says it while the voice is on (read each time: the navigation screen turns it off and on), or
     * {@code asked} by the rider; never aloud when the voice is only for a headset that is not there.
     */
    private void say(String s, boolean asked) {
        if (s == null || !asked && !Hub.prefs(this).getBoolean(Hub.KEY_NAV_VOICE, true)) return;
        if (Hub.prefs(this).getBoolean(Hub.KEY_CURVE_SOUND_HEADSET, true) && !CurveSound.headsetConnected(this)) return;
        if (voice == null) voice = new CurveSound(this);
        voice.say(s);
    }

    /**
     * The rider leaves out the next via point: a new route from here to the via points after it and the
     * destination. While a new route is still being computed, it waits for it.
     */
    private void skipVia() {
        if (navigator == null || lastMoveFix == null || navigator.route().hidesVias()) return;
        if (rerouting) {
            main.postDelayed(this::skipVia, 1000);
            return;
        }
        List<double[]> targets = navigator.targets();
        if (targets.size() < 2) return;
        targets.remove(0);
        Logger.log("Navigation: via point skipped by the rider");
        rerouteFailedAt = 0;
        reroute(lastMoveFix, targets);
    }

    /** A new route from here to the targets (what is left of the old one), in the background. */
    private void reroute(Location loc, List<double[]> targets) {
        if (rerouting || System.currentTimeMillis() - rerouteFailedAt < REROUTE_RETRY_MS) return;
        rerouting = true;
        Route old = navigator.route();
        List<double[]> pts = new ArrayList<>();
        pts.add(new double[]{loc.getLatitude(), loc.getLongitude()});
        pts.addAll(targets);
        double h = heading;
        boolean lh = leftHand();
        worker.execute(() -> {
            Route next = null;
            try {
                Router.Request req = new Router.Request(pts, old.profile);
                req.startHeading = h;
                req.leftHandTraffic = lh;
                next = new Router(graph).route(req);
                next.roundTrip = old.roundTrip;
                next.followsTrack = old.followsTrack;
            } catch (Exception e) {
                Logger.log("Navigation: no new route (" + e.getMessage() + ")");
            }
            Route found = next;
            main.post(() -> {
                rerouting = false;
                if (navigator == null) return;
                if (found == null) {
                    rerouteFailedAt = System.currentTimeMillis();
                    return;
                }
                navigator.replace(found);
                Hub.route = found;
                Logger.log(String.format(Locale.ROOT, "Navigation: new route, %.1f km", found.length / 1000));
            });
        });
    }

    private void updateHeading(Location loc) {
        if (loc.hasBearing() && loc.hasSpeed() && loc.getSpeed() >= MIN_SPEED_FOR_BEARING) {
            heading = loc.getBearing();
            lastBearingFix = loc;
        } else if (lastBearingFix != null && lastBearingFix.distanceTo(loc) > 8) {
            heading = lastBearingFix.bearingTo(loc);
            if (heading < 0) heading += 360;
            lastBearingFix = loc;
        } else if (lastBearingFix == null) {
            lastBearingFix = loc;
        }
    }

    @Override
    public void onDestroy() {
        ((LocationManager) getSystemService(Context.LOCATION_SERVICE)).removeUpdates(this);
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        if (voice != null) voice.shutdown();
        voice = null;
        navigator = null;
        Hub.nav = null;
        Hub.navAhead = null;
        Hub.navRoundabouts = java.util.Collections.emptyList();
        Hub.navHeading = Double.NaN;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification(String s) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, NavActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, NavService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle(Lang.t(R.string.nav_notification_title))
                .setContentText(s)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    // LocationListener defaults for older callbacks
    @Override
    public void onProviderEnabled(String provider) {}

    @Override
    public void onProviderDisabled(String provider) {}
}
