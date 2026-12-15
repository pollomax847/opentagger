package com.opentagger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Fichier coupé (téléchargement inachevé) : vu le 2026-12-15, « Love Strikes.flac » de 53 s lisibles sur 244 s annoncées. */
public class CutFileTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aCutFileIsRememberedAsCutAcrossSessions() throws Exception {
        Path memory = tmp.getRoot().toPath().resolve("failed.txt");
        Path audio = Files.write(tmp.newFile("x.flac").toPath(), new byte[]{1, 2, 3});
        Path broken = Files.write(tmp.newFile("y.m4a").toPath(), new byte[]{4, 5});

        TranscodeFailureMemory first = new TranscodeFailureMemory(memory);
        first.rememberCut(audio, 53, 244);
        first.remember(broken);

        TranscodeFailureMemory second = new TranscodeFailureMemory(memory);
        assertTrue(second.known(audio));
        assertArrayEquals(new int[]{53, 244}, second.cut(audio));
        assertTrue(second.known(broken));
        assertNull("flux abîmé, pas coupé", second.cut(broken));

        Files.write(audio, new byte[]{1, 2, 3, 4});                                 // téléchargement terminé depuis
        assertNull(second.cut(audio));
        assertFalse(second.known(audio));
    }

    @Test
    public void anOldFormatLineIsRetriedOnce() throws Exception {
        Path audio = Files.write(tmp.newFile("z.flac").toPath(), new byte[]{1, 2, 3});
        Path memory = tmp.getRoot().toPath().resolve("old.txt");
        Files.write(memory, List.of(TranscodeFailureMemory.keyOf(audio)), StandardCharsets.UTF_8);
        assertFalse("ancien format : ne disait pas si le fichier était coupé", new TranscodeFailureMemory(memory).known(audio));
    }

    private static boolean ffmpeg(Path out, int seconds) throws Exception {
        Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=" + seconds,
                out.toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor() == 0 && Files.size(out) > 0;
    }

    @Test
    public void aTruncatedFlacIsReportedAsCutAndKeptUntouched() throws Exception {
        Path dir = tmp.newFolder("dl").toPath();
        Path src = dir.resolve("07 - Love Strikes.flac");
        org.junit.Assume.assumeTrue("ffmpeg absent", ffmpeg(src, 20));
        try (RandomAccessFile raf = new RandomAccessFile(src.toFile(), "rw")) {
            raf.setLength(raf.length() * 2 / 5);                                    // l'en-tête annonce toujours 20 s
        }
        long size = Files.size(src);
        try {
            new AudioTranscoder().transcode(src, AudioTranscoder.Format.MP3, 192, true);
            fail("un fichier coupé ne doit pas passer pour converti");
        } catch (AudioTranscoder.IncompleteSourceException e) {
            assertEquals(20, e.declaredSec);
            assertTrue("lisible : " + e.readableSec, e.readableSec < 15);
        }
        assertEquals("source gardée telle quelle", size, Files.size(src));
        try (var files = Files.list(dir)) {
            assertEquals("ni .mp3 ni .part laissé à côté", 1, files.count());
        }
    }
}
