package io.github.darthbob.kawanav;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Shared in-process state between the notification listener, the bridge service and the UI.
 * Everything is touched on the main thread only.
 */
public final class Hub {
    private Hub() {}

    /** What the bridge should show for Google Maps; null when Maps is not navigating. */
    public static final class MapsTurn {
        public final int turn;        // KawaProtocol turn id, or TURN_NONE when not recognised
        public final int distanceM;   // -1 when no distance was found
        public final String text;     // human readable, for UI/log
        public final long updatedAt;

        public MapsTurn(int turn, int distanceM, String text) {
            this.turn = turn;
            this.distanceM = distanceM;
            this.text = text;
            this.updatedAt = System.currentTimeMillis();
        }
    }

    /** A frame the bridge sends; distance in metres. */
    public static final class Output {
        public final int turn;
        public final int distanceM;
        public final String source;
        /** Speed camera warning: the OpenStreetMap node id, or -1 when this is not one. */
        public final long cameraId;
        /** "Speed camera in 350 m (50 km/h)"; only with a camera warning. */
        public final String alert;

        public Output(int turn, int distanceM, String source) {
            this(turn, distanceM, source, -1, null);
        }

        public Output(int turn, int distanceM, String source, long cameraId, String alert) {
            this.turn = turn;
            this.distanceM = distanceM;
            this.source = source;
            this.cameraId = cameraId;
            this.alert = alert;
        }

        /** For the log: "Curve: Left in 300 m". */
        public String describe() {
            String name = turn >= 0 && turn < KawaProtocol.TURN_NAMES.length ? KawaProtocol.TURN_NAMES[turn] : "?";
            return source + ": " + name + (distanceM >= 0 ? " in " + distanceM + " m" : "");
        }

        /** For the notification, in the app's language: "Turn left · 300 m". */
        public String shown() {
            return MainActivity.turnName(turn) + (distanceM >= 0 ? " · " + Lang.t(R.string.unit_m, distanceM) : "");
        }
    }

    /** KawaNav's own navigation ({@link NavService}): what the dash and the screens show. */
    public static final class Nav {
        public final int turn;           // KawaProtocol turn id
        public final int distanceM;      // to the maneuver
        public final String text;        // "Turn left onto Via Roma"
        public final double remainingM;
        public final double remainingS;
        public final Navigator.State state;
        public final long updatedAt;
        /** The road ridden now ("" unknown) and its speed limit (km/h, 0 unknown). */
        public String road = "";
        public int limitKmh;
        /** The maneuver straight after the next one (turn id, "Then turn right"), TURN_NONE / null when none. */
        public int thenTurn = KawaProtocol.TURN_NONE;
        public String thenText;
        /** Metres ridden along {@link Hub#route}, its maneuvers, and how winding the next km are ({@link Navigator#curvesAhead}). */
        public double progressM;
        public java.util.List<Instructions.Maneuver> maneuvers;
        public java.util.List<double[]> curves;

        public Nav(int turn, int distanceM, String text, double remainingM, double remainingS, Navigator.State state) {
            this.turn = turn;
            this.distanceM = distanceM;
            this.text = text;
            this.remainingM = remainingM;
            this.remainingS = remainingS;
            this.state = state;
            this.updatedAt = System.currentTimeMillis();
        }
    }

    /** How a navigation ended at its destination: what the navigation screen sums up. */
    public static final class Arrival {
        public final String text;        // "You have arrived"
        public final double riddenM;     // ridden while moving
        public final long elapsedMs;     // from the start to the destination
        public final long movingMs;

        public Arrival(String text, double riddenM, long elapsedMs, long movingMs) {
            this.text = text;
            this.riddenM = riddenM;
            this.elapsedMs = elapsedMs;
            this.movingMs = movingMs;
        }
    }

    /** The navigation's state, null when it is not running. */
    public static volatile Nav nav;
    /** The last navigation's arrival, null when it was stopped before (or a new one runs). */
    public static volatile Arrival navArrival;
    /** The route the navigation rides (replaced when it reroutes). */
    public static volatile Route route;
    /** The planner's points, kept while the app runs. */
    public static final Waypoints planner = new Waypoints();
    /** Recent destinations and favourite places of the planner ({@link Places}). */
    public static final String KEY_PLACES_RECENT = "places_recent";
    public static final String KEY_PLACES_FAVOURITE = "places_favourite";
    /** The route ahead of the rider while navigating ({lat, lon} points), for the curve warnings; else null. */
    public static volatile java.util.List<double[]> navAhead;
    /** Distances ahead (from, to, metres) on roundabouts within {@link #navAhead}: their bends are no curves. */
    public static volatile java.util.List<double[]> navRoundabouts = java.util.Collections.emptyList();
    /** The rider's direction while navigating (degrees, from the GPS or the movement), NaN when not known. */
    public static volatile double navHeading = Double.NaN;
    /** The navigation map turns with the rider's direction (on unless turned off on the navigation screen). */
    public static final String KEY_NAV_HEADING_UP = "nav_heading_up";

