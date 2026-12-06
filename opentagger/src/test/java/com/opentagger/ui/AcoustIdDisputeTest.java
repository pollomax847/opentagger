package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.model.TagInfo;
import org.junit.Test;

/** AcoustID contredit le fichier, et Shazam entend encore autre chose : trois avis différents, le fichier va en revue au lieu
 *  d'être identifié à 100 d'après AcoustID (cas réels des 2026-12-05/06). */
public class AcoustIdDisputeTest {

    private static TagInfo t(String artist, String title) {
        TagInfo t = new TagInfo();
        t.artist = artist;
        t.title = title;
        return t;
    }

    @Test public void aThirdSongIsADispute() {
        assertTrue(TaggingWorker.disputes(t("Morsy & John Spinosa", "Never Stop (Radio Edit)"),
                t("Mighty Dub Katz", "Just Another Groove (original mix)")));
        assertTrue(TaggingWorker.disputes(t("Jeffrey Jey Bartle", "Siebtes Modul Tag 43 bis 49"),
                t("Quantic & Alice Russell", "Magdalena (reprise)")));
        assertTrue(TaggingWorker.disputes(t("Aaron Smith", "Dancin (feat. Luvli) [Krono Remix]"),
                t("Ariana DeBose & Original Broadway Cast of Summer", "Bad Girls")));
        assertTrue(TaggingWorker.disputes(t("Logjiask", "Starlight Voltage"), t("Clark", "Nostalgic Oblong")));
        assertTrue(TaggingWorker.disputes(t("Kerri Chandler", "Atmosphere (The Lost Dubs)"),
                t("Urban Soul", "Sex on My Mind (DJ Pierre mix)")));
    }

    @Test public void theSameArtistIsNoDispute() {
        assertFalse(TaggingWorker.disputes(t("2Pac", "Untouchable (feat. Yaki Kadafi)"), t("2Pac", "[Outro]")));
    }

    @Test public void shazamHearingTheAcoustIdSongIsNoDispute() {
        assertFalse(TaggingWorker.disputes(t("Copyright", "He Is (feat. Song Williamson) [Ferrer & Sydenham Inc Vox mix]"),
                t("Copyright feat. Song Williamson", "He Is (Ferrer & Sydenham Inc Vox mix)")));
        assertFalse(TaggingWorker.disputes(t("Aim", "Sail (Rae & Christian Remix)"),
                t("Aim feat. Kate Rogers", "Sail (Rae & Christian remix)")));
        assertFalse(TaggingWorker.disputes(t("Rune RK", "Calabria (Firebeatz Remix)"), t("Kaner", "Calabria")));
    }

    @Test public void aShazamExcerptCannotJudgeALongRecordingOfTheSameLength() {
        assertFalse("75:50 contre 75:50 (Gareth Emery, mix continu)", TaggingWorker.shazamCanJudge(4550, 4550));
        assertTrue("morceau de 3 min", TaggingWorker.shazamCanJudge(190, 192));
        assertTrue("format long d'une autre durée", TaggingWorker.shazamCanJudge(4550, 3000));
    }
}
