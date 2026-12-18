package io.github.darthbob.kawanav;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A ride from a file back into the riding log: KawaNav's own ride file (the raw one, or the table with
 * every value, which is the same columns) as it was recorded, or a GPX track with times, from KawaNav
 * (its values come back too) or from any other app or device (the track only).
 *
 * Plain Java.
 */
public final class RideImport {
    private RideImport() {}

    /** The file is a track without times: a route, not a ride. */
    public static final class NoTimesException extends Exception {
        NoTimesException() {
            super("the track has no times");
        }
    }

    /** A gap longer than this is a stop: the ride's time does not count it. */
    static final long PAUSE_MS = 60_000;

    /**
     * The ride in the file with its samples; null when the file is no ride KawaNav reads.
     *
     * @param fileName the file's name, for the ride's name when the file has none
     */
    public static Ride read(String text, String fileName, List<RideTsv.Sample> samplesOut)
            throws NoTimesException, java.io.IOException {
        String name = "";
        List<RideTsv.Sample> samples;
        String head = text.length() > 400 ? text.substring(0, 400) : text;
        if (head.startsWith(RideTsv.magic())) {
            samples = RideTsv.parse(Arrays.asList(text.split("\r?\n")));
        } else if (head.startsWith("# ") && head.contains("\nt_ms\t")) {
            // the table with every value: a comment line instead of the magic one, then the same columns
            List<String> lines = new ArrayList<>(Arrays.asList(text.split("\r?\n")));
            lines.set(0, RideTsv.magic());
            samples = RideTsv.parse(lines);
        } else if (head.contains("<gpx")) {
            RouteGpx.Content c = RouteGpx.read(text);
            name = c.name;
            samples = fromGpx(c);
        } else {
            return null;
        }
        if (samples.isEmpty()) return null;
        Ride r = new Ride();
        r.id = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                .format(new java.util.Date(samples.get(0).epochMs));
        r.name = name.isEmpty() ? nameOf(fileName) : name;
        r.state = "done";
        r.summarize(samples);
        samplesOut.addAll(samples);
        return r;
    }

    /** The ride's name from the file's: without the extension and the suffix KawaNav's exports add. */
    static String nameOf(String fileName) {
        if (fileName == null) return "";
        String n = fileName.replaceAll("\\.[A-Za-z0-9]{1,5}$", "").replaceAll("_(kawanav|full|gpx|csv)$", "");
        return n.replace('_', ' ').trim();
    }

    /**
     * The track's points as one sample each. Points without a time are left out; a track with none is
     * not a ride. A stop (a gap of over a minute) counts as one second, as the recorder pauses.
     */
    static List<RideTsv.Sample> fromGpx(RouteGpx.Content c) throws NoTimesException {
        List<RideTsv.Sample> out = new ArrayList<>();
        long prevEpoch = 0, t = 0;
        RideTsv.Sample prev = null;
        for (int i = 0; i < c.track.size(); i++) {
            long at = c.times.get(i);
            if (at <= 0 || at <= prevEpoch) continue;
            RideTsv.Sample s = new RideTsv.Sample();
            if (prev != null) {
                long gap = at - prevEpoch;
                t += gap > PAUSE_MS ? 1000 : gap;
            }
            s.tMs = t;
            s.epochMs = at;
            s.lat = c.track.get(i)[0];
            s.lon = c.track.get(i)[1];
            s.altM = c.heights.get(i);
            s.flags = RideTsv.FLAG_GPS;
            if (prev != null && at - prevEpoch <= PAUSE_MS) {
                s.gpsKmh = Ride.distanceM(prev.lat, prev.lon, s.lat, s.lon) / ((at - prevEpoch) / 1000.0) * 3.6;
            }
            if (values(s, c.values.get(i))) s.flags |= RideTsv.FLAG_BIKE;
            out.add(s);
            prev = s;
            prevEpoch = at;
        }
        if (out.size() < 2) {
            if (c.track.size() >= 2) throw new NoTimesException();
            out.clear();
        }
        return out;
    }

    /** KawaNav's values of one point ({@link RideExport#gpx}) into the sample; true when it had any. */
    static boolean values(RideTsv.Sample s, Map<String, String> v) {
        if (v.isEmpty()) return false;
        s.kmh = num(v, "speed");
        s.rpm = num(v, "rpm");
        String gear = v.get("gear");
        if (gear != null) s.gear = "N".equals(gear) ? 0 : RouteGpx.number(gear);
        s.lean = num(v, "lean");
        s.thrPct = num(v, "throttle");
        s.accG = num(v, "acceleration");
        s.waterC = num(v, "coolant");
        s.oilC = num(v, "oil");
        s.intakeC = num(v, "intake");
        s.fuelInst = num(v, "fuelEconomy");
        s.fuelRate = num(v, "fuelRate");
        s.tyreFrontKpa = num(v, "tyreFront") * 100; // written in bar
        s.tyreRearKpa = num(v, "tyreRear") * 100;
        s.batteryV = num(v, "battery");
        s.outsideC = num(v, "outside");
        s.brakeFrontBar = num(v, "brakeFront");
        s.tcs = num(v, "tcs");
        s.abs = num(v, "abs");
        s.susp_f_stroke_mm = num(v, "suspFrontMm");
        s.susp_r_stroke_mm = num(v, "suspRearMm");
        s.wheel_f_kmh = num(v, "wheelFront");
        s.wheel_r_kmh = num(v, "wheelRear");
        s.torque_req = num(v, "torqueRequest");
        s.torque_actual = num(v, "torqueActual");
        s.brake_f_master = num(v, "brakeFrontMaster");
        s.brake_r_caliper = num(v, "brakeRearCaliper");
        s.abs_target = num(v, "absTarget");
        s.damping = num(v, "damping");
        s.cruise_on = num(v, "cruise");
        return true;
    }

    private static double num(Map<String, String> v, String key) {
        return RouteGpx.number(v.get(key));
    }
}
