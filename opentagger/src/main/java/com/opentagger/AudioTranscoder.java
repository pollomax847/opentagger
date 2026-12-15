package com.opentagger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Transcode un fichier audio via ffmpeg.
 * Format cible, débit et conservation de la source sont configurables.
 */
public class AudioTranscoder {

    /** La source ne se décode que sur une partie de la durée qu'elle annonce : fichier coupé (téléchargement inachevé, copie
     *  interrompue). Son en-tête (FLAC, M4A) déclare pourtant la durée complète, donc aucune autre vérification de durée ne le
     *  voit : sans cette distinction, le morceau était identifié, tagué et rangé dans la bibliothèque à moitié (2026-12-15). */
    public static final class IncompleteSourceException extends IOException {
        public final int readableSec;
        public final int declaredSec;
        public IncompleteSourceException(String message, int readableSec, int declaredSec) {
            super(message);
            this.readableSec = readableSec;
            this.declaredSec = declaredSec;
        }
    }

    public enum Format {
        MP3 ("mp3",  "mp3",  "libmp3lame", true,  "mp3"),
        FLAC("flac", "flac", "flac",        false, "flac"),
        AAC ("aac",  "m4a",  "aac",         true,  "ipod"),
        OGG ("ogg",  "ogg",  "libvorbis",   true,  "ogg"),
        OPUS("opus", "opus", "libopus",      true,  "opus");

        public final String id, ext, codec;
        public final boolean hasBitrate;
        /** Format de sortie ffmpeg (« -f ») : la conversion s'écrit d'abord sous un nom en « .part », sans extension audio. */
        final String muxer;

        Format(String id, String ext, String codec, boolean hasBitrate, String muxer) {
            this.id = id; this.ext = ext; this.codec = codec; this.hasBitrate = hasBitrate; this.muxer = muxer;
        }

        public static Format fromId(String id) {
            for (Format f : values()) if (f.id.equalsIgnoreCase(id)) return f;
            return MP3;
        }

        @Override public String toString() { return id.toUpperCase(); }
    }

    private final String ffmpegPath;

    public AudioTranscoder() {
        this.ffmpegPath = Config.get().str("audio.ffmpeg_path", "ffmpeg");
    }

    /**
     * Transcode {@code source} vers {@code format}.
     *
     * @return chemin du fichier produit, ou {@code null} si la source est déjà dans ce format
     * @throws IOException si ffmpeg échoue ou si le fichier produit est vide
     */
    public Path transcode(Path source, Format format, int bitrateKbps, boolean deleteSource)
            throws IOException, InterruptedException {

        String srcName = source.getFileName().toString();
        String srcExt  = srcName.contains(".")
                ? srcName.substring(srcName.lastIndexOf('.') + 1).toLowerCase() : "";

        if (srcExt.equals(format.ext)) return null; // déjà dans le bon format

        String stem = srcName.contains(".")
                ? srcName.substring(0, srcName.lastIndexOf('.')) : srcName;

        // Conversion déjà faite lors d'un passage précédent, la source étant restée là : la reprendre au lieu d'en créer une copie
        // de plus. Avant (2026-12-05), chaque démarrage reconvertissait ces sources en « _1 », « _2 »… (113 sources, jusqu'à 13
        // copies). La source part alors dans la corbeille de l'appli (récupérable) si le réglage demande de la supprimer.
        Path earlier = earlierConversion(source, format);
        if (earlier != null) {
            System.out.println("[OT] Conversion déjà faite reprise : " + earlier.getFileName() + " (au lieu d'une nouvelle copie de "
                    + srcName + ")");
            if (deleteSource) TrashHelper.moveToTrash(source.toFile());
            return earlier;
        }

        Path dest = source.getParent().resolve(stem + "." + format.ext);
        // Éviter d'écraser un fichier existant
        for (int i = 1; Files.exists(dest); i++)
            dest = source.getParent().resolve(stem + "_" + i + "." + format.ext);

        // Pochette : conservée (MP3, FLAC, M4A) quand la source en porte une — avant, « -vn » la supprimait toujours
        // et chaque transcodage faisait perdre la pochette. OGG/OPUS la stockent autrement (bloc METADATA_BLOCK_PICTURE) :
        // pas gérée ici. Si ffmpeg refuse la pochette, on retente sans elle plutôt que d'échouer.
        boolean keepCover = (format == Format.MP3 || format == Format.FLAC || format == Format.AAC)
                && hasAttachedPicture(source);
        // ffmpeg lit la source et écrit à côté : un seul à la fois par disque mécanique (voir DiskIoThrottle). Cinq conversions en
        // parallèle sur le même disque USB le saturaient (file d'attente 4-6, < 1 Mo/s) et affamaient aussi l'enregistrement.
        java.util.concurrent.Semaphore diskGate = DiskIoThrottle.acquireFor(source.toFile());
        try {
            try {
                return transcodeOnce(source, format, bitrateKbps, deleteSource, dest, keepCover);
            } catch (IOException e) {
                if (!keepCover || e instanceof IncompleteSourceException) throw e;   // coupé : sans pochette, il le serait autant
                Files.deleteIfExists(dest);
                return transcodeOnce(source, format, bitrateKbps, deleteSource, dest, false);
            }
        } finally {
            DiskIoThrottle.release(diskGate);
        }
    }

