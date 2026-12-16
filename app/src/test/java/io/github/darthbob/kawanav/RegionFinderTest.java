package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class RegionFinderTest {

    /** A rectangle region, lon/lat. */
    private static RegionFinder.Shape box(String id, String parent, double w, double s, double e, double n) {
        List<double[]> rings = new ArrayList<>();
        rings.add(new double[]{w, s, e, s, e, n, w, n});
        return new RegionFinder.Shape(id, id, parent, "https://download.geofabrik.de/" + id + "-latest.osm.pbf", rings);
    }

    /** europe > germany > bayern > four districts (one degree each); austria next to it. */
    private static List<RegionFinder.Shape> world() {
        List<RegionFinder.Shape> l = new ArrayList<>();
        l.add(box("europe", null, -10, 35, 30, 70));
        l.add(box("germany", "europe", 6, 47, 15, 55));
        l.add(box("austria", "europe", 9, 46, 17, 47));
        l.add(box("bayern", "germany", 9, 47, 13, 49));
        l.add(box("oberbayern", "bayern", 11, 47, 13, 48));
        l.add(box("schwaben", "bayern", 9, 47, 11, 48));
        l.add(box("mittelfranken", "bayern", 9, 48, 11, 49));
        l.add(box("niederbayern", "bayern", 11, 48, 13, 49));
        return l;
    }

    private static List<String> ids(List<RegionFinder.Shape> l) {
        List<String> r = new ArrayList<>();
        for (RegionFinder.Shape s : l) r.add(s.id);
        return r;
    }

    @Test
    public void theSmallestRegionHoldingTheDestination() {
        assertEquals(List.of("oberbayern"), ids(RegionFinder.suggest(List.of(new double[]{47.5, 11.5}), world())));
        assertEquals(List.of("austria"), ids(RegionFinder.suggest(List.of(new double[]{46.5, 14.0}), world())));
        // only the continent holds it: then the continent
        assertEquals(List.of("europe"), ids(RegionFinder.suggest(List.of(new double[]{40.0, 0.0}), world())));
        // the sea
        assertTrue(RegionFinder.suggest(List.of(new double[]{0.0, -30.0}), world()).isEmpty());
    }

    @Test
    public void manySmallRegionsBecomeTheOneTheyLieIn() {
        List<double[]> three = List.of(new double[]{47.5, 11.5}, new double[]{47.5, 9.5}, new double[]{48.5, 9.5});
        assertEquals(List.of("oberbayern", "schwaben", "mittelfranken"), ids(RegionFinder.suggest(three, world())));
        List<double[]> four = new ArrayList<>(three);
        four.add(new double[]{48.5, 12.5});
        assertEquals(List.of("bayern"), ids(RegionFinder.suggest(four, world())));
        // across a border: each side's smallest, lifted only where needed
        List<double[]> across = new ArrayList<>(four);
        across.add(new double[]{46.5, 14.0});
        assertEquals(List.of("bayern", "austria"), ids(RegionFinder.suggest(across, world())));
    }

    @Test
    public void whatLiesOutsideTheMaps() {
        RegionFinder.Coverage west = (lat, lon) -> lon < 11.0;
        List<double[]> pts = List.of(new double[]{47.5, 10.5}, new double[]{47.5, 10.8}, new double[]{47.5, 11.5});
        assertEquals(List.of(2), RegionFinder.outsidePoints(pts, west));
        List<double[]> legs = RegionFinder.outsideLegs(pts, west);
        assertFalse(legs.isEmpty());
        for (double[] p : legs) assertTrue(p[1] >= 11.0);
        assertEquals(11.5, legs.get(legs.size() - 1)[1], 1e-9);
        // inside all the way
        assertTrue(RegionFinder.outsideLegs(pts.subList(0, 2), west).isEmpty());
        // a straight line that leaves the map between two points inside it
        RegionFinder.Coverage notch = (lat, lon) -> !(lon > 10.6 && lon < 10.7);
        assertTrue(RegionFinder.outsidePoints(pts.subList(0, 2), notch).isEmpty());
        assertFalse(RegionFinder.outsideLegs(pts.subList(0, 2), notch).isEmpty());

        List<double[]> line = new ArrayList<>();
        for (int i = 0; i <= 100; i++) line.add(new double[]{47.5, 10.9 + i * 0.002});
        assertFalse(RegionFinder.outsideLine(line, west).isEmpty());
        assertTrue(RegionFinder.outsideLine(line.subList(0, 40), west).isEmpty());
    }

    @Test
    public void insideAnOutlineWithAHole() {
        List<double[]> rings = new ArrayList<>();
        rings.add(new double[]{0, 0, 10, 0, 10, 10, 0, 10});
        rings.add(new double[]{4, 4, 6, 4, 6, 6, 4, 6}); // an enclave of another region
        RegionFinder.Shape s = new RegionFinder.Shape("x", "X", "europe", "u", rings);
        assertTrue(s.contains(2, 2));
        assertFalse(s.contains(5, 5));
        assertFalse(s.contains(20, 5));
    }
}