    /** KawaNav's navigation, while it is running and its last fix is recent. */
    public static Nav navActive() {
        Nav n = nav;
        return n != null && System.currentTimeMillis() - n.updatedAt < 15_000 ? n : null;
    }

    /** Spoken navigation (on unless turned off). */
    public static final String KEY_NAV_VOICE = "nav_voice";
    /** The planner's route kind: an index into {@link RouteProfile.Kind} (curvy unless changed). */
    public static final String KEY_NAV_PROFILE = "nav_profile";
    public static final String KEY_NAV_AVOID_MOTORWAYS = "nav_avoid_motorways";
    public static final String KEY_NAV_AVOID_TOLLS = "nav_avoid_tolls";
    /** Gravel and dirt roads avoided (on unless turned off). */
    public static final String KEY_NAV_AVOID_UNPAVED = "nav_avoid_unpaved";

    /** The route profile the settings choose. */
    public static RouteProfile routeProfile(Context c) {
        SharedPreferences p = prefs(c);
        RouteProfile.Kind[] kinds = RouteProfile.Kind.values();
        int k = Math.max(0, Math.min(kinds.length - 1, p.getInt(KEY_NAV_PROFILE, RouteProfile.Kind.CURVY.ordinal())));
        return new RouteProfile(kinds[k], p.getBoolean(KEY_NAV_AVOID_MOTORWAYS, false),
                p.getBoolean(KEY_NAV_AVOID_TOLLS, false), p.getBoolean(KEY_NAV_AVOID_UNPAVED, true));
    }

    // --- live state
    public static MapsTurn maps;
    public static boolean serviceRunning;
    public static String bikeStatus = "Not running";
    /** What the rider can do about the bike status, or "". */
    public static String bikeHint = "";
    public static boolean bikeConnected;
    /** The bike's dash is older than BLE5 (KawaProtocol.olderDash): KawaNav does not connect to it. */
    public static boolean bikeOlderDash;
    /** What the meter shows right now (null: nothing). */
    public static Output output;
    public static String outputStatus = "–";
    public static String curveStatus = "–";
    public static boolean offlineRunning;
    public static String offlineStatus = "–";
    /** Progress of pairing the bike from KawaNav ("" = not pairing). */
    public static String pairStatus = "";
    /** What the connected meter says it can show (null: not known yet). */
    public static BikeFrames.GeneralCaps bikeCapabilities;
    /** Debug: the meter's Bluetooth services, read once per connect while the debug card is shown. */
    public static String gattDump = "";
    /** Status icons last sent to the meter, for the debug card. */
    public static String iconsStatus = "–";
    /** Vehicle data and settings from the meter (last values, also after the bike is switched off). */
    public static final BikeData bike = new BikeData();
    /** ATT MTU of the current connection, for the debug card. */
    public static int bikeMtu;
    /** Settings write waiting for the meter's answer, see {@link BridgeService#writeSettings}. */
    public static BridgeService.PendingSettings settingsWritePending;
    /** Warnings the bike's values show right now (tyres, ABS, battery), see {@link BikeAlerts}. */
    public static java.util.List<BikeAlerts.Alert> bikeAlerts = java.util.Collections.emptyList();
    /** When the 12 V battery warning was last shown, so it does not repeat every day the app starts. */
    public static final String KEY_BATTERY_WARNED_AT = "battery_warned_at";
    /** Maintenance entries: work the dash cannot know about, see {@link MaintenanceLog}. */
    public static java.util.List<MaintenanceLog.Entry> maintenanceEntries = java.util.Collections.emptyList();
    /** The 12 V readings at rest, oldest first, see {@link BatteryLog}. */
    public static java.util.List<BatteryLog.Reading> batteryReadings = java.util.Collections.emptyList();
    /** Refuels: detected at the pump by the bridge, added or corrected on the fuel screen. */
    public static java.util.List<FuelLog.Entry> fuelEntries = java.util.Collections.emptyList();
    /** Last GPS fix any part of KawaNav got (curves, ride recorder), or null. */
    public static android.location.Location lastFix;

