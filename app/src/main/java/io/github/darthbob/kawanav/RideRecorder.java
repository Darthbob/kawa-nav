package io.github.darthbob.kawanav;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

/**
 * Records a ride: once a second the bike's values (speed, rpm, gear, throttle, lean, temperatures…),
 * the phone's position and the odometer are written to a file ({@link RideStore}), and the summary is
 * updated as it goes. Started and stopped by hand from the app or the notification, optionally by
 * itself when the bike is moving. Runs on the main thread; the files are written on the ride thread.
 */
public final class RideRecorder implements android.location.LocationListener {

    /** The ride is longer than this: stop it (Rideology's limit is 24 h). */
    private static final long MAX_RIDE_MS = 24 * 60 * 60_000L;
    /** Stop when the phone is that low and not charging, like Rideology. */
    /** Below this charge (not charging) no ride is recorded, unless the rider set a limit of their own. */
    static final int MIN_BATTERY_PERCENT = 10;
    /** The limits the rider can pick ({@link Hub#KEY_RIDE_BATTERY_MIN}); 0: until the phone is empty. */
    static final int[] BATTERY_LIMITS = {0, 5, 10, 15, 20, 25, 30};
    static final int BATTERY_LIMIT_DEFAULT = 5;

    /** The charge at or below which no ride is recorded: the rider's own limit, or 10 %. */
    static int batteryLimit(Context context) {
        android.content.SharedPreferences p = Hub.prefs(context);
        return p.getBoolean(Hub.KEY_RIDE_BATTERY_CUSTOM, false)
                ? p.getInt(Hub.KEY_RIDE_BATTERY_MIN, BATTERY_LIMIT_DEFAULT) : MIN_BATTERY_PERCENT;
    }
    /** Refuse to start with less free space than this. */
    private static final long MIN_FREE_BYTES = 50_000_000;
    /** A GPS fix counts as current this long. */
    private static final long FIX_MS = 5000;
    /** Bike values count as current this long. */
    private static final long BIKE_MS = 3000;
    /** Auto-start: the bike must be moving this fast for this long. */
    private static final double AUTO_KMH = 5;
    private static final long AUTO_MS = 10_000;

    public static final int IDLE = 0, RECORDING = 1, PAUSED = 2;

    private final Context context;
    private final RideStore store;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Ride ride;
    private int state = IDLE;
    private long lastSaveAt;
    /** Recorded time: runs while recording, not while paused. */
    private ActiveClock clock = new ActiveClock(0);
    /** Live distance since the ride started (GPS and bike odometer); a new one for every ride. */
    private Ride.Distance dist = new Ride.Distance();
    private double fuelStart = Double.NaN, lastFuel = Double.NaN;
    private double maxKmh, maxLeanL, maxLeanR;
    private int maxRpm, samples;
    private boolean gpsRequested, partialGps;
    private Location fix;
    private double autoSince = -1;
    /** When the link was lost and paused the ride (-1: not paused by the link), and the speed then. */
    private long linkLostAt = -1;
    private double kmhAtLoss = Double.NaN;

    public RideRecorder(Context context) {
        this.context = context.getApplicationContext();
        this.store = new RideStore(this.context);
    }

    public RideStore store() {
        return store;
    }

    public int state() {
        return state;
    }

    public Ride ride() {
        return ride;
    }

    /** Milliseconds recorded so far (pauses not counted). */
    public long activeMs() {
        if (ride == null) return 0;
        return clock.ms(System.currentTimeMillis());
    }

    public double distanceM() {
        return dist.m();
    }

    // ------------------------------------------------------------------ start / pause / stop

