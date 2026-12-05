package com.opentagger;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TranscodeSafetyTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aTruncatedConversionIsNotAccepted() {
        assertFalse("60 s sur 215 s : source abîmée", AudioTranscoder.durationsMatch(215, 60));
        assertFalse(AudioTranscoder.durationsMatch(215, 210));
    }

    @Test
    public void aNormalConversionIsAccepted() {
        assertTrue(AudioTranscoder.durationsMatch(215, 215));
        assertTrue("arrondis et silence de fin : 1-2 s d'écart", AudioTranscoder.durationsMatch(215, 213));
        assertTrue("1 % d'un long fichier", AudioTranscoder.durationsMatch(3600, 3630));
        assertFalse(AudioTranscoder.durationsMatch(3600, 3300));
    }

    @Test
    public void aFailedFileIsRememberedAcrossSessionsButOnlyWhileItIsUnchanged() throws Exception {
        Path memory = tmp.newFile("failed.txt").toPath();
        Path audio = Files.write(tmp.newFile("x.m4a").toPath(), new byte[]{1, 2, 3, 4});

        TranscodeFailureMemory first = new TranscodeFailureMemory(memory);
        assertFalse(first.known(audio));
        first.remember(audio);
        assertTrue(first.known(audio));

        TranscodeFailureMemory second = new TranscodeFailureMemory(memory);       // nouvelle session
        assertTrue("retenu après redémarrage", second.known(audio));

        Files.write(audio, new byte[]{1, 2, 3, 4, 5, 6});                         // fichier remplacé ou réparé
        assertFalse("retenté s'il a changé", second.known(audio));
    }

    @Test
    public void anUnknownFileIsNotKnownAsFailed() throws Exception {
        TranscodeFailureMemory m = new TranscodeFailureMemory(tmp.getRoot().toPath().resolve("none.txt"));
        assertFalse(m.known(Files.write(tmp.newFile("y.m4a").toPath(), new byte[]{9})));
    }

    // ── Durée lue malgré les avertissements de ffprobe ; conversion déjà faite reprise (2026-12-05) ─────────

    @Test
    public void aDurationIsReadEvenAfterACoverWarning() {
        assertTrue(AudioDuration.parseDuration("[png @ 0x5cd6991bbc00] chunk too big\n227.555556\n") == 227.555556);
        assertTrue(AudioDuration.parseDuration("[mjpeg @ 0x58309b22aa80] unable to decode APP fields: Invalid data\r\n61.2") == 61.2);
        assertTrue(AudioDuration.parseDuration("215.000000") == 215.0);
        assertTrue(AudioDuration.parseDuration("N/A") < 0);
        assertTrue(AudioDuration.parseDuration("") < 0);
        assertTrue(AudioDuration.parseDuration(null) < 0);
    }

    private static boolean ffmpeg(Path out, int seconds) throws Exception {
        Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=" + seconds,
                out.toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor() == 0 && Files.size(out) > 0;
    }

    @Test
    public void anEarlierConversionOfTheSameLengthIsReusedNotCopiedAgain() throws Exception {
        Path dir = tmp.newFolder("conv").toPath();
        Path src = dir.resolve("Titre.m4a");
        org.junit.Assume.assumeTrue("ffmpeg absent", ffmpeg(src, 5));
        org.junit.Assert.assertNull("rien à côté : rien à reprendre",
                AudioTranscoder.earlierConversion(src, AudioTranscoder.Format.MP3));
        Path longer = dir.resolve("Titre.mp3");
        ffmpeg(longer, 12);                                                         // même nom, autre morceau
        Path same = dir.resolve("Titre_1.mp3");
        ffmpeg(same, 5);                                                            // la conversion d'un passage précédent
        org.junit.Assert.assertEquals(same, AudioTranscoder.earlierConversion(src, AudioTranscoder.Format.MP3));
        org.junit.Assert.assertNull("un mp3 n'est pas sa propre source",
                AudioTranscoder.earlierConversion(same, AudioTranscoder.Format.MP3));
    }

    @Test
    public void aConversionAppearsUnderItsNameOnlyOnceComplete() throws Exception {
        Path dir = tmp.newFolder("part").toPath();
        Path src = dir.resolve("Morceau.m4a");
        org.junit.Assume.assumeTrue("ffmpeg absent", ffmpeg(src, 4));
        Path out = new AudioTranscoder().transcode(src, AudioTranscoder.Format.MP3, 128, true);
        org.junit.Assert.assertEquals(dir.resolve("Morceau.mp3"), out);
        assertTrue(Files.size(out) > 0);
        assertFalse("aucun « .part » laissé derrière", Files.exists(dir.resolve("Morceau.mp3.part")));
        assertFalse("source supprimée une fois la conversion vérifiée", Files.exists(src));
    }
}