    /** « Titre.mp3 », « Titre_1.mp3 »… à côté de la source, de même durée qu'elle (donc sa conversion), ou null. Durée de la
     *  source inconnue : rien ne le prouve, null. */
    public static Path earlierConversion(Path source, Format format) {
        Path dir = source.getParent();
        if (dir == null) return null;
        String name = source.getFileName().toString();
        if (name.toLowerCase().endsWith("." + format.ext)) return null;
        String stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
        Path cand = dir.resolve(stem + "." + format.ext);
        if (!Files.exists(cand)) return null;
        int srcSec = AudioDuration.probeSeconds(source.toAbsolutePath().toString());
        if (srcSec <= 0) return null;
        for (int i = 1; Files.exists(cand) && i <= 50; i++) {
            int sec = AudioDuration.probeSeconds(cand.toAbsolutePath().toString());
            if (sec > 0 && durationsMatch(srcSec, sec)) return cand;
            cand = dir.resolve(stem + "_" + i + "." + format.ext);
        }
        return null;
    }

    /** Vrai si la source contient une pochette (flux image marqué « attached_pic »). */
    private boolean hasAttachedPicture(Path source) {
        try {
            ProcessBuilder pb = new ProcessBuilder(Config.get().str("audio.ffprobe_path", "ffprobe"), "-v", "error",
                    "-select_streams", "v", "-show_entries", "stream_disposition=attached_pic", "-of", "csv=p=0",
                    source.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            String out = ProcessUtils.readStringWithTimeout(pb, 15);
            return out != null && out.lines().anyMatch(l -> l.trim().equals("1"));
        } catch (Exception e) { return false; }
    }

    private Path transcodeOnce(Path source, Format format, int bitrateKbps, boolean deleteSource, Path dest,
                               boolean keepCover) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegPath);
        cmd.add("-y");
        cmd.add("-i");  cmd.add(source.toAbsolutePath().toString());
        if (keepCover) {
            cmd.add("-map"); cmd.add("0:a:0");
            cmd.add("-map"); cmd.add("0:v:0");
            cmd.add("-c:v"); cmd.add("copy");
            cmd.add("-disposition:v:0"); cmd.add("attached_pic");
            if (format == Format.MP3) { cmd.add("-id3v2_version"); cmd.add("3"); }
        }
        cmd.add("-codec:a"); cmd.add(format.codec);
        if (format.hasBitrate && bitrateKbps > 0) {
            cmd.add("-b:a"); cmd.add(bitrateKbps + "k");
            if (format == Format.MP3) { cmd.add("-q:a"); cmd.add("0"); }
        }
        cmd.add("-map_metadata"); cmd.add("0"); // conserver les tags existants
        if (!keepCover) cmd.add("-vn");          // sans pochette : pas de flux vidéo (évite erreurs AAC)
        // Écrit sous « Titre.mp3.part », renommé en « Titre.mp3 » seulement une fois la conversion vérifiée. Avant (2026-12-05),
        // ffmpeg écrivait directement le fichier final : un arrêt de l'appli en pleine conversion laissait un MP3 tronqué
        // (vu en direct : « Fast Car » coupé à 2:01 sur 3:38, 3 670 016 octets) qui passait ensuite pour un vrai morceau, et la
        // source était reconvertie à côté en « _1 ». Un « .part » n'est pas lu comme de l'audio par le scan.
        Path part = dest.resolveSibling(dest.getFileName() + ".part");
        cmd.add("-f"); cmd.add(format.muxer);
        cmd.add(part.toAbsolutePath().toString());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();

