package io.github.darthbob.kawanav;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * The rides of one day: the riding log grouped by the day a ride started, and a day's rides joined into
 * one to look at together (plain Java, tested in {@code RideDayTest}).
 */
final class RideDay {

    private RideDay() {
    }

    /**
     * Two rides of a day are this far apart in the joined recording: more than {@link RideAnalysis#GAP_MS},
     * so no bend or braking runs from the end of one into the start of the next.
     */
    static final long GAP_MS = 3_000;

    /** The day a moment falls on in the zone: its midnight, in ms. */
    static long dayOf(long epochMs, TimeZone zone) {
        Calendar c = Calendar.getInstance(zone);
        c.setTimeInMillis(epochMs);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** The rides by the day they started, in the order they come (the list's: newest first), each day's too. */
    static List<List<Ride>> byDay(List<Ride> rides, TimeZone zone) {
        Map<Long, List<Ride>> days = new LinkedHashMap<>();
        for (Ride r : rides) days.computeIfAbsent(dayOf(r.start, zone), k -> new ArrayList<>()).add(r);
        return new ArrayList<>(days.values());
    }

    /**
     * The day's rides as one: their seconds one after the other, oldest ride first, into {@code out}. Each
     * ride's times are moved to follow the one before after a short gap, and between two rides is a second
     * with no value at all, so the track and the chart break there instead of drawing a line from where
     * one ride ended to where the next began. The samples are changed (their times): pass ones read for this.
     *
     * <p>The totals are the rides' own added up (distance, fuel, riding time, gear changes): the time and the
     * odometer between two rides, parked or ridden without recording, do not count. Everything else (top
     * speed, lean, the values' ranges) is worked out from the joined seconds.
     */
    static Ride merge(List<Ride> rides, List<List<RideTsv.Sample>> samples, List<RideTsv.Sample> out) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < rides.size(); i++) order.add(i);
        order.sort((a, b) -> Long.compare(rides.get(a).start, rides.get(b).start));
        double distM = 0, gpsM = 0, bikeM = 0, fuelUsed = 0, fuelEst = 0;
        long activeMs = 0;
        int count = 0, up = 0, down = 0;
        double kqsUp = Double.NaN, kqsDown = Double.NaN;
        Ride first = null, last = null;
        long t = 0;
        for (int i : order) {
            Ride r = rides.get(i);
            List<RideTsv.Sample> s = samples.get(i);
            if (s.isEmpty()) continue;
            // a ride saved before its summary knew everything: summed up here, in memory
            if (r.summaryVersion < Ride.SUMMARY_VERSION) r.summarize(s);
            if (!out.isEmpty()) {
                RideTsv.Sample gap = new RideTsv.Sample();
                gap.tMs = t + GAP_MS;
                gap.epochMs = out.get(out.size() - 1).epochMs + 1;
                out.add(gap);
                t = gap.tMs + GAP_MS;
            }
            long shift = t - s.get(0).tMs;
            for (RideTsv.Sample x : s) {
                x.tMs += shift;
                out.add(x);
            }
            t = out.get(out.size() - 1).tMs;
            if (first == null) first = r;
            last = r;
            distM += r.km() * 1000;
            gpsM += r.distGpsM;
            bikeM += r.distBikeM;
            fuelUsed += r.fuelUsedL;
            fuelEst += r.fuelEstL;
            activeMs += r.activeMs;
            count += r.samples;
            up += r.shiftsUp;
            down += r.shiftsDown;
            if (r.kqsUp == r.kqsUp) kqsUp = (kqsUp == kqsUp ? kqsUp : 0) + r.kqsUp;
            if (r.kqsDown == r.kqsDown) kqsDown = (kqsDown == kqsDown ? kqsDown : 0) + r.kqsDown;
        }
        Ride m = new Ride();
        if (first == null) return m;
        m.id = "day-" + first.id;
        m.state = "done";
        m.summarize(out);
        m.start = first.start;
        m.end = last.end;
        m.activeMs = activeMs;
        m.distM = distM;
        m.distGpsM = gpsM;
        m.distBikeM = bikeM;
        m.fuelUsedL = fuelUsed;
        m.fuelEstL = fuelEst;
        m.samples = count;
        m.shiftsUp = up;
        m.shiftsDown = down;
        m.kqsUp = kqsUp;
        m.kqsDown = kqsDown;
        double hours = activeMs / 3_600_000.0;
        if (distM > 0 && hours > 0) m.avgKmh = distM / 1000 / hours;
        m.odoStartKm = first.odoStartKm;
        m.odoEndKm = last.odoEndKm;
        m.endReason = "";
        return m;
    }
}
