package com.opentagger;

import java.util.*;

/**
 * Une seule édition par album : les pistes d'un dossier qui portent le même nom d'album mais pointent vers PLUSIEURS
 * parutions MusicBrainz (single, édition brésilienne, édition canadienne… d'un même « High Hopes ») sont rattachées à
 * UNE parution qui les contient toutes — comme beets, Picard et SongKong, qui décident la parution au niveau de l'album.
 *
 * <p>Pourquoi (mesuré le 2026-12-15 en comparant le code de beets) : 935 dossiers de la bibliothèque mélangeaient
 * plusieurs éditions d'un même album (4 327 fichiers). OpenTagger identifie chaque fichier séparément, et sa passe de
 * cohérence ne voyait que les fichiers d'un même lot : une piste ré-identifiée seule, ou un dossier tagué en plusieurs
 * fois, gardait l'édition que son empreinte désignait. Plex et Navidrome, qui regroupent par identifiant de parution,
 * en font plusieurs albums.
 *
 * <p>Règles : on ne change jamais de MORCEAU, seulement d'édition — un fichier ne rejoint une parution que si son
 * enregistrement y figure (même identifiant) ou si un titre presque identique y a une durée compatible (voir
 * {@link AlbumMatcher#pairScore}). On choisit la parution qui explique le plus de fichiers, puis celle qui en porte déjà
 * le plus (le moins de changements), puis officielle, puis le pays préféré. Les fichiers marqués « fixes » (déjà
 * enregistrés, pendant le taguage) ne bougent pas : la parution est alors choisie parmi les leurs.
 */
public final class FolderReleaseAligner {

    private FolderReleaseAligner() {}

    /** Un fichier du dossier. {@code movable} : peut changer d'édition (faux = déjà enregistré, sert de repère). */
    public record FileTrack(String id, String title, String artist, int durationSec, int trackNo, int discNo,
                            String recordingMbid, String releaseMbid, String releaseGroupMbid, String album, boolean movable) {
        String release() { return releaseMbid == null ? "" : releaseMbid.trim().toLowerCase(Locale.ROOT); }
        String group() { return releaseGroupMbid == null ? "" : releaseGroupMbid.trim().toLowerCase(Locale.ROOT); }
    }

    /** Accès à MusicBrainz (interface pour les tests). */
    public interface Lookup {
        MusicBrainzClient.ReleaseTracklist release(String releaseMbid) throws Exception;
        default List<MusicBrainzClient.GroupRelease> releasesOfGroup(String releaseGroupMbid) throws Exception { return List.of(); }
    }

    /**
     * Parution retenue et nouvelle piste de chaque fichier à déplacer (par {@link FileTrack#id}). {@code explained} :
     * fichiers que cette parution explique, sur {@code total}.
     */
    public record Plan(MusicBrainzClient.ReleaseTracklist release, Map<String, MusicBrainzClient.ReleaseTrack> moves,
                       int explained, int total) {}

    /** Noms d'album qui ne désignent aucun album (jamais une base de regroupement). */
    private static final Set<String> GENERIC = Set.of("unknown album", "album inconnu", "sans titre", "untitled", "no album",
            "none", "singles", "single", "musique", "music", "divers", "various", "audio", "audios");

    /** Clé de regroupement d'un nom d'album (casse, accents, ponctuation ignorés). */
    public static String albumKey(String album) {
        String k = AlbumMatcher.norm(album);
        return GENERIC.contains(k) ? "" : k;
    }

    /**
     * Les groupes d'un dossier (même nom d'album, au moins 2 fichiers) dont les fichiers pointent vers au moins deux
     * parutions différentes. Les fichiers sans identifiant de parution sont laissés de côté.
     */
    public static List<List<FileTrack>> mixedGroups(List<FileTrack> folder) {
        Map<String, List<FileTrack>> byAlbum = new LinkedHashMap<>();
        for (FileTrack f : folder) {
            if (f.release().isEmpty()) continue;
            String k = albumKey(f.album());
            if (k.isEmpty()) continue;
            byAlbum.computeIfAbsent(k, x -> new ArrayList<>()).add(f);
        }
        List<List<FileTrack>> out = new ArrayList<>();
        for (List<FileTrack> g : byAlbum.values()) {
            if (g.size() < 2) continue;
            Set<String> rel = new HashSet<>();
            for (FileTrack f : g) rel.add(f.release());
            if (rel.size() >= 2) out.add(g);
        }
        return out;
    }

