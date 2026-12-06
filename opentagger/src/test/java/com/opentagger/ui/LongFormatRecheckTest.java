package com.opentagger.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.opentagger.MetadataCache;
import com.opentagger.model.TagInfo;
import org.junit.Test;

/** Fichiers de 20 min ou plus « tagués » sans que l'écoute l'ait confirmé : revérifiés (demande du 2026-12-05). */
public class LongFormatRecheckTest {

    private static final long BEFORE = MainFrame.LONG_FORMAT_RECHECK_SINCE - 86_400_000L;
    private static final long AFTER  = MainFrame.LONG_FORMAT_RECHECK_SINCE + 60_000L;

    private static TagInfo tags(int sec, String recordingMbid) {
        TagInfo t = new TagInfo();
        t.artist = "T. Rex";
        t.title = "Talking to a Critic";
        t.durationSec = sec;
        t.recordingMbid = recordingMbid;
        return t;
    }

    @Test public void anotherToolsMbidOnALongFileIsRechecked() {
        assertTrue(MainFrame.needsLongFormatRecheck(tags(1535, "79e74c63"), null));
        assertTrue(MainFrame.needsLongFormatRecheck(tags(1535, "79e74c63"), new MetadataCache.HistoryRow("text", BEFORE)));
    }

    @Test public void theOldLongFormatFallbackIsRechecked() {
        assertTrue(MainFrame.needsLongFormatRecheck(tags(2177, ""), new MetadataCache.HistoryRow("unverified_tags", BEFORE)));
    }

    @Test public void listenedToOrSavedSinceIsNotRecheckedAgain() {
        assertFalse(MainFrame.needsLongFormatRecheck(tags(1535, "79e74c63"), new MetadataCache.HistoryRow("acoustid", BEFORE)));
        assertFalse(MainFrame.needsLongFormatRecheck(tags(2177, ""), new MetadataCache.HistoryRow("unverified_tags", AFTER)));
    }

    @Test public void aLongFileSavedOnShazamsWordAloneIsRechecked() {
        assertTrue(MainFrame.needsLongFormatRecheck(tags(3180, ""), new MetadataCache.HistoryRow("songrec", BEFORE)));
        assertTrue(MainFrame.needsLongFormatRecheck(tags(3180, "79e74c63"), new MetadataCache.HistoryRow("songrec", BEFORE)));
        assertFalse(MainFrame.needsLongFormatRecheck(tags(3180, ""), new MetadataCache.HistoryRow("songrec", AFTER)));
    }

    @Test public void shortFilesAndTagsThatNameNoRecordingAreLeftAlone() {
        assertFalse(MainFrame.needsLongFormatRecheck(tags(240, "79e74c63"), null));
        assertFalse(MainFrame.needsLongFormatRecheck(tags(3600, ""), null));
    }

    @Test public void aRemixOrAnEditNamesOneTrackButAContinuousMixDoesNot() {
        assertTrue(TaggingWorker.namesOneTrack("Mococa (Fernando Tessis Remix)"));
        assertTrue(TaggingWorker.namesOneTrack("Sweet Love (Blacksmith Remix)"));
        assertTrue(TaggingWorker.namesOneTrack("Satisfaction [Radio Edit]"));
        assertTrue(TaggingWorker.namesOneTrack("Promises feat. Sam Smith"));
        assertTrue(TaggingWorker.namesOneTrack("Gimme (Extended Version, Parts 1 & 2)"));   // Beck, 25 min (2026-12-06)
        assertTrue(TaggingWorker.namesOneTrack("Dark Star (2013 Remaster)"));
        assertFalse(TaggingWorker.namesOneTrack("For Lack of a Better Name (continuous mix)"));
        assertFalse(TaggingWorker.namesOneTrack("Defected in the House Amsterdam 09 (Continuous DJ Mix)"));
        assertFalse(TaggingWorker.namesOneTrack("Mix Bar Live 15 Aout 2015"));
        assertFalse(TaggingWorker.namesOneTrack("Episode 16 Saison 5"));
    }

    @Test public void anEpisodeNumberAloneIsAnEpisodeLabel() {
        assertTrue(TaggingWorker.isEpisodeLabel("Saison 1 -Episode 9"));
        assertTrue(TaggingWorker.isEpisodeLabel("Episode 16 Saison 5"));
        assertTrue(TaggingWorker.isEpisodeLabel("S06E01"));
        assertFalse(TaggingWorker.isEpisodeLabel("Funky Disco Mix Sessions Episode 16"));
        assertFalse(TaggingWorker.isEpisodeLabel("Saison des pluies"));
    }

    @Test public void withoutListeningTheMusicBrainzLengthMustBeTheSame() {
        assertTrue(TaggingWorker.sameLongLength(6442, 6440));            // Urban Soundtracks 107:20
        assertTrue(TaggingWorker.sameLongLength(1380, 1431));            // Dark Star 23:51, fichier 23:00
        assertTrue(TaggingWorker.sameLongLength(3000, 3000 + 150));      // 5 %
        assertFalse(TaggingWorker.sameLongLength(1800, 1200));           // 30 min contre 20 : FileEntry l'acceptait
        assertFalse(TaggingWorker.sameLongLength(1380, 1020));           // un autre soir de 17 min
        assertFalse(TaggingWorker.sameLongLength(1380, 0));              // durée inconnue
    }

    @Test public void shazamAloneDoesNotConfirmALongFileButAcoustIdDoes() {
        assertFalse("set de 53 min, Shazam sur un extrait, MB sans durée",
                TaggingWorker.longFormatConfirmed(MetadataCache.SOURCE_SONGREC, 3180, 0));
        assertFalse(TaggingWorker.longFormatConfirmed(MetadataCache.SOURCE_SONGREC, 3180, 330));
        assertTrue(TaggingWorker.longFormatConfirmed(MetadataCache.SOURCE_SONGREC, 1378, 1380));
        assertTrue(TaggingWorker.longFormatConfirmed(MetadataCache.SOURCE_ACOUSTID, 1500, 0));
        assertFalse(TaggingWorker.longFormatConfirmed("text", 1800, 1200));
    }
}
