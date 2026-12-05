package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import com.opentagger.model.TagInfo;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.audio.mp3.MP3File;
import org.jaudiotagger.tag.FieldKey;
import org.junit.Test;

/** Un ID3v2.3 écrit par un autre outil avec un cadre du v2.4 (TDRC) faisait échouer la mise à jour du v1 en fin de MP3
 *  (ClassCastException dans jaudiotagger), donc toute l'écriture : vu le 2026-12-06 sur « Ava Max – Slippin' » pendant la
 *  réparation de la casse. Fichier synthétique (ffmpeg), jamais un fichier de la bibliothèque. */
public class Id3v1RefreshTest {

    private static boolean ffmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    private static byte[] frame(String id, String text) {
        byte[] body = ("\0" + text).getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(id.getBytes(StandardCharsets.ISO_8859_1));
        o.writeBytes(new byte[]{(byte) (body.length >>> 24), (byte) (body.length >>> 16), (byte) (body.length >>> 8), (byte) body.length, 0, 0});
        o.writeBytes(body);
        return o.toByteArray();
    }

    private static byte[] v23(byte[]... frames) {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        for (byte[] fr : frames) f.writeBytes(fr);
        int n = f.size();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{'I', 'D', '3', 3, 0, 0,
                (byte) ((n >> 21) & 0x7f), (byte) ((n >> 14) & 0x7f), (byte) ((n >> 7) & 0x7f), (byte) (n & 0x7f)});
        o.writeBytes(f.toByteArray());
        return o.toByteArray();
    }

    private static byte[] v1(String title, String artist) {
        byte[] t = new byte[128];
        System.arraycopy("TAG".getBytes(StandardCharsets.ISO_8859_1), 0, t, 0, 3);
        byte[] ti = title.getBytes(StandardCharsets.ISO_8859_1), ar = artist.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(ti, 0, t, 3, ti.length);
        System.arraycopy(ar, 0, t, 33, ar.length);
        t[127] = (byte) 255;
        return t;
    }

    @Test public void aV24DateFrameInAV23TagNoLongerBlocksTheWrite() throws Exception {
        assumeTrue("ffmpeg absent", ffmpegAvailable());
        Path dir = Files.createTempDirectory("ot_id3v1_");
        File raw = dir.resolve("raw.mp3").toFile();
        Process p = new ProcessBuilder("ffmpeg", "-v", "quiet", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                "-c:a", "libmp3lame", "-id3v2_version", "0", raw.getAbsolutePath()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assumeTrue(p.waitFor() == 0 && raw.isFile());
        File f = dir.resolve("t.mp3").toFile();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(v23(frame("TIT2", "Old"), frame("TPE1", "Ava Max"), frame("TDRC", "2020-01-03")));
        o.writeBytes(Files.readAllBytes(raw.toPath()));
        o.writeBytes(v1("Old", "Ava Max"));
        Files.write(f.toPath(), o.toByteArray());

        new TagWriter().writeCaseOnly(f, new CaseRepair.Fields("New", null, null, null));

        TagInfo back = TagReader.read(f);
        assertEquals("New", back.title);
        assertEquals("Ava Max", back.artist);
        assertEquals("New", ((MP3File) AudioFileIO.read(f)).getID3v1Tag().getFirst(FieldKey.TITLE));
    }
}
