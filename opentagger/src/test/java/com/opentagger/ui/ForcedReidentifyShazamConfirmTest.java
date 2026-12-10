package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import java.io.File;
import org.junit.Test;

/**
 * Ré-identification forcée : un résultat dont le titre ne correspond ni au nom du fichier ni aux anciens tags n'est pris
 * que si Shazam a entendu ce même morceau. Cas réels du 2026-12-10 (« Tout réidentifier »).
 */
public class ForcedReidentifyShazamConfirmTest {

    private static TagInfo t(String artist, String title) {
        TagInfo t = new TagInfo();
        t.artist = artist;
        t.title = title;
        return t;
    }

    private static String fnTitle(String name) {
        return TaggingWorker.parseFilename(new File("/x/" + name))[1];
    }

    @Test public void anotherSongThanTheNameAndTheTagsIsAContradiction() {
        assertTrue(TaggingWorker.titleContradictsInput(fnTitle("05 - Jazztronik - Amor (Amigosamba mix).mp3"),
                "Amor (Amigosamba mix)", "Hollywood"));
        assertTrue(TaggingWorker.titleContradictsInput(fnTitle("00 - The Beach Boys - How's About A Little Bit of Your Sweet Lovin'.mp3"),
                "How's About A Little Bit of Your Sweet Lovin'", "Beach Boy's Stomp"));
        assertTrue(TaggingWorker.titleContradictsInput(fnTitle("04 - Mon p'tit loup (Ça va faire mal) (2).mp3"),
                "Mon p'tit loup (Ça va faire mal)", "P'tit blues peinard"));
        assertTrue(TaggingWorker.titleContradictsInput(fnTitle("Crazy P - Walk Dance Talk Sing - 05 - Echo.mp3"),
                "Echo", "All I Ever Need"));
    }

    @Test public void theSameSongSpelledOtherwiseIsNoContradiction() {
        assertFalse(TaggingWorker.titleContradictsInput(fnTitle("02 - Ratatat - Party & Bullshit.mp3"),
                "Party & Bullshit", "Party and Bullshit"));
        assertFalse(TaggingWorker.titleContradictsInput(fnTitle("01 - Scratch the Upsetter - Cloak and Dagger.mp3"),
                "Cloak and Dagger", "Cloak & Dagger"));
        assertFalse(TaggingWorker.titleContradictsInput(fnTitle("Gabry Ponte - Dottor Jekill & Mister DJ - 07 - Maria (Corto Mix).mp3"),
                "", "Maria"));
    }

    @Test public void aReferenceThatHoldsTheFoundTitleIsNoContradiction() {
        assertFalse(TaggingWorker.titleContradictsInput("Cha", "07 Faul & Wad Ad vs. Pnau - Changes (radio mix)", "Changes (radio mix)"));
        assertFalse(TaggingWorker.titleContradictsInput("NOW Thats What I Call A Workou",
                "NOW Thats What I Call A Workout & 101 Running Songs & 100 Hits - Running Songs CD 1 - 03 - Outkast - Hey Ya", "Hey Ya!"));
        assertFalse(TaggingWorker.titleContradictsInput("D O D O", "Tayc - D O D O", "Dodo"));
        assertTrue("un autre titre reste une contradiction",
                TaggingWorker.titleContradictsInput("Celebrate Goo", "Kool and the Gang - Celebrate Good Times", "Celebration"));
    }

    @Test public void oneMatchingReferenceIsEnough() {
        // Le nom du fichier est juste, les anciens tags étaient faux : pas une contradiction.
        assertFalse(TaggingWorker.titleContradictsInput("Hollywood", "Amor (Amigosamba mix)", "Hollywood"));
    }

    @Test public void withoutAUsableReferenceNothingIsContradicted() {
        assertFalse(TaggingWorker.titleContradictsInput("Piste 2", "", "Schall (album version)"));
        assertFalse(TaggingWorker.titleContradictsInput("", "", "Hollywood"));
        assertFalse(TaggingWorker.titleContradictsInput("Track 04", "Untitled", "Hollywood"));
    }

    @Test public void shazamHearingTheSameSongConfirms() {
        assertTrue(TaggingWorker.shazamConfirms(t("Caribou", "All I Ever Need"), t("Caribou", "All I Ever Need")));
        assertTrue(TaggingWorker.shazamConfirms(t("AFROJACK & David Guetta", "Hero"), t("Afrojack & David Guetta", "Hero")));
        assertTrue(TaggingWorker.shazamConfirms(t("Bob Marley", "Stop The Train"), t("Bob Marley & The Wailers", "Stop the Train")));
        assertTrue(TaggingWorker.shazamConfirms(t("Kota the Friend", "Long Beach (feat. Hello O'shay & Alex Banin)"),
                t("KOTA the Friend", "Long Beach")));
        assertTrue(TaggingWorker.shazamConfirms(t("Cincinnati Pops Orchestra, Erich Kunzel & William Tritt", "Concerto in F: III. Allegro agitato"),
                t("William Tritt, Cincinnati Pops Orchestra, Erich Kunzel", "Concerto in F for Piano and Orchestra: III. Allegro agitato")));
        assertTrue(TaggingWorker.shazamConfirms(t("Elektrochemie LK", "Schall (Remix)"), t("Elektrochemie LK", "Schall (album version)")));
        assertTrue(TaggingWorker.shazamConfirms(t("DJ Frank", "The Inside (Extended Mix)"), t("Dj F.r.a.n.k.", "The Inside")));
    }

    @Test public void shazamHearingNothingOrAnotherSongDoesNotConfirm() {
        assertFalse(TaggingWorker.shazamConfirms(null, t("Truth Hurts feat. Dr. Dre", "Hollywood")));
        assertFalse(TaggingWorker.shazamConfirms(t("", ""), t("Truth Hurts feat. Dr. Dre", "Hollywood")));
        assertFalse(TaggingWorker.shazamConfirms(t("Carole Fredericks, J.J. Goldman & Michael Jones", "Il y a (Live du New Morning au Zénith 1994)"),
                t("Fredericks Goldman Jones", "P'tit blues peinard")));
        assertFalse(TaggingWorker.shazamConfirms(t("LOBBY", "Lobby Megamix"), t("Lobby", "Move On")));
    }
}
