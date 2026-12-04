package com.opentagger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * Redémarrages automatiques (2026-12-04) : relancer sur « RAM disponible < 15 % » seul faisait redémarrer
 * l'appli — et tout rescanner — alors que la moitié du swap était libre et qu'earlyoom n'aurait rien tué.
 * La règle suit maintenant earlyoom : RAM basse ET swap presque plein.
 */
public class SelfHealthMonitorTest {

    private static final long GB = 1024L * 1024; // en kio
    private static final long TOTAL = 31 * GB, SWAP = 8 * GB;

    @Test public void lowRamButSwapHalfFreeDoesNotRestart() {
        // Cas réel du 2026-12-04 17:33 : 3,7 % de RAM disponible, swap à moitié libre, appli à 8,5 Go.
        assertNull(SelfHealthMonitor.restartReason(8 * GB + GB / 2, TOTAL, TOTAL * 37 / 1000, SWAP, SWAP / 2));
    }

    @Test public void lowRamAndSwapNearlyFullRestarts() {
        assertNotNull(SelfHealthMonitor.restartReason(8 * GB, TOTAL, TOTAL * 5 / 100, SWAP, SWAP * 10 / 100));
    }

    @Test public void noSwapMeansRamAloneDecides() {
        assertNotNull(SelfHealthMonitor.restartReason(8 * GB, TOTAL, TOTAL * 8 / 100, 0, 0));
        assertNull(SelfHealthMonitor.restartReason(8 * GB, TOTAL, TOTAL * 13 / 100, 0, 0));
    }

    @Test public void smallAppNeverRestartsForOthersMemory() {
        // Un autre programme (Lidarr, Picard…) remplit la machine : relancer une appli de 1 Go ne libère rien.
        assertNull(SelfHealthMonitor.restartReason(GB, TOTAL, TOTAL * 2 / 100, SWAP, SWAP * 2 / 100));
    }

    @Test public void ownRssAboveLimitRestartsWhateverTheSystem() {
        assertNotNull(SelfHealthMonitor.restartReason(13 * GB, TOTAL, TOTAL / 2, SWAP, SWAP));
    }

    @Test public void unknownValuesNeverRestart() {
        assertNull(SelfHealthMonitor.restartReason(-1, -1, -1, -1, -1));
        assertNull(SelfHealthMonitor.restartReason(8 * GB, TOTAL, TOTAL * 5 / 100, SWAP, -1));
    }

    @Test public void parsesMeminfo() {
        String text = "MemTotal:       32562916 kB\nMemFree:          412000 kB\nMemAvailable:    1204800 kB\n"
                + "Buffers:            1000 kB\nSwapCached:        1000 kB\nSwapTotal:       8388604 kB\nSwapFree:        4194300 kB\n";
        assertArrayEquals(new long[] {32562916, 1204800, 8388604, 4194300}, SelfHealthMonitor.parseMeminfo(text));
    }
}
