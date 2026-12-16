package io.github.darthbob.kawanav;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SharedPlaceTest {

    private static final double E = 1e-7;

    @Test
    public void whatGoogleMapsShares() {
        String text = "Gasthaus Sonne\nhttps://maps.app.goo.gl/XvXukVhZNT7tQHY29";
        assertEquals("https://maps.app.goo.gl/XvXukVhZNT7tQHY29", SharedPlace.link(text));
        assertEquals("Gasthaus Sonne", SharedPlace.name(text));
        assertNull(SharedPlace.coords(text));
        assertTrue(SharedPlace.isShortLink(SharedPlace.link(text)));
        assertTrue(SharedPlace.mayOpen(SharedPlace.link(text)));
    }

    @Test
    public void theShortLinksForwardHasThePlace() {
        // what https://maps.app.goo.gl/… forwards to: the place (!3d!4d) can differ from the map's centre (@)
        String forward = "https://www.google.com/maps/place/M%C3%B6venpick+Hotel+and+Residences+Riyadh/@24.7640000,46.6530000,17z"
                + "/data=!3m1!4b1!4m9!3m8!1s0x3e2ee310aa8d2a99:0x6b3c7285c552b1ac!5m2!4m1!1i2!8m2!3d24.7640327!4d46.6532401"
                + "!16s%2Fg%2F11ny1g45b2?entry=tts&g_ep=EgoyMDI1MDkyOS4wIPu8ASoASAFQAw%3D%3D";
        assertArrayEquals(new double[]{24.7640327, 46.6532401}, SharedPlace.linkCoords(forward), E);
        assertEquals("Mövenpick Hotel and Residences Riyadh", SharedPlace.query(forward));
        assertFalse(SharedPlace.isShortLink(forward));
    }

    @Test
    public void theMapsCentreWhenThereIsNothingElse() {
        assertArrayEquals(new double[]{47.1410, 9.5209},
                SharedPlace.linkCoords("https://www.google.com/maps/@47.1410,9.5209,15z"), E);
    }

    @Test
    public void coordinatesInTheQuery() {
        assertArrayEquals(new double[]{47.14, -9.52}, SharedPlace.linkCoords("https://maps.google.com/?q=47.14,-9.52"), E);
        assertArrayEquals(new double[]{47.14, 9.52}, SharedPlace.linkCoords("https://www.google.com/maps/search/?api=1&query=47.14%2C9.52"), E);
        assertArrayEquals(new double[]{47.14, 9.52}, SharedPlace.linkCoords("https://www.google.com/maps/dir/?api=1&destination=47.14,9.52"), E);
        assertArrayEquals(new double[]{47.14, 9.52}, SharedPlace.linkCoords("https://www.google.com/maps/search/47.14,+9.52?entry=tts"), E);
        assertArrayEquals(new double[]{47.2, 9.6}, SharedPlace.linkCoords("https://www.google.com/maps/dir/47.1,9.5/47.2,9.6/@47.15,9.55,12z"), E);
    }

    @Test
    public void anAddressInTheLinkIsLookedUp() {
        String l = "https://maps.google.com/?q=Hauptstra%C3%9Fe+12,+9490+Vaduz&ftid=0x479b3:0x1";
        assertNull(SharedPlace.linkCoords(l));
        assertEquals("Hauptstraße 12, 9490 Vaduz", SharedPlace.query(l));
    }

    @Test
    public void geoLinks() {
        assertArrayEquals(new double[]{47.14, 9.52}, SharedPlace.linkCoords("geo:47.14,9.52"), E);
        assertArrayEquals(new double[]{47.14, 9.52}, SharedPlace.linkCoords("geo:47.14,9.52;u=35"), E);
        assertArrayEquals(new double[]{47.15, 9.53}, SharedPlace.linkCoords("geo:0,0?q=47.15,9.53(Sonne)"), E);
        assertNull(SharedPlace.linkCoords("geo:0,0?q=Hauptstrasse+12,+Vaduz"));
        assertEquals("Hauptstrasse 12, Vaduz", SharedPlace.query("geo:0,0?q=Hauptstrasse+12,+Vaduz"));
        assertEquals("Vaduz", SharedPlace.query("geo:0,0?q=Vaduz(Town)"));
        assertNull(SharedPlace.query("geo:47.14,9.52"));
    }

    @Test
    public void aDroppedPinsCoordinates() {
        assertArrayEquals(new double[]{47.141234, 9.520987},
                SharedPlace.coords("Dropped pin\nNear Vaduz\n47.141234, 9.520987\nhttps://maps.app.goo.gl/abc"), E);
        assertEquals("Dropped pin", SharedPlace.name("47.141234, 9.520987\nDropped pin"));
    }

    @Test
    public void nothingOrNonsense() {
        assertNull(SharedPlace.link("just some words"));
        assertNull(SharedPlace.coords("just some words"));
        assertNull(SharedPlace.coords(null));
        assertNull(SharedPlace.name("https://maps.app.goo.gl/abc"));
        assertNull(SharedPlace.linkCoords("https://www.google.com/maps/@95.1,9.5,15z"));
        assertFalse(SharedPlace.mayOpen("http://maps.app.goo.gl/abc"));
        assertFalse(SharedPlace.mayOpen("https://example.com/maps"));
        assertEquals("https://maps.app.goo.gl/abc", SharedPlace.link("Look here: https://maps.app.goo.gl/abc."));
    }
}
