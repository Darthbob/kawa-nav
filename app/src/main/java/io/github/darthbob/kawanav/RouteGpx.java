package io.github.darthbob.kawanav;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Routes as GPX 1.1, the file every route planner, navigation app and GPS device reads.
 *
 * <ul>
 * <li>A planned route ({@link #of(Route, String)}): its line as a track, the start, via points and
 *     destination as waypoints.</li>
 * <li>A saved route ({@link #of(SavedRoutes.Saved)}): a planned one as a GPX route (rte) through its
 *     points, which other apps plan again on their own maps, with its route kind and what it avoids
 *     as a KawaNav extension; one kept from a ride as a track (trk), the line itself.</li>
 * <li>Reading ({@link #parse}): KawaNav's own files back as they were; another app's route (rte) as a
 *     planned route through its points, a track (trk) or a route with very many points as a line to
 *     follow.</li>
 * </ul>
 * Plain Java.
 */
public final class RouteGpx {
    private RouteGpx() {}

    static final String NS = "https://github.com/Darthbob/kawa-nav";
    /** A GPX route with more points than this is a line drawn point by point, not a list of places. */
    static final int MAX_PLACES = 25;

    public static String of(Route r, String name) {
        StringBuilder sb = new StringBuilder(64 + r.lat.length * 48);
        head(sb, name, 0);
        for (int i = 0; i < r.asked.size(); i++) {
            double[] p = r.asked.get(i);
            String what = i == 0 ? "Start" : i == r.asked.size() - 1 ? "Destination" : "Via " + i;
            if (r.hidesVias() && i > 0 && i < r.asked.size() - 1) continue;
            sb.append(String.format(Locale.ROOT, "  <wpt lat=\"%.6f\" lon=\"%.6f\"><name>%s</name></wpt>\n", p[0], p[1], what));
        }
        sb.append("  <trk><name>").append(escape(name)).append("</name><trkseg>\n");
        for (int i = 0; i < r.lat.length; i++) {
            sb.append(String.format(Locale.ROOT, "    <trkpt lat=\"%.6f\" lon=\"%.6f\"/>\n", r.lat[i], r.lon[i]));
        }
        sb.append("  </trkseg></trk>\n</gpx>\n");
        return sb.toString();
    }

    /** A saved route as a file to share: a route through its points, or the line it keeps. */
    public static String of(SavedRoutes.Saved s) {
        StringBuilder sb = new StringBuilder(256 + (s.points.size() + s.track.size()) * 60);
        head(sb, s.name, s.created);
        if (s.isTrack()) {
            sb.append("  <trk><name>").append(escape(s.name)).append("</name><trkseg>\n");
            for (double[] t : s.track) {
                sb.append(String.format(Locale.ROOT, "    <trkpt lat=\"%.6f\" lon=\"%.6f\"/>\n", t[0], t[1]));
            }
            sb.append("  </trkseg></trk>\n");
        } else {
            sb.append("  <rte><name>").append(escape(s.name)).append("</name>\n");
            sb.append("    <extensions><kawanav:route profile=\"").append(s.kind.name())
                    .append("\" roundTrip=\"").append(s.roundTrip)
                    .append("\" avoidMotorways=\"").append(s.avoidMotorways)
                    .append("\" avoidTolls=\"").append(s.avoidTolls)
                    .append("\" avoidUnpaved=\"").append(s.avoidUnpaved)
                    .append(String.format(Locale.ROOT, "\" km=\"%.1f", s.km)).append("\"/></extensions>\n");
            for (Places.Place p : s.points) {
                sb.append(String.format(Locale.ROOT, "    <rtept lat=\"%.6f\" lon=\"%.6f\">", p.lat, p.lon));
                if (p.name != null && !p.name.isEmpty()) sb.append("<name>").append(escape(p.name)).append("</name>");
                sb.append("</rtept>\n");
            }
            sb.append("  </rte>\n");
        }
        sb.append("</gpx>\n");
        return sb.toString();
    }

    private static void head(StringBuilder sb, String name, long time) {
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<gpx version=\"1.1\" creator=\"KawaNav\" xmlns=\"http://www.topografix.com/GPX/1/1\" xmlns:kawanav=\"")
                .append(NS).append("\">\n");
        sb.append("  <metadata><name>").append(escape(name)).append("</name>");
        if (time > 0) sb.append("<time>").append(RideExport.iso(time)).append("</time>");
        sb.append("</metadata>\n");
    }

    /** A file name for the route that is safe on every phone. */
    public static String fileName(String name) {
        String base = name == null ? "" : name.replaceAll("[^\\p{L}\\p{N}._-]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "KawaNav_route";
        if (base.length() > 60) base = base.substring(0, 60);
        return base + ".gpx";
    }

    // ------------------------------------------------------------------ reading

    /** What a GPX file holds, as read. */
    static final class Content {
        String name = "";
        final List<double[]> track = new ArrayList<>();
        final List<Places.Place> routePoints = new ArrayList<>();
        final List<Places.Place> waypoints = new ArrayList<>();
        /** KawaNav's own options of the route, null in another app's file. */
        String profile;
        boolean roundTrip, avoidMotorways, avoidTolls, avoidUnpaved = true;
        /** The planned length KawaNav kept, 0 when unknown. */
        double km;
        /** Times of the track points (epoch ms, 0 when a point has none). */
        final List<Long> times = new ArrayList<>();
        /** Height of the track points (NaN when a point has none). */
        final List<Double> heights = new ArrayList<>();
        /** KawaNav's values of each track point (a ride's GPX: speed, rpm, gear…), by name; empty in others. */
        final List<java.util.Map<String, String>> values = new ArrayList<>();
    }

    /**
     * The route the file holds, to be saved; null when it holds none (fewer than two points). The name is
     * the file's own, else {@code fallbackName}.
     */
    public static SavedRoutes.Saved parse(String xml, String fallbackName) throws java.io.IOException {
        Content c = read(xml);
        SavedRoutes.Saved s = new SavedRoutes.Saved();
        s.name = c.name.isEmpty() ? fallbackName : c.name;
        boolean ours = c.profile != null;
        if (c.routePoints.size() >= 2 && (ours || c.routePoints.size() <= MAX_PLACES)) {
            s.points.addAll(c.routePoints);
            if (ours) {
                try {
                    s.kind = RouteProfile.Kind.valueOf(c.profile);
                } catch (IllegalArgumentException e) {
                    // a kind of a later version: the default
                }
                s.roundTrip = c.roundTrip;
                s.avoidMotorways = c.avoidMotorways;
                s.avoidTolls = c.avoidTolls;
                s.avoidUnpaved = c.avoidUnpaved;
                s.km = c.km;
            }
            // another app's route has no length on the roads until it is planned: the list shows none
            return s;
        }
        List<double[]> line = c.track.size() >= 2 ? c.track : new ArrayList<>();
        if (line.isEmpty() && c.routePoints.size() >= 2) {
            for (Places.Place p : c.routePoints) line.add(new double[]{p.lat, p.lon});
        }
        if (line.size() >= 2) {
            return trackRoute(s, line);
        }
        if (c.waypoints.size() >= 2 && c.waypoints.size() <= MAX_PLACES) {
            s.points.addAll(c.waypoints);
            return s;
        }
        return null;
    }

    /** A saved route that follows the line (kept within {@link TrackRoute#KEEP_M}). */
    static SavedRoutes.Saved trackRoute(SavedRoutes.Saved s, List<double[]> line) {
        s.track.addAll(TrackRoute.simplify(line, TrackRoute.KEEP_M));
        double[] a = s.track.get(0), b = s.track.get(s.track.size() - 1);
        s.points.add(new Places.Place("", a[0], a[1]));
        s.points.add(new Places.Place("", b[0], b[1]));
        s.km = TrackRoute.length(line) / 1000;
        s.roundTrip = false;
        return s;
    }

    /** Reads the file's tracks, route, waypoints and KawaNav's options. */
    static Content read(String xml) throws java.io.IOException {
        Content c = new Content();
        try {
            javax.xml.parsers.SAXParserFactory f = javax.xml.parsers.SAXParserFactory.newInstance();
            f.setNamespaceAware(false);
            // a GPX file has no business with a DTD: refusing one keeps entities out
            try {
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception e) {
                // not every parser knows the feature: the resolver below still answers nothing
            }
            javax.xml.parsers.SAXParser p = f.newSAXParser();
            org.xml.sax.XMLReader r = p.getXMLReader();
            r.setEntityResolver((publicId, systemId) -> new org.xml.sax.InputSource(new java.io.StringReader("")));
            r.setContentHandler(new Handler(c));
            r.parse(new org.xml.sax.InputSource(new java.io.StringReader(xml)));
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
            throw new java.io.IOException(e.getMessage(), e);
        }
        return c;
    }

    private static final class Handler extends org.xml.sax.helpers.DefaultHandler {
        private final Content c;
        private final StringBuilder text = new StringBuilder();
        /** The element names open, innermost last, without prefixes. */
        private final List<String> open = new ArrayList<>();
        private double lat = Double.NaN, lon = Double.NaN;
        private String pointName = "";
        private long time;
        private double ele = Double.NaN;
        private java.util.Map<String, String> values = new java.util.HashMap<>();

        Handler(Content c) {
            this.c = c;
        }

        private static String local(String qName) {
            int colon = qName.indexOf(':');
            return colon < 0 ? qName : qName.substring(colon + 1);
        }

        private String parent() {
            return open.size() >= 2 ? open.get(open.size() - 2) : "";
        }

        @Override
        public void startElement(String uri, String localName, String qName, org.xml.sax.Attributes a) {
            String n = local(qName);
            open.add(n);
            text.setLength(0);
            if (n.equals("trkpt") || n.equals("rtept") || n.equals("wpt")) {
                lat = number(a.getValue("lat"));
                lon = number(a.getValue("lon"));
                pointName = "";
                time = 0;
                ele = Double.NaN;
                values = new java.util.HashMap<>();
            } else if (n.equals("route") && qName.contains(":") && open.contains("extensions")) {
                c.profile = a.getValue("profile");
                c.roundTrip = Boolean.parseBoolean(a.getValue("roundTrip"));
                c.avoidMotorways = Boolean.parseBoolean(a.getValue("avoidMotorways"));
                c.avoidTolls = Boolean.parseBoolean(a.getValue("avoidTolls"));
                c.avoidUnpaved = !"false".equals(a.getValue("avoidUnpaved"));
                double km = number(a.getValue("km"));
                c.km = km == km && km > 0 ? km : 0;
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            text.append(ch, start, length);
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String n = local(qName);
            String parent = parent();
            String t = text.toString().trim();
            if (n.equals("name")) {
                if (parent.equals("trkpt") || parent.equals("rtept") || parent.equals("wpt")) pointName = t;
                else if (c.name.isEmpty() && (parent.equals("metadata") || parent.equals("trk") || parent.equals("rte"))) c.name = t;
            } else if (n.equals("time") && parent.equals("trkpt")) {
                time = parseTime(t);
            } else if (n.equals("ele") && parent.equals("trkpt")) {
                ele = number(t);
            } else if (qName.startsWith("kawanav:") && parent.equals("data") && open.contains("trkpt")) {
                values.put(n, t);
            } else if (lat == lat && lon == lon && Math.abs(lat) <= 90 && Math.abs(lon) <= 180) {
                if (n.equals("trkpt")) {
                    c.track.add(new double[]{lat, lon});
                    c.times.add(time);
                    c.heights.add(ele);
                    c.values.add(values);
                } else if (n.equals("rtept")) {
                    c.routePoints.add(new Places.Place(pointName, lat, lon));
                } else if (n.equals("wpt")) {
                    c.waypoints.add(new Places.Place(pointName, lat, lon));
                }
            }
            if (!open.isEmpty()) open.remove(open.size() - 1);
            text.setLength(0);
        }
    }

    static double number(String s) {
        if (s == null) return Double.NaN;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    /** An ISO-8601 time ("2024-05-01T10:15:30Z", with or without fractions or an offset); 0 when unreadable. */
    static long parseTime(String s) {
        try {
            return java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (Exception e) {
            try {
                return java.time.LocalDateTime.parse(s).toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
            } catch (Exception e2) {
                return 0;
            }
        }
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
