package io.github.darthbob.kawanav;

import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Builds the routing graph of an offline region while {@link PbfImporter} writes its tiles: every road
 * way is cut at its junctions into edges, each with its length, attributes and curviness, and the
 * result is written as the flat files {@link RouteGraph} maps into memory.
 *
 * Plain Java without Android classes. Memory stays small for a country too: a junction is a bit over
 * the road point indices of {@link PbfImporter} (a few MB for India's 150 million points), and the big
 * tables (node coordinates, adjacency, spatial index) are built in memory-mapped files, outside the
 * Java heap. Before, the junction ids alone took 16 bytes per edge on the heap, and a region of some
 * 14 million edges (India) ran out of Android's 512 MB.
 *
 * Files of a region (all ints little-endian unless noted):
 * <ul>
 * <li>nodes.bin: lat7, lon7 per node (junctions and way ends);</li>
 * <li>edges.bin: a, b, length in dm, flags ({@link RouteGraph#F_CLASS} ...), bearings (leaving a in the
 *     low 16 bits, arriving at b in the high 16, degrees), geometry offset (in ints, -1 without inner
 *     points), name id;</li>
 * <li>geometry.bin: per edge with inner points: count, then lat7, lon7 of each, from a to b;</li>
 * <li>adjoff.bin + adj.bin: for each node the directed edges leaving it, edge * 2 + (0 a→b, 1 b→a);</li>
 * <li>cells.bin + celledges.bin: grid cells of {@link RouteGraph#CELL_DEG} (key, first index) and the
 *     edges touching each cell, for finding the road nearest to a point;</li>
 * <li>border.bin: OSM id (long) and node of the junctions in tiles on the region border, so neighbour
 *     regions can be joined;</li>
 * <li>names.txt: "name\tref" per name id (UTF-8); meta.properties.</li>
 * </ul>
 */
public final class RouteGraphBuilder {

    private final File dir;
    private final File tmp;
    private final DataOutputStream edgesOut;
    /** The road point indices that are a node of the graph: an end of an edge. */
    private final java.util.BitSet towers = new java.util.BitSet();
    /** The cells of each edge's spatial index while the edges are numbered (read back for the index). */
    private final File cellsTmp;
    private final Map<String, Integer> names = new HashMap<>();
    private int edgeCount;
    /** Kilometres of residential streets per town cell: many of them make the cell built-up. */
    private final LongFloatMap streets = new LongFloatMap();
    static final double TOWN_CELL_DEG = 0.005;
    static final float TOWN_STREET_KM = 1.5f;

    /** @param dir where the region's graph goes (replaced when the build completes) */
    public RouteGraphBuilder(File dir, File tmpDir) throws IOException {
        this.dir = dir;
        this.tmp = new File(tmpDir, "graph-edges.bin");
        this.cellsTmp = new File(tmpDir, "graph-cells.bin");
        tmpDir.mkdirs();
        edgesOut = new DataOutputStream(new PbfImporter.PlainBufferedOut(new FileOutputStream(tmp), 1 << 16));
        names.put("\t", 0);
    }

    // ------------------------------------------------------------------ way attributes

    /** Road class index in {@link RouteGraph#CLASSES}, or -1 for a highway type not routed on. */
    static int roadClass(String highway) {
        for (int i = 0; i < RouteGraph.CLASSES.length; i++) if (RouteGraph.CLASSES[i].equals(highway)) return i;
        return -1;
    }

    /**
     * The attribute bits of a way that do not depend on its geometry: surface, toll, speed limit,
     * built-up area and access, see {@link RouteGraph}. Tags that are missing are passed as "".
     */
    static int attributes(String surface, String tracktype, String smoothness, String maxspeed,
                          String access, String motorVehicle, String motorcycle, String toll) {
        return attributes(surface, tracktype, smoothness, maxspeed, access, motorVehicle, motorcycle, toll, "", "", "");
    }

    /**
     * As above, with the hints of a built-up area besides the speed limit: a sidewalk, or street lights
     * on a road that is not a motorway or trunk road.
     */
    static int attributes(String surface, String tracktype, String smoothness, String maxspeed,
                          String access, String motorVehicle, String motorcycle, String toll,
                          String sidewalk, String lit, String highway) {
        int s = surface(surface, tracktype, smoothness);
        int flags = s << RouteGraph.F_SURFACE_SHIFT;
        if (toll.equals("yes")) flags |= RouteGraph.F_TOLL;
        String ms = maxspeed.toLowerCase(java.util.Locale.ROOT);
        int kmh;
        boolean urban = false;
        if (ms.endsWith(":urban")) {
            kmh = 50;
            urban = true;
        } else if (ms.endsWith(":rural")) {
            kmh = 90;
        } else if (ms.endsWith(":motorway")) {
            kmh = 130;
        } else if (ms.endsWith(":living_street")) {
            kmh = 10;
            urban = true;
        } else {
            kmh = PbfImporter.maxspeedKmh(maxspeed);
            if (ms.contains("mph")) kmh = (int) Math.round(kmh * 1.609);
            urban = kmh > 0 && kmh <= 50;
        }
        flags |= Math.min(31, Math.max(0, Math.round(kmh / 5f))) << RouteGraph.F_MAXSPEED_SHIFT;
        switch (sidewalk) {
            case "both": case "left": case "right": case "yes": case "separate":
                urban = true;
                break;
            default:
                break;
        }
        if (lit.equals("yes") && !highway.startsWith("motorway") && !highway.startsWith("trunk")) urban = true;
        if (urban) flags |= RouteGraph.F_URBAN;
        // the most specific tag wins: motorcycle over motor_vehicle over access
        String a = !motorcycle.isEmpty() ? motorcycle : !motorVehicle.isEmpty() ? motorVehicle : access;
        flags |= access(a) << RouteGraph.F_ACCESS_SHIFT;
        return flags;
    }

    /** 0 paved, 1 rough (cobbles, paving stones), 2 unpaved, 3 bad. Unknown counts as paved. */
    static int surface(String surface, String tracktype, String smoothness) {
        int s;
        switch (surface) {
            case "cobblestone": case "sett": case "unhewn_cobblestone": case "cobblestone:flattened":
            case "paving_stones": case "concrete:lanes": case "concrete:plates": case "metal": case "wood":
            case "grass_paver":
                s = 1;
                break;
            case "unpaved": case "compacted": case "fine_gravel": case "gravel": case "pebblestone": case "dirt":
            case "earth": case "ground": case "grass": case "rock": case "stone": case "woodchips": case "salt":
            case "snow": case "ice":
                s = 2;
                break;
            case "mud": case "sand":
                s = 3;
                break;
            default:
                s = 0;
        }
        if (surface.isEmpty()) {
            if (tracktype.equals("grade2") || tracktype.equals("grade3")) s = 2;
            else if (tracktype.equals("grade4") || tracktype.equals("grade5")) s = 3;
        }
        switch (smoothness) {
            case "very_bad": case "horrible": case "very_horrible": case "impassable":
                s = 3;
                break;
            case "bad":
                s = Math.max(s, 1);
                break;
            default:
                break;
        }
        return s;
    }

    /** 0 open, 1 destination only, 2 closed (private, no, agricultural ...). */
    static int access(String v) {
        switch (v) {
            case "no": case "private": case "agricultural": case "forestry": case "delivery": case "emergency":
            case "military": case "restricted": case "bus": case "psv":
                return 2;
            case "destination": case "customers":
                return 1;
            default:
                return 0;
        }
    }

    /** 0 both ways, 1 only in node order, 2 only against node order. */
    static int oneway(String oneway, String highway, String junction) {
        switch (oneway) {
            case "yes": case "true": case "1": return 1;
            case "-1": case "reverse": return 2;
            case "no": case "false": case "0": return 0;
            default:
                return highway.equals("motorway") || junction.equals("roundabout") || junction.equals("circular") ? 1 : 0;
        }
    }

    // ------------------------------------------------------------------ edges

    /**
     * Adds a way: points {@code 0..n-1} with their OSM ids, their road point indices (one number per
     * node, in the order of the OSM ids, see {@link PbfImporter}), coordinates (1e-7 degrees) and whether
     * another road uses the point too (a junction). Points the extract does not hold are already left
     * out by the caller; {@code gapBefore[i]} marks a point that follows such a hole, where the way is
     * cut instead of joining the two sides with a straight line.
     */
    void addWay(String highway, String name, String ref, String oneway, String junction, int attributes,
                long[] ids, int[] points, int[] lat7, int[] lon7, boolean[] junctionAt, boolean[] gapBefore, int n)
            throws IOException {
        int cls = roadClass(highway);
        if (cls < 0 || n < 2) return;
        int start = 0;
        for (int i = 1; i <= n; i++) {
            if (i == n || gapBefore[i]) {
                if (i - start >= 2) addPiece(cls, name, ref, oneway, junction, highway, attributes,
                        ids, points, lat7, lon7, junctionAt, start, i - 1);
                start = i;
            }
        }
    }

    private void addPiece(int cls, String name, String ref, String oneway, String junction, String highway,
                          int attributes, long[] ids, int[] points, int[] lat7, int[] lon7, boolean[] junctionAt,
                          int from, int to) throws IOException {
        int n = to - from + 1;
        double lat0 = lat7[from] / 1e7, lon0 = lon7[from] / 1e7;
        double ky = 111_132.0, kx = 111_320.0 * Math.cos(Math.toRadians(lat0));
        double[] x = new double[n], y = new double[n];
        for (int i = 0; i < n; i++) {
            x[i] = (lon7[from + i] / 1e7 - lon0) * kx;
            y[i] = (lat7[from + i] / 1e7 - lat0) * ky;
        }
        boolean rb = junction.equals("roundabout") || junction.equals("circular");
        int base = cls | oneway(oneway, highway, junction) << RouteGraph.F_ONEWAY_SHIFT
                | (rb ? RouteGraph.F_ROUNDABOUT : 0) | attributes;
        int nameId = nameId(name, ref);
        // positions of the junctions along the way: many close together mean a village or town
        double[] along = new double[n];
        for (int i = 1; i < n; i++) along[i] = along[i - 1] + Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]);
        PbfImporter.LongList junctionPos = new PbfImporter.LongList(8);
        for (int i = 0; i < n; i++) if (junctionAt[from + i]) junctionPos.add(Math.round(along[i]));
        if (cls == RouteGraph.C_RESIDENTIAL || cls == RouteGraph.C_LIVING_STREET) {
            for (int i = 1; i < n; i++) {
                long c = townCell((lat7[from + i - 1] + lat7[from + i]) / 2.0, (lon7[from + i - 1] + lon7[from + i]) / 2.0);
                streets.add(c, (float) ((along[i] - along[i - 1]) / 1000));
            }
        }
        int s = 0;
        for (int i = 1; i < n; i++) {
            boolean tower = i == n - 1 || junctionAt[from + i];
            if (!tower) continue;
            double len = along[i] - along[s];
            int flags = base; // the curviness level is added once the whole graph is there, see applyCurviness
            if (!rb && !motorway(cls) && junctionsNear(junctionPos, (along[s] + along[i]) / 2) >= TOWN_JUNCTIONS) {
                flags |= RouteGraph.F_URBAN;
            }
            int hStart = (int) Math.round(RoadNetwork.bearing(x[s], y[s], x[s + 1], y[s + 1])) % 360;
            int hEnd = (int) Math.round(RoadNetwork.bearing(x[i - 1], y[i - 1], x[i], y[i])) % 360;
            edgesOut.writeLong(ids[from + s]);
            edgesOut.writeLong(ids[from + i]);
            edgesOut.writeInt(points[from + s]);
            edgesOut.writeInt(points[from + i]);
            edgesOut.writeInt(lat7[from + s]);
            edgesOut.writeInt(lon7[from + s]);
            edgesOut.writeInt(lat7[from + i]);
            edgesOut.writeInt(lon7[from + i]);
            edgesOut.writeInt((int) Math.max(1, Math.round(len * 10)));
            edgesOut.writeInt(flags);
            edgesOut.writeInt(hStart | hEnd << 16);
            edgesOut.writeInt(nameId);
            edgesOut.writeInt(i - s - 1);
            for (int k = s + 1; k < i; k++) {
                edgesOut.writeInt(lat7[from + k]);
                edgesOut.writeInt(lon7[from + k]);
            }
            towers.set(points[from + s]);
            towers.set(points[from + i]);
            edgeCount++;
            s = i;
        }
    }

    /** Junctions within {@link #TOWN_WINDOW_M} of a point of the way mark a built-up area from this many on. */
    static final int TOWN_JUNCTIONS = 5;
    /** Junctions of three or more roads in one town cell that make it built-up. */
    static final int TOWN_CELL_JUNCTIONS = 6;
    static final double TOWN_WINDOW_M = 300;

    private static boolean motorway(int cls) {
        return cls == RouteGraph.C_MOTORWAY || cls == RouteGraph.C_MOTORWAY_LINK;
    }

    static long townCell(double lat7, double lon7) {
        long cy = (long) Math.floor(lat7 / 1e7 / TOWN_CELL_DEG), cx = (long) Math.floor(lon7 / 1e7 / TOWN_CELL_DEG);
        return cy << 32 | (cx & 0xffffffffL);
    }

    /** Open addressing map from long keys to summed floats (the street lengths per town cell). */
    static final class LongFloatMap {
        long[] keys = new long[1 << 12];
        float[] vals = new float[1 << 12];
        boolean[] used = new boolean[1 << 12];
        int size;

        private int index(long k) {
            long h = k * 0x9E3779B97F4A7C15L;
            return (int) (h ^ (h >>> 29)) & (keys.length - 1);
        }

        void add(long k, float v) {
            int i = index(k);
            while (used[i] && keys[i] != k) i = (i + 1) & (keys.length - 1);
            if (!used[i]) {
                used[i] = true;
                keys[i] = k;
                if (++size * 2 > keys.length) {
                    grow();
                    add(k, v);
                    return;
                }
            }
            vals[i] += v;
        }

        float get(long k) {
            int i = index(k);
            while (used[i]) {
                if (keys[i] == k) return vals[i];
                i = (i + 1) & (keys.length - 1);
            }
            return 0;
        }

        private void grow() {
            long[] ok = keys;
            float[] ov = vals;
            boolean[] ou = used;
            keys = new long[ok.length * 2];
            vals = new float[ok.length * 2];
            used = new boolean[ok.length * 2];
            for (int i = 0; i < ok.length; i++) {
                if (!ou[i]) continue;
                int j = index(ok[i]);
                while (used[j]) j = (j + 1) & (keys.length - 1);
                used[j] = true;
                keys[j] = ok[i];
                vals[j] = ov[i];
            }
        }
    }

    private static int junctionsNear(PbfImporter.LongList pos, double at) {
        int c = 0;
        for (int i = 0; i < pos.size; i++) if (Math.abs(pos.a[i] - at) <= TOWN_WINDOW_M) c++;
        return c;
    }

    private int nameId(String name, String ref) {
        String key = name + "\t" + ref;
        Integer id = names.get(key);
        if (id == null) {
            id = names.size();
            names.put(key, id);
        }
        return id;
    }

    // ------------------------------------------------------------------ finish

    /** Something that tells whether a road tile lies completely inside the region (see {@link PbfImporter.Polygon}). */
    public interface Border {
        boolean containsTile(int ty, int tx);
    }

    /**
     * Numbers the junctions, writes the region's files and replaces the previous graph in {@code dir}.
     * A node's number is the count of nodes with a smaller road point index, so the nodes come in the
     * order of their OSM ids. The large tables are written through memory-mapped files, not the heap.
     *
     * @return {nodes, edges}
     */
    public int[] finish(Border border, PbfImporter.Progress progress) throws Exception {
        edgesOut.close();
        File out = new File(dir.getPath() + ".new");
        deleteTree(out);
        out.mkdirs();
        try {
            progress.status(Lang.t(R.string.offline_step_graph_junctions));
            // node number of a road point: the junction bits before it
            long[] words = towers.toLongArray();
            int[] rankBase = new int[words.length + 1];
            for (int w = 0; w < words.length; w++) rankBase[w + 1] = rankBase[w] + Long.bitCount(words[w]);
            int nodes = rankBase[words.length];
            MappedInts nodeXY = new MappedInts(new File(out, "nodes.bin"), 2L * nodes);
            java.util.BitSet seen = new java.util.BitSet(nodes);
            List<long[]> borderNodes = new ArrayList<>(); // {OSM id, node} of the junctions in border tiles
            Map<Long, Boolean> inside = new HashMap<>();
            IntIntMap cellCount = new IntIntMap();

            progress.status(Lang.t(R.string.offline_step_graph_roads, 0));
            int geoInts = 0;
            long cellPairs = 0;
            int[] cellBuf = new int[64];
            try (DataInputStream in = new DataInputStream(new PbfImporter.PlainBufferedIn(new FileInputStream(tmp), 1 << 16));
                 DataOutputStream edges = le(new File(out, "edges.bin"));
                 DataOutputStream geo = le(new File(out, "geometry.bin"));
                 DataOutputStream cellsOut = new DataOutputStream(new PbfImporter.PlainBufferedOut(new FileOutputStream(cellsTmp), 1 << 16))) {
                for (int e = 0; e < edgeCount; e++) {
                    if (e % 200_000 == 0) {
                        if (progress.cancelled()) throw new PbfImporter.CancelledException();
                        progress.status(Lang.t(R.string.offline_step_graph_roads, (long) e * 100 / Math.max(1, edgeCount)));
                    }
                    long osmA = in.readLong(), osmB = in.readLong();
                    int a = rank(words, rankBase, in.readInt());
                    int b = rank(words, rankBase, in.readInt());
                    int la = in.readInt(), oa = in.readInt(), lb = in.readInt(), ob = in.readInt();
                    node(nodeXY, seen, border, inside, borderNodes, a, osmA, la, oa);
                    node(nodeXY, seen, border, inside, borderNodes, b, osmB, lb, ob);
                    int len = in.readInt(), flags = in.readInt(), bearings = in.readInt(), name = in.readInt();
                    int inner = in.readInt();
                    int[] gl = new int[inner], go = new int[inner];
                    for (int k = 0; k < inner; k++) {
                        gl[k] = in.readInt();
                        go[k] = in.readInt();
                    }
                    double midLat = inner > 0 ? gl[inner / 2] : (la + (double) lb) / 2;
                    double midLon = inner > 0 ? go[inner / 2] : (oa + (double) ob) / 2;
                    if (!motorway(flags & RouteGraph.F_CLASS) && streets.get(townCell(midLat, midLon)) >= TOWN_STREET_KM) {
                        flags |= RouteGraph.F_URBAN;
                    }
                    writeInts(edges, a, b, len, flags, bearings, inner == 0 ? -1 : geoInts, name);
                    if (inner > 0) {
                        writeInts(geo, inner);
                        for (int k = 0; k < inner; k++) writeInts(geo, gl[k], go[k]);
                        geoInts += 1 + 2 * inner;
                    }
                    cellBuf = edgeCells(cellBuf, la, oa, gl, go, lb, ob);
                    int nc = cellBuf[0];
                    cellsOut.writeInt(nc);
                    for (int k = 1; k <= nc; k++) {
                        cellsOut.writeInt(cellBuf[k]);
                        cellCount.add(cellBuf[k], 1);
                    }
                    cellPairs += nc;
                }
            }
            tmp.delete();
            nodeXY.done();

            progress.status(Lang.t(R.string.offline_step_graph_border));
            borderNodes.sort((x, y) -> Long.compare(x[1], y[1]));
            try (DataOutputStream bo = le(new File(out, "border.bin"))) {
                for (long[] bn : borderNodes) {
                    bo.writeLong(Long.reverseBytes(bn[0]));
                    writeInts(bo, (int) bn[1]);
                }
            }
            borderNodes = null;
            seen = null;

            progress.status(Lang.t(R.string.offline_step_graph_connections));
            // adjacency by counting: degrees, their running sum, then each node's edges in edge order
            MappedInts edgeFile = MappedInts.read(new File(out, "edges.bin"));
            MappedInts off = new MappedInts(new File(out, "adjoff.bin"), nodes + 1L);
            for (int e = 0; e < edgeCount; e++) {
                int a = edgeFile.get((long) e * RouteGraph.EDGE_INTS), b = edgeFile.get((long) e * RouteGraph.EDGE_INTS + 1);
                off.put(a + 1L, off.get(a + 1L) + 1);
                off.put(b + 1L, off.get(b + 1L) + 1);
            }
            for (long i = 0; i < nodes; i++) off.put(i + 1, off.get(i + 1) + off.get(i));
            MappedInts adj = new MappedInts(new File(out, "adj.bin"), 2L * edgeCount);
            for (int e = 0; e < edgeCount; e++) {
                int a = edgeFile.get((long) e * RouteGraph.EDGE_INTS), b = edgeFile.get((long) e * RouteGraph.EDGE_INTS + 1);
                int pa = off.get(a);
                off.put(a, pa + 1);
                adj.put(pa, e * 2);
                int pb = off.get(b);
                off.put(b, pb + 1);
                adj.put(pb, e * 2 + 1);
            }
            // each start has moved to the next node's start: back by one
            for (long i = nodes; i > 0; i--) off.put(i, off.get(i - 1));
            off.put(0, 0);
            off.done();
            adj.done();
            edgeFile = null;

            progress.status(Lang.t(R.string.offline_step_graph_index));
            // the cells in ascending order, each with the index of its first edge in celledges.bin
            int[] keys = cellCount.keys();
            Arrays.sort(keys);
            int cellCount2 = keys.length;
            if (cellPairs > Integer.MAX_VALUE) throw new IOException("routing index too large");
            try (DataOutputStream c = le(new File(out, "cells.bin"))) {
                int first = 0;
                for (int key : keys) {
                    writeInts(c, key, first);
                    int n = cellCount.get(key);
                    cellCount.put(key, first); // from here on: where the cell's next edge goes
                    first += n;
                }
                writeInts(c, Integer.MAX_VALUE, first); // end marker: the last cell's list ends here
            }
            MappedInts ce = new MappedInts(new File(out, "celledges.bin"), cellPairs);
            try (DataInputStream in = new DataInputStream(new PbfImporter.PlainBufferedIn(new FileInputStream(cellsTmp), 1 << 16))) {
                for (int e = 0; e < edgeCount; e++) {
                    int nc = in.readInt();
                    for (int k = 0; k < nc; k++) {
                        int key = in.readInt();
                        int at = cellCount.get(key);
                        cellCount.put(key, at + 1);
                        ce.put(at, e);
                    }
                }
            }
            ce.done();
            cellsTmp.delete();
            cellCount = null;

            String[] byId = new String[names.size()];
            for (Map.Entry<String, Integer> e : names.entrySet()) byId[e.getValue()] = e.getKey();
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(new File(out, "names.txt")), StandardCharsets.UTF_8))) {
                for (String s : byId) {
                    w.write(s.replace('\n', ' '));
                    w.write('\n');
                }
            }

            Properties meta = new Properties();
            meta.setProperty("version", String.valueOf(RouteGraph.FORMAT));
            meta.setProperty("nodes", String.valueOf(nodes));
            meta.setProperty("edges", String.valueOf(edgeCount));
            meta.setProperty("cells", String.valueOf(cellCount2));
            meta.setProperty("built", String.valueOf(System.currentTimeMillis()));
            try (FileOutputStream f = new FileOutputStream(new File(out, "meta.properties"))) {
                meta.store(f, "KawaNav routing graph");
            }

            deleteTree(dir);
            dir.getParentFile().mkdirs();
            if (!out.renameTo(dir)) throw new IOException("cannot store the routing graph in " + dir);
            applyCurviness(dir, progress);
            return new int[]{nodes, edgeCount};
        } finally {
            tmp.delete();
            cellsTmp.delete();
            deleteTree(out);
        }
    }

    /** Node number of a road point that is a node: the nodes before it. */
    private static int rank(long[] words, int[] rankBase, int point) {
        int w = point >>> 6;
        return rankBase[w] + Long.bitCount(words[w] & ((1L << (point & 63)) - 1));
    }

    /** A node's coordinates into nodes.bin and, the first time, whether it lies in a border tile. */
    private static void node(MappedInts nodeXY, java.util.BitSet seen, Border border, Map<Long, Boolean> inside,
                             List<long[]> borderNodes, int node, long osm, int lat7, int lon7) {
        if (seen.get(node)) return;
        seen.set(node);
        nodeXY.put(2L * node, lat7);
        nodeXY.put(2L * node + 1, lon7);
        int ty = (int) Math.floor(lat7 / 1e7 / RoadStore.TILE_DEG);
        int tx = (int) Math.floor(lon7 / 1e7 / RoadStore.TILE_DEG);
        long key = ((long) ty << 32) | (tx & 0xffffffffL);
        Boolean in = inside.get(key);
        if (in == null) {
            in = border.containsTile(ty, tx);
            inside.put(key, in);
        }
        if (!in) borderNodes.add(new long[]{osm, node});
    }

    /**
     * Little-endian ints in a memory-mapped file, outside the Java heap: Android maps it into the
     * process and writes the pages back itself. One mapping holds up to 2 GB (512 million ints).
     */
    static final class MappedInts {
        private final java.nio.MappedByteBuffer buf;
        private final java.nio.IntBuffer ints;

        /** A new file of {@code count} ints, all 0. */
        MappedInts(File f, long count) throws IOException {
            if (count * 4 > Integer.MAX_VALUE) throw new IOException("routing table too large: " + f.getName());
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw"); FileChannel ch = raf.getChannel()) {
                raf.setLength(count * 4);
                buf = ch.map(FileChannel.MapMode.READ_WRITE, 0, count * 4);
            }
            buf.order(ByteOrder.LITTLE_ENDIAN);
            ints = buf.asIntBuffer();
        }

        private MappedInts(java.nio.MappedByteBuffer buf) {
            this.buf = buf;
            buf.order(ByteOrder.LITTLE_ENDIAN);
            ints = buf.asIntBuffer();
        }

        /** An existing file, to read. */
        static MappedInts read(File f) throws IOException {
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r"); FileChannel ch = raf.getChannel()) {
                return new MappedInts(ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()));
            }
        }

        int get(long i) {
            return ints.get((int) i);
        }

        void put(long i, int v) {
            ints.put((int) i, v);
        }

        /** Writes the pages to the file. */
        void done() {
            buf.force();
        }
    }

    /** Open addressing map from int keys to int values (edges per index cell). */
    static final class IntIntMap {
        private int[] keys = new int[1 << 12], vals = new int[1 << 12];
        private boolean[] used = new boolean[1 << 12];
        private int size;

        private int index(int k) {
            int h = k * 0x9E3779B9;
            return (h ^ (h >>> 16)) & (keys.length - 1);
        }

        private int slot(int k) {
            int i = index(k);
            while (used[i] && keys[i] != k) i = (i + 1) & (keys.length - 1);
            return i;
        }

        void add(int k, int v) {
            int i = slot(k);
            if (!used[i]) {
                if ((size + 1) * 2 > keys.length) {
                    grow();
                    i = slot(k);
                }
                used[i] = true;
                keys[i] = k;
                size++;
            }
            vals[i] += v;
        }

        int get(int k) {
            int i = slot(k);
            return used[i] ? vals[i] : 0;
        }

        void put(int k, int v) {
            int i = slot(k);
            if (!used[i]) {
                add(k, v);
                return;
            }
            vals[i] = v;
        }

        int[] keys() {
            int[] r = new int[size];
            int n = 0;
            for (int i = 0; i < keys.length; i++) if (used[i]) r[n++] = keys[i];
            return r;
        }

        private void grow() {
            int[] ok = keys, ov = vals;
            boolean[] ou = used;
            keys = new int[ok.length * 2];
            vals = new int[ok.length * 2];
            used = new boolean[ok.length * 2];
            for (int i = 0; i < ok.length; i++) {
                if (!ou[i]) continue;
                int j = slot(ok[i]);
                used[j] = true;
                keys[j] = ok[i];
                vals[j] = ov[i];
            }
        }
    }

    // ------------------------------------------------------------------ curviness

    /** How far the window reaches beyond an edge along the road it belongs to (each side). */
    static final double CURVY_REACH_M = Curviness.WINDOW_M / 2;

    /**
     * Sets every edge's curviness level in the stored graph. An edge is measured together with up to
     * {@link #CURVY_REACH_M} of the road on either side: OSM cuts roads into many ways (at bridges, at
     * every change of a tag), and a short piece on its own would say little.
     */
    static void applyCurviness(File dir, PbfImporter.Progress progress) throws Exception {
        RouteGraph g = RouteGraph.open(java.util.Collections.singletonList(dir));
        int n = g.edgeCount();
        int[] out = new int[g.degreeBound()];
        // junctions per town cell: many close together are a village or a town
        LongFloatMap junctions = new LongFloatMap();
        for (int v = 0; v < g.nodeCount(); v++) {
            if (g.out(v, out) >= 3) junctions.add(townCell(g.lat7(v), g.lon7(v)), 1);
        }
        byte[] level = new byte[n];
        // every edge on its own, so threads share the work: they take blocks of edges in turn and only
        // read the graph (its files are mapped, read with absolute positions) and the junction counts
        int block = 4096;
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        int threads = PbfImporter.maxThreads;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> work = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                work.add(pool.submit(() -> {
                    int[] adj = new int[g.degreeBound()];
                    while (!stop.get()) {
                        int from = next.getAndAdd(block);
                        if (from >= n) break;
                        int to = Math.min(n, from + block);
                        for (int e = from; e < to; e++) {
                            level[e] = (byte) Curviness.level(degreesPerKm(g, e, adj));
                            int[] p = g.points(e);
                            int mid = (p.length / 4) * 2;
                            if (!motorway(RouteGraph.roadClass(g.flags(e)))
                                    && junctions.get(townCell(p[mid], p[mid + 1])) >= TOWN_CELL_JUNCTIONS) {
                                level[e] |= 4; // built-up
                            }
                        }
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : work) {
                while (true) {
                    try {
                        f.get(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                        break;
                    } catch (java.util.concurrent.TimeoutException waiting) {
                        if (progress.cancelled()) {
                            stop.set(true);
                            throw new PbfImporter.CancelledException();
                        }
                        progress.status(Lang.t(R.string.offline_step_graph_curves,
                                (long) Math.min(n, next.get()) * 100 / Math.max(1, n)));
                    } catch (java.util.concurrent.ExecutionException failed) {
                        stop.set(true);
                        Throwable c = failed.getCause();
                        if (c instanceof Exception) throw (Exception) c;
                        throw new RuntimeException(c);
                    }
                }
            }
        } finally {
            stop.set(true);
            pool.shutdown();
            pool.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES);
        }
        // rewrite the flags in place, a block at a time
        File f = new File(dir, "edges.bin");
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw"); FileChannel ch = raf.getChannel()) {
            int perBlock = 1 << 14;
            ByteBuffer b = ByteBuffer.allocate(perBlock * RouteGraph.EDGE_INTS * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int first = 0; first < n; first += perBlock) {
                int count = Math.min(perBlock, n - first);
                long pos = (long) first * RouteGraph.EDGE_INTS * 4;
                b.clear();
                b.limit(count * RouteGraph.EDGE_INTS * 4);
                while (b.hasRemaining()) if (ch.read(b, pos + b.position()) < 0) throw new IOException("short edges file");
                for (int i = 0; i < count; i++) {
                    int at = (i * RouteGraph.EDGE_INTS + 3) * 4;
                    int flags = b.getInt(at) & ~(3 << RouteGraph.F_CURVY_SHIFT);
                    int lv = level[first + i];
                    flags |= (lv & 3) << RouteGraph.F_CURVY_SHIFT;
                    if ((lv & 4) != 0) flags |= RouteGraph.F_URBAN;
                    b.putInt(at, flags);
                }
                b.flip();
                while (b.hasRemaining()) ch.write(b, pos + b.position());
            }
        }
    }

    /** Degrees per km of the edge, measured over it and the road continuing on both sides. */
    static double degreesPerKm(RouteGraph g, int edge, int[] out) {
        int[] own = g.points(edge);
        List<int[]> ahead = continuation(g, edge * 2, out);
        List<int[]> behind = continuation(g, edge * 2 + 1, out);
        // behind (reversed, so it leads into a), the edge, ahead
        PbfImporter.LongList pts = new PbfImporter.LongList(own.length + 64);
        for (int k = behind.size() - 1; k >= 0; k--) {
            int[] p = behind.get(k);
            for (int i = p.length - 2; i >= 2; i -= 2) pts.add((long) p[i] << 32 | (p[i + 1] & 0xffffffffL));
        }
        int startIdx = pts.size;
        for (int i = 0; i < own.length; i += 2) pts.add((long) own[i] << 32 | (own[i + 1] & 0xffffffffL));
        int endIdx = pts.size - 1;
        for (int[] p : ahead) for (int i = 2; i < p.length; i += 2) pts.add((long) p[i] << 32 | (p[i + 1] & 0xffffffffL));

        int m = pts.size;
        double lat0 = (int) (pts.a[startIdx] >> 32) / 1e7;
        double lon0 = (int) pts.a[startIdx] / 1e7;
        double ky = 111_132.0, kx = 111_320.0 * Math.cos(Math.toRadians(lat0));
        double[] x = new double[m], y = new double[m];
        for (int i = 0; i < m; i++) {
            y[i] = ((int) (pts.a[i] >> 32) / 1e7 - lat0) * ky;
            x[i] = ((int) pts.a[i] / 1e7 - lon0) * kx;
        }
        double[] perVertex = Curviness.atVertices(x, y);
        return Curviness.between(perVertex, x, y, startIdx, endIdx);
    }

    /**
     * The road beyond the end of the state, up to {@link #CURVY_REACH_M}: the edges carrying the same
     * name or ref (the straightest of them), or the only way on. Each as its points in driving direction.
     */
    private static List<int[]> continuation(RouteGraph g, int state, int[] out) {
        List<int[]> l = new ArrayList<>();
        int s = state;
        int startEdge = RouteGraph.edgeOf(state);
        double reach = 0;
        for (int guard = 0; guard < 40 && reach < CURVY_REACH_M; guard++) {
            int e = RouteGraph.edgeOf(s);
            String name = g.name(e), ref = g.ref(e);
            boolean rb = RouteGraph.roundabout(g.flags(e));
            int k = g.out(g.to(s), out);
            int next = -1, others = 0;
            double bestTurn = Double.MAX_VALUE;
            int inBearing = g.endBearing(s);
            for (int i = 0; i < k; i++) {
                int x = out[i];
                int xe = RouteGraph.edgeOf(x);
                if (xe == e) continue;
                others++;
                if (RouteGraph.roundabout(g.flags(xe)) != rb) continue;
                boolean same = (!name.isEmpty() && name.equals(g.name(xe))) || (!ref.isEmpty() && ref.equals(g.ref(xe)));
                if (!same) continue;
                double turn = Math.abs(RoadNetwork.angleDiff(inBearing, g.startBearing(x)));
                if (turn < bestTurn) {
                    bestTurn = turn;
                    next = x;
                }
            }
            if (next < 0 && others == 1) {
                for (int i = 0; i < k; i++) {
                    if (RouteGraph.edgeOf(out[i]) != e && RouteGraph.roundabout(g.flags(RouteGraph.edgeOf(out[i]))) == rb) next = out[i];
                }
            }
            if (next < 0 || RouteGraph.edgeOf(next) == startEdge) break;
            l.add(g.points(RouteGraph.edgeOf(next), RouteGraph.reversed(next)));
            reach += g.length(RouteGraph.edgeOf(next));
            s = next;
        }
        return l;
    }

    /**
     * Grid cells the edge touches, ascending without repeats, into {@code buf} (count at 0, the cells
     * from 1; a bigger array is returned when it does not fit). Long segments are sampled so no cell in
     * between is missed.
     */
    static int[] edgeCells(int[] buf, int la, int lo, int[] gl, int[] go, int lb, int ob) {
        int pla = la, plo = lo;
        int n = 0, last = 0;
        boolean any = false;
        int pts = gl.length + 1;
        for (int k = 0; k < pts; k++) {
            int qla = k < gl.length ? gl[k] : lb, qlo = k < gl.length ? go[k] : ob;
            double dLat = Math.abs(qla - pla) / 1e7, dLon = Math.abs(qlo - plo) / 1e7;
            int steps = (int) Math.ceil(Math.max(dLat, dLon) / (RouteGraph.CELL_DEG / 2)) + 1;
            for (int s = 0; s <= steps; s++) {
                double t = (double) s / steps;
                int cell = RouteGraph.cell(pla + (qla - pla) * t, plo + (qlo - plo) * t);
                if (any && cell == last) continue;
                if (n + 1 >= buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
                buf[++n] = cell;
                last = cell;
                any = true;
            }
            pla = qla;
            plo = qlo;
        }
        Arrays.sort(buf, 1, n + 1);
        int m = 0;
        for (int i = 1; i <= n; i++) if (m == 0 || buf[i] != buf[m]) buf[++m] = buf[i];
        buf[0] = m;
        return buf;
    }

    /** A little-endian int stream (what {@link RouteGraph} maps). */
    private static DataOutputStream le(File f) throws IOException {
        return new DataOutputStream(new PbfImporter.PlainBufferedOut(new FileOutputStream(f), 1 << 16));
    }

    private static void writeInts(DataOutputStream o, int... v) throws IOException {
        for (int x : v) o.writeInt(Integer.reverseBytes(x));
    }

    private static void writeIntFile(File f, int[] a, int n) throws IOException {
        try (FileChannel ch = new FileOutputStream(f).getChannel()) {
            ByteBuffer b = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) {
                if (b.remaining() < 4) {
                    b.flip();
                    while (b.hasRemaining()) ch.write(b);
                    b.clear();
                }
                b.putInt(a[i]);
            }
            b.flip();
            while (b.hasRemaining()) ch.write(b);
        }
    }

    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    /** Stops a build that will not be finished (the import failed or was cancelled). */
    public void abandon() {
        try {
            edgesOut.close();
        } catch (IOException ignored) {
            // nothing to keep
        }
        tmp.delete();
        cellsTmp.delete();
    }
}
