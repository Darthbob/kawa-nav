package io.github.darthbob.kawanav;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The planner's and the navigation's map: a route coloured by how winding it is (blue straight, green
 * sweeping, orange winding, red very winding), its points, and the rider's position. Under it
 * OpenStreetMap's map where it can be fetched ({@link MapTiles}), and otherwise the offline roads of
 * the downloaded regions ({@link RoadStore}), so it works without a network too. Drag, pinch or double
 * tap; a tap and a long press report where they were. While navigating, the part of the route ridden is
 * grey, the next maneuver has a dot, and the zoom follows {@link #zoomTo}. When {@link #setEditable editable}, the points
 * can be dragged to another place or tapped. The view's padding is the part covered by other views:
 * the map centres and fits the route in the rest.
 */
public final class RouteMapView extends View {

    public interface Listener {
        void onTap(double lat, double lon);

        void onLongPress(double lat, double lon);

        /** The point {@code index} (as given to {@link #setMarkers}) was dragged to a new place. */
        default void onMarkerMoved(int index, double lat, double lon) {}

        default void onMarkerTap(int index) {}
    }

    /** Kinds of points: the start, a numbered via point, the destination, a round trip's corner. */
    public static final int START = 0, VIA = 1, DEST = 2, CORNER = 3;
    /** Colours of the curviness levels. */
    static final int[] LEVEL_COLOURS = {0xFF3D7BFF, 0xFF43A047, 0xFFFB8C00, 0xFFE53935};
    /** A finger this close to a point picks it up. */
    private static final int GRAB_DP = 28;
    /** Offline roads are drawn from this tile zoom on (closer than about 1:250 000). */
    private static final int OFFLINE_FROM_ZOOM = 11;

    private final float density;
    private final float tilePx;
    private final boolean night;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint casing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint road = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint credit = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * The downloaded regions' borders: per ring the Web Mercator x, y pairs and its box {minX, minY, maxX,
     * maxY}, so a ring off the screen is skipped.
     */
    private List<double[]> borderRings = new ArrayList<>(), borderBoxes = new ArrayList<>();
    private final Path path = new Path();
    private final Path arrow = new Path();
    private final Rect src = new Rect(), dst = new Rect();
    private final ScaleGestureDetector scaler;
    private final GestureDetector gestures;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MapTiles tiles;
    private Listener listener;

    // what is drawn, in Web Mercator
    private double[] rx, ry;
    private int[] segColour;
    /** Each point's distance along the route, the metres ridden (drawn grey), and the next maneuver (NaN: none). */
    private double[] rd;
    private double ridden;
    private double manX = Double.NaN, manY;
    /** The zoom the map eases to (world width in pixels, 0: none), and whether a finger zoomed since. */
    private double targetPpw;
    private boolean zoomedByHand;
    private final List<double[]> markers = new ArrayList<>(); // {x, y, kind, number}
    /** A round trip's direction: a dashed arrow from the start to the place it heads for (NaN: none). */
    private double dirFromX = Double.NaN, dirFromY, dirToX, dirToY;
    private double posX = Double.NaN, posY, posHeading = Double.NaN;
    // dragging a point: which one, where it was, the finger's offset from it, and whether it moved yet
    private boolean editable;
    private int dragging = -1;
    private double dragFromX, dragFromY, grabDx, grabDy;
    private float downX, downY;
    private boolean dragMoved;
    private final int touchSlop;
    private boolean follow;
    /** The view's centre in Web Mercator and the world's width in screen pixels. */
    private double cx = MapTiles.x(11), cy = MapTiles.y(46), ppw;
    /**
     * Heading up: while following the rider the map turns so the way ahead points up, and the rider sits
     * low on the screen. {@link #bearing} is the map's turn now (0: north up); it eases towards the target.
     */
    private boolean headingUp;
    private double bearing, targetBearing, lastHeading = Double.NaN;
    /** Where on the screen the centre (cx, cy) is drawn, and the map turns around. */
    private float ax, ay;

    // offline roads: tiles of RoadStore, as Web Mercator polylines with their road rank
    private final RoadStore store;
    private final ExecutorService loader = Executors.newSingleThreadExecutor(r -> new Thread(r, "map-roads"));
    private final Map<String, List<float[]>> roadTiles = Collections.synchronizedMap(
            new LinkedHashMap<String, List<float[]>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<float[]>> e) {
                    return size() > 120;
                }
            });
    private final Set<String> roadLoading = Collections.synchronizedSet(new HashSet<>());

    public RouteMapView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        tilePx = MapTiles.TILE * Math.max(1f, density * 0.75f);
        night = Ui.night(context);
        store = new RoadStore(context);
        ppw = tilePx * (1 << 9);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeWidth(density * 4.5f);
        casing.setStyle(Paint.Style.STROKE);
        casing.setStrokeCap(Paint.Cap.ROUND);
        casing.setStrokeJoin(Paint.Join.ROUND);
        casing.setStrokeWidth(density * 7.5f);
        casing.setColor(night ? 0xDD000000 : 0xEEFFFFFF);
        road.setStyle(Paint.Style.STROKE);
        road.setStrokeCap(Paint.Cap.ROUND);
        marker.setStyle(Paint.Style.FILL);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(density * 2);
        credit.setTextSize(density * 10);
        credit.setColor(night ? 0xAAFFFFFF : 0xAA000000);
        label.setTextSize(density * 11);
        label.setTextAlign(Paint.Align.CENTER);
        label.setFakeBoldText(true);
        label.setColor(0xFF171717);
        dash.setStyle(Paint.Style.STROKE);
        dash.setStrokeWidth(density * 2.5f);
        dash.setStrokeCap(Paint.Cap.ROUND);
        dash.setColor(night ? 0xDDFFFFFF : 0xDD171717);
        dash.setPathEffect(new DashPathEffect(new float[]{density * 6, density * 5}, 0));
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeJoin(Paint.Join.ROUND);
        border.setStrokeWidth(density * 2);
        border.setColor(night ? 0xB3FF6B6B : 0xB3D32F2F);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        if (night) tilePaint.setColorFilter(darkMap());
        if (Hub.prefs(context).getBoolean(Hub.KEY_RIDE_MAP, false)) tiles = new MapTiles(context, this::postInvalidateOnAnimation);
        scaler = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                zoomAround(d.getFocusX(), d.getFocusY(), d.getScaleFactor());
                return true;
            }
        });
        scaler.setQuickScaleEnabled(false);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                double[] d = unturn(dx, dy);
                cx += d[0] / ppw;
                cy += d[1] / ppw;
                follow = false;
                aim();
                invalidate();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) {
                    double[] ll = latLon(e.getX(), e.getY());
                    listener.onTap(ll[0], ll[1]);
                }
                return performClick();
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (listener == null) return;
                double[] ll = latLon(e.getX(), e.getY());
                listener.onLongPress(ll[0], ll[1]);
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                zoomAround(e.getX(), e.getY(), 2);
                return true;
            }
        });
        setContentDescription(Lang.t(R.string.map_description));
    }

    public void setListener(Listener l) {
        listener = l;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    /**
     * The borders of the downloaded regions to draw, each ring as lon, lat pairs ({@link
     * OfflineRegions#borders}): a thin red line shows how far the offline roads reach. Overlapping
     * regions each keep their own line.
     */
    public void setBorders(List<double[]> rings) {
        List<double[]> xy = new ArrayList<>(rings.size()), boxes = new ArrayList<>(rings.size());
        for (double[] r : rings) {
            double[] m = new double[r.length];
            double[] box = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
            for (int i = 0; i + 1 < r.length; i += 2) {
                m[i] = MapTiles.x(r[i]);
                m[i + 1] = MapTiles.y(r[i + 1]);
                box[0] = Math.min(box[0], m[i]);
                box[1] = Math.min(box[1], m[i + 1]);
                box[2] = Math.max(box[2], m[i]);
                box[3] = Math.max(box[3], m[i + 1]);
            }
            xy.add(m);
            boxes.add(box);
        }
        borderRings = xy;
        borderBoxes = boxes;
        invalidate();
    }

    private void drawBorders(Canvas canvas, float halfW, float halfH) {
        double r = reach() / ppw;
        float step = density * 1.5f;
        for (int k = 0; k < borderRings.size(); k++) {
            double[] box = borderBoxes.get(k);
            if (box[2] < cx - r || box[0] > cx + r || box[3] < cy - r || box[1] > cy + r) continue;
            double[] m = borderRings.get(k);
            path.reset();
            float lx = 0, ly = 0;
            for (int i = 0; i + 1 < m.length; i += 2) {
                float x = (float) ((m[i] - cx) * ppw + halfW), y = (float) ((m[i + 1] - cy) * ppw + halfH);
                // points closer than a pixel or two add nothing at this zoom (a country has thousands)
                if (i == 0) path.moveTo(x, y);
                else if (Math.abs(x - lx) >= step || Math.abs(y - ly) >= step) path.lineTo(x, y);
                else continue;
                lx = x;
                ly = y;
            }
            path.close();
            canvas.drawPath(path, border);
        }
    }

    /** The route to draw (null: none), coloured by its edges' curviness. */
    public void setRoute(Route r, RouteGraph g) {
        ridden = 0;
        manX = Double.NaN;
        if (r == null || r.lat.length < 2) {
            rx = ry = rd = null;
            segColour = null;
            invalidate();
            return;
        }
        rd = r.dist;
        int n = r.lat.length;
        rx = new double[n];
        ry = new double[n];
        for (int i = 0; i < n; i++) {
            rx[i] = MapTiles.x(r.lon[i]);
            ry[i] = MapTiles.y(r.lat[i]);
        }
        segColour = new int[n];
        int s = 0;
        for (int i = 0; i + 1 < n; i++) {
            double mid = (r.dist[i] + r.dist[i + 1]) / 2;
            while (s + 1 < r.states.length && r.stateFrom[s + 1] <= mid) s++;
            int level = g == null ? 0 : RouteGraph.curvy(g.flags(RouteGraph.edgeOf(r.states[s])));
            segColour[i] = LEVEL_COLOURS[level];
        }
        invalidate();
    }

    /** How far along the route the rider is (the part behind is grey) and where the next maneuver is ({lat, lon}, null: none). */
    public void setProgress(double metres, double[] maneuver) {
        ridden = metres;
        if (maneuver == null) {
            manX = Double.NaN;
        } else {
            manX = MapTiles.x(maneuver[1]);
            manY = MapTiles.y(maneuver[0]);
        }
        invalidate();
    }

    /**
     * Eases the map to a zoom level, unless a finger zoomed it since {@link #autoZoom} (the navigation
     * zooms out when fast and in before a maneuver).
     */
    public void zoomTo(double zoom) {
        if (zoomedByHand) return;
        double t = tilePx * Math.pow(2, zoom);
        if (Math.abs(t - targetPpw) < 1e-6 * t) return;
        targetPpw = t;
        invalidate();
    }

    /** {@link #zoomTo} works again after a finger zoomed. */
    public void autoZoom() {
        zoomedByHand = false;
    }

    /** Start, via points and destination ({lat, lon}); the first is the start, the last the destination. */
    public void setPoints(List<double[]> pts) {
        int[] kinds = new int[pts.size()];
        for (int i = 0; i < kinds.length; i++) kinds[i] = i == 0 ? START : i == kinds.length - 1 ? DEST : VIA;
        setMarkers(pts, kinds);
    }

    /** Points ({lat, lon}) of the given kinds; via points are numbered in order. */
    public void setMarkers(List<double[]> pts, int[] kinds) {
        // a point held by the finger stays under it
        double[] held = dragging >= 0 && dragging < markers.size() ? markers.get(dragging) : null;
        markers.clear();
        int number = 0;
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            markers.add(new double[]{MapTiles.x(p[1]), MapTiles.y(p[0]), kinds[i], kinds[i] == VIA ? ++number : 0});
        }
        if (dragging >= markers.size()) dragging = -1;
        else if (held != null) {
            markers.get(dragging)[0] = held[0];
            markers.get(dragging)[1] = held[1];
        }
        invalidate();
    }

    /** Points can be dragged and tapped ({@link Listener#onMarkerMoved}, {@link Listener#onMarkerTap}). */
    public void setEditable(boolean on) {
        editable = on;
    }

    /** A dashed arrow from one place to another (a round trip's direction); null: none. */
    public void setDirection(double[] from, double[] to) {
        if (from == null || to == null) {
            dirFromX = Double.NaN;
        } else {
            dirFromX = MapTiles.x(from[1]);
            dirFromY = MapTiles.y(from[0]);
            dirToX = MapTiles.x(to[1]);
            dirToY = MapTiles.y(to[0]);
        }
        invalidate();
    }

    /** The rider's position and heading (NaN: unknown); with {@link #setFollow} the map keeps it in the middle. */
    public void setPosition(double lat, double lon, double heading) {
        posX = MapTiles.x(lon);
        posY = MapTiles.y(lat);
        posHeading = heading;
        if (heading == heading) lastHeading = heading; // standing still keeps the map as it was
        if (follow) {
            cx = posX;
            cy = posY;
        }
        aim();
        invalidate();
    }

    /** The map turns with the rider's direction while it follows them (off: north up). */
    public void setHeadingUp(boolean on) {
        headingUp = on;
        aim();
        invalidate();
    }

    /** The turn the map eases towards: the rider's heading in heading-up while following, else north. */
    private void aim() {
        targetBearing = headingUp && follow && lastHeading == lastHeading ? lastHeading : 0;
    }

    /** A screen offset (from the turning point) as an offset in the unturned map. */
    private double[] unturn(double dx, double dy) {
        double b = Math.toRadians(bearing), c = Math.cos(b), s = Math.sin(b);
        return new double[]{dx * c - dy * s, dx * s + dy * c};
    }

    /** Keeps the rider in the middle at street level (also when the first position is still to come). */
    public void setFollow(boolean f) {
        follow = f;
        if (f) {
            ppw = Math.max(ppw, tilePx * (1 << 16));
            if (posX == posX) {
                cx = posX;
                cy = posY;
            }
        }
        aim();
        invalidate();
    }

    public boolean following() {
        return follow;
    }

    /** Moves to the place at a zoom level. */
    public void center(double lat, double lon, int zoom) {
        cx = MapTiles.x(lon);
        cy = MapTiles.y(lat);
        targetPpw = 0;
        ppw = tilePx * (1L << zoom);
        follow = false;
        invalidate();
    }

    /** The whole route (or the points) in view. */
    public void fitRoute() {
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        if (rx != null) {
            for (int i = 0; i < rx.length; i++) {
                minX = Math.min(minX, rx[i]);
                maxX = Math.max(maxX, rx[i]);
                minY = Math.min(minY, ry[i]);
                maxY = Math.max(maxY, ry[i]);
            }
        }
        for (double[] m : markers) {
            minX = Math.min(minX, m[0]);
            maxX = Math.max(maxX, m[0]);
            minY = Math.min(minY, m[1]);
            maxY = Math.max(maxY, m[1]);
        }
        if (minX > maxX || getWidth() == 0) return;
        float pad = density * 36;
        double w = Math.max(1, getWidth() - getPaddingLeft() - getPaddingRight() - 2 * pad),
                h = Math.max(1, getHeight() - getPaddingTop() - getPaddingBottom() - 2 * pad);
        double span = Math.max((maxX - minX) / w, (maxY - minY) / h);
        targetPpw = 0;
        ppw = span <= 0 ? tilePx * (1 << 15) : Math.min(tilePx * (1 << 16), 1 / span);
        cx = (minX + maxX) / 2;
        cy = (minY + maxY) / 2;
        follow = false;
        aim();
        invalidate();
    }

    /** Shows all the regions' borders ({@link #setBorders}); false when there are none or no size yet. */
    public boolean fitBorders() {
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (double[] b : borderBoxes) {
            minX = Math.min(minX, b[0]);
            minY = Math.min(minY, b[1]);
            maxX = Math.max(maxX, b[2]);
            maxY = Math.max(maxY, b[3]);
        }
        if (minX > maxX || getWidth() == 0) return false;
        float pad = density * 24;
        double w = Math.max(1, getWidth() - 2 * pad), h = Math.max(1, getHeight() - 2 * pad);
        double span = Math.max((maxX - minX) / w, (maxY - minY) / h);
        targetPpw = 0;
        ppw = span <= 0 ? tilePx * (1 << 10) : Math.max(tilePx * 4, Math.min(tilePx * (1 << 14), 1 / span));
        cx = (minX + maxX) / 2;
        cy = (minY + maxY) / 2;
        follow = false;
        aim();
        invalidate();
        return true;
    }

    /** {lat, lon} of the view's centre. */
    public double[] centre() {
        return new double[]{lat(cy), cx * 360 - 180};
    }

    private double[] latLon(float sx, float sy) {
        anchor();
        double[] d = unturn(sx - ax, sy - ay);
        double wx = cx + d[0] / ppw, wy = cy + d[1] / ppw;
        return new double[]{lat(wy), wx * 360 - 180};
    }

    /** The turning point: the middle of the uncovered part, or low in it while heading up and following. */
    private void anchor() {
        int top = getPaddingTop(), h = getHeight() - top - getPaddingBottom();
        ax = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight()) / 2f;
        ay = top + (headingUp && follow ? h * 0.68f : h / 2f);
    }

    /** A new covered part keeps the map where it is on the screen (the centre moves with the uncovered part). */
    @Override
    public void setPadding(int left, int top, int right, int bottom) {
        if (getWidth() == 0) {
            super.setPadding(left, top, right, bottom);
            return;
        }
        anchor();
        float oldX = ax, oldY = ay;
        super.setPadding(left, top, right, bottom);
        anchor();
        if (!follow) {
            double[] d = unturn(ax - oldX, ay - oldY);
            cx += d[0] / ppw;
            cy += d[1] / ppw;
        }
        invalidate();
    }

    /** Screen position of a Web Mercator point (the map's turn included). */
    private float[] screen(double wx, double wy) {
        anchor();
        double dx = (wx - cx) * ppw, dy = (wy - cy) * ppw;
        double b = Math.toRadians(bearing), c = Math.cos(b), s = Math.sin(b);
        return new float[]{(float) (ax + dx * c + dy * s), (float) (ay - dx * s + dy * c)};
    }

    /** Web Mercator point under a screen position. */
    private double[] world(float sx, float sy) {
        anchor();
        double[] d = unturn(sx - ax, sy - ay);
        return new double[]{cx + d[0] / ppw, cy + d[1] / ppw};
    }

    /** The point under the finger (the one drawn on top when several are), or -1. */
    private int markerAt(float sx, float sy) {
        float grab = density * GRAB_DP;
        int best = -1;
        double bestD = grab;
        for (int i = markers.size() - 1; i >= 0; i--) {
            double[] m = markers.get(i);
            float[] p = screen(m[0], m[1]);
            double d = Math.hypot(p[0] - sx, p[1] - sy);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    /** Picks up, moves and puts down a point; true while a point is held. */
    private boolean drag(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                int hit = markerAt(e.getX(), e.getY());
                if (hit < 0) return false;
                dragging = hit;
                double[] m = markers.get(hit), w = world(e.getX(), e.getY());
                dragFromX = m[0];
                dragFromY = m[1];
                grabDx = m[0] - w[0];
                grabDy = m[1] - w[1];
                downX = e.getX();
                downY = e.getY();
                dragMoved = false;
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (dragging < 0) return false;
                if (!dragMoved && Math.hypot(e.getX() - downX, e.getY() - downY) > touchSlop) dragMoved = true;
                if (dragMoved) {
                    double[] w = world(e.getX(), e.getY());
                    double[] m = markers.get(dragging);
                    m[0] = w[0] + grabDx;
                    m[1] = w[1] + grabDy;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (dragging < 0) return false;
                int i = dragging;
                dragging = -1;
                double[] m = markers.get(i);
                if (dragMoved) {
                    if (listener != null) listener.onMarkerMoved(i, lat(m[1]), m[0] * 360 - 180);
                } else {
                    if (listener != null) listener.onMarkerTap(i);
                    performClick();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                if (dragging < 0) return false;
                double[] m = markers.get(dragging);
                m[0] = dragFromX;
                m[1] = dragFromY;
                dragging = -1;
                invalidate();
                return true;
            }
            default:
                return dragging >= 0; // a second finger while holding a point does nothing
        }
    }

    private static double lat(double wy) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * wy))));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) {
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        if (editable && drag(e)) return true;
        scaler.onTouchEvent(e);
        gestures.onTouchEvent(e);
        return true;
    }

    private void zoomAround(float fx, float fy, double factor) {
        anchor();
        double[] o = unturn(fx - ax, fy - ay);
        double ox = o[0], oy = o[1];
        double px = cx + ox / ppw, py = cy + oy / ppw;
        targetPpw = 0;
        zoomedByHand = true;
        ppw = Math.max(tilePx * 4, Math.min(tilePx * (1L << (MapTiles.MAX_ZOOM + 1)), ppw * factor));
        if (!follow) {
            cx = px - ox / ppw;
            cy = py - oy / ppw;
        }
        invalidate();
    }

    /** Starts drawing OpenStreetMap's map (the rider just accepted it). */
    public void showMap() {
        if (tiles == null) tiles = new MapTiles(getContext(), this::postInvalidateOnAnimation);
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (tiles != null) tiles.close();
        tiles = null;
        loader.shutdownNow();
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(night ? 0xFF1B1B1F : 0xFFF2EFE9);
        // ease the map's turn towards the rider's heading: no jumps from one fix to the next
        double turn = RoadNetwork.angleDiff(bearing, targetBearing);
        if (Math.abs(turn) > 0.3) {
            bearing = (bearing + turn * 0.18 + 360) % 360;
            postInvalidateOnAnimation();
        } else {
            bearing = targetBearing;
        }
        // and the zoom the navigation asks for
        if (targetPpw > 0) {
            double f = targetPpw / ppw;
            if (Math.abs(Math.log(f)) > 0.004) {
                ppw *= Math.pow(f, 0.15);
                postInvalidateOnAnimation();
            } else {
                ppw = targetPpw;
            }
        }
        anchor();
        float halfW = ax, halfH = ay;
        canvas.save();
        canvas.rotate((float) -bearing, ax, ay);
        int z = MapTiles.zoomFor(ppw, tilePx);
        boolean missing = tiles == null || drawMap(canvas, z);
        if (missing && z >= OFFLINE_FROM_ZOOM) drawOfflineRoads(canvas, halfW, halfH);
        if (!borderRings.isEmpty()) drawBorders(canvas, halfW, halfH);

        if (rx != null) {
            float step = density * 1.5f;
            path.reset();
            float lx = 0, ly = 0;
            for (int i = 0; i < rx.length; i++) {
                float x = (float) ((rx[i] - cx) * ppw + halfW), y = (float) ((ry[i] - cy) * ppw + halfH);
                if (i == 0) path.moveTo(x, y);
                else if (Math.abs(x - lx) >= step || Math.abs(y - ly) >= step) path.lineTo(x, y);
                else continue;
                lx = x;
                ly = y;
            }
            canvas.drawPath(path, casing);
            lx = (float) ((rx[0] - cx) * ppw + halfW);
            ly = (float) ((ry[0] - cy) * ppw + halfH);
            for (int i = 1; i < rx.length; i++) {
                float x = (float) ((rx[i] - cx) * ppw + halfW), y = (float) ((ry[i] - cy) * ppw + halfH);
                if (Math.abs(x - lx) < step && Math.abs(y - ly) < step && i < rx.length - 1) continue;
                // the part already ridden is grey
                line.setColor(rd != null && rd[i] <= ridden ? (night ? 0xFF5F5F66 : 0xFFB0B0B8) : segColour[i - 1]);
                canvas.drawLine(lx, ly, x, y, line);
                lx = x;
                ly = y;
            }
        }
        if (dirFromX == dirFromX) drawDirection(canvas, halfW, halfH);
        if (manX == manX) {
            dot(canvas, (float) ((manX - cx) * ppw + halfW), (float) ((manY - cy) * ppw + halfH), 7, 0xFFFFFFFF, 0xFF171717);
        }
        for (int i = 0; i < markers.size(); i++) {
            double[] m = markers.get(i);
            float x = (float) ((m[0] - cx) * ppw + halfW), y = (float) ((m[1] - cy) * ppw + halfH);
            int kind = (int) m[2];
            float grow = i == dragging && dragMoved ? 1.4f : 1; // a held point shows above the finger
            switch (kind) {
                case START: dot(canvas, x, y, 9 * grow, Ui.recordIdle(), 0xFFFFFFFF); break;
                case DEST: dot(canvas, x, y, 9 * grow, 0xFF171717, 0xFFFFFFFF); break;
                case VIA: {
                    dot(canvas, x, y, 10 * grow, 0xFFFFFFFF, 0xFF171717);
                    canvas.save();
                    canvas.rotate((float) bearing, x, y); // the number stays upright
                    canvas.drawText(String.valueOf((int) m[3]), x, y - (label.ascent() + label.descent()) / 2, label);
                    canvas.restore();
                    break;
                }
                default: dot(canvas, x, y, 6 * grow, 0xFFFFFFFF, 0xFF171717); break;
            }
        }
        if (posX == posX) {
            float x = (float) ((posX - cx) * ppw + halfW), y = (float) ((posY - cy) * ppw + halfH);
            if (posHeading == posHeading) {
                double h = Math.toRadians(posHeading);
                float r = density * 14;
                arrow.reset();
                arrow.moveTo(x + (float) (Math.sin(h) * r), y - (float) (Math.cos(h) * r));
                arrow.lineTo(x + (float) (Math.sin(h + 2.5) * r * 0.7), y - (float) (Math.cos(h + 2.5) * r * 0.7));
                arrow.lineTo(x + (float) (Math.sin(h - 2.5) * r * 0.7), y - (float) (Math.cos(h - 2.5) * r * 0.7));
                arrow.close();
                marker.setColor(0xFF1E88E5);
                canvas.drawPath(arrow, marker);
                ring.setColor(0xFFFFFFFF);
                canvas.drawPath(arrow, ring);
            } else {
                dot(canvas, x, y, 7, 0xFF1E88E5, 0xFFFFFFFF);
            }
        }
        canvas.restore();
        String c = tiles != null && !missing ? "© OpenStreetMap contributors" : Lang.t(R.string.map_roads_credit);
        canvas.drawText(c, getWidth() - getPaddingRight() - credit.measureText(c) - density * 6,
                getHeight() - getPaddingBottom() - density * 6, credit);
    }

    /** The round trip's direction: a dashed line from the start with an arrow head at the far end. */
    private void drawDirection(Canvas canvas, float halfW, float halfH) {
        float x0 = (float) ((dirFromX - cx) * ppw + halfW), y0 = (float) ((dirFromY - cy) * ppw + halfH);
        float x1 = (float) ((dirToX - cx) * ppw + halfW), y1 = (float) ((dirToY - cy) * ppw + halfH);
        double len = Math.hypot(x1 - x0, y1 - y0);
        if (len < density * 12) return;
        canvas.drawLine(x0, y0, x1, y1, dash);
        double a = Math.atan2(y1 - y0, x1 - x0), head = density * 12;
        arrow.reset();
        arrow.moveTo(x1, y1);
        arrow.lineTo((float) (x1 - head * Math.cos(a - 0.45)), (float) (y1 - head * Math.sin(a - 0.45)));
        arrow.lineTo((float) (x1 - head * Math.cos(a + 0.45)), (float) (y1 - head * Math.sin(a + 0.45)));
        arrow.close();
        marker.setColor(dash.getColor());
        canvas.drawPath(arrow, marker);
    }

    /** Screen pixels from the turning point to the farthest corner: what must be drawn when the map turns. */
    private double reach() {
        double w = getWidth(), h = getHeight();
        if (bearing == 0) return Math.max(Math.max(ax, w - ax), Math.max(ay, h - ay)) + 1;
        return Math.max(Math.hypot(Math.max(ax, w - ax), ay), Math.hypot(Math.max(ax, w - ax), h - ay)) + 1;
    }

    private void dot(Canvas canvas, float x, float y, float radiusDp, int fill, int edge) {
        float r = density * radiusDp;
        marker.setColor(fill);
        canvas.drawCircle(x, y, r, marker);
        ring.setColor(edge);
        canvas.drawCircle(x, y, r, ring);
    }

    /** OpenStreetMap's tiles; returns true when some had nothing to show (no network, not cached). */
    private boolean drawMap(Canvas canvas, int z) {
        int n = 1 << z;
        double size = ppw / n;
        // world pixels at the canvas origin; the tiles cover a circle round the turning point that holds the
        // whole screen, whichever way the map is turned
        double left = cx * ppw - ax, top = cy * ppw - ay;
        double reach = reach();
        int x0 = (int) Math.max(0, Math.floor((cx * ppw - reach) / size)), x1 = (int) Math.min(n - 1, Math.floor((cx * ppw + reach) / size));
        int y0 = (int) Math.max(0, Math.floor((cy * ppw - reach) / size)), y1 = (int) Math.min(n - 1, Math.floor((cy * ppw + reach) / size));
        Set<String> keys = new HashSet<>();
        for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) keys.add(MapTiles.key(z, x, y));
        tiles.frame(keys);
        boolean missing = false;
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                dst.set((int) Math.round(x * size - left), (int) Math.round(y * size - top),
                        (int) Math.round((x + 1) * size - left), (int) Math.round((y + 1) * size - top));
                Bitmap b = tiles.get(z, x, y);
                if (b != null) {
                    canvas.drawBitmap(b, null, dst, tilePaint);
                    continue;
                }
                boolean stood = false;
                for (int k = 1; k <= 4 && z - k >= 0; k++) {
                    Bitmap p = tiles.peek(z - k, x >> k, y >> k);
                    if (p == null) continue;
                    int sub = p.getWidth() >> k;
                    int sx = (x - ((x >> k) << k)) * sub, sy = (y - ((y >> k) << k)) * sub;
                    src.set(sx, sy, sx + sub, sy + sub);
                    canvas.drawBitmap(p, src, dst, tilePaint);
                    stood = true;
                    break;
                }
                if (!stood) missing = true;
            }
        }
        return missing;
    }

    /** The downloaded regions' roads under the view, loaded tile by tile in the background. */
    private void drawOfflineRoads(Canvas canvas, float halfW, float halfH) {
        double r = reach() / ppw;
        double north = lat(cy - r), south = lat(cy + r), west = (cx - r) * 360 - 180, east = (cx + r) * 360 - 180;
        int ty0 = RoadStore.tileY(south), ty1 = RoadStore.tileY(north);
        int tx0 = RoadStore.tileX(west), tx1 = RoadStore.tileX(east);
        if ((long) (ty1 - ty0 + 1) * (tx1 - tx0 + 1) > 100) return;
        int zoom = MapTiles.zoomFor(ppw, tilePx);
        for (int ty = ty0; ty <= ty1; ty++) {
            for (int tx = tx0; tx <= tx1; tx++) {
                String key = ty + "_" + tx;
                List<float[]> ways = roadTiles.get(key);
                if (ways == null) {
                    requestRoads(ty, tx, key);
                    continue;
                }
                for (float[] w : ways) {
                    int rank = (int) w[0];
                    if (zoom < 13 && rank > 4) continue; // small streets only when close
                    road.setStrokeWidth(density * (rank <= 1 ? 3.5f : rank <= 3 ? 2.5f : 1.4f));
                    road.setColor(roadColour(rank));
                    path.reset();
                    for (int i = 1; i + 1 < w.length; i += 2) {
                        float x = (float) ((w[i] - cx) * ppw + halfW), y = (float) ((w[i + 1] - cy) * ppw + halfH);
                        if (i == 1) path.moveTo(x, y);
                        else path.lineTo(x, y);
                    }
                    canvas.drawPath(path, road);
                }
            }
        }
    }

    private int roadColour(int rank) {
        if (night) return rank <= 1 ? 0xFFB8752E : rank <= 3 ? 0xFF8F8A6A : 0xFF5A5A60;
        return rank <= 1 ? 0xFFE8913A : rank <= 3 ? 0xFFF3D36B : 0xFFFFFFFF;
    }

    private void requestRoads(int ty, int tx, String key) {
        if (!store.hasAny(ty, tx) || !roadLoading.add(key)) return;
        loader.execute(() -> {
            List<float[]> ways = new ArrayList<>();
            for (RoadNetwork.RawWay w : store.load(ty, tx)) {
                float[] f = new float[1 + 2 * w.lats.length];
                f[0] = RoadNetwork.rank(w.highway);
                for (int i = 0; i < w.lats.length; i++) {
                    f[1 + 2 * i] = (float) MapTiles.x(w.lons[i]);
                    f[2 + 2 * i] = (float) MapTiles.y(w.lats[i]);
                }
                ways.add(f);
            }
            // bigger roads last, so they lie on top
            ways.sort((a, b) -> Float.compare(b[0], a[0]));
            roadTiles.put(key, ways);
            roadLoading.remove(key);
            main.post(this::invalidate);
        });
    }

    /** At night the map is turned dark like the ride map's. */
    private static ColorMatrixColorFilter darkMap() {
        ColorMatrix m = new ColorMatrix(new float[]{-1, 0, 0, 0, 255, 0, -1, 0, 0, 255, 0, 0, -1, 0, 255, 0, 0, 0, 1, 0});
        m.postConcat(new ColorMatrix(new float[]{-0.574f, 1.430f, 0.144f, 0, 0, 0.426f, 0.430f, 0.144f, 0, 0,
                0.426f, 1.430f, -0.856f, 0, 0, 0, 0, 0, 1, 0}));
        ColorMatrix dim = new ColorMatrix();
        dim.setScale(0.8f, 0.8f, 0.8f, 1);
        m.postConcat(dim);
        return new ColorMatrixColorFilter(m);
    }
}
