package io.github.darthbob.kawanav;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A route that follows a line someone rode: a recorded ride, or a GPX track from another app. The line
 * is put onto the downloaded roads by routing through guide points along it, each on the road that runs
 * the way the line does, so the route rides the same roads, and navigation announces its turns as for
 * any planned route. The guide points are the planner's, not the rider's: they are not announced, and
 * leaving the line leads back to the next one.
 *
 * Plain Java.
 */
public final class TrackRoute {
    private TrackRoute() {}

    /** Distance between guide points along the line: short enough that no other road is quicker between two. */
    static final double GUIDE_M = 400;
    /** How far from the line a guide point may be put onto a road. */
    static final double SNAP_M = 35;
    /** The road at a guide point must run within this angle of the line (degrees). */
    static final double HEADING_DEG = 40;
    /**
     * A guide point stays this far from a junction (the ends of its road's edge): next to one, the line's
     * heading mixes two roads, and a point on the road straight on would mean riding past the turn and
     * turning round.
     */
    static final double JUNCTION_M = 40;
    /** Where a guide point is tried when the spot itself will not do: metres along the line from it. */
    private static final double[] SHIFTS = {0, 60, -60, 120, -120, 180};
    /** Points kept when a ride's track is saved: the line within this many metres. */
    public static final double KEEP_M = 8;