        // Drainer la sortie sur un thread séparé PENDANT que waitFor(timeout) attend : lire tout
        // le flux (bloquant jusqu'à EOF) AVANT d'appeler waitFor rendait ce timeout inopérant —
        // un ffmpeg bloqué (fichier corrompu, montage NAS/MergerFS capricieux) gelait ce thread
        // indéfiniment sans jamais être tué.
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        Thread drain = Thread.ofVirtual().start(() -> {
            try (InputStream is = p.getInputStream()) { is.transferTo(out); }
            catch (Exception ignored) {}
        });

        boolean finished = p.waitFor(5, TimeUnit.MINUTES);
        if (!finished) { p.destroyForcibly(); Files.deleteIfExists(part); throw new IOException("Timeout ffmpeg"); }
        try { drain.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }

        if (p.exitValue() != 0 || !Files.exists(part) || Files.size(part) == 0) {
            Files.deleteIfExists(part);
            String tail = out.toString(java.nio.charset.StandardCharsets.UTF_8).strip();
            if (tail.length() > 400) tail = "…" + tail.substring(tail.length() - 400);
            throw new IOException("Transcodage échoué (code " + p.exitValue() + ") — " + tail);
        }

        // ffmpeg peut finir « avec succès » sur une source partiellement illisible : il saute les paquets abîmés et écrit un fichier
        // plus court. Avant de supprimer la source, on compare les durées ; un écart signale une conversion incomplète, qu'on annule.
        int srcSec = AudioDuration.probeSeconds(source.toAbsolutePath().toString());
        int dstSec = AudioDuration.probeSeconds(part.toAbsolutePath().toString());
        if (srcSec > 0 && dstSec >= 0 && !durationsMatch(srcSec, dstSec)) {
            Files.deleteIfExists(part);
            String msg = "Transcodage incomplet : " + dstSec + " s au lieu de " + srcSec + " s (flux source abîmé) — source conservée";
            if (dstSec < srcSec) throw new IncompleteSourceException(msg, dstSec, srcSec);
            throw new IOException(msg);
        }
        Files.move(part, dest, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        // Durée de la source inconnue : on ne peut pas prouver que la conversion est complète, donc on ne supprime rien.
        if (deleteSource && srcSec > 0) Files.deleteIfExists(source);

        return dest;
    }

    /** Durées compatibles : écart d'au plus 2 s, ou 1 % de la durée de la source pour les longs fichiers. */
    static boolean durationsMatch(int sourceSec, int convertedSec) {
        int tolerance = Math.max(2, (int) Math.round(sourceSec * 0.01));
        return Math.abs(sourceSec - convertedSec) <= tolerance;
    }

    /** Signatures ffmpeg typiques d'une source qu'il ne parvient même pas à ouvrir/décoder —
     *  corrompue ou téléchargement tronqué, PAS un problème de réglages (codec de sortie manquant,
     *  bitrate invalide, disque plein...). Utilisé à la fois pour classer l'échec initial du
     *  transcodage et pour la contre-vérification indépendante de verifyUnreadable() ci-dessous. */
    public static boolean isUnreadableSourceError(String message) {
        if (message == null) return false;
        String m = message.toLowerCase();
        return m.contains("moov atom not found")
            || m.contains("invalid data found when processing input")
            || m.contains("error opening input")
            || m.contains("could not find codec parameters")
            // Deux signatures manquantes trouvées en direct (2026-09-07) sur de vrais fichiers de
            // cette bibliothèque, jusque-là jamais reconnues donc jamais proposées à la corbeille —
            // elles se contentaient d'échouer en boucle silencieusement à chaque tentative de
            // transcodage. "decode error rate" : seuil de robustesse propre à ffmpeg (n'apparaît que
            // si une fraction significative des paquets échoue à décoder, pas un faux positif
            // transitoire). "failed to configure output pad" : échec du graphe de filtres
            // (auto_aresample) constaté sur plusieurs .m4a de cette bibliothèque — toujours
            // recontrôlé indépendamment par verifyUnreadable() avant tout déplacement, donc pas plus
            // risqué que les 4 signatures déjà en place.
            || m.contains("decode error rate")
            || m.contains("failed to configure output pad");
    }

