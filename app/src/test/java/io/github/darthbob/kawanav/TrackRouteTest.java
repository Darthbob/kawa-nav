package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A ridden line put back onto the roads. The graph is {@link RouterTest}'s: a straight road and a snake of
 * tight bends between the same two junctions, the snake crossing the straight road (on a bridge) at
 * every bend. The fastest route takes the straight road; a line ridden along the snake must stay on it.
 */
public class TrackRouteTest {

    private static List<TestGraphs.Way> roads() {
        TestGraphs.Way straight = TestGraphs.way(new long[]{1, 101, 102, 103, 104, 2},
                0, 0, 1000, 0, 2000, 0, 3000, 0, 4000, 0, 5000, 0).name("Straight");
        TestGraphs.Way snake = TestGraphs.snake(1000, 0, 0, 5000 / 44.0, 22, 6).highway("tertiary").name("Snake");
        snake.ids[0] = 1;
        snake.ids[snake.ids.length - 1] = 2;
        TestGraphs.Way west = TestGraphs.way(new long[]{50, 1}, -500, 0, 0, 0).name("West");
        TestGraphs.Way east = TestGraphs.way(new long[]{2, 60}, 5000, 0, 5500, 0).name("East");
        return new ArrayList<>(Arrays.asList(straight, snake, west, east));
    }

    /** The way's points as a ridden line, a few metres off the road to either side as a GPS puts them. */
    private static List<double[]> ridden(TestGraphs.Way... ways) {
        List<double[]> line = new ArrayList<>();
        int n = 0;
        for (TestGraphs.Way w : ways) {
            for (int i = 0; i < w.xs.length; i++) {
                double off = (n++ % 2 == 0 ? 4 : -4);
                line.add(new double[]{TestGraphs.lat(w.ys[i] + off), TestGraphs.lon(w.xs[i])});
            }
        }
        return line;
    }

    private static Set<String> names(RouteGraph g, Route r) {
        Set<String> s = new HashSet<>();
        for (int st : r.states) s.add(g.name(RouteGraph.edgeOf(st)));
        return s;
    }

    @Test
    public void followsTheBendsTheRiderTook() throws Exception {
        List<TestGraphs.Way> ways = roads();
        RouteGraph g = TestGraphs.open(TestGraphs.build(ways));
        Route r = TrackRoute.route(g, ridden(ways.get(2), ways.get(1), ways.get(3)), false, null);
        Set<String> used = names(g, r);
        assertTrue(used.contains("Snake"));
        assertFalse("never on the straight road the snake crosses", used.contains("Straight"));
        assertEquals(7.85 + 1.0, r.length / 1000, 0.2);
        assertTrue(r.followsTrack);
        assertTrue(r.hidesVias());
        // its guide points are not announced as via points
        for (Instructions.Maneuver m : Instructions.of(g, r, false)) assertTrue(m.kind != Instructions.Kind.VIA);
    }

    @Test
    public void followsTheStraightRoadToo() throws Exception {
        List<TestGraphs.Way> ways = roads();
        RouteGraph g = TestGraphs.open(TestGraphs.build(ways));
        Route r = TrackRoute.route(g, ridden(ways.get(2), ways.get(0), ways.get(3)), false, null);
        assertFalse(names(g, r).contains("Snake"));
        assertEquals(6.0, r.length / 1000, 0.05);
    }

    @Test
    public void snapsOnlyOntoARoadRunningTheLinesWay() throws Exception {
        List<TestGraphs.Way> ways = roads();
        RouteGraph g = TestGraphs.open(TestGraphs.build(ways));
        RouteProfile p = new RouteProfile(RouteProfile.Kind.FASTEST, false, false, false);
        // the snake crosses the straight road at x = 2 r: heading north it is the snake, east the straight one
        double x = 2 * 5000 / 44.0;
        double[] at = {TestGraphs.lat(0), TestGraphs.lon(x)};
        double[] north = TrackRoute.snap(g, at, 0, p);
        double[] east = TrackRoute.snap(g, at, 90, p);
        assertTrue(north != null && east != null);
        assertEquals(x, TestGraphs.x(north[1]), 3);
        assertEquals(0, TestGraphs.y(east[0]), 1);
        // a heading no road near runs in: no guide point
        assertEquals(null, TrackRoute.snap(g, new double[]{TestGraphs.lat(0), TestGraphs.lon(3500)}, 45, p));
    }

    @Test
    public void simplifyKeepsTheShape() {
        List<double[]> line = new ArrayList<>();
        for (int i = 0; i <= 1000; i++) line.add(new double[]{TestGraphs.lat(0), TestGraphs.lon(i)}); // 1 m steps
        for (int i = 1; i <= 1000; i++) line.add(new double[]{TestGraphs.lat(i), TestGraphs.lon(1000)});
        List<double[]> kept = TrackRoute.simplify(line, TrackRoute.KEEP_M);
        assertEquals(3, kept.size());
        assertEquals(TestGraphs.lon(1000), kept.get(1)[1], 1e-9);
        assertEquals(2000, TrackRoute.length(kept), 2);
        assertEquals(1, TrackRoute.simplify(line.subList(0, 1), 5).size());
    }

    @Test
    public void aTurnJustBeforeAGuidePointIsNoUTurn() throws Exception {
        // the line turns off 10 m before the first guide point: that point must not go onto the road ahead
        double turnAt = TrackRoute.GUIDE_M - 10, a = Math.toRadians(40);
        TestGraphs.Way ahead = TestGraphs.way(new long[]{1, 2, 3}, 0, 0, turnAt, 0, turnAt + 700, 0).name("Ahead");
        TestGraphs.Way off = TestGraphs.way(new long[]{2, 20, 21}, turnAt, 0,
                turnAt + 300 * Math.cos(a), 300 * Math.sin(a), turnAt + 900 * Math.cos(a), 900 * Math.sin(a)).name("Off");
        RouteGraph g = TestGraphs.open(TestGraphs.build(Arrays.asList(ahead, off)));
        List<double[]> line = new ArrayList<>();
        for (double x = 0; x <= turnAt; x += 10) line.add(new double[]{TestGraphs.lat(0), TestGraphs.lon(x)});
        for (double d = 10; d <= 900; d += 10) {
            line.add(new double[]{TestGraphs.lat(d * Math.sin(a)), TestGraphs.lon(turnAt + d * Math.cos(a))});
        }
        Route r = TrackRoute.route(g, line, false, null);
        assertEquals(turnAt + 900, r.length, 15);
        for (Instructions.Maneuver m : Instructions.of(g, r, false)) assertTrue(m.kind != Instructions.Kind.U_TURN);
    }
}