    /**
     * La parution sur laquelle aligner {@code files} (un groupe de {@link #mixedGroups}), ou {@code null} s'il n'y a rien
     * de sûr à faire.
     * @param maxGroupLookups éditions du même groupe de parutions à examiner en plus de celles déjà présentes, quand aucune
     *                        de celles-ci n'explique tout le groupe (0 = jamais)
     */
    public static Plan plan(List<FileTrack> files, Lookup lookup, int maxGroupLookups) {
        if (files == null || files.size() < 2) return null;
        Map<String, Integer> onRelease = new LinkedHashMap<>();
        Map<String, Integer> onFixed = new LinkedHashMap<>();
        for (FileTrack f : files) {
            if (f.release().isEmpty()) continue;
            onRelease.merge(f.release(), 1, Integer::sum);
            if (!f.movable()) onFixed.merge(f.release(), 1, Integer::sum);
        }
        if (onRelease.size() < 2) return null;
        boolean anyMovable = files.stream().anyMatch(FileTrack::movable);
        if (!anyMovable) return null;

        // Candidates : parutions des fichiers fixes s'il y en a (ils ne bougeront pas), sinon toutes celles présentes.
        Map<String, Integer> base = onFixed.isEmpty() ? onRelease : onFixed;
        List<String> ids = new ArrayList<>(base.keySet());
        ids.sort(Comparator.comparingInt((String id) -> -base.get(id)).thenComparing(id -> id));

        List<AlbumMatcher.Item> items = new ArrayList<>();
        for (FileTrack f : files)
            items.add(new AlbumMatcher.Item(f.id(), nz(f.title()), nz(f.artist()), f.durationSec(), f.trackNo(), f.discNo(),
                    nz(f.recordingMbid())));
        List<List<AlbumMatcher.Item>> slots = AlbumMatcher.dedupe(items);

        List<Scored> scored = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            Scored s = evaluate(id, lookup, slots, onRelease);
            seen.add(id);
            if (s != null) scored.add(s);
        }
        boolean someoneExplainsAll = scored.stream().anyMatch(s -> s.explainedFiles == files.size());
        if (!someoneExplainsAll && onFixed.isEmpty() && maxGroupLookups > 0) {
            // Aucune édition présente ne contient tout : les autres éditions du même album (groupe de parutions le plus porté).
            Map<String, Integer> groups = new HashMap<>();
            for (FileTrack f : files) if (!f.group().isEmpty()) groups.merge(f.group(), 1, Integer::sum);
            String rg = groups.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
            if (rg.isEmpty()) for (Scored s : scored) if (!nz(s.tl.releaseGroupMbid()).isBlank()) { rg = s.tl.releaseGroupMbid(); break; }
            if (!rg.isBlank()) {
                List<MusicBrainzClient.GroupRelease> editions;
                try { editions = lookup.releasesOfGroup(rg); } catch (Exception e) { editions = List.of(); }
                String[] countries = Config.get().preferredCountries();
                List<MusicBrainzClient.GroupRelease> usable = new ArrayList<>();
                for (MusicBrainzClient.GroupRelease g : editions) {
                    String gid = nz(g.releaseMbid()).toLowerCase(Locale.ROOT);
                    if (gid.isEmpty() || seen.contains(gid) || g.totalTracks() < slots.size()) continue;
                    if (!g.status().isBlank() && !"official".equalsIgnoreCase(g.status())) continue;
                    usable.add(g);
                }
                usable.sort(Comparator.comparingInt((MusicBrainzClient.GroupRelease g) -> countryRank(g.country(), countries))
                        .thenComparingInt(g -> g.totalTracks() - slots.size()));
                for (MusicBrainzClient.GroupRelease g : usable.subList(0, Math.min(maxGroupLookups, usable.size()))) {
                    String gid = g.releaseMbid().toLowerCase(Locale.ROOT);
                    seen.add(gid);
                    Scored s = evaluate(gid, lookup, slots, onRelease);
                    if (s != null) scored.add(s);
                }
            }
        }
        if (scored.isEmpty()) return null;
        String[] countries = Config.get().preferredCountries();
        scored.sort(Comparator.comparingInt((Scored s) -> -s.explainedFiles)
                .thenComparingInt(s -> -s.alreadyOn)
                .thenComparing(s -> !"official".equalsIgnoreCase(nz(s.tl.releaseStatus())))
                .thenComparingInt(s -> countryRank(s.tl.country(), countries))
                .thenComparingInt(s -> s.tl.tracks().size())
                .thenComparing(s -> s.id));
        Scored best = scored.get(0);
        if (best.explainedFiles < 2 || best.explainedFiles * 2 <= files.size()) return null;

        Map<String, MusicBrainzClient.ReleaseTrack> moves = new LinkedHashMap<>();
        for (FileTrack f : files) {
            if (!f.movable() || f.release().equals(best.id)) continue;
            MusicBrainzClient.ReleaseTrack t = best.trackById.get(f.id());
            if (t != null) moves.put(f.id(), t);
        }
        return moves.isEmpty() ? null : new Plan(best.tl, moves, best.explainedFiles, files.size());
    }

    private record Scored(String id, MusicBrainzClient.ReleaseTracklist tl, Map<String, MusicBrainzClient.ReleaseTrack> trackById,
                          int explainedFiles, int alreadyOn) {}

    private static Scored evaluate(String id, Lookup lookup, List<List<AlbumMatcher.Item>> slots, Map<String, Integer> onRelease) {
        MusicBrainzClient.ReleaseTracklist tl;
        try { tl = lookup.release(id); } catch (Exception e) { return null; }
        if (tl == null || tl.tracks() == null || tl.tracks().isEmpty()) return null;
        Map<Integer, MusicBrainzClient.ReleaseTrack> pairs = AlbumMatcher.pairAsManyAsPossible(slots, tl);
        Map<String, MusicBrainzClient.ReleaseTrack> byId = new HashMap<>();
        int explained = 0;
        for (var e : pairs.entrySet())
            for (AlbumMatcher.Item it : slots.get(e.getKey())) { byId.put(it.id(), e.getValue()); explained++; }
        return new Scored(id, tl, byId, explained, onRelease.getOrDefault(id, 0));
    }

    private static int countryRank(String country, String[] preferred) {
        if (country == null || country.isBlank()) return preferred.length + 1;
        for (int i = 0; i < preferred.length; i++) if (preferred[i].trim().equalsIgnoreCase(country.trim())) return i;
        return preferred.length;
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
