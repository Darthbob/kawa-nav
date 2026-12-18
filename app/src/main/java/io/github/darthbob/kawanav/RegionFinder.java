package io.github.darthbob.kawanav;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which parts of a route lie outside the downloaded regions, and which of Geofabrik's regions to download
 * for them (plain Java, tested in {@code RegionFinderTest}). The regions' outlines come from Geofabrik's
 * index ({@code Geofabrik.shapes}): the search runs on the phone, nothing about the route is sent.
 */
final class RegionFinder {

    private RegionFinder() {
    }

    /** The straight line between two points is checked every this many metres. */
    static final double SAMPLE_M = 2000;
    /** No more regions than this are suggested: more small ones become the region they lie in. */
    static final int MAX_SUGGESTED = 3;

    /** Whether a point lies in a downloaded region. */
    interface Coverage {
        boolean covered(double lat, double lon);
    }

    /** A region of Geofabrik with its outline. */
    static final class Shape {
        final String id, name, parentId, pbfUrl;
        String parentName = "";
        /** Rings as lon, lat pairs; inside is by the even-odd rule over all of them (holes too). */
        final List<double[]> rings;
        final double south, west, north, east;
        /** Square degrees, roughly: only to compare sizes. */
        final double area;

        Shape(String id, String name, String parentId, String pbfUrl, List<double[]> rings) {
            this.id = id;
            this.name = name;
            this.parentId = parentId == null ? "" : parentId;
            this.pbfUrl = pbfUrl;
            this.rings = rings;
            double s = 90, w = 180, n = -90, e = -180, a = 0;
            for (double[] r : rings) {
                double ra = 0;
                for (int i = 0, j = r.length / 2 - 1; i < r.length / 2; j = i++) {
                    w = Math.min(w, r[2 * i]);
                    e = Math.max(e, r[2 * i]);
                    s = Math.min(s, r[2 * i + 1]);
                    n = Math.max(n, r[2 * i + 1]);
                    ra += (r[2 * j] - r[2 * i]) * (r[2 * j + 1] + r[2 * i + 1]);
                }
                a += Math.abs(ra) / 2;
            }
            south = s;
            west = w;
            north = n;
            east = e;
            area = a;
        }

        boolean contains(double lat, double lon) {
            if (lat < south || lat > north || lon < west || lon > east) return false;
            boolean in = false;
            for (double[] r : rings) {
                int n = r.length / 2;
                for (int i = 0, j = n - 1; i < n; j = i++) {
                    double xi = r[2 * i], yi = r[2 * i + 1], xj = r[2 * j], yj = r[2 * j + 1];
                    if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) in = !in;
                }
            }
            return in;
        }

        /** "Oberbayern (Bayern)" */
        String label() {
            return parentName.isEmpty() ? name : name + " (" + parentName + ")";
        }
    }

    // ------------------------------------------------------------------ what lies outside

    /** The indices of the points outside the downloaded regions. */
    static List<Integer> outsidePoints(List<double[]> pts, Coverage c) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) if (!c.covered(pts.get(i)[0], pts.get(i)[1])) out.add(i);
        return out;
    }

    /** Spots on the straight lines between the points (the points too) that lie outside the downloaded regions. */
    static List<double[]> outsideLegs(List<double[]> pts, Coverage c) {
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) {
            double[] a = pts.get(i);
            if (i + 1 == pts.size()) {
                if (!c.covered(a[0], a[1])) out.add(a);
                break;
            }
            double[] b = pts.get(i + 1);
            int k = Math.max(1, (int) Math.ceil(Ride.distanceM(a[0], a[1], b[0], b[1]) / SAMPLE_M));
            for (int j = 0; j < k; j++) {
                double f = (double) j / k;
                double[] p = {a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f};
                if (!c.covered(p[0], p[1])) out.add(p);
            }
        }
        return out;
    }

    /** Spots of a line (a ridden one) outside the downloaded regions, one every {@link #SAMPLE_M} or so. */
    static List<double[]> outsideLine(List<double[]> line, Coverage c) {
        List<double[]> out = new ArrayList<>();
        double since = SAMPLE_M;
        for (int i = 0; i < line.size(); i++) {
            double[] p = line.get(i);
            if (i > 0) since += Ride.distanceM(line.get(i - 1)[0], line.get(i - 1)[1], p[0], p[1]);
            if (since < SAMPLE_M && i != line.size() - 1) continue;
            since = 0;
            if (!c.covered(p[0], p[1])) out.add(p);
        }
        return out;
    }

    // ------------------------------------------------------------------ the regions to download

    /**
     * The regions to download for the spots: for each the smallest region it lies in; when that makes more
     * than {@link #MAX_SUGGESTED}, the smallest ones are replaced by the region they belong to (districts by
     * their state, states by their country) until it does not. A continent is never suggested while a
     * smaller region holds the spot. Empty when no region holds any spot (the sea).
     */
    static List<Shape> suggest(List<double[]> spots, List<Shape> shapes) {
        Map<String, Shape> byId = new HashMap<>();
        for (Shape s : shapes) byId.put(s.id, s);
        List<Shape> chosen = new ArrayList<>();
        for (double[] p : spots) {
            Shape best = null;
            for (Shape s : shapes) {
                if (!s.contains(p[0], p[1])) continue;
                boolean top = s.parentId.isEmpty(), bestTop = best != null && best.parentId.isEmpty();
                // the smallest; a continent only when nothing else holds it
                if (best == null) best = s;
                else if (top != bestTop) {
                    if (!top) best = s;
                } else if (s.area < best.area) best = s;
            }
            if (best != null) chosen.add(best);
        }
        Set<Shape> distinct = new LinkedHashSet<>(chosen);
        while (distinct.size() > MAX_SUGGESTED) {
            // lift the deepest ones (furthest from their continent) to their parent
            int deepest = 0;
            for (Shape s : distinct) deepest = Math.max(deepest, depth(s, byId));
            if (deepest <= 1) break; // only countries below a continent left: no continent instead
            List<Shape> lifted = new ArrayList<>();
            for (Shape s : chosen) {
                Shape p = byId.get(s.parentId);
                lifted.add(depth(s, byId) == deepest && p != null ? p : s);
            }
            chosen = lifted;
            distinct = new LinkedHashSet<>(chosen);
        }
        List<Shape> out = new ArrayList<>(distinct);
        return out.size() > MAX_SUGGESTED ? out.subList(0, MAX_SUGGESTED) : out;
    }

    /** Steps up to a region without a parent (a continent: 0). */
    private static int depth(Shape s, Map<String, Shape> byId) {
        int d = 0;
        Shape p = s;
        while (!p.parentId.isEmpty() && byId.containsKey(p.parentId) && d < 10) {
            p = byId.get(p.parentId);
            d++;
        }
        return d;
    }
}
