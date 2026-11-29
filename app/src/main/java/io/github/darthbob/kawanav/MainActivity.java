package io.github.darthbob.kawanav;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Home tab: the link to the bike and what the dash shows right now, the ride being recorded,
 * the bike's last values, and a menu of tiles, like Rideology's home screen. Settings that keep
 * KawaNav from working show up in the orange banner, and the first start walks through them.
 * Test switches are adb-only, see {@link #handleAdbIntent}; the log is in files/kawanav.log.
 */
public class MainActivity extends KawaActivity {

    private final Handler handler = new Handler(Looper.getMainLooper());

    // status
    private TextView statusChip;
    private TextView statusHint;
    private TextView meterArrow;
    private Figure meterDistance;
    private TextView meterText;
    private TextView meterSource;
    // speed camera warning (offline map data)
    private LinearLayout cameraCard;
    private TextView cameraText;
    // warnings the bike sends: tyres, ABS, battery
    private LinearLayout alertCard;
    private TextView alertText;
    private LinearLayout meterTextBlock;
    private Button startButton;
    // ride being recorded
    private LinearLayout rideStrip;
    private TextView rideTitle;
    private TextView rideStatus;
    private Button ridePauseButton;
    // bike
    private TextView bikeTitle;
    private Figure bikeRange;
    private SegmentBar bikeFuel;
    private TextView bikeFuelText;
    private Figure bikeOdometer;
    private TextView bikeUpdated;
    private LinearLayout bikeStats;
    // banner: settings that keep KawaNav from working fully
    private LinearLayout banner;
    private TextView bannerTitle;
    private View permRow, bluetoothRow, pairRow, gpsRow, accessRow, batteryRow, bgLocRow;
    private TextView pairSub;
    /** How often the banner re-reads the system (see updateUi): its checks are binder calls. */
    private static final long BANNER_MS = 4000;
    private long bannerAt;
    private boolean permsOk, btEnabled, pairedOk, locationOn, notifAccess, batteryOk, backgroundLocation;
    // first start: walks through every permission once (see continueSetup)
    private static final String KEY_SETUP_STEP = "setup_step";
    private static final String KEY_NOTICE_SEEN = "riding_notice_seen";
    private static final int SETUP_STEPS = 4;
    private boolean setupWaiting;  // a permission dialog or settings screen of the guide is open
    private boolean setupDialog;   // an explanation dialog of the guide is showing
    private boolean fromSetup;     // the pending permission request comes from the guide
    private int stepInFlight = -1; // the guide step whose dialog is open (in memory: see setupStepDone)
    private boolean listenerSettingsOpened; // notification access settings opened, see onResume
    // in-app update
    private static final String KEY_UPDATE_SKIPPED = "update_skipped"; // version the user skipped
    private static final String KEY_PLAY_OFFERED = "play_offered"; // the Google Play notice was shown
    // when the last update check ran: the notification listener keeps the process alive for days, so it
    // is checked again whenever the app is opened and this is long enough ago; 0 = not yet, or it failed
    private static volatile long updateCheckedAt;
    private static final long UPDATE_CHECK_MS = 6 * 60 * 60_000L;
    private Updater.Release pendingUpdate; // waits for "Install unknown apps", see onResume

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE); // the screen has its own title
        Logger.init(this);
        prefs = Hub.prefs(this);
        BikeStore.load(this);
        setContentView(buildUi());
        // the launch intent is handled once: not again when Android recreates the activity
        // (rotation, restart after a crash, opened from recents)
        boolean fromHistory = (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        if (savedInstanceState == null && !fromHistory) pendingIntent = getIntent();
        android.companion.AssociationInfo bike = BikePresence.association(this);
        if (bike != null) BikePresence.observe(this, bike); // make sure the system keeps watching
    }

    /** Intent from adb to act on once resumed: services using GPS may only start while we are visible. */
    private Intent pendingIntent;

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        pendingIntent = intent; // onResume follows
    }

    /** Copies the log (and a notification capture) to Download/KawaNav, see {@link LogExport}. */
    private void exportLog() {
        LogExport.export(this);
    }

    /**
     * Test switches from a PC, e.g.
     * adb shell am start -n io.github.darthbob.kawanav/io.github.darthbob.kawanav.MainActivity --ez bridge true|false
     * Also: --ez free_mode true|false, --es offline_region bayern, --ez offline_cancel true, --ez export_log true,
     * --ez notif_capture true|false, --ez notif_capture_all true|false, --ez cameras true|false,
     * --ei camera_warn 500
     * Every one of them is a debug-build switch: {@link Hub#adbAllowed} refuses them all in a release
     * build, because this activity is exported and any installed app could send them.
     */
    private void handleAdbIntent(Intent i) {
        if (i == null) return;
        // This activity is exported, so a release build must ignore every control extra: see Hub.adbAllowed.
        if (Hub.adbAllowed("free_mode", Hub.DEBUG_TOOLS) && i.hasExtra("free_mode")) {
            prefs.edit().putBoolean(Hub.KEY_FREE_MODE, i.getBooleanExtra("free_mode", false)).apply();
            BridgeService.settingsChanged();
        }
        if (Hub.adbAllowed("offline_cancel", Hub.DEBUG_TOOLS) && i.getBooleanExtra("offline_cancel", false)) {
            OfflineService.stop(this);
        }
        if (Hub.adbAllowed("export_log", Hub.DEBUG_TOOLS) && i.getBooleanExtra("export_log", false)) {
            Logger.withLogFiles(this::exportLog);
        }
        if (Hub.adbAllowed(OfflineService.EXTRA_REGION, Hub.DEBUG_TOOLS) && i.hasExtra(OfflineService.EXTRA_REGION)) {
            OfflineService.startRegion(this, i.getStringExtra(OfflineService.EXTRA_REGION));
        }
        if (Hub.DEBUG_TOOLS) {
            // debug builds: vehicle data tests, e.g. --es bike_read 41, --ei init_level 2, --es replay 20261013-190000.txt
            if (i.hasExtra("bike_read")) {
                int id;
                try {
                    id = Integer.parseInt(String.valueOf(i.getStringExtra("bike_read")), 16);
                } catch (NumberFormatException e) {
                    id = -1;
                }
                Logger.log("adb: read " + i.getStringExtra("bike_read") + ": " + BridgeService.read(id));
            }
            int level = i.getIntExtra("init_level", -1);
            if (level >= KawaProtocol.INIT_NONE && level <= KawaProtocol.INIT_FULL) {
                prefs.edit().putInt(Hub.KEY_DEBUG_INIT_LEVEL, level).apply();
            }
            if (i.hasExtra("raw_capture")) prefs.edit().putBoolean(Hub.KEY_DEBUG_CAPTURE, i.getBooleanExtra("raw_capture", false)).apply();
            if (i.hasExtra("cameras")) {
                prefs.edit().putBoolean(Hub.KEY_CAMERAS, i.getBooleanExtra("cameras", false)).apply();
                BridgeService.settingsChanged();
            }
            if (i.hasExtra("camera_warn")) {
                prefs.edit().putInt(Hub.KEY_CAMERA_WARN, i.getIntExtra("camera_warn", Hub.CAMERA_WARN_DEFAULT)).apply();
            }
            if (i.hasExtra("notif_capture")) {
                prefs.edit().putBoolean(Hub.KEY_DEBUG_NOTIF_CAPTURE, i.getBooleanExtra("notif_capture", false)).apply();
                if (!i.getBooleanExtra("notif_capture", false)) NotifCapture.stop();
            }
            if (i.hasExtra("ignore_caps")) {
                prefs.edit().putBoolean(Hub.KEY_IGNORE_CAPS, i.getBooleanExtra("ignore_caps", false)).apply();
                BridgeService.settingsChanged();
            }
            if (i.hasExtra("notif_capture_all")) {
                prefs.edit().putBoolean(Hub.KEY_DEBUG_NOTIF_CAPTURE_ALL, i.getBooleanExtra("notif_capture_all", false)).apply();
            }
            // open a screen directly, e.g. --es screen rides | bike | settings | ride --es ride <id>
            if (i.hasExtra("screen")) {
                String screen = i.getStringExtra("screen");
                if ("rides".equals(screen)) openTab(TAB_RIDES, null);
                else if ("bike".equals(screen)) openTab(TAB_BIKE, null);
                else if ("settings".equals(screen)) openTab(TAB_SETTINGS, i.getStringExtra(EXTRA_SECTION));
                else if ("fuel".equals(screen)) startActivity(new Intent(this, FuelActivity.class));
                else if ("battery".equals(screen)) startActivity(new Intent(this, BatteryActivity.class));
                else if ("maintenance".equals(screen)) startActivity(new Intent(this, MaintenanceActivity.class));
                else if ("ride".equals(screen)) {
                    Intent target = new Intent(this, RideActivity.class);
                    if (i.hasExtra("ride")) target.putExtra(RideActivity.EXTRA_ID, i.getStringExtra("ride"));
                    startActivity(target);
                }
            }
            if (i.hasExtra("replay")) {
                // a capture of this phone, or a file copied into the app's files/ (adb push + run-as cp)
                java.io.File f = new java.io.File(RawCapture.dir(this), i.getStringExtra("replay"));
                if (!f.isFile()) f = new java.io.File(getFilesDir(), i.getStringExtra("replay"));
                Logger.log("adb: replay " + f.getName() + ": " + BridgeService.replay(f));
            }
        }
        if (Hub.DEBUG_TOOLS && i.hasExtra("bridge")) {
            if (i.getBooleanExtra("bridge", false)) {
                if (!Hub.serviceRunning) BridgeService.start(this);
            } else {
                BridgeService.stop(this);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeService.appVisible();
        BikePresence.invalidate(); // back from the system's Bluetooth settings: the link may be gone
        bannerAt = 0;              // and the banner's own checks are due again
        // back from the guide's permission dialog or settings screen: that step is over, so the guide
        // moves on. Only when the wait was the guide's — an ordinary resume must not spend a step.
        boolean guideReturned = setupWaiting;
        setupWaiting = false;
        if (guideReturned) setupStepDone();
        if (listenerSettingsOpened) {
            listenerSettingsOpened = false;
            // back without notification access: with a downloaded APK, Android greys the switch out
            if (!hasNotificationAccess() && installedFromFile()) handler.post(this::showRestrictedSettingsHelp);
        }
        handler.post(this::continueSetup);
        long now = System.currentTimeMillis();
        if (!BuildConfig.PLAY && now - updateCheckedAt >= UPDATE_CHECK_MS) { // not in the Play build: Play updates it
            updateCheckedAt = now;
            checkForUpdate();
        }
        if (pendingUpdate != null) {
            // back from Android's "Install unknown apps" screen
            Updater.Release r = pendingUpdate;
            pendingUpdate = null;
            if (getPackageManager().canRequestPackageInstalls()) handler.post(() -> installUpdate(r));
        }
        if (pendingIntent != null) {
            Intent i = pendingIntent;
            pendingIntent = null;
            handler.post(() -> handleAdbIntent(i)); // after the resume has completed
        }
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateUi();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        boolean guide = fromSetup;
        fromSetup = false;
        if (guide) {
            // Android may answer without showing anything (declined before): go on right away
            setupWaiting = false;
            handler.post(this::setupStepDone);
        }
        List<String> denied = requestCode == REQ_BG_LOCATION
                ? (hasBackgroundLocation() ? new ArrayList<>() : List.of(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                : missingPermissions();
        if (!denied.isEmpty()) {
            Logger.log("Permissions not granted: " + denied);
            // Android stops showing the request after it was declined: when asked from the banner,
            // go to the app's settings instead (the guide just moves on, the banner stays)
            boolean blocked = false;
            for (String d : denied) if (!shouldShowRequestPermissionRationale(d)) blocked = true;
            if (blocked && !guide) openAppSettings();
        }
        updateUi();
    }

    // ------------------------------------------------------------------ first-start guide

    /**
     * First start: asks for everything KawaNav needs, one step at a time (permissions, location
     * "all the time", reading Maps' notification, unrestricted battery). Each step is offered once,
     * declined or not; whatever is still missing afterwards stays in the orange banner.
     * Called on every resume; continues after each permission dialog or settings screen.
     */
    private void continueSetup() {
        if (setupWaiting || setupDialog || isFinishing()) return;
        if (!prefs.getBoolean(KEY_NOTICE_SEEN, false)) {
            setupDialog = true;
            new AlertDialog.Builder(this)
                    .setTitle(Lang.t(R.string.main_notice_title))
                    .setMessage(Lang.t(R.string.main_riding_notice) + "\n\n" + Lang.t(R.string.main_affiliation_notice))
                    .setPositiveButton(Lang.t(R.string.main_notice_ok), (d, w) -> {
                        prefs.edit().putBoolean(KEY_NOTICE_SEEN, true).apply();
                        setupDialog = false;
                        continueSetup();
                    })
                    .setCancelable(false)
                    .show();
            return;
        }
        int step = prefs.getInt(KEY_SETUP_STEP, 0);
        while (step < SETUP_STEPS) {
            int s = step++;
            // The step in progress is what is stored here; it is advanced only once the step is over
            // (setupStepDone). Writing the *next* one before running the step marked it done before its
            // permission dialog was even answered: the app killed while that dialog was on screen left
            // the step consumed, and its permission was never asked again.
            prefs.edit().putInt(KEY_SETUP_STEP, s).apply();
            if (!setupNeeded(s)) continue;
            stepInFlight = s;
            runSetupStep(s);
            return;
        }
        prefs.edit().putInt(KEY_SETUP_STEP, SETUP_STEPS).apply(); // nothing left to ask for
        offerPlay();
    }

    /**
     * Once, in the GitHub build of a rider who updated it (not a new install): KawaNav is on Google Play,
     * which installs over this version, keeps the data and takes over the updates.
     */
    private void offerPlay() {
        if (BuildConfig.PLAY || prefs.getBoolean(KEY_PLAY_OFFERED, false) || !updatedBefore()) return;
        prefs.edit().putBoolean(KEY_PLAY_OFFERED, true).apply();
        Logger.log("Google Play offered");
        setupDialog = true; // an update offered meanwhile waits for the next start
        new AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.main_play_title))
                .setMessage(Lang.t(R.string.main_play_text))
                .setPositiveButton(Lang.t(R.string.main_play_open), (d, w) -> openPlayPage())
                .setNegativeButton(Lang.t(R.string.main_play_stay), null)
                .setOnDismissListener(d -> setupDialog = false)
                .show();
    }

    /** Whether this install was updated at least once, rather than installed fresh. */
    private boolean updatedBefore() {
        try {
            android.content.pm.PackageInfo p = getPackageManager().getPackageInfo(getPackageName(), 0);
            return p.lastUpdateTime > p.firstInstallTime;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /**
     * The guide's step is over — answered, declined, or back from a settings screen — so the next one
     * is offered. Idempotent for one step: the return from a permission dialog can arrive through both
     * onResume and onRequestPermissionsResult, and only the first of them must advance.
     */
    private void setupStepDone() {
        if (stepInFlight < 0) return;
        int s = stepInFlight;
        stepInFlight = -1;
        prefs.edit().putInt(KEY_SETUP_STEP, s + 1).apply();
        continueSetup();
    }

    private boolean setupNeeded(int step) {
        switch (step) {
            case 0: return !missingPermissions().isEmpty();
            case 1: return !hasBackgroundLocation()
                    && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            case 2: return Hub.mapsEnabled(this) && !hasNotificationAccess();
            default: return !batteryUnrestricted();
        }
    }

    private void runSetupStep(int step) {
        switch (step) {
            case 0:
                setupWaiting = true;
                fromSetup = true;
                requestMissingPermissions();
                break;
            case 1:
                setupDialog = true;
                askBackgroundLocation(() -> {
                    // Android's dialog opens: the guide goes on when KawaNav is back
                    setupDialog = false;
                    setupWaiting = true;
                    fromSetup = true;
                }, () -> {
                    setupDialog = false;
                    setupStepDone(); // declined or not available: the step is over either way
                });
                break;
            case 2:
                setupDialog = true;
                new AlertDialog.Builder(this)
                        .setTitle(Lang.t(R.string.main_maps_access_title))
                        .setMessage(Lang.t(R.string.main_maps_access_message))
                        .setPositiveButton(Lang.t(R.string.common_continue), (d, w) -> {
                            setupDialog = false;
                            setupWaiting = true;
                            openListenerSettings();
                        })
                        .setNegativeButton(Lang.t(R.string.main_not_now), (d, w) -> {
                            setupDialog = false;
                            setupStepDone();
                        })
                        .setCancelable(false)
                        .show();
                break;
            default:
                setupWaiting = true;
                requestBatteryExemption(); // Android's own dialog explains it
                break;
        }
    }

    private void openListenerSettings() {
        listenerSettingsOpened = true;
        startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }

    /**
     * Installed from a downloaded APK (not an app store or adb): Android 13+ then blocks
     * "restricted settings" such as notification access until the user allows them in App info.
     */
    private boolean installedFromFile() {
        try {
            int source = getPackageManager().getInstallSourceInfo(getPackageName()).getPackageSource();
            return source == PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE
                    || source == PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** How to unlock notification access for a downloaded APK, with a screenshot of the ⋮ menu. */
    private void showRestrictedSettingsHelp() {
        if (isFinishing()) return;
        setupDialog = true; // the first-start guide waits for this dialog
        LinearLayout c = column();
        c.setPadding(dp(24), dp(8), dp(24), 0);
        c.addView(itemTitle(Lang.t(R.string.main_restricted_steps)));
        android.widget.ImageView shot = new android.widget.ImageView(this);
        shot.setImageResource(R.drawable.restricted_settings_help);
        shot.setAdjustViewBounds(true);
        shot.setContentDescription(Lang.t(R.string.main_restricted_shot));
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(14), 0, 0);
        c.addView(shot, lp);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(c);
        boolean[] leaving = {false};
        new AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.main_restricted_title))
                .setView(scroll)
                .setPositiveButton(Lang.t(R.string.main_open_app_info), (d, w) -> {
                    leaving[0] = true; // the guide goes on when KawaNav is back (onResume)
                    openAppSettings();
                })
                .setNeutralButton(Lang.t(R.string.main_try_switch), (d, w) -> {
                    leaving[0] = true;
                    openListenerSettings();
                })
                .setNegativeButton(Lang.t(R.string.common_close), null)
                .setOnDismissListener(d -> {
                    setupDialog = false;
                    if (!leaving[0]) continueSetup();
                })
                .show();
    }

    private void requestBatteryExemption() {
        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:" + getPackageName())));
    }

    private boolean batteryUnrestricted() {
        return getSystemService(android.os.PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean hasNotificationAccess() {
        String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(new ComponentName(this, MapsListener.class).flattenToString());
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        night = isNight();
        LinearLayout root = column();
        root.setPadding(dp(Ui.SPACE4), dp(Ui.SPACE3), dp(Ui.SPACE4), dp(Ui.SPACE6));

        LinearLayout head = row();
        head.setPadding(0, dp(Ui.SPACE2), 0, dp(Ui.SPACE2));
        head.setMinimumHeight(dp(56));
        TextView title = display("KawaNav");
        head.addView(title, weight());
        statusChip = pill("", Ui.surface(night), Ui.inkSecondary(night));
        statusChip.setTextSize(13);
        statusChip.setPadding(dp(10), dp(5), dp(12), dp(5));
        head.addView(statusChip);
        root.addView(head);

        root.addView(banner());
        root.addView(bikeAlertCard());
        root.addView(cameraWarning());
        root.addView(dashPanel());
        root.addView(rideStrip());
        root.addView(sectionHeader(R.drawable.ic_moto, Lang.t(R.string.main_my_vehicle)));
        root.addView(vehicleCard());
        root.addView(sectionHeader(R.drawable.ic_grid, Lang.t(R.string.main_menu)));
        root.addView(menu());
        return tabPage(TAB_HOME, root);
    }

    /** Warnings from the bike (tyre pressure, TPMS sensor, ABS, 12 V battery), while they last. */
    private LinearLayout bikeAlertCard() {
        alertCard = column();
        alertCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.dangerFill(night));
        bg.setCornerRadius(dp(16));
        alertCard.setBackground(bg);
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView warn = icon(R.drawable.ic_alert, false);
        warn.setColorFilter(0xFFFFFFFF);
        r.addView(warn, iconGap());
        alertText = text(15, true);
        alertText.setTextColor(0xFFFFFFFF);
        r.addView(alertText, weight());
        alertCard.addView(r);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(6), 0, dp(6));
        alertCard.setLayoutParams(lp);
        alertCard.setVisibility(View.GONE);
        return alertCard;
    }

    /**
     * The speed camera ahead, while it is inside the warning distance: the one thing the rider cannot
     * see coming. Hidden the rest of the time (the dash shows it too, see BridgeService).
     */
    private LinearLayout cameraWarning() {
        cameraCard = column();
        cameraCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.warnFill());
        bg.setCornerRadius(dp(16));
        cameraCard.setBackground(bg);
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.addView(icon(R.drawable.ic_camera, false), iconGap());
        LinearLayout t = column();
        cameraText = itemTitle("");
        cameraText.setTextColor(Ui.bannerInk());
        cameraText.setTextSize(16);
        t.addView(cameraText);
        TextView sub = secondary(Lang.t(R.string.main_camera_sub));
        sub.setTextColor(Ui.bannerInk());
        t.addView(sub);
        r.addView(t, weight());
        cameraCard.addView(r);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, 0, 0, dp(Ui.SPACE3));
        cameraCard.setLayoutParams(lp);
        cameraCard.setVisibility(View.GONE);
        return cameraCard;
    }

    /**
     * What the rider checks most: what the dash shows right now (the arrow and its distance, big, in a
     * dark panel like the dash itself), the link to the bike, and Start / Stop.
     */
    private LinearLayout dashPanel() {
        LinearLayout c = panel();
        TextView label = secondary(Lang.t(R.string.main_on_dash));
        c.addView(label);
        LinearLayout meter = row();
        meter.setPadding(0, dp(Ui.SPACE2), 0, dp(Ui.SPACE2));
        meterArrow = text(52, true);
        meterArrow.setGravity(Gravity.CENTER);
        meterArrow.setMinWidth(dp(68));
        meterArrow.setTextColor(Ui.accentText(night));
        meter.addView(meterArrow);
        LinearLayout mt = column();
        meterTextBlock = mt;
        meterDistance = figure(40, Gravity.START);
        mt.addView(meterDistance.view);
        meterText = text(16, false);
        meterText.setTypeface(Ui.titles());
        mt.addView(meterText);
        meterSource = text(13, false);
        meterSource.setTextColor(Ui.highlight(night));
        mt.addView(meterSource);
        meter.addView(mt, weight());
        c.addView(meter);
        statusHint = secondary("");
        statusHint.setPadding(0, 0, 0, dp(Ui.SPACE3));
        c.addView(statusHint);
        startButton = primaryButton("", v -> toggleBridge());
        c.addView(startButton, matchWrap());
        return c;
    }

    /** While a ride is recorded: its time and distance, Pause / Continue and Stop. Gone otherwise. */
    private LinearLayout rideStrip() {
        LinearLayout c = card();
        LinearLayout head = row();
        rideTitle = text(16, false);
        rideTitle.setTypeface(Ui.titles());
        head.addView(rideTitle, weight());
        c.addView(head);
        rideStatus = number(20);
        rideStatus.setPadding(0, dp(Ui.SPACE1), 0, dp(Ui.SPACE2));
        c.addView(rideStatus);
        LinearLayout buttons = row();
        ridePauseButton = secondaryButton(Lang.t(R.string.main_pause), v -> {
            BridgeService.toggleRidePause();
            handler.postDelayed(this::updateUi, 300);
        });
        buttons.addView(ridePauseButton, weight());
        View gap = new View(this);
        buttons.addView(gap, new LinearLayout.LayoutParams(dp(Ui.SPACE2), 1));
        buttons.addView(neutralButton(Lang.t(R.string.main_stop_ride), v -> {
            BridgeService.stopRide();
            handler.postDelayed(this::updateUi, 300);
        }), weight());
        c.addView(buttons);
        c.setVisibility(View.GONE);
        rideStrip = c;
        return c;
    }

    /**
     * The bike's last values, like Rideology's "My vehicle": its name, the range, the fuel gauge and the
     * odometer. The card opens the Bike tab with everything else.
     */
    private LinearLayout vehicleCard() {
        LinearLayout c = card();
        LinearLayout head = row();
        bikeTitle = text(17, false);
        bikeTitle.setTypeface(Ui.titles());
        head.addView(bikeTitle, weight());
        head.addView(chevron());
        c.addView(head);
        bikeUpdated = secondary("");
        c.addView(bikeUpdated);

        bikeStats = row();
        bikeStats.setPadding(0, dp(Ui.SPACE3), 0, dp(Ui.SPACE1));
        bikeStats.setGravity(Gravity.BOTTOM);
        LinearLayout range = column();
        bikeRange = figure(28, Gravity.START);
        range.addView(bikeRange.view);
        range.addView(note(Lang.t(R.string.main_range)));
        bikeStats.addView(range, weight());
        LinearLayout fuel = column();
        bikeFuel = new SegmentBar(this);
        fuel.addView(bikeFuel, new LinearLayout.LayoutParams(dp(96), dp(14)));
        bikeFuelText = note(Lang.t(R.string.main_fuel));
        bikeFuelText.setPadding(0, dp(Ui.SPACE2), 0, 0);
        fuel.addView(bikeFuelText);
        bikeStats.addView(fuel, weight());
        LinearLayout odo = column();
        bikeOdometer = figure(22, Gravity.START);
        odo.addView(bikeOdometer.view);
        odo.addView(note(Lang.t(R.string.main_odometer)));
        bikeStats.addView(odo, weight());
        c.addView(bikeStats);
        c.setOnClickListener(v -> openTab(TAB_BIKE, null));
        return c;
    }

    /** Rideology's tile menu: the places a rider goes to now and then. */
    private View menu() {
        return statGrid(3,
                menuTile(R.drawable.ic_route, NavService.running() ? Lang.t(R.string.settings_section_navigation) : Lang.t(R.string.settings_route_planner),
                        v -> startActivity(new Intent(this, NavService.running() ? NavActivity.class : PlannerActivity.class))),
                menuTile(R.drawable.ic_list, Lang.t(R.string.settings_rides), v -> openTab(TAB_RIDES, null)),
                menuTile(R.drawable.ic_pin, Lang.t(R.string.main_walk), v -> walkToBike()),
                menuTile(R.drawable.ic_map, Lang.t(R.string.settings_section_maps), v -> openTab(TAB_SETTINGS, "maps")),
                menuTile(R.drawable.ic_power, Lang.t(R.string.settings_section_autostart), v -> openTab(TAB_SETTINGS, "autostart")),
                menuTile(R.drawable.ic_road, Lang.t(R.string.settings_section_road), v -> openTab(TAB_SETTINGS, "road")),
                menuTile(R.drawable.ic_bell, Lang.t(R.string.main_dash_icons), v -> openTab(TAB_SETTINGS, "dash")));
    }

    /** Opens Maps on foot to where the bike was parked (where the link to it was lost). */
    private void walkToBike() {
        BikeData.Place p = Hub.bike.parked;
        if (p == null) {
            android.widget.Toast.makeText(this, Lang.t(R.string.main_no_parked),
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        android.net.Uri uri = android.net.Uri.parse(String.format(Locale.ROOT,
                "https://www.google.com/maps/dir/?api=1&destination=%.6f,%.6f&travelmode=walking", p.lat, p.lon));
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, Lang.t(R.string.main_no_maps_app), android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void updateUi() {
        updateTabBar();
        // --- status: a short state in the chip, the details in the panel
        String chip;
        int chipInk;
        if (!Hub.serviceRunning) {
            chip = Lang.t(R.string.common_off);
            chipInk = Ui.inkSecondary(night);
            boolean autostart = BikePresence.enabled(this) || prefs.getString(Hub.KEY_HELMET, null) != null;
            statusHint.setText(autostart && Hub.autostartPaused(this)
                    ? Lang.t(R.string.main_stopped_by_hand)
                    : Lang.t(R.string.main_start_hint));
        } else {
            boolean noBike = Hub.bikeStatus.equals(Lang.t(R.string.bridge_no_paired));
            chip = Hub.bikeConnected ? Lang.t(R.string.main_chip_connected) : Hub.bikeOlderDash ? Lang.t(R.string.main_chip_not_supported)
                    : noBike ? Lang.t(R.string.main_chip_not_paired) : Lang.t(R.string.main_chip_searching);
            chipInk = Hub.bikeConnected ? Ui.ok(night) : noBike || Hub.bikeOlderDash ? Ui.danger(night) : Ui.warn(night);
            statusHint.setText(Hub.bikeStatus + (Hub.bikeHint.isEmpty() ? "" : "\n" + Hub.bikeHint));
        }
        String chipText = "● " + chip;
        if (!chipText.contentEquals(statusChip.getText())) statusChip.setText(chipText);
        statusChip.setTextColor(chipInk);

        Hub.Output out = Hub.output;
        // the bike's own warnings, one line each, while they last
        java.util.List<BikeAlerts.Alert> alerts = Hub.bikeAlerts;
        alertCard.setVisibility(alerts.isEmpty() ? View.GONE : View.VISIBLE);
        if (!alerts.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (BikeAlerts.Alert a : alerts) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(a.title).append(" — ").append(a.detail);
            }
            if (!sb.toString().contentEquals(alertText.getText())) alertText.setText(sb);
        }
        // the camera warning is shown while the bridge says one is ahead (it also goes to the dash)
        boolean camera = out != null && out.alert != null;
        cameraCard.setVisibility(camera ? View.VISIBLE : View.GONE);
        if (camera && !out.alert.contentEquals(cameraText.getText())) cameraText.setText(out.alert);
        if (!Hub.serviceRunning || out == null) {
            meterArrow.setVisibility(View.GONE);
            meterDistance.view.setVisibility(View.GONE);
            meterText.setText(Hub.serviceRunning ? Lang.t(R.string.main_nothing_to_show) : Lang.t(R.string.main_nothing_sent));
            boolean maps = Hub.mapsEnabled(this);
            meterSource.setText(!Hub.serviceRunning ? ""
                    : maps && Hub.maps != null ? Lang.t(R.string.main_maps_starting)
                    : Hub.freeMode(this) ? (Hub.curveStatus.contains("·") ? Lang.t(R.string.main_waiting_gps) : Hub.curveStatus)
                    : maps ? Lang.t(R.string.main_start_maps_or_curves)
                    : Lang.t(R.string.main_turn_on_maps_or_curves));
        } else {
            meterArrow.setVisibility(View.VISIBLE);
            meterArrow.setText(arrow(out.turn));
            boolean dist = out.distanceM >= 0;
            meterDistance.view.setVisibility(dist ? View.VISIBLE : View.GONE);
            if (dist) meterDistance.set(distance(out.distanceM));
            meterText.setText(turnName(out.turn));
            meterSource.setText("Maps".equals(out.source) ? Lang.t(R.string.main_from_maps)
                    : "Camera".equals(out.source) ? Lang.t(R.string.main_from_camera)
                    : Lang.t(R.string.main_from_curves));
        }
        meterSource.setVisibility(meterSource.getText().length() > 0 ? View.VISIBLE : View.GONE);
        // the text sits next to the arrow, or flush left when there is none
        meterTextBlock.setPadding(meterArrow.getVisibility() == View.VISIBLE ? dp(Ui.SPACE3) : 0, 0, 0, 0);
        startButton.setText(Hub.serviceRunning ? Lang.t(R.string.main_stop_kawanav) : Lang.t(R.string.main_start_kawanav));
        if (Hub.serviceRunning) neutral(startButton);
        else primary(startButton);

        // --- ride being recorded
        boolean recording = Hub.rideState != RideRecorder.IDLE;
        rideStrip.setVisibility(recording ? View.VISIBLE : View.GONE);
        if (recording) {
            boolean paused = Hub.rideState == RideRecorder.PAUSED;
            rideTitle.setText(paused ? Lang.t(R.string.main_ride_paused) : Lang.t(R.string.main_ride_recording));
            rideTitle.setTextColor(paused ? Ui.warn(night) : Ui.recording());
            rideStatus.setText(Hub.rideText);
            ridePauseButton.setText(paused ? Lang.t(R.string.common_continue) : Lang.t(R.string.main_pause));
        }

        // --- bike
        BikeData b = Hub.bike;
        bikeTitle.setText(BikeActivity.name(b, prefs.getString(Hub.KEY_BIKE_NAME, null)));
        BikeFrames.VehicleInfo info = b.info;
        bikeStats.setVisibility(info != null ? View.VISIBLE : View.GONE);
        if (info != null) {
            bikeRange.set(info.rangeKm >= 0 ? Lang.t(R.string.unit_km, info.rangeKm) : "–");
            bikeOdometer.set(info.odometerKm >= 0 ? Lang.t(R.string.unit_km_grouped, info.odometerKm) : "–");
            bikeFuel.set(info.fuelBars, BikeActivity.fuelSegments(info.fuelBars));
            bikeFuel.setReserve(info.fuelBars == BikeFrames.VehicleInfo.FUEL_RESERVE);
            bikeFuelText.setText(info.fuelBars >= 0 ? Lang.t(R.string.main_fuel_bars, BikeActivity.fuelWords(info.fuelBars))
                    : Lang.t(R.string.main_fuel));
        }
        bikeUpdated.setText(Hub.bikeConnected && info != null ? Lang.t(R.string.main_chip_connected)
                : info == null ? Lang.t(R.string.main_bike_values_hint)
                : BikeActivity.lastRead(b, System.currentTimeMillis()));

        // --- banner: what still keeps KawaNav from working fully. The checks behind it are binder
        // round-trips (companion device, Bluetooth, location, power, permissions); on the half-second
        // refresh that was six of them twice a second, on the main thread. They are read every few
        // seconds instead, and again on resume — which is when a permission or setting can have changed.
        long nowBanner = System.currentTimeMillis();
        if (nowBanner - bannerAt >= BANNER_MS) {
            bannerAt = nowBanner;
            permsOk = missingPermissions().isEmpty();
            android.bluetooth.BluetoothAdapter bt = getSystemService(android.bluetooth.BluetoothManager.class).getAdapter();
            btEnabled = bt != null && bt.isEnabled();
            pairedOk = BridgeService.pairedBike(this) != null;
            locationOn = getSystemService(android.location.LocationManager.class).isLocationEnabled();
            notifAccess = hasNotificationAccess();
            batteryOk = batteryUnrestricted();
            backgroundLocation = hasBackgroundLocation();
        }
        android.companion.AssociationInfo bike = BikePresence.association(this);
        boolean anyAuto = bike != null || prefs.getString(Hub.KEY_HELMET, null) != null;
        boolean curves = Hub.freeMode(this) || prefs.getInt(Hub.KEY_NAV_CURVES, 0) > 0;
        int missing = 0;
        missing += show(permRow, !permsOk);
        missing += show(bluetoothRow, permsOk && !btEnabled);
        missing += show(pairRow, permsOk && btEnabled && !pairedOk);
        pairSub.setText(Hub.pairStatus.isEmpty() ? Lang.t(R.string.main_pair_hint) : Hub.pairStatus);
        missing += show(gpsRow, curves && !locationOn);
        boolean dashAlerts = prefs.getBoolean(Hub.KEY_DASH_CALLS, false) || prefs.getBoolean(Hub.KEY_DASH_MAIL, false);
        missing += show(accessRow, (Hub.mapsEnabled(this) || dashAlerts) && !notifAccess);
        missing += show(batteryRow, !batteryOk);
        missing += show(bgLocRow, curves && anyAuto && !backgroundLocation);
        banner.setVisibility(missing > 0 ? View.VISIBLE : View.GONE);
        bannerTitle.setText(Lang.plural(R.plurals.main_banner_title, missing));
    }

    /** Shows the banner row when needed; 1 if shown. */
    private static int show(View row, boolean needed) {
        row.setVisibility(needed ? View.VISIBLE : View.GONE);
        return needed ? 1 : 0;
    }

    /** Orange banner on top: what still keeps KawaNav from working fully, each with a button to fix it. */
    private LinearLayout banner() {
        banner = column();
        banner.setPadding(dp(16), dp(14), dp(16), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.warnFill());
        bg.setCornerRadius(dp(16));
        banner.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(6), 0, dp(6));
        banner.setLayoutParams(lp);
        bannerTitle = text(17, true);
        bannerTitle.setTextColor(Ui.bannerInk());
        LinearLayout bannerHead = row();
        android.widget.ImageView warn = icon(R.drawable.ic_alert, false);
        warn.setColorFilter(Ui.bannerInk());
        bannerHead.addView(warn);
        LinearLayout.LayoutParams warnLp = weight();
        warnLp.leftMargin = dp(Ui.SPACE2);
        bannerHead.addView(bannerTitle, warnLp);
        banner.addView(bannerHead);
        TextView sub = text(13, false);
        sub.setTextColor(Ui.bannerInk());
        sub.setText(Lang.t(R.string.main_banner_sub));
        banner.addView(sub);
        permRow = bannerRow(Lang.t(R.string.main_perms),
                Lang.t(R.string.main_perms_sub), Lang.t(R.string.main_allow), v -> requestMissingPermissions());
        bluetoothRow = bannerRow(Lang.t(R.string.main_bluetooth), Lang.t(R.string.main_bluetooth_sub), Lang.t(R.string.main_turn_on),
                v -> enableBluetooth());
        pairRow = bannerRow(Lang.t(R.string.main_pair), Lang.t(R.string.main_pair_hint), Lang.t(R.string.main_pair_button), v -> pairBike());
        pairSub = (TextView) pairRow.getTag();
        gpsRow = bannerRow(Lang.t(R.string.main_gps), Lang.t(R.string.main_gps_sub), Lang.t(R.string.main_open),
                v -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
        accessRow = bannerRow(Lang.t(R.string.main_access), installedFromFile()
                        ? Lang.t(R.string.main_access_sub_file)
                        : Lang.t(R.string.main_access_sub),
                Lang.t(R.string.main_open), v -> openListenerSettings());
        batteryRow = bannerRow(Lang.t(R.string.main_battery), Lang.t(R.string.main_battery_sub),
                Lang.t(R.string.main_allow), v -> requestBatteryExemption());
        bgLocRow = bannerRow(Lang.t(R.string.main_bg_location), Lang.t(R.string.main_bg_location_sub),
                Lang.t(R.string.main_allow), v -> askBackgroundLocation());
        for (View r : new View[]{permRow, bluetoothRow, pairRow, gpsRow, accessRow, batteryRow, bgLocRow}) banner.addView(r);
        return banner;
    }

    private View bannerRow(String title, String sub, String action, View.OnClickListener l) {
        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, dp(4));
        LinearLayout t = column();
        TextView tt = text(15, true);
        tt.setTextColor(Ui.bannerInk());
        tt.setText(title);
        t.addView(tt);
        TextView st = text(13, false);
        st.setTextColor(Ui.bannerInk());
        st.setAlpha(0.8f);
        st.setText(sub);
        t.addView(st);
        r.addView(t, weight());
        Button b = button(action, l);
        b.setTextColor(Ui.bannerInk());
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setStateListAnimator(null);
        b.setMinWidth(dp(72));
        GradientDrawable bb = new GradientDrawable();
        bb.setColor(0xFFFFFFFF);
        bb.setCornerRadius(dp(22));
        b.setBackground(bb);
        b.setPadding(dp(16), 0, dp(16), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        b.setMinHeight(dp(Ui.TOUCH_MIN));
        lp.setMargins(dp(10), 0, 0, 0);
        r.addView(b, lp);
        r.setOnClickListener(l);
        r.setTag(st); // the subtitle, for rows that show progress
        return r;
    }


    /** Pairs the phone with the bike (and sets up autostart), see {@link BikePresence#pair}. */
    /**
     * Asks Android to switch Bluetooth on. The row only shows with the Bluetooth permission, but the
     * permission can be taken back while the screen is open: ask for it again then.
     */
    private void enableBluetooth() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestMissingPermissions();
            return;
        }
        startActivity(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
    }

    private void pairBike() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestMissingPermissions();
            return;
        }
        BikePresence.pair(this);
    }

    // ------------------------------------------------------------------ meter display

    private String distance(int m) {
        if (prefs.getBoolean(Hub.KEY_IMPERIAL, false)) return Math.round(m / 0.3048) + " ft";
        return m >= 1000 ? String.format(Locale.ROOT, "%.1f km", m / 1000.0) : m + " m";
    }

    /** The arrows of {@link KawaProtocol#TURN_NAMES} in words, 0-17. */
    private static final int[] TURN_TEXTS = {R.string.turn_straight, R.string.turn_left, R.string.turn_right,
            R.string.turn_sharp_left, R.string.turn_sharp_right, R.string.turn_slight_left, R.string.turn_slight_right,
            R.string.turn_u_left, R.string.turn_u_right, R.string.turn_fork_left, R.string.turn_fork_right,
            R.string.turn_fork_middle, R.string.turn_ramp_left, R.string.turn_ramp_right, R.string.turn_exit_left,
            R.string.turn_exit_right, R.string.turn_merge_left, R.string.turn_merge_right};

    /** The arrow on the dash in words, for the screen (the log keeps {@link KawaProtocol#TURN_NAMES}). */
    static String turnName(int turn) {
        if (turn >= 18 && turn <= 29) return Lang.t(R.string.turn_roundabout, turn - 17);
        if (turn >= 30 && turn <= 41) return Lang.t(R.string.turn_roundabout, turn - 29);
        if (turn >= 0 && turn < TURN_TEXTS.length) return Lang.t(TURN_TEXTS[turn]);
        if (turn == 42) return Lang.t(R.string.turn_departure);
        if (turn == 43) return Lang.t(R.string.turn_destination);
        if (turn >= 44 && turn <= 55) return Lang.t(R.string.turn_waypoint, turn - 43);
        return "?";
    }

    /** A symbol close to the meter's arrow. */
    static String arrow(int turn) {
        switch (turn) {
            case 0: case 11: case 42: return "↑";
            case 1: return "↰";
            case 2: return "↱";
            case 3: return "↙";
            case 4: return "↘";
            case 5: case 9: case 12: case 14: case 16: return "↖";
            case 6: case 10: case 13: case 15: case 17: return "↗";
            case 7: return "↶";
            case 8: return "↷";
            case 43: return "◎";
            default:
                if (turn >= 18 && turn <= 29) return "↻";
                if (turn >= 30 && turn <= 41) return "↺";
                return "•";
        }
    }

    private void toggleBridge() {
        if (Hub.serviceRunning) {
            BridgeService.stop(this);
            return;
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestMissingPermissions();
            return;
        }
        BridgeService.start(this);
    }

    // ------------------------------------------------------------------ in-app update

    private void checkForUpdate() {
        new Thread(() -> {
            try {
                Updater.Release r = Updater.check();
                if (r != null) runOnUiThread(() -> offerUpdate(r));
            } catch (Exception e) {
                Logger.log("Update check failed: " + e);
                updateCheckedAt = 0; // offline, say: try again the next time the app is opened
            }
        }, "update-check").start();
    }

    /** Asks to update, with what changed; a skipped version is not offered again. */
    private void offerUpdate(Updater.Release r) {
        if (isFinishing() || isDestroyed()) return;
        if (Updater.compare(r.version, prefs.getString(KEY_UPDATE_SKIPPED, "0")) <= 0) return;
        // the first-start guide goes first, the update is offered on the next start
        if (setupDialog || setupWaiting || prefs.getInt(KEY_SETUP_STEP, 0) < SETUP_STEPS) return;
        Logger.log("Update " + r.version + " offered");
        new AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.main_update_title, r.version))
                .setMessage(r.changes + (Hub.serviceRunning
                        ? Lang.t(R.string.main_update_stops) : ""))
                .setPositiveButton(Lang.t(R.string.settings_update), (d, w) -> installUpdate(r))
                .setNeutralButton(Lang.t(R.string.main_later), null)
                .setNegativeButton(Lang.t(R.string.main_skip_version), (d, w) -> {
                    prefs.edit().putString(KEY_UPDATE_SKIPPED, r.version).apply();
                    Logger.log("Update " + r.version + " skipped");
                })
                .show();
    }

    /** Downloads the APK and hands it to Android's installer, which asks to confirm. */
    private void installUpdate(Updater.Release r) {
        if (isFinishing() || isDestroyed()) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this)
                    .setTitle(Lang.t(R.string.main_allow_installs))
                    .setMessage(Lang.t(R.string.main_allow_installs_message))
                    .setPositiveButton(Lang.t(R.string.common_continue), (d, w) -> {
                        pendingUpdate = r;
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:" + getPackageName())));
                    })
                    .setNegativeButton(Lang.t(R.string.common_cancel), null)
                    .show();
            return;
        }
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setMax(1000);
        LinearLayout c = column();
        c.setPadding(dp(24), dp(12), dp(24), 0);
        c.addView(bar, matchWrap());
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.main_update_downloading, r.version))
                .setView(c)
                .setCancelable(false)
                .show();
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String failed = null;
            try {
                Updater.install(app, r, (done, total) -> {
                    if (total > 0) runOnUiThread(() -> {
                        bar.setIndeterminate(false);
                        bar.setProgress((int) (done * 1000 / total));
                    });
                });
            } catch (Exception e) {
                Logger.log("Update download failed: " + e);
                failed = Lang.t(R.string.main_update_failed);
            }
            String msg = failed;
            runOnUiThread(() -> {
                if (!isDestroyed()) dialog.dismiss();
                if (msg != null) android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show();
            });
        }, "update-download").start();
    }
}
