package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Contributions envoyées par lots après l'enregistrement, comme Picard (2026-12-10). */
public class ContributionQueueTest {

    private Path dir;
    private final List<String> calls = new ArrayList<>();

    /** Faux envois : AcoustID répond selon {@code acoustIdAnswer}, MusicBrainz refuse ce qui contient {@code badMbid}. */
    private final class FakeSender implements ContributionQueue.Sender {
        java.util.function.Function<List<AcoustIdSubmitter.Fingerprinted>, AcoustIdSubmitter.BatchOutcome> acoustIdAnswer;
        String badMbid = "";
        int mbStatus = 400;

        @Override public AcoustIdSubmitter.BatchOutcome acoustId(List<AcoustIdSubmitter.Fingerprinted> items) {
            calls.add("acoustid " + items.size());
            return acoustIdAnswer.apply(items);
        }
        @Override public void mbTags(Map<String, List<String>> byRecording) throws Exception {
            calls.add("tags " + byRecording);
            if (byRecording.containsKey(badMbid)) throw new MusicBrainzOAuth.HttpError(mbStatus, "refusé");
        }
        @Override public void mbRatings(Map<String, Integer> byRecording) { calls.add("ratings " + byRecording); }
        @Override public void mbCollection(List<String> releases) { calls.add("collection " + releases); }
    }

    private FakeSender sender;

    @Before public void setUp() throws Exception {
        dir = Files.createTempDirectory("otcontrib");
        sender = new FakeSender();
        ContributionQueue.useForTests(dir, sender);
    }

    @After public void tearDown() {
        ContributionQueue.useForTests(null, null);
    }

    private static ContributionQueue.FpItem fp(long id, String mbid) {
        return new ContributionQueue.FpItem(id, "/m/" + id + ".mp3", "AQAAfingerprint" + id, 200, mbid);
    }

    private static ContributionQueue.MbItem mb(long id, String mbid, String... tags) {
        return new ContributionQueue.MbItem(id, mbid, List.of(tags), 0, "");
    }

    @Test public void onlyRecordingsFoundWithoutAcoustIdAndOfTheSameLengthAreSent() {
        assertTrue(ContributionQueue.fingerprintWorthSending("songrec", "AQAA", 200, 215));
        assertTrue(ContributionQueue.fingerprintWorthSending("discid", "AQAA", 200, 230));
        assertFalse("autre durée", ContributionQueue.fingerprintWorthSending("songrec", "AQAA", 200, 245));
        assertFalse("durée MusicBrainz inconnue", ContributionQueue.fingerprintWorthSending("songrec", "AQAA", 200, 0));
        assertFalse("recherche texte, rien vérifié", ContributionQueue.fingerprintWorthSending("text", "AQAA", 200, 200));
        assertFalse("AcoustID la connaît déjà", ContributionQueue.fingerprintWorthSending("acoustid", "AQAA", 200, 200));
        assertFalse("pas d'empreinte", ContributionQueue.fingerprintWorthSending("songrec", "", 200, 200));
    }

    @Test public void theQueueSurvivesARestart() {
        ContributionQueue.enqueue(fp(1, "rec-a"));
        ContributionQueue.enqueue(mb(2, "rec-b", "House", "Party"));
        ContributionQueue.useForTests(dir, sender);          // « redémarrage » : tout relu depuis le disque
        assertEquals(1, ContributionQueue.pendingFingerprints());
        assertEquals(1, ContributionQueue.pendingMusicBrainz());
    }

    @Test public void sentKnownAndRefusedFingerprintsLeaveTheQueueTheUnsentOnesStay() throws Exception {
        for (long i = 1; i <= 4; i++) ContributionQueue.enqueue(fp(i, "rec-" + i));
        sender.acoustIdAnswer = items -> new AcoustIdSubmitter.BatchOutcome(List.of(
                new AcoustIdSubmitter.Sent(items.get(0).id(), true, false, "pending"),
                new AcoustIdSubmitter.Sent(items.get(1).id(), true, true, "déjà connue"),
                new AcoustIdSubmitter.Sent(items.get(2).id(), false, false, "invalid fingerprint")),
                "AcoustID injoignable");
        String msg = ContributionQueue.flush(true);
        assertTrue(msg, msg.contains("1 empreinte(s) envoyée(s)"));
        assertTrue(msg, msg.contains("1 déjà connue(s)"));
        assertTrue(msg, msg.contains("1 refusée(s)"));
        assertTrue(msg, msg.contains("nouvel essai"));
        assertEquals("la 4e n'a pas été traitée : elle attend", 1, ContributionQueue.pendingFingerprints());
        ContributionQueue.useForTests(dir, sender);
        assertEquals("et elle est encore là après un redémarrage", 1, ContributionQueue.pendingFingerprints());
    }

    @Test public void aFailedRequestWaitsBeforeTheNextAutomaticTry() {
        ContributionQueue.enqueue(fp(1, "rec-1"));
        sender.acoustIdAnswer = items -> new AcoustIdSubmitter.BatchOutcome(List.of(), "réseau");
        ContributionQueue.flush(false);
        calls.clear();
        assertNull("attente d'une minute au moins : rien d'envoyé", ContributionQueue.flush(false));
        assertTrue(calls.isEmpty());
        ContributionQueue.flush(true);                        // le bouton, lui, n'attend pas
        assertEquals(List.of("acoustid 1"), calls);
    }

    @Test public void musicBrainzTagsOfManyRecordingsGoInOneRequest() throws Exception {
        ContributionQueue.MbOutcome out = ContributionQueue.sendMb(List.of(
                mb(1, "rec-a", "House"), mb(2, "rec-b", "Trance"), mb(3, "rec-a", "house", "Party")), sender);
        assertNull(out.retryError());
        assertEquals(3, out.settled().size());
        assertEquals(List.of("tags {rec-a=[House, Party], rec-b=[Trance]}"), calls);
    }

    @Test public void oneRefusedRecordingDoesNotStopTheOthers() {
        sender.badMbid = "rec-bad";
        ContributionQueue.MbOutcome out = ContributionQueue.sendMb(List.of(
                mb(1, "rec-a", "House"), mb(2, "rec-bad", "Trance"), mb(3, "rec-c", "Party"), mb(4, "rec-d", "Funk")), sender);
        assertNull(out.retryError());
        assertEquals(4, out.settled().size());
        assertEquals(1, out.dropped().size());
        assertTrue(out.dropped().get(0).startsWith("rec-bad"));
    }

    @Test public void aBusyServerKeepsEverythingForLater() {
        sender.badMbid = "rec-a";
        sender.mbStatus = 503;
        ContributionQueue.MbOutcome out = ContributionQueue.sendMb(List.of(mb(1, "rec-a", "House"), mb(2, "rec-b", "Trance")), sender);
        assertTrue(out.settled().isEmpty());
        assertTrue(out.retryError(), out.retryError().contains("refusé"));
    }

    @Test public void tagsXmlCarriesEveryRecording() {
        String xml = MusicBrainzOAuth.tagsXml(new java.util.LinkedHashMap<>(Map.of("rec-a", List.of("House & Garage"))));
        assertTrue(xml, xml.contains("<recording id=\"rec-a\"><user-tag-list><user-tag><name>House &amp; Garage</name>"));
        String ratings = MusicBrainzOAuth.ratingsXml(new java.util.LinkedHashMap<>(Map.of("rec-a", 4)));
        assertTrue(ratings, ratings.contains("<recording id=\"rec-a\"><user-rating>80</user-rating></recording>"));
    }
}
