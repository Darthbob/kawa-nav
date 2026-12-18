package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;

/** Rides back from KawaNav's own exports and from other apps' GPX tracks. */
public class RideImportTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static List<RideTsv.Sample> recorded() {
        List<RideTsv.Sample> l = new ArrayList<>();
        long t0 = 1714558530000L;
        for (int i = 0; i < 120; i++) {
            RideTsv.Sample s = new RideTsv.Sample();
            s.tMs = i * 1000L;
            s.epochMs = t0 + i * 1000L;
            s.lat = 46 + i * 0.0001;
            s.lon = 11;
            s.altM = 500 + i;
            s.flags = RideTsv.FLAG_GPS | RideTsv.FLAG_BIKE;
            s.kmh = 40 + i % 10;
            s.rpm = 4000 + i;
            s.gear = i < 5 ? 0 : 3;
            s.lean = i % 2 == 0 ? 20 : -15;
            s.waterC = 85;
            s.tyreFrontKpa = 250;
            l.add(s);
        }
        return l;
    }

    private static Ride ride() {
        Ride r = new Ride();
        r.id = "x";
        r.name = "Lake loop";
        List<RideTsv.Sample> s = recorded();
        r.summarize(s);
        return r;
    }

    @Test
    public void theRawFileComesBackWhole() throws Exception {
        List<RideTsv.Sample> samples = new ArrayList<>();
        Ride r = RideImport.read(RideExport.rawTsv(recorded()), "Lake_loop_kawanav.tsv", samples);
        assertNotNull(r);
        assertEquals("Lake loop", r.name);
        assertEquals(120, samples.size());
        assertEquals(4119, r.maxRpm);
        assertEquals(20, r.maxLeanR, 1e-9);
        assertTrue(r.hasBike);
        assertEquals(ride().km(), r.km(), 1e-6);
        assertEquals(new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                .format(new java.util.Date(1714558530000L)), r.id);
    }

    @Test
    public void theTableWithEveryValueToo() throws Exception {
        List<RideTsv.Sample> samples = new ArrayList<>();
        Ride r = RideImport.read(RideExport.fullCsv(ride(), recorded()), "Lake_loop_full.csv", samples);
        assertNotNull(r);
        assertEquals(120, samples.size());
        assertEquals(85, samples.get(3).waterC, 1e-9);
    }

    @Test
    public void kawaNavsGpxKeepsTheBikesValues() throws Exception {
        List<RideTsv.Sample> samples = new ArrayList<>();
        Ride r = RideImport.read(RideExport.gpx(ride(), recorded()), "whatever.gpx", samples);
        assertEquals("Lake loop", r.name);
        assertEquals(120, samples.size());
        RideTsv.Sample s = samples.get(10);
        assertEquals(3, s.gear, 1e-9);
        assertEquals(0, samples.get(1).gear, 1e-9);
        assertEquals(4010, s.rpm, 1e-9);
        assertEquals(250, s.tyreFrontKpa, 1e-6);
        assertEquals(510, s.altM, 1e-6);
        assertTrue(r.hasBike);
        assertEquals(119_000, r.activeMs);
    }

    @Test
    public void anotherAppsTrackIsAGpsRide() throws Exception {
        String gpx = "<gpx><trk><name>Evening</name><trkseg>"
                + "<trkpt lat=\"46\" lon=\"11\"><time>2024-05-01T10:00:00Z</time></trkpt>"
                + "<trkpt lat=\"46.001\" lon=\"11\"><time>2024-05-01T10:00:10Z</time></trkpt>"
                // a stop of half an hour: one second of riding
                + "<trkpt lat=\"46.0011\" lon=\"11\"><time>2024-05-01T10:30:10Z</time></trkpt>"
                + "<trkpt lat=\"46.002\" lon=\"11\"><time>2024-05-01T10:30:20Z</time></trkpt>"
                + "</trkseg></trk></gpx>";
        List<RideTsv.Sample> samples = new ArrayList<>();
        Ride r = RideImport.read(gpx, "x.gpx", samples);
        assertEquals("Evening", r.name);
        assertFalse(r.hasBike);
        assertTrue(r.hasGps);
        assertEquals(21_000, r.activeMs);
        assertEquals(40, samples.get(1).gpsKmh, 0.5);
    }

    @Test(expected = RideImport.NoTimesException.class)
    public void aTrackWithoutTimesIsARoute() throws Exception {
        RideImport.read("<gpx><trk><trkseg><trkpt lat=\"46\" lon=\"11\"/><trkpt lat=\"46.1\" lon=\"11\"/></trkseg></trk></gpx>",
                "x.gpx", new ArrayList<>());
    }

    @Test
    public void notARide() throws Exception {
        assertNull(RideImport.read("hello", "x.txt", new ArrayList<>()));
    }

    @Test
    public void addedOnceToTheLog() throws Exception {
        RideStore.resetForTests();
        RideStore store = new RideStore(tmp.newFolder("rides"));
        List<RideTsv.Sample> samples = new ArrayList<>();
        Ride r = RideImport.read(RideExport.rawTsv(recorded()), "Lake_loop_kawanav.tsv", samples);
        // the summary is JSON, which the JVM tests do not have: the samples are what is written here
        assertTrue(store.addSamples(r.id, samples));
        assertFalse("the same ride twice", store.addSamples(r.id, samples));
        List<RideTsv.Sample> back = store.samples(r.id);
        assertEquals(120, back.size());
        assertEquals(4119, back.get(119).rpm, 1e-9);
    }
}