    // --- settings
    public static final String PREFS = "settings";
    public static final String KEY_FREE_MODE = "free_mode";
    public static final String KEY_MAPS = "maps_directions";
    public static final String KEY_LEFT_HAND = "left_hand_traffic";
    public static final String KEY_IMPERIAL = "imperial";
    public static final String KEY_SENSITIVITY = "curve_sensitivity"; // 0 low, 1 normal, 2 high
    public static final String KEY_LOOKAHEAD = "curve_lookahead_m";
    public static final String KEY_DEVICE = "device";
    /** Bluetooth name of the bike last connected (e.g. "Kawasaki-ZR900S"), for the bike screens. */
    public static final String KEY_BIKE_NAME = "bike_name";
    /** Address of the helmet whose Bluetooth connection starts the bridge (autostart fallback). */
    public static final String KEY_HELMET = "helmet";
    /** Phone battery icon on the bike's display (on unless turned off). */
    public static final String KEY_PHONE_BATTERY = "phone_battery";
    /** When the user stopped the bridge by hand (0: not), see {@link #autostartPaused}. */
    public static final String KEY_STOPPED_BY_USER = "stopped_by_user_at";
    /** A stop by hand pauses autostart at most this long (normally until the bike is switched off). */
    public static final long AUTOSTART_PAUSE_MS = 60 * 60_000;
    /** When the bike was last reported out of range (0: not since the last manual stop). */
    public static final String KEY_BIKE_GONE_AT = "bike_gone_at";
    /**
     * The bike must be gone this long before it counts as switched off. Right after Stop, Android
     * reports it out of range and back within ~2 s (the link closes, the bike advertises again).
     */
    public static final long BIKE_OFF_MS = 20_000;
    /**
     * Debug builds only: the hidden debug card and everything behind it (icon values, phone name,
     * Bluetooth service list). Release builds ignore those settings even if a debug build left them set.
     */
    public static final boolean DEBUG_TOOLS = BuildConfig.DEBUG;
    /** Hidden debug card for the meter's status icons is shown (tap the title 7 times). */
    public static final String KEY_DEBUG_ICONS = "debug_icons";
    /** Debug: fixed values (0..15) for the status icon fields, -1 = automatic. */
    public static final String KEY_ICON_BATTERY = "icon_battery";
    public static final String KEY_ICON_VOICE = "icon_voice";
    public static final String KEY_ICON_HEADSET = "icon_headset";
    public static final String KEY_ICON_RIDING_LOG = "icon_riding_log";
    /** Debug: text sent to the meter as the phone's name on every connect ("" = none). */
    public static final String KEY_DEBUG_PHONE_NAME = "debug_phone_name";
    /** Debug: requests sent after connecting, {@link KawaProtocol#INIT_NONE} / INIT_READ / INIT_FULL. */
    public static final String KEY_DEBUG_INIT_LEVEL = "debug_init_level";
    /** Debug: leave the 0x45 riding log request out of the read-only connect sequence and ride start. */
    public static final String KEY_DEBUG_NO_EXT = "debug_no_ext_request";
    /** Debug: every frame to and from the meter is written to a capture file, see {@link RawCapture}. */
    public static final String KEY_DEBUG_CAPTURE = "debug_capture";
    /** Debug: when a field test was marked done ({@link FieldTests}), this prefix + its id; 0 = still to do. */
    public static final String KEY_DEBUG_FIELD_TEST = "debug_field_test_";
    /**
     * Send the status-icon and navigation frames even when the dash's capability answer says it has no such
     * feature. Off by default (the dash is believed, as Rideology believes it); a rider whose dash answers
     * wrongly turns it on and gets the arrows back, which is why it is a normal setting and not a debug
     * one: a release build must have a way back.
     */
    public static final String KEY_IGNORE_CAPS = "ignore_caps";
    /** Debug: notifications are written down, to see what an app like Waze puts in them. */
    public static final String KEY_DEBUG_NOTIF_CAPTURE = "debug_notif_capture";
    /** Debug: capture every app's notifications, not only Waze and the shell. */
    public static final String KEY_DEBUG_NOTIF_CAPTURE_ALL = "debug_notif_capture_all";
    /** The meter clock is set from the phone once per connection (off until tried on the bike). */
    public static final String KEY_CLOCK_SYNC = "clock_sync";
    /** Call icon on the dash (Rideology's notification icons). */
    public static final String KEY_DASH_CALLS = "dash_calls";
    /** Mail/message icon on the dash. */
    public static final String KEY_DASH_MAIL = "dash_mail";
    /**
     * Speed camera warnings from the offline OpenStreetMap data, on the phone and on the dash.
     * Off by default: announcing cameras is restricted in some countries (see README).
     */
    public static final String KEY_CAMERAS = "speed_cameras";
    /** Warn about a camera from this many metres on (the value of {@link #CAMERA_WARN_CHOICES}). */
    public static final String KEY_CAMERA_WARN = "camera_warn_m";
    public static final int CAMERA_WARN_DEFAULT = 500;
    /** Warnings about the bike's 12 V battery (low with the engine off, not charging with it running). */
    public static final String KEY_BATTERY_WARNINGS = "battery_warnings";
    /** A warning after a ride whose clutch slipped under load ({@link Ride#clutchSlipping}). */
    public static final String KEY_CLUTCH_WARNINGS = "clutch_warnings";
    /** The rider's own maintenance reminders, {@link MaintenanceLog#saveReminders}'s lines. */
    public static final String KEY_MAINT_REMINDERS = "maintenance_reminders";
    /** The due reminders already announced ({@link MaintenanceLog#toldKey}). */
    public static final String KEY_MAINT_TOLD = "maintenance_told";
    /** The cold engine warning (off unless turned on), above this engine speed, below this coolant temperature. */
    public static final String KEY_COLD_ENGINE = "cold_engine_on";
    public static final String KEY_COLD_ENGINE_RPM = "cold_engine_rpm";
    public static final String KEY_COLD_ENGINE_C = "cold_engine_c";
    /** The unit fuel economy is shown in: an index into {@link FuelEconomy#LABELS}. */
    public static final String KEY_FUEL_UNIT = "fuel_unit";
    /** The profile name sent with the ride settings ("" = none), kept for the next write. */
    public static final String KEY_SETTINGS_NAME = "settings_name";
    /** Ride settings kept under a name on the phone, see {@link SettingsProfiles}. */
    public static final String KEY_SETTINGS_PROFILES = "settings_profiles";
    /** Start recording by itself when the bike is moving (off by default). */
    public static final String KEY_RIDE_AUTO = "ride_auto";
    /** When a ride ends after the bike is switched off: an index into {@link RideEnd#labels}. */
    public static final String KEY_RIDE_END = "ride_end";
    /** A battery limit of the rider's own for recording (off: {@link RideRecorder#MIN_BATTERY_PERCENT}). */
    public static final String KEY_RIDE_BATTERY_CUSTOM = "ride_battery_custom";
    /** That limit in percent, 0: until the phone is empty. */
    public static final String KEY_RIDE_BATTERY_MIN = "ride_battery_min";
    /**
     * OpenStreetMap's map under a recorded ride's track and in the planner: off until the rider accepts it
     * where the map would be (KawaActivity.mapConsent) or switches it on. The map pictures come from
     * openstreetmap.org, which then sees the area looked at: the one thing about a ride that leaves the phone.
     */
    public static final String KEY_RIDE_MAP = "ride_map";
    /** The file an export was last saved as (a content URI): the "save as" screen opens in its folder. */
    public static final String KEY_EXPORT_FOLDER = "export_folder";
    /** The app the bike's parked place opens in (a component name); none: the rider picks one each time. */
    public static final String KEY_MAPS_APP = "maps_app";
    /** The riding log grouped by day (default) or one card per ride. */
    public static final String KEY_RIDES_BY_DAY = "rides_by_day";
    /** Light or dark: {@link Ui#THEME_SYSTEM} (default, like the phone), THEME_LIGHT or THEME_DARK. */
    public static final String KEY_THEME = "theme";
    /** Set while the bridge is being started only because a ride was asked for. */
    public static final String KEY_RIDE_WANTED = "ride_wanted";
    /** Ride state ({@link RideRecorder#IDLE}, RECORDING, PAUSED) and its "3.4 km · 12 min" text, for the UI. */
    public static int rideState;
    public static String rideText = "";
    /** The id of the ride being recorded, or null: which row of the ride list is still being written. */
    public static String rideId;
    /** Curve warnings between Google Maps instructions: 0 off, 1 sharp curves only, 2 all curves. */
    public static final String KEY_NAV_CURVES = "nav_curves";
    /** Curves said by voice: {@link CurveAlerts#OFF} (default), HAIRPINS, SHARP or ALL. */
    public static final String KEY_CURVE_SOUND = "curve_sound";
    /**
     * Bends also said, with "slow down", when the rider comes at them too fast for this pace:
     * {@link CurveAlerts#PACE_OFF} (default), RELAXED, NORMAL, SPORTY, FAST or FROM_RIDES.
     */
    public static final String KEY_CURVE_PACE = "curve_pace";
    /** The curve warnings (and the spoken cameras) as beeps instead of words (off unless turned on). */
    public static final String KEY_CURVE_BEEPS = "curve_beeps";
    /** With the speed camera warnings on: each camera also said in the helmet (off unless turned on). */
    public static final String KEY_CAMERA_VOICE = "camera_voice";
    /** Spoken curve warnings only while a headset is connected (on unless turned off). */
    public static final String KEY_CURVE_SOUND_HEADSET = "curve_sound_headset";

