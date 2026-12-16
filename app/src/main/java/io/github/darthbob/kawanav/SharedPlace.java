package io.github.darthbob.kawanav;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A place shared with KawaNav (plain Java, tested in {@code SharedPlaceTest}): what Google Maps' Share
 * sends ("Name\nhttps://maps.app.goo.gl/…"), a Google Maps link or a {@code geo:} link. The place's
 * coordinates are read from the link; a short link has none and is opened first ({@link #isShortLink},
 * done by the planner: only its forward is read, see {@code PlannerActivity.resolve}).
 */
final class SharedPlace {

    private SharedPlace() {
    }

    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|geo:)[^\\s<>\"]+");
    /** The place itself in Google's long links: …!3d47.14!4d9.52… (the last pair is the place). */
    private static final Pattern DATA = Pattern.compile("!3d(-?\\d{1,2}(?:\\.\\d+)?)!4d(-?\\d{1,3}(?:\\.\\d+)?)");
    /** The map's centre in Google's long links: /@47.14,9.52,17z */
    private static final Pattern AT = Pattern.compile("@(-?\\d{1,2}\\.\\d+),(-?\\d{1,3}\\.\\d+)");
    /** "47.14,9.52", "47.14, 9.52", "47.14,+9.52" at the start of a text. */
    private static final Pattern PAIR = Pattern.compile("^\\s*(-?\\d{1,2}(?:\\.\\d+)?)\\s*,\\s*\\+?\\s*(-?\\d{1,3}(?:\\.\\d+)?)\\s*(?:\\(.*\\))?\\s*$");
    /** A "lat, lon" anywhere on a line of the shared text (a dropped pin). */
    private static final Pattern LINE_PAIR = Pattern.compile("(-?\\d{1,2}\\.\\d{3,})\\s*,\\s*(-?\\d{1,3}\\.\\d{3,})");
    private static final String[] COORD_KEYS = {"q", "query", "destination", "daddr", "ll", "sll", "center"};
    private static final String[] TEXT_KEYS = {"q", "query", "destination", "daddr"};

    /** The first link in a shared text, or null. */
    static String link(String text) {
        if (text == null) return null;
        Matcher m = URL.matcher(text);
        if (!m.find()) return null;
        String u = m.group();
        // a sentence's full stop or a closing bracket after the link
        while (u.endsWith(".") || u.endsWith(",") || u.endsWith(")") && !u.contains("(")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /** The shared text without its link: the place's name (its first line), or null. */
    static String name(String text) {
        if (text == null) return null;
        String rest = URL.matcher(text).replaceAll("\n");
        for (String line : rest.split("\\R")) {
            String l = line.trim();
            if (!l.isEmpty() && !LINE_PAIR.matcher(l).find()) return l.length() > 80 ? l.substring(0, 80) : l;
        }
        return null;
    }

    /** A link that names no place itself and forwards to one: Google's short links. */
    static boolean isShortLink(String link) {
        String host = host(link);
        if (host == null) return false;
        return host.equals("maps.app.goo.gl") || host.equals("goo.gl") || host.equals("g.co");
    }

    /** A link KawaNav may open to read its forward: a short link of Google Maps, over https. */
    static boolean mayOpen(String link) {
        return link != null && link.toLowerCase(Locale.ROOT).startsWith("https://") && isShortLink(link);
    }

    /** The place's {lat, lon} in a shared text or link, or null. */
    static double[] coords(String text) {
        if (text == null) return null;
        String link = link(text);
        if (link != null) {
            double[] c = linkCoords(link);
            if (c != null) return c;
        }
        // a dropped pin shares its coordinates as text
        Matcher m = LINE_PAIR.matcher(text);
        while (m.find()) {
            double[] c = valid(m.group(1), m.group(2));
            if (c != null) return c;
        }
        return null;
    }

    /** The place's {lat, lon} in a link, or null. */
    static double[] linkCoords(String link) {
        if (link == null) return null;
        String l = decode(link);
        if (l.regionMatches(true, 0, "geo:", 0, 4)) {
            String q = param(l, "q");
            double[] c = q == null ? null : pair(q);
            if (c != null) return c;
            int end = l.length();
            for (char ch : new char[]{'?', ';'}) {
                int i = l.indexOf(ch);
                if (i >= 0) end = Math.min(end, i);
            }
            c = pair(l.substring(4, end));
            // geo:0,0?q=an+address: no place in the link
            return c != null && (c[0] != 0 || c[1] != 0) ? c : null;
        }
        double[] best = null;
        Matcher m = DATA.matcher(l);
        while (m.find()) {
            double[] c = valid(m.group(1), m.group(2));
            if (c != null) best = c;
        }
        if (best != null) return best;
        for (String key : COORD_KEYS) {
            String v = param(l, key);
            double[] c = v == null ? null : pair(v);
            if (c != null) return c;
        }
        // /maps/place/47.14,9.52/… or /maps/search/47.14,+9.52 or the last stop of /maps/dir/…/47.14,9.52
        String path = path(l);
        if (path != null) {
            String[] parts = path.split("/");
            for (int i = parts.length - 1; i >= 0; i--) {
                if (parts[i].startsWith("@")) continue;
                double[] c = pair(parts[i]);
                if (c != null) return c;
            }
        }
        m = AT.matcher(l);
        if (m.find()) return valid(m.group(1), m.group(2));
        return null;
    }

    /** A place's name or address in a link, to look it up when the link has no coordinates; or null. */
    static String query(String link) {
        if (link == null) return null;
        String l = decode(link);
        if (l.regionMatches(true, 0, "geo:", 0, 4)) {
            String q = param(l, "q");
            return q == null || pair(q) != null ? null : clean(q);
        }
        for (String key : TEXT_KEYS) {
            String v = param(l, key);
            if (v != null && pair(v) == null && !v.trim().isEmpty()) return clean(v);
        }
        // /maps/place/Name+of+the+place/…
        String path = path(l);
        if (path != null) {
            String[] parts = path.split("/");
            for (int i = 0; i + 1 < parts.length; i++) {
                if (parts[i].equals("place") && pair(parts[i + 1]) == null && !parts[i + 1].startsWith("@")) return clean(parts[i + 1]);
            }
        }
        return null;
    }

    private static String clean(String s) {
        String t = s.replace('+', ' ').trim();
        // geo:0,0?q=Address(Label)
        int b = t.indexOf('(');
        if (b > 0 && t.endsWith(")")) t = t.substring(0, b).trim();
        return t.isEmpty() ? null : t;
    }

    private static double[] pair(String s) {
        Matcher m = PAIR.matcher(s.replace('+', ' '));
        return m.matches() ? valid(m.group(1), m.group(2)) : null;
    }

    private static double[] valid(String a, String b) {
        try {
            double lat = Double.parseDouble(a), lon = Double.parseDouble(b);
            if (Math.abs(lat) > 90 || Math.abs(lon) > 180) return null;
            return new double[]{lat, lon};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A value of the link's query (already decoded, '+' left as it is), or null. */
    private static String param(String link, String key) {
        int q = link.indexOf('?');
        if (q < 0) return null;
        String query = link.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equalsIgnoreCase(key)) return part.substring(eq + 1);
        }
        return null;
    }

    private static String path(String link) {
        int s = link.indexOf("://");
        if (s < 0) return null;
        int p = link.indexOf('/', s + 3);
        if (p < 0) return null;
        int end = link.length();
        for (char ch : new char[]{'?', '#'}) {
            int i = link.indexOf(ch, p);
            if (i >= 0) end = Math.min(end, i);
        }
        return link.substring(p + 1, end);
    }

    private static String host(String link) {
        try {
            String h = new URI(link).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static String decode(String s) {
        try {
            // keep '+' (a space in a query, but also a sign): decode only the %xx
            return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
