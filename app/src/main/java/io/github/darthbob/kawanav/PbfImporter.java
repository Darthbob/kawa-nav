package io.github.darthbob.kawanav;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Turns a Geofabrik extract (OpenStreetMap PBF) into {@link RoadStore} tiles, on the phone.
 * Plain Java without Android classes, so it can be tested on a PC (tools/pbftest).
 *
 * Memory stays small (a country fits) by working through temporary files:
 * 1. ways: roads (same highway types as the live download) go to a temporary file;
 * 2. nodes: coordinates of the road points, in rounds of at most {@link #roundRefs} node ids
 *    (one round for a state, several for a country; sized to the heap), stored in a coordinate
 *    file parallel to the road points;
 * 3. each road is written into every tile it touches. Geofabrik files are sorted (nodes, ways,
 * relations), so pass 1 starts at the first way block and pass 2 stops there.
 *
 * Tiles completely inside the region border are complete; tiles on the border only hold the roads
 * of this region and are stored as "partial" (merged with neighbour regions, and replaced by a live
 * download when riding there online).
 */
public final class PbfImporter {

    public interface Progress {
        void status(String s);

        boolean cancelled();
    }

    public static final class CancelledException extends Exception {
        CancelledException() {
            super("cancelled");
        }
    }

    /** The highway kinds that become roads: the one list, shared with the network that reads the tiles. */
    private static final Set<String> HIGHWAYS = RoadNetwork.HIGHWAYS;
    /** Tile rows per temporary bucket file when sorting roads into tiles. */
    private static final int BAND_ROWS = 1;
    /**
     * Road points resolved per round, sized to the heap ({@link #roundRefsFor}): the ids of a round, sorted
     * (the list and its copy without repeats, briefly side by side), then their coordinates, come to
     * about 17 bytes per point at the peak; 32 are budgeted, from half the heap. A 512 MB heap gives the
     * 8 million points of earlier versions (~200 MB), a smaller one more rounds instead of an OutOfMemory,
     * a bigger one fewer rounds and a faster conversion.
     */
    private static final long ROUND_REFS_MIN = 1_000_000, ROUND_REFS_MAX = 32_000_000;
    private static final int ROUND_REF_BYTES = 32;
    static long roundRefs = roundRefsFor(Runtime.getRuntime().maxMemory());

    /** Points per round for a heap of {@code maxMemory} bytes, see {@link #roundRefs}. */
    static long roundRefsFor(long maxMemory) {
        return Math.max(ROUND_REFS_MIN, Math.min(ROUND_REFS_MAX, maxMemory / 2 / ROUND_REF_BYTES));
    }
    private static final int MISSING = Integer.MIN_VALUE;

    private final File pbf;
    private final Polygon region;
    private final RoadStore store;
    private final File tmpDir;
    private final Progress progress;
    private final Inflater inflater = new Inflater();

    private boolean sorted; // the file is sorted by type then id (Geofabrik's are)
    private long[] blobPos; // file offset of each data blob
    private int[] blobLen;
    private int blobCount;

    private long totalRefs;
    private long[] need; // sorted node ids of the current round
    private int[] lat7, lon7; // their coordinates in 1e-7 degrees

    private boolean deleteWhenRead;
    /** Where the region's routing graph goes; null: no graph (desktop tests of the tiles alone). */
    private File routingDir;
    private int[] graphSize = {0, 0};

    /** Speed cameras seen while the nodes are read (each node blob is looked at once, see cameraScanned). */
    private final Map<Long, Hazards.Camera> cameras = new java.util.LinkedHashMap<>();
    private boolean[] cameraScanned; // per blob: its cameras are taken (a blob can be read by two rounds)

    /** Every so many road point ids, kept while the ways are read: the rounds are cut at its quantiles. */
    private final IdSample refSample = new IdSample();
    /** Per blob: the id of its first node, once looked up (sorted files: ascending over the node blobs). */
    private long[] blobFirstId;
    private static final long UNKNOWN = Long.MIN_VALUE;

    /** Delete the PBF file once it is read completely (before the tiles are written). */
    public PbfImporter deleteWhenRead() {
        deleteWhenRead = true;
        return this;
    }

    /** Also build the region's routing graph ({@link RouteGraphBuilder}) into this directory. */
    public PbfImporter routingTo(File dir) {
        routingDir = dir;
        return this;
    }

    /** {nodes, edges} of the routing graph built by the last {@link #run}. */
    public int[] graphSize() {
        return graphSize;
    }

    public PbfImporter(File pbf, Polygon region, RoadStore store, File tmpDir, Progress progress) {
        this.pbf = pbf;
        this.region = region;
        this.store = store;
        this.tmpDir = tmpDir;
        this.progress = progress;
    }

    /** Speed cameras inside the region, for {@link HazardStore}. */
    public java.util.List<Hazards.Camera> cameras() {
        // by id: the order of the file (sorted by id), whichever thread found them
        java.util.List<Hazards.Camera> list = new java.util.ArrayList<>(cameras.values());
        list.sort((a, b) -> Long.compare(a.id, b.id));
        return list;
    }

    /** @return {roads, complete tiles, partial tiles} */
    public int[] run() throws Exception {
        tmpDir.mkdirs();
        File waysFile = new File(tmpDir, "ways.bin");
        RouteGraphBuilder graph = null;
        try {
            sorted = indexBlobs();
            int firstWay = sorted ? firstBlobOf(1) : 0;
            int roads = readWays(firstWay, sorted, waysFile);
            File[] coords = resolve(waysFile, roads, sorted ? firstWay : blobCount);
            if (deleteWhenRead) pbf.delete(); // frees the storage the tiles are about to need
            if (routingDir != null) graph = new RouteGraphBuilder(routingDir, tmpDir);
            int[] res = writeTiles(waysFile, coords, roads, graph);
            if (graph != null) {
                graphSize = graph.finish(region::containsTile, progress);
                graph = null;
            }
            return res;
        } finally {
            if (graph != null) graph.abandon();
            inflater.end();
            File[] fs = tmpDir.listFiles();
            if (fs != null) for (File f : fs) f.delete();
        }
    }

    private void check() throws CancelledException {
        if (progress.cancelled()) throw new CancelledException();
    }

    // ------------------------------------------------------------------ blobs

    /** Lists the data blobs; returns whether the file is sorted by type then id. */
    private boolean indexBlobs() throws IOException {
        List<long[]> list = new ArrayList<>();
        boolean sorted = false;
        try (RandomAccessFile f = new RandomAccessFile(pbf, "r")) {
            long pos = 0, len = f.length();
            while (pos + 4 <= len) {
                f.seek(pos);
                int hl = f.readInt();
                byte[] h = new byte[hl];
                f.readFully(h);
                Pb hp = new Pb(h, 0, hl);
                String type = "";
                int size = 0;
                while (hp.more()) {
                    int k = hp.key();
                    if (k == (1 << 3 | 2)) type = hp.string();
                    else if (k == (3 << 3)) size = (int) hp.varint();
                    else hp.skip(k);
                }
                long data = pos + 4 + hl;
                if (type.equals("OSMHeader")) {
                    sorted = headerSorted(readBlob(f, data, size));
                } else if (type.equals("OSMData")) {
                    list.add(new long[]{data, size});
                }
                pos = data + size;
            }
        }
        blobCount = list.size();
        blobPos = new long[blobCount];
        blobLen = new int[blobCount];
        for (int i = 0; i < blobCount; i++) {
            blobPos[i] = list.get(i)[0];
            blobLen[i] = (int) list.get(i)[1];
        }
        return sorted;
    }

    private static boolean headerSorted(byte[] b) {
        Pb p = new Pb(b, 0, b.length);
        while (p.more()) {
            int k = p.key();
            if ((k >>> 3) == 4 || (k >>> 3) == 5) { // required / optional features
                if (p.string().equals("Sort.Type_then_ID")) return true;
            } else {
                p.skip(k);
            }
        }
        return false;
    }

    private byte[] readBlob(RandomAccessFile f, long pos, int size) throws IOException {
        return readBlob(f, pos, size, inflater);
    }

    /** One blob, unpacked with {@code inflater}: each thread reading blobs has its own. */
    private static byte[] readBlob(RandomAccessFile f, long pos, int size, Inflater inflater) throws IOException {
        byte[] raw = new byte[size];
        f.seek(pos);
        f.readFully(raw);
        Pb p = new Pb(raw, 0, size);
        int rawSize = 0, zs = -1, zl = 0;
        byte[] plain = null;
        while (p.more()) {
            int k = p.key();
            int field = k >>> 3;
            if (field == 1) { // raw
                int l = (int) p.varint();
                plain = Arrays.copyOfRange(raw, p.pos, p.pos + l);
                p.pos += l;
            } else if (field == 2) {
                rawSize = (int) p.varint();
            } else if (field == 3) { // zlib
                zl = (int) p.varint();
                zs = p.pos;
                p.pos += zl;
            } else if (field >= 4 && field <= 7) {
                throw new IOException("unsupported PBF compression (field " + field + ")");
            } else {
                p.skip(k);
            }
        }
        if (plain != null) return plain;
        if (zs < 0) throw new IOException("empty blob");
        byte[] out = new byte[rawSize];
        inflater.reset();
        inflater.setInput(raw, zs, zl);
        try {
            int n = 0;
            while (n < rawSize) {
                int r = inflater.inflate(out, n, rawSize - n);
                if (r == 0 && (inflater.finished() || inflater.needsInput())) break;
                n += r;
            }
        } catch (DataFormatException e) {
            throw new IOException("broken PBF block: " + e.getMessage());
        }
        return out;
    }

    // ------------------------------------------------------------------ primitive blocks

    /** A decoded PrimitiveBlock: string table, coordinate scaling and the group byte ranges. */
    private static final class Block {
        final byte[] b;
        String[] strings = new String[0];
        long granularity = 100, latOffset, lonOffset;
        final List<int[]> groups = new ArrayList<>(); // {start, end}

        Block(byte[] b) {
            this.b = b;
            Pb p = new Pb(b, 0, b.length);
            while (p.more()) {
                int k = p.key();
                int field = k >>> 3;
                if (field == 1) {
                    int l = (int) p.varint();
                    List<String> s = new ArrayList<>();
                    Pb sp = new Pb(b, p.pos, p.pos + l);
                    while (sp.more()) {
                        int sk = sp.key();
                        if ((sk >>> 3) == 1) s.add(sp.string());
                        else sp.skip(sk);
                    }
                    strings = s.toArray(new String[0]);
                    p.pos += l;
                } else if (field == 2) {
                    int l = (int) p.varint();
                    groups.add(new int[]{p.pos, p.pos + l});
                    p.pos += l;
                } else if (field == 17) {
                    granularity = p.varint();
                } else if (field == 19) {
                    latOffset = p.varint();
                } else if (field == 20) {
                    lonOffset = p.varint();
                } else {
                    p.skip(k);
                }
            }
        }

        /** 0 nodes, 1 ways, 2 relations / other, by the first group's content. */
        int kind() {
            for (int[] g : groups) {
                Pb p = new Pb(b, g[0], g[1]);
                if (!p.more()) continue;
                int field = p.key() >>> 3;
                return field <= 2 ? 0 : field == 3 ? 1 : 2;
            }
            return 2;
        }

        /** Degrees * 1e7 from a raw PBF coordinate. */
        int lat7(long raw) {
            return (int) Math.round((latOffset + granularity * raw) / 100.0);
        }

        int lon7(long raw) {
            return (int) Math.round((lonOffset + granularity * raw) / 100.0);
        }
    }

    private Block block(RandomAccessFile f, int i) throws IOException {
        return new Block(readBlob(f, blobPos[i], blobLen[i]));
    }

    private Block block(RandomAccessFile f, int i, Inflater inflater) throws IOException {
        return new Block(readBlob(f, blobPos[i], blobLen[i], inflater));
    }

    /** First blob whose content is at least of the kind (binary search, file sorted by type). */
    private int firstBlobOf(int kind) throws IOException {
        int lo = 0, hi = blobCount;
        try (RandomAccessFile f = new RandomAccessFile(pbf, "r")) {
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (block(f, mid).kind() < kind) lo = mid + 1;
                else hi = mid;
            }
        }
        return lo;
    }

    // ------------------------------------------------------------------ pass 1: ways

    private int readWays(int from, boolean sorted, File out) throws Exception {
        int roads = 0;
        try (RandomAccessFile f = new RandomAccessFile(pbf, "r");
             DataOutputStream w = new DataOutputStream(new PlainBufferedOut(new FileOutputStream(out), 1 << 16))) {
            for (int i = from; i < blobCount; i++) {
                check();
                if (i % 50 == 0) progress.status(Lang.t(R.string.offline_step_roads,
                        (i - from) * 100 / Math.max(1, blobCount - from)));
                Block bl = block(f, i);
                if (sorted && bl.kind() == 2) break; // relations follow: no more ways
                for (int[] g : bl.groups) {
                    Pb p = new Pb(bl.b, g[0], g[1]);
                    while (p.more()) {
                        int k = p.key();
                        if ((k >>> 3) == 3) {
                            int l = (int) p.varint();
                            int n = way(bl, p.pos, p.pos + l, w, refSample);
                            if (n > 0) {
                                roads++;
                                totalRefs += n;
                            }
                            p.pos += l;
                        } else {
                            p.skip(k);
                        }
                    }
                }
            }
        }
        return roads;
    }

    /** Writes the way to the temporary file if it is a road; returns its number of points (0: no road). */
    private static int way(Block bl, int start, int end, DataOutputStream w, IdSample sample) throws IOException {
        Pb p = new Pb(bl.b, start, end);
        long id = 0;
        int keysS = -1, keysE = -1, valsS = -1, valsE = -1, refsS = -1, refsE = -1;
        while (p.more()) {
            int k = p.key();
            int field = k >>> 3;
            if (field == 1) {
                id = p.varint();
            } else if (field == 2 || field == 3 || field == 8) {
                int l = (int) p.varint();
                if (field == 2) { keysS = p.pos; keysE = p.pos + l; }
                else if (field == 3) { valsS = p.pos; valsE = p.pos + l; }
                else { refsS = p.pos; refsE = p.pos + l; }
                p.pos += l;
            } else {
                p.skip(k);
            }
        }
        if (keysS < 0 || refsS < 0) return 0;
        String highway = null, name = "", ref = "", oneway = "", junction = "";
        // only for the routing graph, see RouteGraphBuilder.attributes
        String surface = "", tracktype = "", smoothness = "", maxspeed = "", access = "", motorVehicle = "",
                motorcycle = "", toll = "", sidewalk = "", lit = "";
        Pb kp = new Pb(bl.b, keysS, keysE), vp = new Pb(bl.b, valsS, valsE);
        while (kp.more() && vp.more()) {
            String key = bl.strings[(int) kp.varint()];
            String val = bl.strings[(int) vp.varint()];
            switch (key) {
                case "highway": highway = val; break;
                case "name": name = val; break;
                case "ref": ref = val; break;
                case "oneway": oneway = val; break;
                case "junction": junction = val; break;
                case "surface": surface = val; break;
                case "tracktype": tracktype = val; break;
                case "smoothness": smoothness = val; break;
                case "maxspeed": maxspeed = val; break;
                case "access": access = val; break;
                case "motor_vehicle": motorVehicle = val; break;
                case "motorcycle": motorcycle = val; break;
                case "toll": toll = val; break;
                case "sidewalk": case "sidewalk:both": sidewalk = val; break;
                case "sidewalk:left": case "sidewalk:right": if (!val.equals("no")) sidewalk = "yes"; break;
                case "lit": lit = val; break;
                default: break;
            }
        }
        if (highway == null || !HIGHWAYS.contains(highway)) return 0;
        Pb rp = new Pb(bl.b, refsS, refsE);
        LongList nodes = new LongList(16);
        long node = 0;
        while (rp.more()) {
            node += rp.sint();
            nodes.add(node);
        }
        if (nodes.size < 2) return 0;
        w.writeLong(id);
        w.writeUTF(highway);
        w.writeUTF(name);
        w.writeUTF(ref);
        w.writeUTF(oneway);
        w.writeUTF(junction);
        w.writeInt(RouteGraphBuilder.attributes(surface, tracktype, smoothness, maxspeed, access, motorVehicle,
                motorcycle, toll, sidewalk, lit, highway));
        w.writeInt(nodes.size);
        for (int i = 0; i < nodes.size; i++) {
            w.writeLong(nodes.a[i]);
            sample.add(nodes.a[i]);
        }
        return nodes.size;
    }

    /** Way record of the temporary file without its point ids (read separately). */
    private static final class WayHead {
        long id;
        String highway, name, ref, oneway, junction;
        int attributes;
        int n;

        WayHead read(DataInputStream in) throws IOException {
            id = in.readLong();
            highway = in.readUTF();
            name = in.readUTF();
            ref = in.readUTF();
            oneway = in.readUTF();
            junction = in.readUTF();
            attributes = in.readInt();
            n = in.readInt();
            return this;
        }
    }

    private static DataInputStream in(File f) throws IOException {
        return new DataInputStream(new PlainBufferedIn(new FileInputStream(f), 1 << 16));
    }

    private static DataOutputStream out(File f) throws IOException {
        return new DataOutputStream(new PlainBufferedOut(new FileOutputStream(f), 1 << 16));
    }

    /**
     * A buffered input stream without locks. {@link java.io.BufferedInputStream} takes a lock for every
     * byte, and {@link DataInputStream#readInt} reads an int byte by byte: for the billions of numbers of
     * a country this was the biggest cost of the conversion.
     */
    static final class PlainBufferedIn extends java.io.InputStream {
        private final java.io.InputStream in;
        private final byte[] buf;
        private int pos, end;

        PlainBufferedIn(java.io.InputStream in, int size) {
            this.in = in;
            this.buf = new byte[size];
        }

        private boolean fill() throws IOException {
            int n = in.read(buf, 0, buf.length);
            if (n <= 0) return false;
            pos = 0;
            end = n;
            return true;
        }

        @Override
        public int read() throws IOException {
            if (pos == end && !fill()) return -1;
            return buf[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (pos == end) {
                if (len >= buf.length) return in.read(b, off, len);
                if (!fill()) return -1;
            }
            int n = Math.min(len, end - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** A buffered output stream without locks, see {@link PlainBufferedIn}. */
    static final class PlainBufferedOut extends java.io.OutputStream {
        private final java.io.OutputStream out;
        private final byte[] buf;
        private int pos;

        PlainBufferedOut(java.io.OutputStream out, int size) {
            this.out = out;
            this.buf = new byte[size];
        }

        @Override
        public void write(int b) throws IOException {
            if (pos == buf.length) flushBuffer();
            buf[pos++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len >= buf.length) {
                flushBuffer();
                out.write(b, off, len);
                return;
            }
            if (len > buf.length - pos) flushBuffer();
            System.arraycopy(b, off, buf, pos, len);
            pos += len;
        }

        private void flushBuffer() throws IOException {
            if (pos > 0) out.write(buf, 0, pos);
            pos = 0;
        }

        @Override
        public void flush() throws IOException {
            flushBuffer();
            out.flush();
        }

        @Override
        public void close() throws IOException {
            try {
                flushBuffer();
            } finally {
                out.close();
            }
        }
    }

    // ------------------------------------------------------------------ pass 2: coordinates in rounds

    /** Where the rounds are cut, see {@link #roundBounds}: round k takes {@code bounds[k] <= id < bounds[k + 1]}. */
    private long[] bounds;

    /**
     * Fills one coordinate file per round: lat7, lon7, a junction byte and the point index for each road
     * point of the round, in the order the points come in the ways file ({@link #writeTiles} takes each
     * point's values from its round's file). Round k handles the node ids in the k-th range of
     * {@link #roundBounds}, so each round's id list fits in memory.
     *
     * <p>The road points are first split into one id file per round, once: a round then reads and writes
     * only its own points, not the whole ways and coordinate files (for India 15 rounds of 1.3 + 1.5 GB
     * read and 1.5 GB written each). In a sorted file the node blobs come in id order, so a round also
     * only reads the blobs of its own range.
     *
     * <p>The point index numbers the distinct nodes of all roads in the order of their ids (rounds go up
     * by id, and each round's ids are sorted): the routing graph numbers its junctions with it instead
     * of keeping their ids, see {@link RouteGraphBuilder}. A point is a junction when more than one road
     * point refers to its node (two roads meet, or a way passes it twice); the routing graph cuts the
     * ways there.
     */
    private File[] resolve(File waysFile, int roads, int nodeBlobs) throws Exception {
        int rounds = (int) Math.max(1, (totalRefs + roundRefs - 1) / roundRefs);
        bounds = roundBounds(refSample.sorted(), rounds);
        cameraScanned = new boolean[blobCount];
        blobFirstId = new long[blobCount];
        Arrays.fill(blobFirstId, UNKNOWN);

        File[] idFiles = new File[rounds];
        long[] count = new long[rounds];
        DataOutputStream[] split = new DataOutputStream[rounds];
        WayHead h = new WayHead();
        try (DataInputStream w = in(waysFile)) {
            for (int k = 0; k < rounds; k++) {
                idFiles[k] = new File(tmpDir, "ids" + k + ".bin");
                split[k] = out(idFiles[k]);
            }
            for (int r = 0; r < roads; r++) {
                if (r % 20000 == 0) {
                    check();
                    progress.status(Lang.t(R.string.offline_step_split, (long) r * 100 / Math.max(1, roads)));
                }
                h.read(w);
                for (int i = 0; i < h.n; i++) {
                    long id = w.readLong();
                    int k = roundOf(bounds, id);
                    split[k].writeLong(id);
                    count[k]++;
                }
            }
        } finally {
            for (DataOutputStream o : split) if (o != null) o.close();
        }

        File[] coords = new File[rounds];
        int pointBase = 0; // point index of the round's first node
        for (int k = 0; k < rounds; k++) {
            long from = bounds[k], until = bounds[k + 1]; // this round's ids: from <= id < until
            String round = rounds > 1 ? Lang.t(R.string.offline_round, k + 1, rounds) : "";
            progress.status(Lang.t(R.string.offline_step_collect, round));
            if (count[k] > Integer.MAX_VALUE - 16) throw new IOException("too many road points in a round");
            LongList ids = new LongList((int) count[k] + 16);
            try (DataInputStream in = in(idFiles[k])) {
                for (long i = 0; i < count[k]; i++) ids.add(in.readLong());
            }
            check();
            java.util.BitSet multi = new java.util.BitSet();
            need = ids.sortedUnique(multi);
            ids = null;
            lat7 = new int[need.length];
            lon7 = new int[need.length];
            Arrays.fill(lat7, MISSING);
            readNodes(nodeBlobs, round, from, until);
            check();
            progress.status(Lang.t(R.string.offline_step_save, round));
            coords[k] = new File(tmpDir, "coords" + k + ".bin");
            try (DataInputStream in = in(idFiles[k]); DataOutputStream c = out(coords[k])) {
                for (long i = 0; i < count[k]; i++) {
                    int j = Arrays.binarySearch(need, in.readLong()); // every id of the round is in need
                    c.writeInt(lat7[j]);
                    c.writeInt(lon7[j]);
                    c.writeByte(multi.get(j) ? 1 : 0);
                    c.writeInt(pointBase + j);
                }
            }
            idFiles[k].delete();
            if (pointBase + (long) need.length > Integer.MAX_VALUE) throw new IOException("too many road points");
            pointBase += need.length;
            need = null;
            lat7 = lon7 = null;
        }
        return coords;
    }

    /** Has a batch's text lines made by the helper threads and hands it to every band writer. */
    private static void send(TileBatch batch, java.util.concurrent.ExecutorService formatters, BandWriter[] writers)
            throws Exception {
        if (batch.roads.isEmpty()) return;
        int parts = writers.length;
        batch.formatted = new java.util.concurrent.CountDownLatch(parts);
        int size = batch.roads.size();
        for (int p = 0; p < parts; p++) {
            int from = size * p / parts, to = size * (p + 1) / parts;
            formatters.execute(() -> {
                try {
                    for (int i = from; i < to; i++) batch.roads.get(i).format();
                } finally {
                    batch.formatted.countDown();
                }
            });
        }
        for (BandWriter w : writers) {
            while (!w.queue.offer(batch, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (w.failed != null) break;
            }
            if (w.failed instanceof Exception) throw (Exception) w.failed;
            if (w.failed != null) throw new RuntimeException(w.failed);
        }
    }

    /** The round a node id belongs to: the last k with {@code bounds[k] <= id}. */
    static int roundOf(long[] bounds, long id) {
        int lo = 0, hi = bounds.length - 2;
        while (lo < hi) {
            int m = (lo + hi + 1) >>> 1;
            if (bounds[m] <= id) lo = m;
            else hi = m - 1;
        }
        return lo;
    }

    // ------------------------------------------------------------------ pass 2: nodes

    /** Threads that read node blobs at the same time; each holds one unpacked blob. */
    static int maxThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));

    /** One reading thread's place: where its last id was found, how many it found, whether to take cameras. */
    private static final class Cursor {
        int hint, found;
        boolean scanCameras;
    }

    /**
     * Reads the coordinates of the round's node ids, {@code lo <= id < hi}, from the node blobs before
     * {@code until}, in {@link #maxThreads} threads. A sorted file holds its nodes in id order, so only the
     * blobs from the one the range starts in to the last one starting below {@code hi} are read; an unsorted
     * one is read whole. Each id is stored once, at its own index, so the threads never write the same place.
     */
    private void readNodes(int until, String round, long lo, long hi) throws Exception {
        int from, to;
        try (RandomAccessFile f = new RandomAccessFile(pbf, "r")) {
            from = sorted ? firstBlobFor(f, until, lo) : 0;
            to = sorted && hi != Long.MAX_VALUE ? Math.min(until, firstBlobFor(f, until, hi - 1) + 1) : until;
        }
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(from);
        java.util.concurrent.atomic.AtomicInteger found = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(maxThreads);
        try {
            List<java.util.concurrent.Future<Void>> work = new ArrayList<>();
            for (int t = 0; t < maxThreads; t++) {
                work.add(pool.submit(() -> {
                    Inflater inf = new Inflater();
                    Cursor c = new Cursor();
                    try (RandomAccessFile f = new RandomAccessFile(pbf, "r")) {
                        for (int i; (i = next.getAndIncrement()) < to; ) {
                            check();
                            if (i % 50 == 0) progress.status(Lang.t(R.string.offline_step_coords,
                                    round, i * 100 / Math.max(1, until)));
                            Block bl = block(f, i, inf);
                            if (!sorted && bl.kind() != 0) continue;
                            if (sorted) blobFirstId[i] = firstNodeId(bl);
                            c.scanCameras = !cameraScanned[i];
                            cameraScanned[i] = true;
                            nodes(c, bl);
                        }
                    } finally {
                        inf.end();
                    }
                    found.addAndGet(c.found);
                    return null;
                }));
            }
            for (java.util.concurrent.Future<Void> w : work) {
                try {
                    w.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    next.set(Integer.MAX_VALUE); // the other threads stop at their next blob
                    if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
                    if (e.getCause() instanceof Error) throw (Error) e.getCause();
                    throw e;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (found.get() < need.length) Logger.log("Offline: " + (need.length - found.get()) + " road points without coordinates");
    }

    /** The nodes of one block: their coordinates into lat7/lon7 where they are road points of the round. */
    private void nodes(Cursor c, Block bl) {
        for (int[] g : bl.groups) {
            Pb p = new Pb(bl.b, g[0], g[1]);
            while (p.more()) {
                int k = p.key();
                int field = k >>> 3;
                if (field == 2) {
                    int l = (int) p.varint();
                    c.found += dense(c, bl, p.pos, p.pos + l);
                    p.pos += l;
                } else if (field == 1) {
                    int l = (int) p.varint();
                    c.found += node(c, bl, p.pos, p.pos + l);
                    p.pos += l;
                } else {
                    p.skip(k);
                }
            }
        }
    }

    /**
     * The blob a sorted file's range {@code lo…} starts in: the last node blob whose first id is at or
     * below {@code lo} (binary search; the first ids looked up are kept, so later rounds decompress few).
     */
    private int firstBlobFor(RandomAccessFile f, int until, long lo) throws IOException {
        int a = 0, b = until; // first blob whose first id is above lo
        while (a < b) {
            int m = (a + b) >>> 1;
            if (firstNodeId(f, m) <= lo) a = m + 1;
            else b = m;
        }
        return Math.max(0, a - 1);
    }

    private long firstNodeId(RandomAccessFile f, int i) throws IOException {
        if (blobFirstId[i] == UNKNOWN) blobFirstId[i] = firstNodeId(block(f, i));
        return blobFirstId[i];
    }

    /** Id of a block's first node (dense or plain); Long.MIN_VALUE + 1 for a block without nodes. */
    private static long firstNodeId(Block bl) {
        for (int[] g : bl.groups) {
            Pb p = new Pb(bl.b, g[0], g[1]);
            while (p.more()) {
                int k = p.key();
                int field = k >>> 3;
                if (field == 2 || field == 1) { // dense nodes / node
                    int l = (int) p.varint();
                    Pb q = new Pb(bl.b, p.pos, p.pos + l);
                    while (q.more()) {
                        int qk = q.key();
                        if (field == 2 && qk >>> 3 == 1) { // packed ids: the first is the id itself
                            q.varint();
                            return q.sint();
                        }
                        if (field == 1 && qk >>> 3 == 1) return q.sint();
                        q.skip(qk);
                    }
                    p.pos += l;
                } else {
                    p.skip(k);
                }
            }
        }
        return UNKNOWN + 1;
    }

    /**
     * Where the rounds are cut: {@code rounds + 1} ascending ids, from Long.MIN_VALUE to Long.MAX_VALUE,
     * round k taking {@code bounds[k] <= id < bounds[k + 1]}. The cuts are quantiles of the sorted
     * sample of road point ids, so each round gets about as many points as the others.
     */
    static long[] roundBounds(long[] sample, int rounds) {
        long[] b = new long[rounds + 1];
        b[0] = Long.MIN_VALUE;
        b[rounds] = Long.MAX_VALUE;
        for (int k = 1; k < rounds; k++) {
            b[k] = sample.length == 0 ? Long.MAX_VALUE : sample[(int) ((long) k * sample.length / rounds)];
        }
        return b;
    }

    /**
     * Every 2^shift-th value added, at most {@link #CAP}: when full, every second one is dropped and the
     * step doubles, so the sample stays evenly spread over everything added without knowing the count first.
     */
    static final class IdSample {
        static final int CAP = 1 << 20; // 8 MB
        private long[] a = new long[1024];
        private int size, shift;
        private long seen;

        void add(long v) {
            if ((seen++ & ((1L << shift) - 1)) != 0) return;
            if (size == a.length) a = Arrays.copyOf(a, Math.min(CAP, a.length * 2));
            a[size++] = v;
            if (size == CAP) {
                for (int i = 0; i < size / 2; i++) a[i] = a[2 * i];
                size /= 2;
                shift++;
            }
        }

        long[] sorted() {
            long[] r = Arrays.copyOf(a, size);
            Arrays.sort(r);
            return r;
        }
    }

    /** Nodes come sorted: the search goes on from where the thread's last id was ({@code c.hint}). */
    private int store(Cursor c, long id, int la, int lo) {
        int i;
        if (c.hint < need.length && need[c.hint] == id) {
            i = c.hint;
        } else if (c.hint < need.length && id > need[c.hint]) {
            i = Arrays.binarySearch(need, c.hint, need.length, id);
        } else {
            i = Arrays.binarySearch(need, id);
        }
        if (i < 0) {
            c.hint = Math.min(need.length, -i - 1);
            return 0;
        }
        c.hint = i + 1;
        lat7[i] = la;
        lon7[i] = lo;
        return 1;
    }

    private int dense(Cursor c, Block bl, int start, int end) {
        Pb p = new Pb(bl.b, start, end);
        int idS = -1, idE = 0, laS = -1, laE = 0, loS = -1, loE = 0, kvS = -1, kvE = 0;
        while (p.more()) {
            int k = p.key();
            int field = k >>> 3;
            if ((k & 7) == 2) {
                int l = (int) p.varint();
                if (field == 1) { idS = p.pos; idE = p.pos + l; }
                else if (field == 8) { laS = p.pos; laE = p.pos + l; }
                else if (field == 9) { loS = p.pos; loE = p.pos + l; }
                else if (field == 10) { kvS = p.pos; kvE = p.pos + l; }   // tags of the dense nodes
                p.pos += l;
            } else {
                p.skip(k);
            }
        }
        if (idS < 0 || laS < 0 || loS < 0) return 0;
        Pb ip = new Pb(bl.b, idS, idE), ap = new Pb(bl.b, laS, laE), op = new Pb(bl.b, loS, loE);
        Pb kp = c.scanCameras && kvS >= 0 ? new Pb(bl.b, kvS, kvE) : null;
        long id = 0, la = 0, lo = 0;
        int n = 0;
        while (ip.more()) {
            id += ip.sint();
            la += ap.sint();
            lo += op.sint();
            int la7 = bl.lat7(la), lo7 = bl.lon7(lo);
            n += store(c, id, la7, lo7);
            if (kp != null) denseTags(bl, kp, id, la7, lo7);
        }
        return n;
    }

    private int node(Cursor c, Block bl, int start, int end) {
        Pb p = new Pb(bl.b, start, end);
        long id = 0, la = 0, lo = 0;
        int keysS = -1, keysE = 0, valsS = -1, valsE = 0;
        while (p.more()) {
            int k = p.key();
            int field = k >>> 3;
            if (field == 1) id = p.sint();
            else if (field == 8) la = p.sint();
            else if (field == 9) lo = p.sint();
            else if ((k & 7) == 2 && (field == 2 || field == 3)) {
                int l = (int) p.varint();
                if (field == 2) { keysS = p.pos; keysE = p.pos + l; }
                else { valsS = p.pos; valsE = p.pos + l; }
                p.pos += l;
            } else {
                p.skip(k);
            }
        }
        int la7 = bl.lat7(la), lo7 = bl.lon7(lo);
        if (c.scanCameras && keysS >= 0 && valsS >= 0) {
            cameraTags(bl, new Pb(bl.b, keysS, keysE), new Pb(bl.b, valsS, valsE), id, la7, lo7);
        }
        return store(c, id, la7, lo7);
    }

    // ------------------------------------------------------------------ speed cameras

    /**
     * One dense node's tags: string ids as key/value pairs one after the other, a 0 ending the node.
     * Every node of the block has its entry, also the ones without any tag.
     */
    private void denseTags(Block bl, Pb kp, long id, int lat7, int lon7) {
        int[] keys = null, vals = null;            // most nodes have no tag: nothing to allocate for them
        int n = 0;
        while (kp.more()) {
            long k = kp.varint();
            if (k == 0) break;                      // next node
            if (!kp.more()) break;
            long v = kp.varint();
            if (keys == null) {
                keys = new int[8];
                vals = new int[8];
            } else if (n == keys.length) {
                keys = Arrays.copyOf(keys, n * 2);
                vals = Arrays.copyOf(vals, n * 2);
            }
            keys[n] = (int) k;
            vals[n] = (int) v;
            n++;
        }
        if (keys != null) cameraTags(bl, keys, vals, n, id, lat7, lon7);
    }

    /**
     * Keeps the node when its tags say it is a camera: OpenStreetMap has fixed ones as
     * {@code highway=speed_camera}, red-light ones as {@code camera:type=red_light} (or
     * {@code enforcement=traffic_signals}), and sections as {@code camera:type=average_speed}.
     */
    private void cameraTags(Block bl, int[] keys, int[] vals, int n, long id, int lat7, int lon7) {
        String highway = null, type = null, enforcement = null, maxspeed = null;
        for (int i = 0; i < n; i++) {
            if (keys[i] < 0 || keys[i] >= bl.strings.length || vals[i] < 0 || vals[i] >= bl.strings.length) continue;
            String key = bl.strings[keys[i]], val = bl.strings[vals[i]];
            switch (key) {
                case "highway": highway = val; break;
                case "camera:type": type = val; break;
                case "enforcement": enforcement = val; break;
                case "maxspeed": maxspeed = val; break;
                default: break;
            }
        }
        String kind = null;
        if ("speed_camera".equals(highway)) kind = type != null ? type : "fixed";
        else if (type != null) kind = type;
        else if ("maxspeed".equals(enforcement)) kind = "fixed";
        else if ("traffic_signals".equals(enforcement)) kind = "red_light";
        if (kind == null || kind.isEmpty()) return;
        if (!region.contains(lat7 / 1e7, lon7 / 1e7)) return;
        synchronized (cameras) { // node blobs are read in several threads
            cameras.put(id, new Hazards.Camera(id, lat7, lon7, kind, maxspeedKmh(maxspeed)));
        }
    }

    /** Key/value ids of a plain node, without separators. */
    private void cameraTags(Block bl, Pb kp, Pb vp, long id, int lat7, int lon7) {
        int[] keys = new int[8], vals = new int[8];
        int n = 0;
        while (kp.more() && vp.more()) {
            if (n == keys.length) {
                keys = Arrays.copyOf(keys, n * 2);
                vals = Arrays.copyOf(vals, n * 2);
            }
            keys[n] = (int) kp.varint();
            vals[n] = (int) vp.varint();
            n++;
        }
        cameraTags(bl, keys, vals, n, id, lat7, lon7);
    }

    /** "50" or "50 km/h" → 50; "50;70" → 50; anything else → 0. */
    static int maxspeedKmh(String s) {
        if (s == null) return 0;
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) i++;
        int v = 0, digits = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i)) && digits < 4) {
            v = v * 10 + (s.charAt(i) - '0');
            i++;
            digits++;
        }
        return v;
    }

    // ------------------------------------------------------------------ tiles

    private static int tileOf7(int v7) {
        return (int) Math.floor(v7 / 1e7 / RoadStore.TILE_DEG);
    }

    /** Roads handed from the reading thread to the band writers at a time. */
    private static final int TILE_BATCH = 2048;

    /** One road on its way into the band files: its text line and the tiles it touches, by band. */
    private static final class TileRoad {
        long id;
        String highway, name, ref, oneway, junction;
        long[] ids;
        int[] la, lo;
        int m;
        byte[] line;
        Map<Integer, Set<Long>> perBand;

        void format() {
            line = tsv(id, highway, name, ref, oneway, junction, ids, la, lo, m).getBytes(StandardCharsets.UTF_8);
            perBand = new HashMap<>();
            for (int i = 0; i < m; i++) {
                int ty = tileOf7(la[i]), tx = tileOf7(lo[i]);
                perBand.computeIfAbsent(Math.floorDiv(ty, BAND_ROWS), x -> new HashSet<>()).add(key(ty, tx));
            }
            ids = null;
            la = lo = null;
        }
    }

    /** A batch of roads; the writers wait until all its text lines are made. */
    private static final class TileBatch {
        final List<TileRoad> roads = new ArrayList<>(TILE_BATCH);
        java.util.concurrent.CountDownLatch formatted;
        static final TileBatch END = new TileBatch();
    }

    /**
     * Writes the band files of some of the bands (band number modulo the writer count): each band has
     * one writer, which takes the roads in the order they were read, so a band file comes out the same
     * as written by one thread. Compressing is most of the work, and the writers do it side by side.
     */
    private final class BandWriter implements Runnable {
        final int index, count;
        final java.util.concurrent.BlockingQueue<TileBatch> queue = new java.util.concurrent.ArrayBlockingQueue<>(3);
        final Map<Integer, DataOutputStream> buckets = new HashMap<>();
        volatile Throwable failed;

        BandWriter(int index, int count) {
            this.index = index;
            this.count = count;
        }

        @Override
        public void run() {
            try {
                while (true) {
                    TileBatch batch = queue.take();
                    if (batch == TileBatch.END) break;
                    batch.formatted.await();
                    for (TileRoad road : batch.roads) {
                        for (Map.Entry<Integer, Set<Long>> e : road.perBand.entrySet()) {
                            if (Math.floorMod(e.getKey(), count) != index) continue;
                            DataOutputStream b = buckets.get(e.getKey());
                            if (b == null) {
                                // compressed (fast level): a country's roads as text would need GBs
                                b = new DataOutputStream(new PlainBufferedOut(new java.util.zip.DeflaterOutputStream(
                                        new FileOutputStream(new File(tmpDir, "band" + e.getKey() + ".bin")),
                                        new java.util.zip.Deflater(1), 1 << 15), 1 << 15));
                                buckets.put(e.getKey(), b);
                            }
                            b.writeInt(e.getValue().size());
                            for (long t : e.getValue()) b.writeLong(t);
                            b.writeInt(road.line.length);
                            b.write(road.line);
                        }
                    }
                }
            } catch (Throwable t) {
                failed = t;
                queue.clear(); // the reading thread must not wait for room that never comes
            } finally {
                for (DataOutputStream b : buckets.values()) {
                    try {
                        b.close();
                    } catch (IOException e) {
                        if (failed == null) failed = e;
                    }
                }
            }
        }
    }

    /**
     * Sorts the roads into bucket files of {@link #BAND_ROWS} tile rows, then writes each band's tiles.
     * This thread reads the roads in order and feeds the routing graph (which needs that order); helper
     * threads make each road's text line, and {@link BandWriter}s compress it into the band files.
     */
    private int[] writeTiles(File waysFile, File[] coordFiles, int roads, RouteGraphBuilder graph) throws Exception {
        Set<Integer> written = new HashSet<>();
        int done = 0;
        WayHead h = new WayHead();
        // each road point's values come from its round's file, which holds them in the order of the ways
        DataInputStream[] coords = new DataInputStream[coordFiles.length];
        int threads = maxThreads;
        BandWriter[] writers = new BandWriter[threads];
        Thread[] writerThreads = new Thread[threads];
        java.util.concurrent.ExecutorService formatters = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try (DataInputStream in = in(waysFile)) {
            for (int t = 0; t < threads; t++) {
                writers[t] = new BandWriter(t, threads);
                writerThreads[t] = new Thread(writers[t], "offline-bands-" + t);
                writerThreads[t].start();
            }
            for (int k = 0; k < coords.length; k++) coords[k] = in(coordFiles[k]);
            TileBatch batch = new TileBatch();
            for (int r = 0; r < roads; r++) {
                if (r % 20000 == 0) {
                    check();
                    progress.status(Lang.t(R.string.offline_step_sort, (long) r * 100 / Math.max(1, roads)));
                }
                h.read(in);
                int n = h.n;
                long[] ids = new long[n];
                int[] points = new int[n];
                int[] la = new int[n], lo = new int[n];
                boolean[] junction = new boolean[n], gapBefore = new boolean[n];
                int m = 0;
                boolean gap = false;
                for (int i = 0; i < n; i++) {
                    long node = in.readLong();
                    DataInputStream cin = coords[coords.length == 1 ? 0 : roundOf(bounds, node)];
                    int a = cin.readInt(), o = cin.readInt();
                    byte j = cin.readByte();
                    int point = cin.readInt();
                    if (a == MISSING) { // outside the extract
                        gap = m > 0;
                        continue;
                    }
                    ids[m] = node;
                    points[m] = point;
                    la[m] = a;
                    lo[m] = o;
                    junction[m] = j != 0;
                    gapBefore[m] = gap;
                    gap = false;
                    m++;
                }
                if (m < 2) continue;
                if (graph != null) {
                    graph.addWay(h.highway, h.name, h.ref, h.oneway, h.junction, h.attributes, ids, points, la, lo,
                            junction, gapBefore, m);
                }
                TileRoad road = new TileRoad();
                road.id = h.id;
                road.highway = h.highway;
                road.name = h.name;
                road.ref = h.ref;
                road.oneway = h.oneway;
                road.junction = h.junction;
                road.ids = ids;
                road.la = la;
                road.lo = lo;
                road.m = m;
                batch.roads.add(road);
                if (batch.roads.size() == TILE_BATCH) {
                    send(batch, formatters, writers);
                    batch = new TileBatch();
                }
                done++;
            }
            send(batch, formatters, writers);
        } finally {
            for (int t = 0; t < threads; t++) {
                if (writers[t] == null) continue;
                while (!writers[t].queue.offer(TileBatch.END, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (writers[t].failed != null) writers[t].queue.clear();
                }
            }
            for (Thread t : writerThreads) if (t != null) t.join();
            formatters.shutdownNow();
            for (DataInputStream c : coords) if (c != null) c.close();
        }
        for (BandWriter w : writers) {
            if (w.failed instanceof Exception) throw (Exception) w.failed;
            if (w.failed != null) throw new RuntimeException(w.failed);
            written.addAll(w.buckets.keySet());
        }
        waysFile.delete();
        for (File f : coordFiles) f.delete();

        // every band of the region, also those without roads (empty tiles inside are complete too)
        double[] bb = region.bbox(); // minLat, minLon, maxLat, maxLon
        int ty0 = RoadStore.tileY(bb[0]), ty1 = RoadStore.tileY(bb[2]);
        int tx0 = RoadStore.tileX(bb[1]), tx1 = RoadStore.tileX(bb[3]);
        int complete = 0, partial = 0;
        int b0 = Math.floorDiv(ty0, BAND_ROWS), b1 = Math.floorDiv(ty1, BAND_ROWS);
        Set<Integer> bands = new HashSet<>(written);
        for (int b = b0; b <= b1; b++) bands.add(b);
        List<Integer> order = new ArrayList<>(bands);
        java.util.Collections.sort(order);
        int bi = 0;
        for (int band : order) {
            check();
            progress.status(Lang.t(R.string.offline_step_write, bi++ * 100 / Math.max(1, order.size())));
            Map<Long, List<String>> tiles = new HashMap<>();
            File bf = new File(tmpDir, "band" + band + ".bin");
            if (bf.exists()) {
                try (DataInputStream in = new DataInputStream(new PlainBufferedIn(
                        new java.util.zip.InflaterInputStream(new FileInputStream(bf)), 1 << 16))) {
                    while (true) {
                        int nt;
                        try {
                            nt = in.readInt();
                        } catch (EOFException eof) {
                            break;
                        }
                        long[] ts = new long[nt];
                        for (int i = 0; i < nt; i++) ts[i] = in.readLong();
                        byte[] line = new byte[in.readInt()];
                        in.readFully(line);
                        String s = new String(line, StandardCharsets.UTF_8);
                        for (long t : ts) tiles.computeIfAbsent(t, x -> new ArrayList<>()).add(s);
                    }
                }
                bf.delete();
            }
            // complete tiles: inside the border; written even without roads
            for (int ty = Math.max(ty0, band * BAND_ROWS); ty <= Math.min(ty1, band * BAND_ROWS + BAND_ROWS - 1); ty++) {
                for (int tx = tx0; tx <= tx1; tx++) {
                    if (region.containsTile(ty, tx)) tiles.putIfAbsent(key(ty, tx), new ArrayList<>());
                }
            }
            for (Map.Entry<Long, List<String>> e : tiles.entrySet()) {
                int ty = (int) (e.getKey() >> 32), tx = (int) (long) e.getKey();
                if (region.containsTile(ty, tx)) {
                    store.writeTile(ty, tx, e.getValue(), false);
                    complete++;
                } else if (!store.has(ty, tx)) { // a complete tile stays; partial ones are merged
                    store.mergePartial(ty, tx, e.getValue());
                    partial++;
                }
            }
        }
        return new int[]{done, complete, partial};
    }

    private static long key(int ty, int tx) {
        return ((long) ty << 32) | (tx & 0xffffffffL);
    }

    private static String clean(String s) {
        return s.replace('\t', ' ').replace('\n', ' ');
    }

    /** Same line format as {@link RoadStore}. */
    private static String tsv(long id, String highway, String name, String ref, String oneway, String junction,
                              long[] ids, int[] la, int[] lo, int n) {
        StringBuilder sb = new StringBuilder(64 + n * 34);
        sb.append(id).append('\t').append(clean(highway)).append('\t').append(clean(name)).append('\t')
                .append(clean(ref)).append('\t').append(clean(oneway)).append('\t').append(clean(junction)).append('\t');
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(ids[i]);
        }
        sb.append('\t');
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            deg6(sb, la[i]);
        }
        sb.append('\t');
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            deg6(sb, lo[i]);
        }
        return sb.append('\n').toString();
    }

    /** Appends 1e-7 degrees as a number with 6 decimals (like "%.6f", without String.format's cost). */
    static void deg6(StringBuilder sb, int v7) {
        long v = Math.round(v7 / 10.0);
        if (v < 0) {
            sb.append('-');
            v = -v;
        }
        sb.append(v / 1_000_000).append('.');
        String frac = Long.toString(v % 1_000_000);
        for (int i = frac.length(); i < 6; i++) sb.append('0');
        sb.append(frac);
    }

    // ------------------------------------------------------------------ helpers

    /** Minimal protobuf reader over a byte range. */
    static final class Pb {
        final byte[] b;
        int pos;
        final int end;

        Pb(byte[] b, int pos, int end) {
            this.b = b;
            this.pos = pos;
            this.end = end;
        }

        boolean more() {
            return pos < end;
        }

        int key() {
            return (int) varint();
        }

        long varint() {
            long r = 0;
            int shift = 0;
            while (true) {
                byte x = b[pos++];
                r |= (long) (x & 0x7f) << shift;
                if (x >= 0) return r;
                shift += 7;
            }
        }

        long sint() {
            long v = varint();
            return (v >>> 1) ^ -(v & 1);
        }

        String string() {
            int l = (int) varint();
            String s = new String(b, pos, l, StandardCharsets.UTF_8);
            pos += l;
            return s;
        }

        void skip(int key) {
            switch (key & 7) {
                case 0: varint(); break;
                case 1: pos += 8; break;
                case 2: { int l = (int) varint(); pos += l; break; }
                case 5: pos += 4; break;
                default: throw new IllegalStateException("bad protobuf wire type " + (key & 7));
            }
        }
    }

    static final class LongList {
        long[] a;
        int size;

        LongList(int cap) {
            a = new long[cap];
        }

        void add(long v) {
            if (size == a.length) a = Arrays.copyOf(a, a.length + (a.length >> 1) + 16);
            a[size++] = v;
        }

        long[] sortedUnique() {
            return sortedUnique(null);
        }

        /** Sorted without repeats; where {@code multi} is given, bit i is set when value i occurred more than once. */
        long[] sortedUnique(java.util.BitSet multi) {
            Arrays.sort(a, 0, size);
            int n = 0;
            for (int i = 0; i < size; i++) {
                if (n == 0 || a[i] != a[n - 1]) a[n++] = a[i];
                else if (multi != null) multi.set(n - 1);
            }
            long[] r = Arrays.copyOf(a, n);
            a = null;
            return r;
        }
    }

    /** Region border from a Geofabrik .poly file (rings of "lon lat"; rings starting with ! are holes). */
    public static final class Polygon {
        final List<double[]> rings = new ArrayList<>(); // x0,y0,x1,y1,... (lon, lat)

        public static Polygon read(File f) throws IOException {
            Polygon p = new Polygon();
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                r.readLine(); // region name
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.equals("END")) continue; // END of the file
                    List<Double> pts = new ArrayList<>();
                    while ((line = r.readLine()) != null && !line.trim().equals("END")) {
                        String[] s = line.trim().split("\\s+");
                        if (s.length < 2) continue;
                        pts.add(Double.parseDouble(s[0]));
                        pts.add(Double.parseDouble(s[1]));
                    }
                    double[] ring = new double[pts.size()];
                    for (int i = 0; i < ring.length; i++) ring[i] = pts.get(i);
                    if (ring.length >= 6) p.rings.add(ring);
                }
            }
            if (p.rings.isEmpty()) throw new IOException("empty region border");
            return p;
        }

        /** Even-odd rule over all rings, so holes work too. */
        public boolean contains(double lat, double lon) {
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

        /** Whether the whole tile lies inside: all corners inside and no border point within it. */
        public boolean containsTile(int ty, int tx) {
            double s = ty * RoadStore.TILE_DEG, w = tx * RoadStore.TILE_DEG;
            double n = s + RoadStore.TILE_DEG, e = w + RoadStore.TILE_DEG;
            if (!contains(s, w) || !contains(s, e) || !contains(n, w) || !contains(n, e)) return false;
            for (double[] r : rings) {
                for (int i = 0; i < r.length; i += 2) {
                    if (r[i] >= w && r[i] <= e && r[i + 1] >= s && r[i + 1] <= n) return false;
                }
            }
            return true;
        }

        /** {minLat, minLon, maxLat, maxLon} */
        public double[] bbox() {
            double[] b = {90, 180, -90, -180};
            for (double[] r : rings) {
                for (int i = 0; i < r.length; i += 2) {
                    b[0] = Math.min(b[0], r[i + 1]);
                    b[1] = Math.min(b[1], r[i]);
                    b[2] = Math.max(b[2], r[i + 1]);
                    b[3] = Math.max(b[3], r[i]);
                }
            }
            return b;
        }
    }
}