    /** Free mode (show upcoming curves) is on unless turned off; Google Maps navigation takes priority. */
    /** Speed camera warnings are on. */
    public static boolean camerasEnabled(Context c) {
        return prefs(c).getBoolean(KEY_CAMERAS, false);
    }

    /** Distance from which a camera is announced, metres. */
    public static int cameraWarnM(Context c) {
        return prefs(c).getInt(KEY_CAMERA_WARN, CAMERA_WARN_DEFAULT);
    }

    public static boolean freeMode(Context c) {
        return prefs(c).getBoolean(KEY_FREE_MODE, true);
    }

    /** Google Maps directions on the meter: on unless turned off; off, free mode runs during navigation too. */
    public static boolean mapsEnabled(Context c) {
        return prefs(c).getBoolean(KEY_MAPS, true);
    }

    /** Debug value of a status icon field (-1 = automatic, always in release builds). */
    public static int iconSetting(Context c, String key) {
        if (!DEBUG_TOOLS) return -1;
        return prefs(c).getInt(key, -1);
    }

    /** Requests sent to the bike after connecting (release builds: read-only). */
    public static int initLevel(Context c) {
        if (!DEBUG_TOOLS) return KawaProtocol.INIT_READ;
        int level = prefs(c).getInt(KEY_DEBUG_INIT_LEVEL, KawaProtocol.INIT_READ);
        return Math.max(KawaProtocol.INIT_NONE, Math.min(KawaProtocol.INIT_FULL, level));
    }

