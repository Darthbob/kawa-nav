package io.github.darthbob.kawanav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * How many road points a conversion round takes: sized to the heap the phone gives the app, so a small
 * heap means more rounds rather than an OutOfMemory, and a big one fewer rounds.
 */
public class PbfRoundsTest {

    private static final long MB = 1024 * 1024;

    @Test
    public void aLargeHeapOf512MbGivesTheEightMillionPointsOfEarlierVersions() {
        assertEquals(8 * MB, PbfImporter.roundRefsFor(512 * MB));
    }

    @Test
    public void aSmallerHeapTakesSmallerRounds() {
        assertEquals(4 * MB, PbfImporter.roundRefsFor(256 * MB));
        assertEquals("never below a million: a round costs a pass over the file", 1_000_000, PbfImporter.roundRefsFor(16 * MB));
    }

    @Test
    public void aBiggerHeapTakesBiggerRoundsUpToACap() {
        assertEquals(16 * MB, PbfImporter.roundRefsFor(1024 * MB));
        assertEquals(32_000_000, PbfImporter.roundRefsFor(8 * 1024 * MB));
    }

    @Test
    public void theRoundsCoverEveryIdOnceAndTakeAboutAsManyPointsEach() {
        PbfImporter.IdSample sample = new PbfImporter.IdSample();
        long[] ids = new long[3_000_000];
        java.util.Random rnd = new java.util.Random(1);
        for (int i = 0; i < ids.length; i++) {
            // dense low ids, a sparse tail: like OpenStreetMap, where old nodes have low ids
            ids[i] = rnd.nextInt(4) == 0 ? 5_000_000_000L + rnd.nextInt(1_000_000_000) : rnd.nextInt(2_000_000);
            sample.add(ids[i]);
        }
        int rounds = 7;
        long[] b = PbfImporter.roundBounds(sample.sorted(), rounds);
        assertEquals(Long.MIN_VALUE, b[0]);
        assertEquals(Long.MAX_VALUE, b[rounds]);
        int[] per = new int[rounds];
        for (long id : ids) {
            int k = 0;
            while (!(id >= b[k] && id < b[k + 1])) k++; // exactly one round, as the bounds ascend
            per[k]++;
        }
        for (int k = 0; k < rounds; k++) {
            assertTrue("round " + k + " has " + per[k], Math.abs(per[k] - ids.length / rounds) < ids.length / rounds / 20);
        }
    }

    @Test
    public void theSampleStaysEvenlySpreadAndSmall() {
        PbfImporter.IdSample sample = new PbfImporter.IdSample();
        int n = 5 * PbfImporter.IdSample.CAP;
        for (int i = 0; i < n; i++) sample.add(i);
        long[] s = sample.sorted();
        assertTrue(s.length <= PbfImporter.IdSample.CAP && s.length >= PbfImporter.IdSample.CAP / 4);
        assertEquals("from the start", 0, s[0]);
        assertTrue("to the end", s[s.length - 1] > n - n / 100);
        assertEquals("one round: everything", Long.MAX_VALUE, PbfImporter.roundBounds(s, 1)[1]);
    }

    @Test
    public void anEmptySampleStillGivesValidRounds() {
        long[] b = PbfImporter.roundBounds(new long[0], 3);
        assertEquals(Long.MIN_VALUE, b[0]);
        assertEquals(Long.MAX_VALUE, b[3]);
    }
}