    /** Starts a ride; the reason why it could not be started, or null. */
    public String start(boolean manual) {
        if (state != IDLE) return "a ride is already running";
        if (context.getFilesDir().getUsableSpace() < MIN_FREE_BYTES) return Lang.t(R.string.record_no_space);
        // it would end at its first second (see sample): not started, so no empty ride is left behind
        if (lowBattery(context)) return Lang.t(R.string.ride_end_battery);
        ride = new Ride();
        ride.id = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(new java.util.Date());
        ride.name = Ride.defaultName(System.currentTimeMillis());
        ride.state = "recording";
        ride.start = System.currentTimeMillis();
        ride.end = ride.start;
        store.open(ride, false);
        state = RECORDING;
        clock = new ActiveClock(0);
        clock.start(System.currentTimeMillis());
        // a ride of its own: the previous ride's last odometer reading and position must not count
        dist = new Ride.Distance();
        fuelStart = lastFuel = Double.NaN;
        maxKmh = maxLeanL = maxLeanR = 0;
        maxRpm = 0;
        samples = 0;
        partialGps = false;
        linkLostAt = -1;
        requestGps();
        // Rideology asks for the riding log extension (temperatures, fuel, tyres) when a recording starts;
        // do the same when none has come in for a while
        if (Hub.bike.ext == null || System.currentTimeMillis() - Hub.bike.extAt > 120_000) {
            // if the bike is not there yet (the ride started the bridge) the ask is kept and sent later
            if (BridgeService.askRidingLogExt(context)) {
                Logger.log("Ride: asked the bike for the riding log extension (0x45)");
            }
        }
        main.post(tick);
        Logger.log("Ride: recording started (" + (manual ? "by hand" : "automatically") + ")");
        return null;
    }

    /**
     * Takes over a ride that was still being recorded when the app was killed: the samples continue in
     * the same file, and the summary keeps counting from where it stopped.
     */
    public String adopt(Ride r) {
        if (state != IDLE) return "a ride is already running";
        if (context.getFilesDir().getUsableSpace() < MIN_FREE_BYTES) return Lang.t(R.string.record_no_space);
        ride = r;
        ride.state = "recording";
        ride.endReason = "";
        store.open(ride, true);
        state = RECORDING;
        clock = new ActiveClock(r.activeMs);
        clock.start(System.currentTimeMillis());
        lastSaveAt = System.currentTimeMillis();
        // the distance carries on from the samples themselves: the summary is up to a minute old, and
        // where the odometer last stepped is in the samples, not in the summary
        dist = new Ride.Distance();
        for (RideTsv.Sample s : store.samples(r.id)) dist.add(s);
        maxKmh = r.maxKmh;
        maxRpm = r.maxRpm;
        maxLeanL = r.maxLeanL;
        maxLeanR = r.maxLeanR;
        samples = r.samples;
        partialGps = !r.hasGps;
        linkLostAt = -1;
        requestGps();
        main.post(tick);
        Logger.log("Ride: continuing " + r.id + " after a restart (" + r.samples + " samples so far)");
        return null;
    }

    public void pause() {
        if (state != RECORDING) return;
        clock.stop(System.currentTimeMillis());
        linkLostAt = -1;   // paused by hand: the rider's to end (linkLost sets it again)
        state = PAUSED;
        ride.state = "paused";
        saveSummary();
        Logger.log("Ride: paused");
    }

    public void resume() {
        if (state != PAUSED) return;
        clock.start(System.currentTimeMillis());
        linkLostAt = -1;
        state = RECORDING;
        ride.state = "recording";
        Logger.log("Ride: resumed");
    }

    /** Ends the ride: the summary is saved and the samples are compressed on the ride thread. */
    public void finish(String reason) {
        if (state == IDLE || ride == null) return;
        main.removeCallbacks(tick);
        ride.activeMs = activeMs();
        ride.end = System.currentTimeMillis();
        ride.endReason = reason;
        ride.state = "done";
        store.close();
        ride.summarize(store.samples(ride.id));
        boolean empty = ride.samples == 0;
        if (empty) {
            store.delete(ride.id); // not a single second recorded: nothing to keep in the riding log
        } else {
            store.save(ride);
            store.compact(ride.id);
        }
        stopGps();
        Logger.log("Ride: finished (" + reason + "), " + ride.samples + " samples, " + ride.distance()
                + ", " + ride.duration() + (empty ? ", deleted (empty)" : ""));
        String name = ride.name;
        String line = RideStats.summaryLine(ride);
        Ride finished = ride;
        ride = null;
        state = IDLE;
        Hub.rideId = null; // nothing is being written any more, so the ride is deletable again
        // what the ride came to, where the rider will see it (the recording itself is over by then)
        if (!empty && !line.isEmpty()) {
            BridgeService.announceRide(context, name.isEmpty() ? Ride.defaultName(finished.start) : name,
                    line, finished.id);
        }
        if (finished.clutchSlipping() && Hub.prefs(context).getBoolean(Hub.KEY_CLUTCH_WARNINGS, true)) {
            BridgeService.warnClutch(context, finished);
        }
    }