    /** KawaNav asks for the 0x45 riding log at connect and at ride start, as Rideology does (release: always). */
    public static boolean askRidingLogExt(Context c) {
        return !DEBUG_TOOLS || !prefs(c).getBoolean(KEY_DEBUG_NO_EXT, false);
    }

    /**
     * The user stopped the bridge: autostart (bike or helmet) must not start it again right away. After
     * Stop the bike advertises again and would be "seen" within seconds. Ends when the bike is switched
     * off (gone for {@link #BIKE_OFF_MS}), on a manual start, or after {@link #AUTOSTART_PAUSE_MS}.
     */
    public static boolean autostartPaused(Context c) {
        long at = prefs(c).getLong(KEY_STOPPED_BY_USER, 0);
        return at > 0 && System.currentTimeMillis() - at < AUTOSTART_PAUSE_MS;
    }

    public static void setStoppedByUser(Context c, boolean stopped) {
        prefs(c).edit().putLong(KEY_STOPPED_BY_USER, stopped ? System.currentTimeMillis() : 0)
                .putLong(KEY_BIKE_GONE_AT, 0).apply();
    }

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * True when the runtime Bluetooth permission is granted. The user can revoke it (Settings, "Nearby
     * devices") while the companion-device association stays: every Bluetooth call then throws
     * {@link SecurityException}, so the background entry points must ask before starting the bridge.
     */
    public static boolean bluetoothAllowed(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** What the app says when the Bluetooth permission is missing: it cannot talk to the bike. */
    public static String bluetoothHint() {
        return Lang.t(R.string.hub_bluetooth_hint);
    }

    /**
     * Extras that only a debug build acts on. {@link MainActivity} is exported, so a release build must
     * ignore every control extra a calling app could send (and the debug tools rely on this list).
     */
    public static final String[] DEBUG_EXTRAS = {"free_mode", "offline_cancel", "export_log",
            "bike_read", "init_level", "raw_capture", "cameras", "camera_warn", "notif_capture",
            "ignore_caps", "notif_capture_all", "screen", "replay", "bridge"};

    /**
     * True when {@link MainActivity} may act on this launch-intent extra. Every extra KawaNav handles
     * from an intent is a control extra, so a release build acts on none of them: the activity is
     * exported and any installed app could otherwise start a region download, export the log or stop
     * the bridge. Debug builds (see {@link #DEBUG_TOOLS}) act on them as before.
     */
    public static boolean adbAllowed(String extra, boolean debugTools) {
        if (extra == null || !debugTools) return false;
        for (String e : DEBUG_EXTRAS) {
            if (e.equals(extra)) return true;
        }
        return OfflineService.EXTRA_REGION.equals(extra);
    }
}
