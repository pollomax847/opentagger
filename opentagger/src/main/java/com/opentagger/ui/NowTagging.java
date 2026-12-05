package com.opentagger.ui;

import com.opentagger.I18n;
import com.opentagger.model.FileEntry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fichiers en cours de taguage et l'étape où chacun en est, pour la carte « En cours » (2026-12-05, demande de
 * l'utilisateur : le tableau qui sautait de fichier en fichier, la pochette qui changeait sans arrêt et la barre de
 * progression ne lui plaisaient plus). Le fil de taguage déclare son fichier ({@link #begin}), chaque étape
 * ({@link #stage}) puis la fin ({@link #end}) ; la carte relit {@link #snapshot()} au plus une fois par seconde.
 */
public final class NowTagging {
    private NowTagging() {}

    /** Étapes dans l'ordre où un fichier les traverse ; la fraction donne la longueur de la petite barre. */
    public enum Stage {
        CONVERSION("Conversion", 0.05),
        IDENTIFICATION("Identification", 0.10),
        SHAZAM("Reconnaissance Shazam", 0.25),
        ACOUSTID("Empreinte AcoustID", 0.25),
        MUSICBRAINZ("Recherche MusicBrainz", 0.35),
        DETAILS("Détails MusicBrainz", 0.45),
        GENRES("Genres", 0.55),
        BPM("Tempo (BPM)", 0.65),
        FINGERPRINT("Empreinte", 0.75),
        LYRICS("Paroles", 0.85),
        REPLAYGAIN("Volume (ReplayGain)", 0.95);

        private final String label;
        public final double fraction;

        Stage(String label, double fraction) { this.label = label; this.fraction = fraction; }

        public String label() { return I18n.t(label); }
    }

    /** Un fichier en cours : ce qu'on affiche (artiste – titre ou nom de fichier) et son étape. */
    public record Item(String who, Stage stage) {}

    // Ordre d'arrivée conservé (les lignes de la carte ne changent pas de place) ; clé par identité, FileEntry n'ayant pas
    // d'equals() propre.
    private static final Map<FileEntry, Item> ITEMS = new LinkedHashMap<>();
    private static final ThreadLocal<FileEntry> CURRENT = new ThreadLocal<>();
    private static volatile long version;

    static void begin(FileEntry e) {
        if (e == null) return;
        CURRENT.set(e);
        synchronized (ITEMS) { ITEMS.put(e, new Item(whoOf(e), Stage.IDENTIFICATION)); }
        version++;
    }

    /** Étape du fichier traité par CE fil ; sans effet hors d'un taguage. */
    public static void stage(Stage s) {
        FileEntry e = CURRENT.get();
        if (e == null || s == null) return;
        synchronized (ITEMS) {
            Item it = ITEMS.get(e);
            if (it == null || it.stage() == s) return;
            ITEMS.put(e, new Item(it.who(), s));
        }
        version++;
    }

    static void end(FileEntry e) {
        CURRENT.remove();
        if (e == null) return;
        synchronized (ITEMS) { ITEMS.remove(e); }
        version++;
    }

    static List<Item> snapshot() {
        synchronized (ITEMS) { return new ArrayList<>(ITEMS.values()); }
    }

    /** Change à chaque début, étape ou fin : la carte ne se redessine que si ce nombre a bougé. */
    static long version() { return version; }

    static void clear() {
        synchronized (ITEMS) { ITEMS.clear(); }
        version++;
    }

    /** « Artiste – Titre » d'après les tags lus au scan, sinon le nom du fichier sans son extension. */
    static String whoOf(FileEntry e) {
        if (e.current != null) {
            String a = e.current.artist == null ? "" : e.current.artist.strip();
            String t = e.current.title == null ? "" : e.current.title.strip();
            if (!a.isEmpty() && !t.isEmpty()) return a + " – " + t;
            if (!t.isEmpty()) return t;
        }
        String n = e.filename();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }
}
