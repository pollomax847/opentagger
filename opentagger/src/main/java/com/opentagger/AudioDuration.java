package com.opentagger;

/**
 * Durée réelle d'un fichier audio via ffprobe — partagé entre le matching de
 * podcasts (durée ± 5 s) et le matching de pistes d'album (durée ± 3 s).
 */
public final class AudioDuration {

    private AudioDuration() {}

    /** Durée en secondes (arrondie), ou -1 si indisponible/ffprobe absent. */
    public static int probeSeconds(String path) {
        try {
            // "ffprobe" en dur ignorait audio.ffprobe_path (voir FfmpegTagIO.ffprobePath()/
            // AudioFormatCheck) : un utilisateur ayant dû configurer un chemin ffmpeg/ffprobe
            // personnalisé (binaire hors PATH) se retrouvait ici avec un ffprobe introuvable,
            // dégradation silencieuse (-1, juste un fallback vers le matching par titre).
            ProcessBuilder pb = new ProcessBuilder(
                Config.get().str("audio.ffprobe_path", "ffprobe"), "-v", "error",
                "-show_entries", "format=duration",
                "-of", "csv=p=0",
                path);
            pb.redirectErrorStream(true);
            double d = parseDuration(ProcessUtils.readStringWithTimeout(pb, 10));
            if (d >= 0) return (int) Math.round(d);
        } catch (Exception ignored) {}
        return -1;
    }

    /**
     * Durée lue dans la sortie de ffprobe, -1 si aucune. La sortie mêle aussi ses avertissements : une pochette abîmée
     * (« [png @ 0x…] chunk too big », « [mjpeg @ …] unable to decode APP fields ») précède la durée, et l'ancien
     * {@code parseDouble(out.trim())} échouait — durée « inconnue » pour ces fichiers. Effet vu en direct (2026-12-05) : le
     * transcodage ne supprimait jamais la source (durée inconnue = conversion non prouvée), donc chaque démarrage la
     * reconvertissait en une nouvelle copie « _1 », « _2 »… (jusqu'à 13 pour un même morceau).
     */
    public static double parseDuration(String out) {
        if (out == null) return -1;
        String[] lines = out.strip().split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].strip();
            if (l.matches("\\d+(\\.\\d+)?")) return Double.parseDouble(l);
        }
        return -1;
    }
}
