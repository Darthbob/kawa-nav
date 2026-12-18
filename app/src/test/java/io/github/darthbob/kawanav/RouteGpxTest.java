package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Routes to GPX and back: KawaNav's own files as they were, other apps' routes and tracks as well as can be. */
public class RouteGpxTest {

    private static SavedRoutes.Saved planned() {
        SavedRoutes.Saved s = new SavedRoutes.Saved();
        s.name = "Ordino & <back>";
        s.created = 1730000000000L;
        s.kind = RouteProfile.Kind.EXTRA_CURVY;
        s.avoidMotorways = true;
        s.avoidUnpaved = false;
        s.points.add(new Places.Place("Andorra la Vella", 42.5063, 1.5218));
        s.points.add(new Places.Place("Coll d'Ordino", 42.5553, 1.5735));
        s.points.add(new Places.Place("Pas de la Casa", 42.5424, 1.7333));
        s.km = 27.34;
        return s;
    }

    @Test
    public void aPlannedRouteComesBackWithItsOptions() throws Exception {
        String gpx = RouteGpx.of(planned());
        assertTrue(gpx.contains("<rte>"));
        assertFalse(gpx.contains("<trk>"));
        SavedRoutes.Saved back = RouteGpx.parse(gpx, "file");
        assertEquals("Ordino & <back>", back.name);
        assertFalse(back.isTrack());
        assertEquals(RouteProfile.Kind.EXTRA_CURVY, back.kind);
        assertTrue(back.avoidMotorways);
        assertFalse(back.avoidTolls);
        assertFalse(back.avoidUnpaved);
        assertEquals(3, back.points.size());
        assertEquals("Coll d'Ordino", back.points.get(1).name);
        assertEquals(1.7333, back.points.get(2).lon, 1e-6);
        assertEquals(27.3, back.km, 1e-9);
    }

    @Test
    public void aTrackComesBackAsALineToFollow() throws Exception {
        SavedRoutes.Saved s = new SavedRoutes.Saved();
        s.name = "Sunday ride";
        for (int i = 0; i < 50; i++) s.track.add(new double[]{46 + i * 0.001, 11 + (i % 2) * 0.001});
        s.points.add(new Places.Place("", 46, 11));
        s.points.add(new Places.Place("", 46.049, 11.001));
        String gpx = RouteGpx.of(s);
        assertTrue(gpx.contains("<trk>"));
        SavedRoutes.Saved back = RouteGpx.parse(gpx, "file");
        assertTrue(back.isTrack());
        assertEquals(50, back.track.size());
        assertEquals(2, back.points.size());
        assertEquals(TrackRoute.length(s.track) / 1000, back.km, 0.01);
    }

    @Test
    public void anotherAppsRouteIsPlannedThroughItsPoints() throws Exception {
        String gpx = "<?xml version=\"1.0\"?>\n<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\" creator=\"x\">"
                + "<rte><name>Pass tour</name><rtept lat=\"46.5\" lon=\"10.4\"><name>Bormio</name></rtept>"
                + "<rtept lat=\"46.53\" lon=\"10.45\"/><rtept lat=\"46.6\" lon=\"10.5\"><name>Stelvio</name></rtept></rte></gpx>";
        SavedRoutes.Saved s = RouteGpx.parse(gpx, "file");
        assertEquals("Pass tour", s.name);
        assertFalse(s.isTrack());
        assertEquals(3, s.points.size());
        assertEquals("Bormio", s.points.get(0).name);
        assertEquals("", s.points.get(1).name);
        assertEquals(RouteProfile.Kind.CURVY, s.kind);
        assertEquals(0, s.km, 0); // unknown until planned
    }

    @Test
    public void aRouteOfVeryManyPointsIsALine() throws Exception {
        StringBuilder sb = new StringBuilder("<gpx><rte>");
        for (int i = 0; i < 200; i++) sb.append("<rtept lat=\"").append(46 + i * 0.0005).append("\" lon=\"11\"/>");
        sb.append("</rte></gpx>");
        SavedRoutes.Saved s = RouteGpx.parse(sb.toString(), "Imported");
        assertTrue(s.isTrack());
        assertEquals("Imported", s.name);
        assertEquals(2, s.track.size()); // a straight line keeps its ends
    }

    @Test
    public void multipleSegmentsAndGarbage() throws Exception {
        String gpx = "<gpx><metadata><name>Two parts</name></metadata><trk><trkseg>"
                + "<trkpt lat=\"46\" lon=\"11\"/><trkpt lat=\"x\" lon=\"11\"/><trkpt lat=\"46.01\" lon=\"11\"/></trkseg>"
                + "<trkseg><trkpt lat=\"46.02\" lon=\"11.01\"/></trkseg></trk></gpx>";
        SavedRoutes.Saved s = RouteGpx.parse(gpx, "file");
        assertEquals("Two parts", s.name);
        assertEquals(3, s.track.size());
        assertNull(RouteGpx.parse("<gpx><wpt lat=\"46\" lon=\"11\"/></gpx>", "file"));
    }

    @Test(expected = java.io.IOException.class)
    public void notXml() throws Exception {
        RouteGpx.parse("this is no gpx", "file");
    }

    @Test(expected = java.io.IOException.class)
    public void noDoctypeEntities() throws Exception {
        RouteGpx.parse("<?xml version=\"1.0\"?><!DOCTYPE gpx [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<gpx><rte><name>&x;</name></rte></gpx>", "file");
    }

    @Test
    public void times() {
        assertEquals(1714558530000L, RouteGpx.parseTime("2024-05-01T10:15:30Z"));
        assertEquals(1714558530500L, RouteGpx.parseTime("2024-05-01T10:15:30.500Z"));
        assertEquals(1714558530000L, RouteGpx.parseTime("2024-05-01T12:15:30+02:00"));
        assertEquals(0, RouteGpx.parseTime("yesterday"));
    }

    @Test
    public void fileNames() {
        assertEquals("Ordino_back.gpx", RouteGpx.fileName("Ordino & <back>"));
        assertEquals("Zürich_Chur.gpx", RouteGpx.fileName("Zürich → Chur"));
        assertEquals("KawaNav_route.gpx", RouteGpx.fileName("→"));
    }
}