    /**
     * Contre-vérification INDÉPENDANTE avant tout déplacement automatique (voir Config.
     * transcodeMoveUnreadableEnabled()) : un échec de transcodage peut avoir plein d'autres causes
     * que la corruption de la source (codec de sortie manquant, bitrate invalide, sortie déjà
     * existante verrouillée...) — on ne veut jamais isoler un fichier sur la seule foi de CE
     * message d'erreur là. Ici, on redécode tout le flux vers le muxer "null" (aucune écriture sur
     * le disque, ni fichier de sortie ni risque d'écraser quoi que ce soit) et on ne considère le
     * fichier illisible que si CETTE tentative séparée échoue AUSSI avec une signature reconnue.
     */
    /** Première ligne d'erreur de décodage de {@code source} (redécodage complet vers le muxer « null », rien n'est
     *  écrit), ou null si le fichier se décode proprement — ou si ffmpeg est indisponible/trop lent : dans le doute, on
     *  ne prétend pas que le fichier est abîmé. Sert à dire « audio illisible » plutôt que « Non identifié » : aucun
     *  moteur d'identification ne peut reconnaître un son qu'on ne sait pas décoder (téléchargement incomplet, etc.). */
    public String decodeProblem(Path source) {
        if (!Files.isRegularFile(source)) return null;   // absent/déplacé : ce n'est pas un problème d'audio
        try {
            List<String> cmd = List.of(ffmpegPath, "-v", "error",
                    "-i", source.toAbsolutePath().toString(), "-f", "null", "-");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            Thread drain = Thread.ofVirtual().start(() -> {
                try (InputStream is = p.getInputStream()) { is.transferTo(out); }
                catch (Exception ignored) {}
            });
            if (!p.waitFor(2, TimeUnit.MINUTES)) { p.destroyForcibly(); return null; }
            try { drain.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            return firstDecodeError(out.toString(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /** Première ligne de la sortie ffmpeg qui trahit un flux indécodable, ou null. */
    static String firstDecodeError(String ffmpegOutput) {
        if (ffmpegOutput == null) return null;
        for (String line : ffmpegOutput.split("\\R")) {
            String l = line.toLowerCase();
            if (l.contains("no such file") || l.contains("permission denied")) return null;   // accès, pas audio
            if (l.contains("invalid data") || l.contains("error while decoding") || l.contains("error submitting")
                    || l.contains("channel element") || l.contains("moov atom") || l.contains("decode error")
                    || l.contains("could not find codec") || l.contains("error opening input")
                    || l.contains("end of file") || l.contains("truncated"))
                return line.strip();
        }
        return null;
    }

    public boolean verifyUnreadable(Path source) {
        try {
            List<String> cmd = List.of(ffmpegPath, "-v", "error",
                    "-i", source.toAbsolutePath().toString(), "-f", "null", "-");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();

            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            Thread drain = Thread.ofVirtual().start(() -> {
                try (InputStream is = p.getInputStream()) { is.transferTo(out); }
                catch (Exception ignored) {}
            });

            boolean finished = p.waitFor(2, TimeUnit.MINUTES);
            if (!finished) { p.destroyForcibly(); return false; }
            try { drain.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }

            if (p.exitValue() == 0) return false; // ffmpeg a réussi à tout décoder → pas corrompu
            String tail = out.toString(java.nio.charset.StandardCharsets.UTF_8);
            return isUnreadableSourceError(tail);
        } catch (Exception e) {
            return false; // en cas de doute (ffmpeg introuvable, etc.) : NE PAS déplacer
        }
    }
}
