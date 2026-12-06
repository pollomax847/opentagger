package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** « Compilation restaurée » (2026-12-06) : quand elle s'applique, et un contexte album cohérent quand elle s'applique. */
public class CompilationRestoreTest {

    @Test public void appliesWhenTheFoundReleaseIsAnotherAlbum() {
        assertTrue(TaggingWorker.compilationRestoreApplies("M6 Hits été 2021", "Phoenix", ""));
        assertTrue("aucune parution", TaggingWorker.compilationRestoreApplies("Tubes 2023", "", ""));
    }

    @Test public void notWhenTheFoundReleaseIsTheFilesOwnAlbum() {
        assertFalse(TaggingWorker.compilationRestoreApplies("Friday Night Lights", "Friday Night Lights", ""));
        assertFalse(TaggingWorker.compilationRestoreApplies("1989", "1989 (Deluxe)", ""));
    }

    @Test public void notWhenTheFoundReleaseIsACompilationOrTheFileHasNoAlbum() {
        assertFalse(TaggingWorker.compilationRestoreApplies("Tubes 2023", "NRJ Hits", "1"));
        assertFalse(TaggingWorker.compilationRestoreApplies("", "Phoenix", ""));
    }

    private static TagInfo foundOnSopranosAlbum() {
        TagInfo found = new TagInfo();
        found.artist = "Soprano"; found.title = "Près des étoiles"; found.recordingMbid = "rec";
        found.album = "Phoenix"; found.albumArtist = "Soprano"; found.albumArtistMbid = "soprano-id";
        found.albumArtistSort = "Soprano"; found.track = "1"; found.trackTotal = "15";
        found.releaseMbid = "rel-phoenix"; found.releaseGroupMbid = "rg-phoenix"; found.releaseTrackMbid = "rt";
        found.releaseType = "album";
        return found;
    }

    @Test public void theWholeAlbumContextComesFromTheFile() {
        TagInfo file = new TagInfo();
        file.album = "M6 Hits été 2021"; file.albumArtist = "Various Artists"; file.albumArtistMbid = "";
        file.track = "8"; file.trackTotal = "40"; file.discNo = "1"; file.isCompilation = "1";

        TagInfo best = foundOnSopranosAlbum();
        TaggingWorker.restoreCompilationAlbum(best, file, "M6 Hits été 2021", "Various Artists");

        assertEquals("M6 Hits été 2021", best.album);
        assertEquals("Various Artists", best.albumArtist);
        assertEquals("1", best.isCompilation);
        assertEquals("8", best.track);
        assertEquals("40", best.trackTotal);
        assertEquals("parution de Soprano retirée", "", best.releaseMbid);
        assertEquals("", best.releaseGroupMbid);
        assertEquals("", best.releaseTrackMbid);
        assertEquals("", best.albumArtistMbid);
        assertEquals("", best.releaseType);
        // le morceau, lui, reste celui trouvé
        assertEquals("Soprano", best.artist);
        assertEquals("Près des étoiles", best.title);
        assertEquals("rec", best.recordingMbid);
    }

    @Test public void aContributorReplacedByVariousArtistsTakesItsId() {
        TagInfo file = new TagInfo();
        file.album = "Vendée 93"; file.albumArtist = "Didier Barbelivien"; file.albumArtistMbid = "barbelivien-id";
        file.albumArtistSort = "Barbelivien, Didier"; file.track = "3";

        TagInfo best = foundOnSopranosAlbum();
        TaggingWorker.restoreCompilationAlbum(best, file, "Vendée 93", "Various Artists");

        assertEquals("Various Artists", best.albumArtist);
        assertEquals(TaggingWorker.VARIOUS_ARTISTS_MBID, best.albumArtistMbid);
        assertEquals("Various Artists", best.albumArtistSort);
        assertEquals("3", best.track);
    }
}
