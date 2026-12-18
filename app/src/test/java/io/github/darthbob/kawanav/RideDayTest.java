package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

public class RideDayTest {

    private static final TimeZone BERLIN = TimeZone.getTimeZone("Europe/Berlin");
    /** 2026-12-16 00:00 in Berlin. */
    private static final long DAY = 1_797_375_600_000L;

    /** A ride of {@code seconds} seconds from {@code startMs}, heading north at {@code kmh}, odometer from {@code odoKm}. */
    private static List<RideTsv.Sample> ride(long startMs, int seconds, double kmh, double odoKm, double lat0) {
        List<RideTsv.Sample> l = new ArrayList<>();
        for (int i = 0; i < seconds; i++) {
            RideTsv.Sample s = new RideTsv.Sample();
            s.tMs = i * 1000L;
            s.epochMs = startMs + i * 1000L;
            s.kmh = kmh;
            s.rpm = 4000;
            s.gear = 3;
            s.odoKm = odoKm + i * kmh / 3600;
            s.lat = lat0 + i * kmh / 3.6 / 111_132.0;
            s.lon = 9.0;
            s.gpsAccM = 5;
            s.flags = RideTsv.FLAG_BIKE | RideTsv.FLAG_GPS;
            l.add(s);
        }
        return l;
    }

    private static Ride summed(String id, List<RideTsv.Sample> s) {
        Ride r = new Ride();
        r.id = id;
        r.summarize(s);
        return r;
    }

    @Test
    public void ridesAreGroupedByTheDayTheyStarted() {
        Ride late = new Ride(), morning = new Ride(), yesterday = new Ride();
        late.start = DAY + 23 * 3_600_000L + 50 * 60_000L;   // 23:50: on into the next day, still this one
        morning.start = DAY + 8 * 3_600_000L;
        yesterday.start = DAY - 3_600_000L;                  // 23:00 the day before
        List<List<Ride>> days = RideDay.byDay(List.of(late, morning, yesterday), BERLIN);
        assertEquals(2, days.size());
        assertEquals(List.of(late, morning), days.get(0));
        assertEquals(List.of(yesterday), days.get(1));
        assertEquals(DAY, RideDay.dayOf(late.start, BERLIN));
    }

    @Test
    public void aDaysRidesJoined() {
        // a morning ride (10 min at 60 km/h) and an afternoon one (5 min at 120), listed newest first
        long am = DAY + 9 * 3_600_000L, pm = DAY + 15 * 3_600_000L;
        List<RideTsv.Sample> a = ride(am, 600, 60, 12_000, 50.0), b = ride(pm, 300, 120, 12_050, 50.2);
        Ride ra = summed("a", a), rb = summed("b", b);
        double kmA = ra.km(), kmB = rb.km();
        List<RideTsv.Sample> out = new ArrayList<>();
        Ride day = RideDay.merge(List.of(rb, ra), List.of(b, a), out);

        assertEquals(901, out.size());                         // both rides and the break between them
        assertEquals(900, day.samples);
        assertEquals(am, day.start);
        assertEquals(pm + 299_000L, day.end);
        // the 40 km ridden between them without recording, and the hours parked, do not count
        assertEquals(kmA + kmB, day.km(), 1e-9);
        assertEquals((599 + 299) * 1000L, day.activeMs);
        assertEquals(120, day.maxKmh, 1e-9);
        assertEquals((kmA + kmB) / (day.activeMs / 3_600_000.0), day.avgKmh, 1e-9);
        assertEquals(12_000, day.odoStartKm, 1e-9);
        assertEquals(rb.odoEndKm, day.odoEndKm, 1e-9);

        // the morning first; the break has no position, and time stands apart around it
        RideTsv.Sample gap = out.get(600);
        assertFalse(gap.hasGps());
        assertTrue(gap.kmh != gap.kmh);
        assertTrue(gap.tMs - out.get(599).tMs > RideAnalysis.GAP_MS);
        assertTrue(out.get(601).tMs - gap.tMs > RideAnalysis.GAP_MS);
        assertEquals(50.0, out.get(0).lat, 1e-9);
        assertEquals(50.2, out.get(601).lat, 1e-9);
        for (int i = 1; i < out.size(); i++) assertTrue(out.get(i).tMs > out.get(i - 1).tMs);
    }
}
