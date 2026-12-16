package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.opentagger.MusicBrainzClient;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Test;

/** Dossier d'album en FLAC converti en MP3 avant taguage, source supprimée (2026-12-16). */
public class TranscodedAlbumPathTest {

    @Test
    public void aDecisionTakenOnTheFlacAppliesToItsConversion() {
        MusicBrainzClient.ReleaseTrack tr = new MusicBrainzClient.ReleaseTrack(1, 15, 16, "Nothing Compares",
                "The Weeknd", "rec", 222000, "art", "trk", null);
        Map<String, MusicBrainzClient.ReleaseTrack> byId = Map.of("/m/After Hours/15. Nothing Compares.flac", tr);
        assertSame(tr, TaggingWorker.trackOf(byId, "/m/After Hours/15. Nothing Compares.flac"));
        assertSame("converti : même chemin, autre extension", tr, TaggingWorker.trackOf(byId, "/m/After Hours/15. Nothing Compares.mp3"));
        assertNull(TaggingWorker.trackOf(byId, "/m/After Hours/16. Missed You.mp3"));
        assertEquals("/m/After Hours/15. Nothing Compares", TaggingWorker.withoutExtension("/m/After Hours/15. Nothing Compares.flac"));
        assertEquals("/m/Vol. 2/piste", TaggingWorker.withoutExtension("/m/Vol. 2/piste"));
    }

    @Test
    public void theVoteFingerprintsTheConvertedFileOnceTheFlacIsGone() throws Exception {
        Path dir = Files.createTempDirectory("ot-vote");
        try {
            Path mp3 = Files.createFile(dir.resolve("15. Nothing Compares.mp3"));
            String flac = dir.resolve("15. Nothing Compares.flac").toString();
            assertEquals(mp3.toFile(), TaggingWorker.currentFileOf(flac, "mp3"));
            assertEquals(new File(flac), TaggingWorker.currentFileOf(flac, null));         // pas de conversion configurée
            Path other = Files.createFile(dir.resolve("16. Missed You.flac"));
            assertEquals(other.toFile(), TaggingWorker.currentFileOf(other.toString(), "mp3"));   // encore là : inchangé
        } finally {
            try (var s = Files.list(dir)) { s.forEach(p -> p.toFile().delete()); }
            Files.deleteIfExists(dir);
        }
    }
}
