package com.opentagger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Se souvient des fichiers que ffmpeg n'a pas réussi à convertir (flux abîmé), pour ne PAS les retenter à chaque taguage : sans cela,
 * un fichier corrompu faisait relancer ffmpeg sur toute sa durée à chaque passe. Un fichier est reconnu par son chemin, sa taille et sa
 * date de modification : s'il est remplacé ou réparé, il est retenté.
 *
 * <p>Chaque ligne : {@code chemin|taille|date<TAB>échec} ou {@code chemin|taille|date<TAB>coupé<TAB>lisible<TAB>annoncé}. Un fichier
 * COUPÉ (ne se décode que sur une partie de sa durée) n'est pas seulement à ne pas reconvertir : il ne doit pas être identifié ni rangé,
 * et c'est ce qu'il faut savoir aux passages suivants. Les lignes de l'ancien format (sans tabulation, avant 2026-12-15) ne disaient pas
 * lequel des deux : elles sont ignorées, le fichier est retenté une fois et noté à nouveau.
 */
public final class TranscodeFailureMemory {

    private final Path file;
    /** clé → note : « échec », ou « coupé\t<lisible>\t<annoncé> ». */
    private final java.util.Map<String, String> notes = new ConcurrentHashMap<>();

    private static volatile TranscodeFailureMemory shared;

    /** Mémoire partagée de l'application (fichier dans le dossier de configuration). */
    public static TranscodeFailureMemory shared() {
        if (shared == null) {
            synchronized (TranscodeFailureMemory.class) {
                if (shared == null) shared = new TranscodeFailureMemory(Path.of(Config.configDir()).resolve("transcode_failed.txt"));
            }
        }
        return shared;
    }

    public TranscodeFailureMemory(Path file) {
        this.file = file;
        try {
            if (Files.isRegularFile(file)) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    int tab = line.indexOf('\t');
                    if (tab > 0) notes.put(line.substring(0, tab), line.substring(tab + 1));
                }
            }
        } catch (IOException ignored) { /* mémoire illisible : on repart de zéro, au pire une tentative de plus */ }
    }

    static String keyOf(Path source) {
        try {
            return source.toAbsolutePath().normalize() + "|" + Files.size(source) + "|" + Files.getLastModifiedTime(source).toMillis();
        } catch (IOException e) {
            return source.toAbsolutePath().normalize() + "|?|?";
        }
    }

    /** Vrai si ce fichier, dans cet état exact, a déjà échoué. */
    public boolean known(Path source) {
        return notes.containsKey(keyOf(source));
    }

    /** {lisible, annoncé} en secondes si ce fichier, dans cet état exact, a été trouvé coupé ; sinon null. */
    public int[] cut(Path source) {
        String note = notes.get(keyOf(source));
        if (note == null || !note.startsWith("coupé\t")) return null;
        String[] p = note.split("\t");
        try {
            return new int[]{Integer.parseInt(p[1]), Integer.parseInt(p[2])};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Note l'échec de ce fichier, dans son état actuel. */
    public void remember(Path source) {
        note(source, "échec");
    }

    /** Note que ce fichier, dans son état actuel, ne se décode que sur {@code readableSec} des {@code declaredSec} annoncées. */
    public void rememberCut(Path source, int readableSec, int declaredSec) {
        note(source, "coupé\t" + readableSec + "\t" + declaredSec);
    }

    private void note(Path source, String note) {
        String key = keyOf(source);
        if (note.equals(notes.put(key, note))) return;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.write(file, List.of(key + "\t" + note), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) { /* au pire, retenté à la prochaine session */ }
    }
}
