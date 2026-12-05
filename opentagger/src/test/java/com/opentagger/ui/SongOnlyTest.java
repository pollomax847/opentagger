package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** État « morceau seul » (2026-12-05) : quand il s'applique, et ce qu'il garde du fichier. */
public class SongOnlyTest {

    @Test public void appliesWhenTheFoundReleaseIsNotTheFoldersAlbum() {
        assertTrue(TaggingWorker.songOnlyApplies("Hits Total 2013", "Hits Total 2013", "Chilled"));
        assertTrue("aucune parution trouvée", TaggingWorker.songOnlyApplies("Vendée 93", "Vendée 93", ""));
    }

    @Test public void doesNotApplyWhenTheReleaseIsTheAlbumOrAnEditionOfIt() {
        assertFalse(TaggingWorker.songOnlyApplies("1989", "1989", "1989 (Deluxe)"));
        assertFalse(TaggingWorker.songOnlyApplies("Now That_s What I Call Running", "Now That_s What I Call Running",
                "Now That's What I Call Running"));
    }

    @Test public void doesNotApplyToAFileThatIsNotFromTheFoldersAlbum() {
        assertFalse("fichier sans album", TaggingWorker.songOnlyApplies("Hits Total 2013", "", "Chilled"));
        assertFalse("fichier égaré d'un autre album", TaggingWorker.songOnlyApplies("Hits Total 2013", "Bravo Hits 105", "Chilled"));
        assertFalse("dossier sans album", TaggingWorker.songOnlyApplies("", "Hits Total 2013", "Chilled"));
    }

    @Test public void keepsTheAlbumContextOfTheFileAndTheSongOfTheIdentification() {
        TagInfo file = new TagInfo();
        file.album = "Hits Total 2013"; file.albumArtist = "Various Artists"; file.track = "12"; file.trackTotal = "40";
        file.discNo = "2"; file.isCompilation = "1"; file.year = "2013"; file.releaseMbid = "";
        file.artist = "Passenger"; file.title = "Let her go";

        TagInfo found = new TagInfo();
        found.artist = "Passenger"; found.title = "Let Her Go"; found.recordingMbid = "rec"; found.isrc = "GB123";
        found.album = "All the Little Lights"; found.albumArtist = "Passenger"; found.track = "2"; found.trackTotal = "11";
        found.discNo = ""; found.year = "2012"; found.releaseMbid = "rel"; found.releaseGroupMbid = "rg"; found.label = "Nettwerk";

        TaggingWorker.keepAlbumOfFile(found, file);
        assertEquals("Hits Total 2013", found.album);
        assertEquals("Various Artists", found.albumArtist);
        assertEquals("12", found.track);
        assertEquals("40", found.trackTotal);
        assertEquals("2", found.discNo);
        assertEquals("1", found.isCompilation);
        assertEquals("2013", found.year);
        assertEquals("une parution qui n'est pas celle du fichier ne doit pas rester", "", found.releaseMbid);
        assertEquals("", found.releaseGroupMbid);
        assertEquals("", found.label);
        // Le morceau, lui, vient de l'identification.
        assertEquals("Let Her Go", found.title);
        assertEquals("rec", found.recordingMbid);
        assertEquals("GB123", found.isrc);
    }

    @Test public void everyAlbumLevelFieldExists() {
        TaggingWorker.keepAlbumOfFile(new TagInfo(), new TagInfo());   // lève une erreur si un nom de champ est faux
        for (String f : TaggingWorker.ALBUM_LEVEL_FIELDS) assertFalse(f, f.isBlank());
    }

    @Test public void attachingAReleaseEndsSongOnlyAndCopyKeepsTheFlag() {
        TagInfo t = new TagInfo();
        t.songOnly = true;
        assertTrue(t.copy().songOnly);
        var track = new com.opentagger.MusicBrainzClient.ReleaseTrack(1, 3, 10, "Song", "Band", "rec", 200_000, "", "", "");
        var tl = new com.opentagger.MusicBrainzClient.ReleaseTracklist("rel", "Album", "Band", "", "2001", "", false,
                java.util.List.of(track), "", "", "Official", "", "", "", "", "", "2001", null);
        TaggingWorker.applyTrackOfRelease(t, tl, track);
        assertFalse(t.songOnly);
        assertEquals("Album", t.album);
    }
}