    /**
     * The line with only the points that matter (Douglas-Peucker): every dropped point is within
     * {@code tolM} metres of what is left. The first and the last point are always kept.
     */
    public static List<double[]> simplify(List<double[]> line, double tolM) {
        int n = line.size();
        if (n <= 2) return new ArrayList<>(line);
        boolean[] keep = new boolean[n];
        keep[0] = keep[n - 1] = true;
        int[] stack = new int[2 * n];
        int top = 0;
        stack[top++] = 0;
        stack[top++] = n - 1;
        while (top > 0) {
            int b = stack[--top], a = stack[--top];
            double worst = -1;
            int at = -1;
            for (int i = a + 1; i < b; i++) {
                double d = offLine(line.get(i), line.get(a), line.get(b));
                if (d > worst) {
                    worst = d;
                    at = i;
                }
            }
            if (at >= 0 && worst > tolM) {
                keep[at] = true;
                stack[top++] = a;
                stack[top++] = at;
                stack[top++] = at;
                stack[top++] = b;
            }
        }
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) if (keep[i]) out.add(line.get(i));
        return out;
    }

    /** Metres from p to the segment a-b. */
    private static double offLine(double[] p, double[] a, double[] b) {
        double ky = 111_132.0, kx = 111_320.0 * Math.cos(Math.toRadians(p[0]));
        double ax = (a[1] - p[1]) * kx, ay = (a[0] - p[0]) * ky;
        double bx = (b[1] - p[1]) * kx, by = (b[0] - p[0]) * ky;
        double dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
        double t = len2 < 1e-9 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len2));
        return Math.hypot(ax + t * dx, ay + t * dy);
    }

    /** Length of the line in metres. */
    public static double length(List<double[]> line) {
        double m = 0;
        for (int i = 1; i < line.size(); i++) {
            m += Ride.distanceM(line.get(i - 1)[0], line.get(i - 1)[1], line.get(i)[0], line.get(i)[1]);
        }
        return m;
    }

    /**
     * The points the route goes through: the line's start, a point on the right road about every
     * {@link #GUIDE_M} metres, and its end. Where no road near the line runs its way (a car park, a
     * stretch off the downloaded roads), there is no guide point and the router finds its own way to the
     * next one.
     */
    static List<double[]> guides(RouteGraph g, List<double[]> line, RouteProfile p) {
        List<double[]> out = new ArrayList<>();
        out.add(line.get(0));
        double[] cum = new double[line.size()];
        for (int i = 1; i < line.size(); i++) {
            cum[i] = cum[i - 1] + Ride.distanceM(line.get(i - 1)[0], line.get(i - 1)[1], line.get(i)[0], line.get(i)[1]);
        }
        double total = cum[cum.length - 1], last = 0;
        for (double d = GUIDE_M; d < total - GUIDE_M / 2; d += GUIDE_M) {
            for (double shift : SHIFTS) {
                double at = d + shift;
                if (at <= last + GUIDE_M / 4 || at >= total - GUIDE_M / 4) continue;
                double heading = bearing(pointAt(line, cum, Math.max(0, at - 15)), pointAt(line, cum, Math.min(total, at + 15)));
                double[] snapped = snap(g, pointAt(line, cum, at), heading, p);
                if (snapped == null) continue;
                out.add(snapped);
                last = at;
                d = at; // the next one a guide distance on from here
                break;
            }
        }
        out.add(line.get(line.size() - 1));
        return out;
    }

    /** The point put on a road near it that runs the given way and may be ridden that way, or null. */
    static double[] snap(RouteGraph g, double[] at, double heading, RouteProfile p) {
        Set<Integer> wrong = new HashSet<>();
        for (int tries = 0; tries < 6; tries++) {
            RouteGraph.Snap s = g.nearest(at[0], at[1], SNAP_M, (e, f) -> p.usable(f) && !wrong.contains(e));
            if (s == null) return null;
            double b = edgeBearing(g, s.edge, s.along);
            if (b == b) {
                boolean forward = angle(b, heading) <= HEADING_DEG;
                boolean backward = angle(b + 180, heading) <= HEADING_DEG;
                boolean clear = s.along >= JUNCTION_M && g.length(s.edge) - s.along >= JUNCTION_M;
                if (!clear) return null; // the right road, but at a junction: try another spot of the line
                if ((forward && g.allowed(s.edge * 2)) || (backward && g.allowed(s.edge * 2 + 1))) {
                    return new double[]{s.lat, s.lon};
                }
            }
            wrong.add(s.edge);
        }
        return null;
    }

    /** Compass bearing of the edge (from its start a to its end b) at the given metres along it. */
    static double edgeBearing(RouteGraph g, int edge, double along) {
        int[] q = g.points(edge);
        double total = 0;
        double[] seg = new double[q.length / 2];
        for (int i = 0; i + 3 < q.length; i += 2) {
            seg[i / 2] = Ride.distanceM(q[i] / 1e7, q[i + 1] / 1e7, q[i + 2] / 1e7, q[i + 3] / 1e7);
            total += seg[i / 2];
        }
        if (total <= 0) return Double.NaN;
        // the snap's position is on the edge's stored length: scale it onto the drawn one
        double want = along * total / Math.max(1e-6, g.length(edge)), run = 0;
        for (int i = 0; i + 3 < q.length; i += 2) {
            run += seg[i / 2];
            if (run >= want || i + 5 >= q.length) {
                return bearing(new double[]{q[i] / 1e7, q[i + 1] / 1e7}, new double[]{q[i + 2] / 1e7, q[i + 3] / 1e7});
            }
        }
        return Double.NaN;
    }

    /**
     * The route along the line. Any road the line rides may be taken (nothing is avoided: the rider was
     * there), and the fastest profile keeps the router on the line between two guide points.
     */
    public static Route route(RouteGraph g, List<double[]> line, boolean leftHandTraffic, Router.Cancel cancel)
            throws Router.NoRouteException, Router.CancelledException {
        if (line.size() < 2) throw new IllegalArgumentException("a line needs two points");
        RouteProfile p = new RouteProfile(RouteProfile.Kind.FASTEST, false, false, false);
        Router.Request req = new Router.Request(guides(g, line, p), p);
        req.leftHandTraffic = leftHandTraffic;
        req.cancel = cancel;
        Route r = new Router(g).route(req);
        r.followsTrack = true;
        return r;
    }

    private static double[] pointAt(List<double[]> line, double[] cum, double d) {
        int i = 1;
        while (i < cum.length - 1 && cum[i] < d) i++;
        double seg = cum[i] - cum[i - 1];
        double t = seg <= 0 ? 0 : Math.max(0, Math.min(1, (d - cum[i - 1]) / seg));
        double[] a = line.get(i - 1), b = line.get(i);
        return new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t};
    }

    /** Compass bearing from a to b, degrees. */
    static double bearing(double[] a, double[] b) {
        double dy = b[0] - a[0], dx = (b[1] - a[1]) * Math.cos(Math.toRadians((a[0] + b[0]) / 2));
        double deg = Math.toDegrees(Math.atan2(dx, dy));
        return deg < 0 ? deg + 360 : deg;
    }

    /** The smaller angle between two bearings. */
    private static double angle(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }
}
