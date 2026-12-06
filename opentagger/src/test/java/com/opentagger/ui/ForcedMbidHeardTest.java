package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** En ré-identification forcée, l'identifiant déjà écrit n'est repris que si Shazam a entendu ce même morceau. */
public class ForcedMbidHeardTest {

    private static TagInfo song(String artist, String title) {
        TagInfo t = new TagInfo();
        t.artist = artist;
        t.title = title;
        return t;
    }

    @Test public void shazamHearingTheStoredSongConfirmsIt() {
        assertTrue(TaggingWorker.sameSong(song("LL COOL J", "We Rollin'"), song("LL Cool J", "We Rollin’")));
        assertTrue(TaggingWorker.sameSong(song("Charmes feat. Wiley", "Skank (Skank Out)"), song("Charmes feat. Wiley", "Skank")));
    }

    @Test public void anotherSongDoesNot() {
        assertFalse(TaggingWorker.sameSong(song("Dr. Dre", "The Next Episode (Instrumental)"), song("Alesso", "Take My Breath Away")));
        assertFalse(TaggingWorker.sameSong(song("Fedde Le Grand & Bluckther", "Skank (Bluckther Remix)"), song("Alesso", "Skank")));
    }

    @Test public void theSameArtistsOtherSongIsNotTheStoredSong() {
        assertFalse(TaggingWorker.sameSong(song("2 Colors", "Number One"), song("2 Colors", "You Look Like the Sun")));
        assertFalse(TaggingWorker.sameTitle("Number One", "You Look Like the Sun"));
        assertTrue(TaggingWorker.sameTitle("Dis-moi", "Dis moi"));
        assertTrue(TaggingWorker.sameTitle("Only Girl (In the World) (Mixin Marc radio mix)", "Only Girl (In the World)"));
    }

    @Test public void nothingHeardConfirmsNothing() {
        assertFalse(TaggingWorker.sameSong(null, song("Alesso", "Take My Breath Away")));
        assertFalse(TaggingWorker.sameSong(song("", ""), song("Alesso", "Take My Breath Away")));
    }
}
