package com.opentagger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import com.opentagger.model.TagInfo;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.junit.Test;

/**
 * Les mesures d'iTunes (iTunNORM = volume de l'« Égaliseur de volume », iTunSMPB = silences d'encodage) survivent à
 * l'enregistrement d'OpenTagger, y compris quand il repart d'un tag vide (tags.clear_existing_tags=true) — avant le
 * 2026-12-05 elles étaient effacées à chaque enregistrement. Fichiers synthétiques dans un dossier temporaire.
 */
public class AppleSoundKeptTest {

    private static final String NORM = " 00000247 0000022D 000017B2 00001629 00024CA8 00024CA8 00007FFF 00007FFF 00002A8C 00002A8C";
    private static final String SMPB = " 00000000 00000210 0000093C 00000000000215B4 00000000 00000000";

    private static File synth(Path dir, String name, String... codecArgs) throws Exception {
        File out = dir.resolve(name).toFile();
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-v", "quiet", "-y", "-f", "lavfi",
                "-i", "sine=frequency=440:duration=2"));
        cmd.addAll(List.of(codecArgs));
        cmd.add(out.getAbsolutePath());
        Process p;
        try { p = new ProcessBuilder(cmd).redirectErrorStream(true).start(); }
        catch (Exception e) { assumeTrue("ffmpeg absent", false); return null; }
        p.getInputStream().readAllBytes();
        assumeTrue("ffmpeg n'a pas produit " + name, p.waitFor() == 0 && out.isFile());
        return out;
    }

    /** Pose un commentaire et les deux mesures d'iTunes, comme le ferait iTunes. */
    private static void asItunesWould(File f) throws Exception {
        AudioFile audio = AudioFileIO.read(f);
        Tag tag = audio.getTagOrCreateAndSetDefault();
        tag.setField(FieldKey.TITLE, "Titre d'origine");
        tag.setField(FieldKey.COMMENT, "mon commentaire");
        TagWriter.restoreAppleSound(tag, Map.of("iTunNORM", NORM, "iTunSMPB", SMPB));
        audio.commit();
    }

    private static Map<String, String> appleSoundOf(File f) throws Exception {
        return TagWriter.readAppleSound(AudioFileIO.read(f).getTag());
    }

    /** Le cycle « repartir d'un tag vide » de TagWriter.doWriteNative, pas à pas. */
    private static void rewriteFromEmptyTag(File f) throws Exception {
        AudioFile audio = AudioFileIO.read(f);
        Map<String, String> sound = TagWriter.readAppleSound(audio.getTag());
        Tag tag = audio.createDefaultTag();
        audio.setTag(tag);
        tag.setField(FieldKey.TITLE, "Nouveau titre");
        tag.setField(FieldKey.COMMENT, "nouveau commentaire");
        TagWriter.restoreAppleSound(tag, sound);
        audio.commit();
    }

    private void check(String name, String... codecArgs) throws Exception {
        Path dir = Files.createTempDirectory("ot-applesound");
        try {
            File f = synth(dir, name, codecArgs);
            asItunesWould(f);
            assertEquals(Map.of("iTunNORM", NORM.trim(), "iTunSMPB", SMPB.trim()), trimmed(appleSoundOf(f)));

            // Repartir d'un tag vide : les mesures reviennent, le vrai commentaire reste le commentaire.
            rewriteFromEmptyTag(f);
            assertEquals(Map.of("iTunNORM", NORM.trim(), "iTunSMPB", SMPB.trim()), trimmed(appleSoundOf(f)));
            assertEquals("nouveau commentaire", TagReader.comment(AudioFileIO.read(f).getTag()));

            // Enregistrement complet par TagWriter (quel que soit le réglage « effacer les tags existants »).
            TagInfo info = new TagInfo();
            info.title = "Titre tagué";
            info.artist = "Artiste";
            new TagWriter().write(f, info);
            assertEquals(NORM.trim(), trimmed(appleSoundOf(f)).get("iTunNORM"));
            assertEquals(SMPB.trim(), trimmed(appleSoundOf(f)).get("iTunSMPB"));
            assertEquals("Titre tagué", AudioFileIO.read(f).getTag().getFirst(FieldKey.TITLE));
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static Map<String, String> trimmed(Map<String, String> m) {
        Map<String, String> out = new java.util.HashMap<>();
        m.forEach((k, v) -> out.put(k, v.trim()));
        return out;
    }

    @Test public void mp3KeepsItunesVolumeMeasure() throws Exception {
        check("a.mp3", "-c:a", "libmp3lame", "-b:a", "128k");
    }

    @Test public void m4aKeepsItunesVolumeMeasure() throws Exception {
        check("a.m4a", "-c:a", "aac", "-b:a", "128k");
    }
}