    /**
     * Called when the link to the bike was lost: a ride with bike data pauses until it is back, or ends
     * when the bike has been gone as long as the rider chose ({@link RideEnd}).
     */
    public void linkLost() {
        if (state != RECORDING || samples == 0) return;
        long now = System.currentTimeMillis();
        double kmh = speedNow(now);
        pause();
        linkLostAt = now;
        kmhAtLoss = kmh;
        Logger.log("Ride: link lost " + (RideEnd.moving(kmh) ? "while moving" : "standing (switched off?)")
                + ", paused");
    }

    /** True while a ride paused by the lost link waits for the bike to come back, or to end. */
    public boolean waitingForBike() {
        return state == PAUSED && linkLostAt >= 0;
    }

    /** Ends a ride paused by the lost link once the bike has been gone long enough ({@link RideEnd}). */
    private void endWhenGone(long now) {
        if (!waitingForBike()) return;
        int choice = Hub.prefs(context).getInt(Hub.KEY_RIDE_END, RideEnd.DEFAULT);
        if (now - linkLostAt < RideEnd.afterMs(choice, kmhAtLoss)) return;
        finish(RideEnd.moving(kmhAtLoss) ? "bike gone" : "bike switched off");
    }

    /** The bike's speed a moment ago, else the phone's; NaN without either. */
    private double speedNow(long now) {
        BikeData b = Hub.bike;
        BikeFrames.Telemetry t = b.live;
        if (now - b.liveAt <= BIKE_MS && t != null && t.speedKmh == t.speedKmh) return t.speedKmh;
        Location l = freshFix();
        return l != null && l.hasSpeed() ? l.getSpeed() * 3.6 : Double.NaN;
    }

    /** Called when the bike is connected again. */
    public void linkBack() {
        if (state == PAUSED && ride != null) resume();
    }

    /** True when the ride was started without a working GPS (e.g. after a background autostart). */
    public boolean partialGps() {
        return partialGps;
    }

