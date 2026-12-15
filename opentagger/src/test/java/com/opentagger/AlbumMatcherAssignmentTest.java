package com.opentagger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.util.Random;
import org.junit.Test;

/** Appariement optimal fichiers ↔ pistes (méthode hongroise), comme le lapjv de beets — 2026-12-15. */
public class AlbumMatcherAssignmentTest {

    @Test public void theSafestPairFirstWouldLeaveAFileWithoutATrack() {
        // Fichier 0 : piste 0 (10) ou piste 1 (8) ; fichier 1 : seulement la piste 0 (9). « Le plus sûr d'abord » donnait
        // la piste 0 au fichier 0 et laissait le fichier 1 sans rien.
        int[] a = AlbumMatcher.maxWeightAssignment(new double[][]{{10, 8}, {9, 0}});
        assertArrayEquals(new int[]{1, 0}, a);
    }

    @Test public void moreFilesThanTracks() {
        assertArrayEquals(new int[]{-1, 0, -1}, AlbumMatcher.maxWeightAssignment(new double[][]{{5}, {7}, {0}}));
    }

    @Test public void nothingPairs() {
        assertArrayEquals(new int[]{-1, -1}, AlbumMatcher.maxWeightAssignment(new double[][]{{0, 0, 0}, {0, 0, 0}}));
        assertArrayEquals(new int[0], AlbumMatcher.maxWeightAssignment(new double[0][0]));
    }

    @Test public void alwaysAsGoodAsTryingEveryAssignment() {
        Random rnd = new Random(42);
        for (int round = 0; round < 400; round++) {
            int rows = 1 + rnd.nextInt(5), cols = 1 + rnd.nextInt(5);
            double[][] w = new double[rows][cols];
            for (double[] r : w) for (int j = 0; j < cols; j++) r[j] = rnd.nextInt(3) == 0 ? 0 : rnd.nextInt(30);
            int[] a = AlbumMatcher.maxWeightAssignment(w);
            boolean[] used = new boolean[cols];
            double total = 0;
            for (int i = 0; i < rows; i++) {
                if (a[i] < 0) continue;
                assertEquals("colonne utilisée deux fois", false, used[a[i]]);
                used[a[i]] = true;
                total += w[i][a[i]];
            }
            assertEquals("round " + round, brute(w, 0, new boolean[cols]), total, 1e-6);
        }
    }

    private static double brute(double[][] w, int i, boolean[] used) {
        if (i == w.length) return 0;
        double best = brute(w, i + 1, used);   // ce fichier sans piste
        for (int j = 0; j < used.length; j++) {
            if (used[j] || w[i][j] <= 0) continue;
            used[j] = true;
            best = Math.max(best, w[i][j] + brute(w, i + 1, used));
            used[j] = false;
        }
        return best;
    }
}
