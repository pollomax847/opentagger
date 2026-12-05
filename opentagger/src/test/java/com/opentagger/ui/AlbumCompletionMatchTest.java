package com.opentagger.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Complétion d'albums : quand un fichier peut recevoir une piste sans avoir été écouté (cas réels du 2026-12-05). */
public class AlbumCompletionMatchTest {

    private static boolean elsewhere(String title, String artist, int sec, String trackTitle, String trackArtist, int trackSec) {
        return AlbumCompletionWorker.plausible(title, artist, sec, false, true, trackTitle, trackArtist, trackSec * 1000);
    }

    @Test
    public void aSharedWordIsNotTheSameTitle() {
        assertFalse(AlbumCompletionWorker.sameTitle("Light", "Green Light"));
        assertFalse(AlbumCompletionWorker.sameTitle("Burn", "Ganja Burn"));
        assertFalse(AlbumCompletionWorker.sameTitle("Je Porte Mon Coeur Sur Ma Main", "Sur ma joue"));
        assertFalse(AlbumCompletionWorker.sameTitle("The Man I Love", "I’m the Man"));
        assertFalse(AlbumCompletionWorker.sameTitle("Red", "Red Bottoms"));
    }

    @Test
    public void theVersionMustMatchToo() {
        assertFalse(AlbumCompletionWorker.sameTitle("Tik Tok (fred Falke Radio Edit)", "Tik Tok"));
        assertFalse(AlbumCompletionWorker.sameTitle("Beachball (vocal Radio Edit)", "Beachball"));
        assertFalse(AlbumCompletionWorker.sameTitle("Untouchable", "Untouchable (Swizz Beatz remix)"));
        assertFalse(AlbumCompletionWorker.sameTitle("Barbra Streisand (HK mix)", "Barbra Streisand (Afrojack Ducky mix)"));
    }

    @Test
    public void sameTitleIgnoresCasePunctuationAndFeaturing() {
        assertTrue(AlbumCompletionWorker.sameTitle("Stop", "Stop"));
        assertTrue(AlbumCompletionWorker.sameTitle("Don't Let Me Be the Last to Know", "Don’t Let Me Be the Last to Know"));
        assertTrue(AlbumCompletionWorker.sameTitle("Do It, Do It, Do It (feat. Sako)", "Do It, Do It, Do It"));
        assertTrue(AlbumCompletionWorker.sameTitle("Rock & Roll", "Rock and Roll"));
        assertTrue(AlbumCompletionWorker.sameTitle("Born To Bounce (Music Is My Destiny) [Video Edit]",
                "Born to Bounce (Music Is My Destiny) (video edit)"));
    }

    @Test
    public void elsewhereInTheLibraryArtistAndLengthMustBothAgree() {
        assertTrue(elsewhere("Follow You", "Nitrous Oxide", 245, "Follow You", "Nitrous Oxide", 247));
        assertFalse("durée inconnue", elsewhere("Follow You", "Nitrous Oxide", 0, "Follow You", "Nitrous Oxide", 247));
        assertFalse("artiste inconnu", elsewhere("Follow You", "", 245, "Follow You", "Nitrous Oxide", 247));
        assertFalse("autre artiste", elsewhere("Mercy", "Shawn Mendes", 208, "Mercy", "Madame Monsieur", 210));
        assertFalse("autre durée", elsewhere("Tik Tok", "Kesha", 320, "Tik Tok", "Kesha", 200));
        assertFalse("Various Artists ne prouve rien",
                elsewhere("Follow You", "Various Artists", 245, "Follow You", "Nitrous Oxide", 247));
        assertTrue("l'un contient l'autre", elsewhere("Help!", "Beatles", 138, "Help!", "The Beatles", 139));
    }

    @Test
    public void besideTheAlbumNameAloneIsEnoughButNothingMayContradict() {
        assertTrue(AlbumCompletionWorker.plausible("Intro", "", 0, true, false, "Intro", "Drake", 95_000));
        assertFalse(AlbumCompletionWorker.plausible("Intro", "", 300, true, false, "Intro", "Drake", 95_000));
        assertFalse(AlbumCompletionWorker.plausible("Intro", "Eminem", 0, true, false, "Intro", "Drake", 95_000));
    }

    @Test
    public void aFileNotYetListenedToWaitsForItsFingerprintUnlessItSitsWithTheAlbum() {
        assertFalse(AlbumCompletionWorker.plausible("Follow You", "Nitrous Oxide", 245, false, false,
                "Follow You", "Nitrous Oxide", 247_000));
        assertTrue(AlbumCompletionWorker.plausible("Follow You", "Nitrous Oxide", 245, true, false,
                "Follow You", "Nitrous Oxide", 247_000));
    }

    @Test
    public void artistAndTitleFromTheFileName() {
        assertEquals("Elsa", AlbumCompletionWorker.filenameArtist("02 - Elsa - Je Porte Mon Coeur Sur Ma Main.mp3"));
        assertEquals("", AlbumCompletionWorker.filenameArtist("13 - Plastic Beach.mp3"));
        assertEquals("Britney Spears", AlbumCompletionWorker.filenameArtist(
                "Britney Spears - Greatest Hits My Prerogative - 12 - Don’t Let Me Be the Last to Know.mp3"));
        assertEquals("Don’t Let Me Be the Last to Know", AlbumCompletionWorker.filenameTitle(
                "Britney Spears - Greatest Hits My Prerogative - 12 - Don’t Let Me Be the Last to Know.mp3"));
        assertEquals("Je Porte Mon Coeur Sur Ma Main",
                AlbumCompletionWorker.filenameTitle("02 - Elsa - Je Porte Mon Coeur Sur Ma Main.mp3"));
    }
}