    // ------------------------------------------------------------------ recording loop

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (state == RECORDING) sample();
            else if (state == PAUSED) endWhenGone(System.currentTimeMillis());
            if (state != IDLE) main.postDelayed(this, 1000);
        }
    };

    /** One recorded second. */
    /** A whole number the decoder reports, or NaN when the frame had none (-1), so the cell stays empty. */
    private static double pos(int v) {
        return v >= 0 ? v : Double.NaN;
    }

    private void sample() {
        long now = System.currentTimeMillis();
        if (clock.ms(now) > MAX_RIDE_MS) {
            finish("24 hours reached");
            return;
        }
        if (lowBattery(context)) {
            finish("phone battery low");
            return;
        }
        RideTsv.Sample s = new RideTsv.Sample();
        s.tMs = clock.ms(now);
        s.epochMs = now;
        s.flags = 0;

        Location l = freshFix();
        if (l != null) {
            s.lat = l.getLatitude();
            s.lon = l.getLongitude();
            if (l.hasAltitude()) s.altM = l.getAltitude();
            if (l.hasSpeed()) s.gpsKmh = l.getSpeed() * 3.6;
            if (l.hasAccuracy()) s.gpsAccM = l.getAccuracy();
            s.flags |= RideTsv.FLAG_GPS;
            ride.addPoint(l.getLatitude(), l.getLongitude());
        }

        BikeData b = Hub.bike;
        // what counts is that the meter sent this a moment ago, not that the link flag is still up: a
        // replay (debug) has no link at all, and after a blip the values would be dropped for no reason
        boolean bikeFresh = now - b.liveAt <= BIKE_MS;
        if (bikeFresh) {
            BikeFrames.Telemetry t = b.live;
            if (t != null) {
                s.kmh = t.speedKmh;
                s.rpm = pos(t.rpm);
                s.gear = pos(t.gear);
                s.thrPct = t.throttlePct;
                s.accG = t.accelG;
                s.lean = t.leanDeg;
                s.tcs = pos(t.tcsLow);
                s.tcs_hi = pos(t.tcsHigh);   // the other half of the same byte, dropped until 0.9
                s.abs = pos(t.abs);
                s.brakeFrontBar = t.brakeFrontBar;
                // the rest of the live frame: torque, the raw brake pressures, ABS state, damping, cruise
                s.torque_rider = pos(t.riderTorque);
                s.torque_req = pos(t.engineTorqueRequest);
                s.torque_actual = pos(t.engineTorque);
                s.brake_f_master = pos(t.brakeFrontMaster);
                s.brake_r_master = pos(t.brakeRearMaster);
                s.brake_r_caliper = pos(t.brakeRearCaliper);
                s.abs_target = pos(t.absTarget);
                s.abs_ind = pos(t.absIndicator);
                s.abs_switching = pos(t.absSwitching);
                s.damping = pos(t.damping);
                s.susp_cal = pos(t.suspCalibration);
                s.susp_status = pos(t.suspStatus);
                s.susp_ecu = pos(t.suspEcu);
                s.cruise_on = pos(t.cruiseOn);
                s.cruise_mode = pos(t.cruiseMode);
                s.wheelie_deg = t.wheelieDeg;
                s.wheel_speed_setting = pos(t.wheelSpeedSetting);
                if (t.speedKmh == t.speedKmh) maxKmh = Math.max(maxKmh, t.speedKmh);
                if (t.rpm >= 0) maxRpm = Math.max(maxRpm, t.rpm);
                if (t.leanDeg == t.leanDeg) {
                    maxLeanR = Math.max(maxLeanR, t.leanDeg);
                    maxLeanL = Math.min(maxLeanL, t.leanDeg);
                }
            }
            if (now - b.extAt <= BIKE_MS && b.ext != null) {
                s.waterC = b.ext.waterC;
                s.oilC = b.ext.oilC;
                s.intakeC = b.ext.intakeC;
                s.fuelInst = b.ext.instantFuel;
                s.fuelRate = b.ext.fuelRate;
                s.tyreFrontKpa = b.ext.tyreFrontKpa;
                s.tyreRearKpa = b.ext.tyreRearKpa;
            }
            if (now - b.infoAt <= BIKE_MS && b.info != null) {
                s.odoKm = b.info.odometerKm >= 0 ? b.info.odometerKm : Double.NaN;
                s.fuelTotalL = b.info.totalFuelL;
                s.batteryV = BikeAlerts.battery(b.info);
                s.outsideC = b.info.outsideC;
                if (s.odoKm == s.odoKm) ride.odoEndKm = s.odoKm;
            }
            // 0x4B: the suspension and the body's movement, on the bikes that send them
            if (now - b.imuAt <= BIKE_MS && b.imu != null) {
                BikeFrames.ImuSusp m = b.imu;
                s.susp_f_stroke_mm = m.frontStrokeMm;
                s.susp_r_stroke_mm = m.rearStrokeMm;
                s.susp_f_stroke_vp = m.frontStrokeSpeed;
                s.susp_r_stroke_vp = m.rearStrokeSpeed;
                s.imu_ax_g = m.axG;
                s.imu_ay_g = m.ayG;
                s.imu_az_g = m.azG;
                s.imu_ax_psip3 = m.rate2;   // Rideology's own order: p3, p1, p2
                s.imu_ay_psip1 = m.rate1;
                s.imu_az_psip2 = m.rate3;
                s.wheel_f_kmh = m.frontWheelKmh;
                s.wheel_r_kmh = m.rearWheelKmh;
                s.tcs_hb = pos(m.tcsLevelHigh);
                s.tcs_lb = pos(m.tcsLevelLow);
                s.kqs_down = pos(m.kqsDown);
                s.kqs_up = pos(m.kqsUp);
                s.wheelie_flag = pos(m.wheelieFlag);
            }
            s.flags |= RideTsv.FLAG_BIKE;
        }
        // distance: the odometer's kilometres and the positions together, as the summary counts it
        if (s.odoKm == s.odoKm && ride.odoStartKm != ride.odoStartKm) ride.odoStartKm = s.odoKm;
        dist.add(s);
        if (s.fuelTotalL == s.fuelTotalL) lastFuel = s.fuelTotalL;
        s.distM = dist.m();

        store.append(s);
        samples++;
        // often enough that the ride list and the ride screen show a ride being recorded nearly as it is
        if (now - lastSaveAt >= 10_000) saveSummary();
    }

    /** Writes the summary while the ride goes on, so the list shows its length and distance. */
    private void saveSummary() {
        if (ride == null) return;
        lastSaveAt = System.currentTimeMillis();
        ride.activeMs = activeMs();
        ride.end = System.currentTimeMillis();
        ride.samples = samples;
        ride.distGpsM = dist.gpsM;
        ride.distBikeM = dist.bikeM;
        ride.distM = dist.m();
        ride.maxKmh = maxKmh;
        double hours = Math.max(1.0 / 3600, ride.activeMs / 3_600_000.0); // at least a second
        ride.avgKmh = ride.distM / 1000 / hours; // km over active hours
        ride.maxRpm = maxRpm;
        ride.maxLeanL = maxLeanL;
        ride.maxLeanR = maxLeanR;
        ride.fuelUsedL = fuelStart == fuelStart && lastFuel == lastFuel ? Math.max(0, lastFuel - fuelStart) : 0;
        if (fuelStart != fuelStart && lastFuel == lastFuel) fuelStart = lastFuel;
        ride.hasGps = dist.gpsM > 0;
        ride.hasBike = samples > 0 && Hub.bikeConnected;
        store.save(ride);
    }

    /** The phone is at {@link #batteryLimit} or less and not charging: no ride is recorded then. */
    static boolean lowBattery(Context context) {
        android.os.BatteryManager bm = context.getSystemService(android.os.BatteryManager.class);
        int percent = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        android.content.Intent battery = context.registerReceiver(null,
                new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        boolean charging = battery != null
                && battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
        return !charging && percent > 0 && percent <= batteryLimit(context);
    }

    /** Auto-start: with the bike connected and moving (its speed or, without it, the GPS speed). */
    public void autoCheck() {
        if (state != IDLE) return;
        if (!Hub.bikeConnected) {
            autoSince = -1;
            return;
        }
        BikeFrames.Telemetry t = Hub.bike.live;
        double kmh = t != null && t.speedKmh == t.speedKmh ? t.speedKmh : Double.NaN;
        if (kmh != kmh) {
            Location l = freshFix();
            if (l != null && l.hasSpeed()) kmh = l.getSpeed() * 3.6;
        }
        if (kmh != kmh || kmh < AUTO_KMH) {
            autoSince = -1;
            return;
        }
        long now = System.currentTimeMillis();
        if (autoSince < 0) autoSince = now;
        if (now - autoSince >= AUTO_MS) {
            autoSince = -1;
            start(false);
        }
    }

    // ------------------------------------------------------------------ location

    /** Registers the recorder's own GPS listener while recording (curves may be off). */
    public void requestGps() {
        if (gpsRequested) return;
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            partialGps = true;
            Logger.log("Ride: no location permission, recording without the track");
            return;
        }
        LocationManager lm = context.getSystemService(LocationManager.class);
        if (!lm.isLocationEnabled() || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            partialGps = true;
            Logger.log("Ride: GPS is off, recording without the track");
            return;
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            gpsRequested = true;
        } catch (SecurityException e) {
            partialGps = true;
            Logger.log("Ride: cannot use GPS: " + e);
        }
    }

    /** Called by the bridge when GPS became usable while recording (after the app was opened). */
    public void gpsBecameUsable() {
        if (state != IDLE) {
            requestGps();
            if (gpsRequested && partialGps) {
                partialGps = false;
                Logger.log("Ride: GPS joined the ride");
            }
        }
    }

    private void stopGps() {
        if (!gpsRequested) return;
        context.getSystemService(LocationManager.class).removeUpdates(this);
        gpsRequested = false;
        fix = null;
    }

    @Override
    public void onLocationChanged(Location loc) {
        fix = loc;
        Hub.lastFix = loc;
    }

    private Location freshFix() {
        if (fix != null && System.currentTimeMillis() - fix.getTime() <= FIX_MS) return fix;
        Location l = Hub.lastFix;
        return l != null && System.currentTimeMillis() - l.getTime() <= FIX_MS ? l : null;
    }

    @Override
    public void onProviderEnabled(String provider) {}

    @Override
    public void onProviderDisabled(String provider) {}

    @Override
    public void onStatusChanged(String provider, int status, android.os.Bundle extras) {}
}
