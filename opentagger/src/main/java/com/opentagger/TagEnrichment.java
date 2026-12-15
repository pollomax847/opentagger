package com.opentagger;

import com.opentagger.model.TagInfo;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Étapes d'enrichissement/bookkeeping partagées entre les pipelines de tagging
 * (App CLI, BatchProcessor, TaggingWorker, InfoCompleterWorker, MatchDialog), pour
 * éviter que chacun recode sa propre version et qu'un correctif appliqué à l'un ne
 * se propage pas aux autres.
 *
 * Les clients (DiscogsClient/LastFmClient/CaaClient/FanArtClient) sont passés en
 * paramètre plutôt qu'instanciés ici : certains appelants tournent dans un pool de
 * threads et doivent garder le contrôle du partage/fraîcheur des instances
 * (voir le commentaire sur LastFmClient dans BatchProcessor — cette classe garde un
 * résultat en cache dans un champ d'instance et ne doit jamais être partagée entre
 * threads concurrents).
 */
public final class TagEnrichment {

    private TagEnrichment() {}

    /** Cascade de genre : Discogs puis Last.fm en repli, uniquement si absent. */
    public static void enrichGenre(TagInfo ti, DiscogsClient discogs, LastFmClient lastFm, MetadataCache cache) {
        if (ti.genre.isBlank()) {
            try { discogs.enrichGenres(ti, cache); } catch (Exception ignored) {}
        }
        if (ti.genre.isBlank()) {
            try { lastFm.enrichGenres(ti, cache); } catch (Exception ignored) {}
        }
    }

    /** Cascade d'informations artiste : Discogs (profil résolu par nom exact — biographie, vrai
     *  nom, URL) en premier, puis Last.fm inconditionnellement en complément — contrairement à
     *  enrichGenre ci-dessus, lastFm.enrichArtistUrls() n'est PAS un simple repli : il peuple aussi
     *  artistOfficialUrl/artistWikipediaUrl (jamais fournis par Discogs), donc doit tourner même
     *  si Discogs a déjà rempli la biographie (ses propres gardes internes par champ évitent tout
     *  travail redondant). Même garde silencieuse sur erreur réseau que enrichGenre. */
    public static void enrichArtistInfo(TagInfo ti, DiscogsClient discogs, LastFmClient lastFm, MetadataCache cache) {
        try { discogs.enrichArtistInfo(ti, cache); } catch (Exception ignored) {}
        try { lastFm.enrichArtistUrls(ti, cache); } catch (Exception ignored) {}
        enrichSourceDetails(ti, discogs, lastFm, cache);
    }

    /**
     * Détails release/piste des sources tierces (Discogs : id/master/styles/format/label ; Last.fm : URL,
     * auditeurs, écoutes globales) — branchés ICI parce que cette méthode est déjà appelée par TOUS les
     * pipelines d'enrichissement (TaggingWorker ×2, BatchProcessor, InfoCompleterWorker, MatchDialog,
     * AlbumCompletionWorker, App CLI) : un seul point à modifier au lieu de 7 (voir le commentaire
     * d'InfoCompleterWorker sur leurs divergences habituelles). Le nom "enrichArtistInfo" est historique.
     */
    private static void enrichSourceDetails(TagInfo ti, DiscogsClient discogs, LastFmClient lastFm, MetadataCache cache) {
        // enrichGenres() ne touche au genre que s'il est vide — l'appeler avec un genre déjà connu ne fait
        // que combler les champs Discogs encore vides (id, master, styles, format, label, code-barres...).
        if (Config.get().discogsAlwaysEnrich() && ti.discogsId.isBlank()) {
            try { discogs.enrichGenres(ti, cache); } catch (Exception ignored) {}
        }
        try { lastFm.enrichTrackStats(ti, cache); } catch (Exception ignored) {}
    }

    /**
     * Opus/Catalogue/Mouvement/Œuvre globale pour une piste classique, via le Work MB déjà lié à
     * l'enregistrement (voir {@link MusicBrainzClient#resolveClassicalWork}). Gate sur
     * {@code ti.workMbid} non vide plutôt que sur {@code ti.isClassical} : ce dernier vient d'une
     * heuristique locale (liste de noms de compositeurs, {@link LocalCorrector#detectClassical})
     * qui n'est pas câblée dans tous les pipelines (InfoCompleterWorker/AlbumCompletionWorker
     * notamment — même divergence que d'habitude) — un Work MB lié est un signal structurel fiable
     * qui ne dépend d'aucune heuristique ni de son câblage. Ne fait jamais planter l'appelant
     * (réseau, comme enrichGenre ci-dessus).
     */
    public static void enrichClassicalWork(TagInfo ti, MusicBrainzClient mb, MetadataCache cache) {
        if (ti.workMbid.isBlank()) return;
        try { mb.resolveClassicalWork(ti, cache); } catch (Exception ignored) {}
    }

    /**
     * Cascade de pochette : essaie chaque fournisseur activé, dans l'ordre configuré
     * ({@code cover.provider_order} — façon Picard, liste de fournisseurs
     * activables/réordonnables), jusqu'au premier succès. Fournisseurs connus :
     * {@code caa_release}, {@code caa_release_group}, {@code shazam} (URL déjà renvoyée par
     * SongRec au moment de l'identification, voir TagInfo.shazamCoverUrl — aucune recherche
     * supplémentaire, juste un téléchargement), {@code local}, {@code fanart},
     * {@code deezer} (dernier recours texte artiste+album, aucun MBID requis — voir DeezerClient,
     * utile notamment pour les fichiers identifiés par SongRec/AudD/texte sans confirmation
     * MusicBrainz, pour lesquels CAA/FanArt ne peuvent structurellement rien renvoyer).
     */
    public static Path resolveCover(TagInfo ti, File audioFile, CaaClient caa, FanArtClient fanArt,
                                     DeezerClient deezer, MetadataCache cache) {
        int min = Config.get().coverMinSize();
        Path best = null;
        long bestArea = -1;
        String bestWhat = "";
        for (String provider : Config.get().coverProviderOrder()) {
            Path cover = tryProvider(provider.trim(), ti, audioFile, caa, fanArt, deezer, cache);
            if (cover == null) continue;
            int[] wh = min > 0 ? imageSize(cover) : null;
            // Taille illisible (format que Java ne décode pas) : prise telle quelle, comme avant.
            if (wh == null || coverLargeEnough(wh[0], wh[1], min)) {
                if (best != null && !best.equals(cover)) discardTemporaryCover(best);
                return cover;
            }
            long area = (long) wh[0] * wh[1];
            if (area > bestArea) {
                if (best != null) discardTemporaryCover(best);
                best = cover;
                bestArea = area;
                bestWhat = provider.trim() + " " + wh[0] + "×" + wh[1];
            } else {
                discardTemporaryCover(cover);
            }
        }
        if (best != null)
            System.out.println("[OT] Pochette : aucune d'au moins " + min + " px carrée pour « " + ti.album
                    + " », la plus grande est gardée (" + bestWhat + ")");
        return best;
    }

    /** Comme le minwidth/enforce_ratio de fetchart (beets) : assez grande, et à peu près carrée (une vignette de vidéo
     *  16:9 ou une photo d'artiste n'est pas une pochette). */
    static boolean coverLargeEnough(int w, int h, int min) {
        if (w <= 0 || h <= 0) return false;
        if (Math.min(w, h) < min) return false;
        return Math.min(w, h) * 10 >= Math.max(w, h) * 8;   // au plus 25 % plus large que haute (ou l'inverse)
    }

    /** Largeur et hauteur lues dans l'en-tête de l'image (sans la décoder), ou null. */
    static int[] imageSize(Path image) {
        try (javax.imageio.stream.ImageInputStream in = javax.imageio.ImageIO.createImageInputStream(image.toFile())) {
            if (in == null) return null;
            java.util.Iterator<javax.imageio.ImageReader> readers = javax.imageio.ImageIO.getImageReaders(in);
            if (!readers.hasNext()) return null;
            javax.imageio.ImageReader r = readers.next();
            try {
                r.setInput(in, true, true);
                return new int[]{r.getWidth(0), r.getHeight(0)};
            } finally {
                r.dispose();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static Path tryProvider(String provider, TagInfo ti, File audioFile,
                                     CaaClient caa, FanArtClient fanArt, DeezerClient deezer,
                                     MetadataCache cache) {
        try {
            switch (provider) {
                case "caa_release":
                    if (Config.get().caaReleaseEnabled() && !ti.releaseMbid.isBlank())
                        return caa.downloadFromRelease(ti, cache);
                    return null;
                case "caa_release_group":
                    if (Config.get().caaReleaseGroupEnabled() && !ti.releaseGroupMbid.isBlank())
                        return caa.downloadFromReleaseGroup(ti, cache);
                    return null;
                case "shazam":
                    if (Config.get().shazamCoverEnabled() && !ti.shazamCoverUrl.isBlank())
                        return ImageDownloader.downloadToTempFile(ti.shazamCoverUrl, cache);
                    return null;
                case "local":
                    if (Config.get().coverSearchLocal())
                        return findLocalCover(audioFile.getParentFile());
                    return null;
                case "fanart":
                    if (Config.get().fanartEnabled() && !ti.artistMbid.isBlank())
                        return fanArt.downloadCover(ti, cache);
                    return null;
                case "deezer":
                    if (Config.get().deezerEnabled() && !ti.artist.isBlank() && !ti.album.isBlank())
                        return deezer.downloadCover(ti, cache);
                    return null;
                default:
                    return null;
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Noms de fichiers de pochette locale reconnus (aussi utilisé par
     *  {@link FileRenamer#deleteEmptyAncestors} pour savoir quels fichiers restants sont de simples
     *  résidus, pas du contenu réel, quand il nettoie les dossiers vidés de leurs pistes). */
    public static final Set<String> LOCAL_COVER_FILENAMES = Set.of(
            "folder.jpg", "cover.jpg", "front.jpg", "albumart.jpg", "album.jpg",
            "folder.png", "cover.png", "front.png");

    /** Supprime la pochette renvoyée par {@link #resolveCover} quand c'est un téléchargement temporaire. Le fournisseur
     *  « local » renvoie, lui, le folder.jpg/cover.jpg de l'utilisateur : ce fichier-là n'est JAMAIS supprimé. */
    public static void discardTemporaryCover(Path cover) {
        if (cover == null || cover.getFileName() == null) return;
        if (LOCAL_COVER_FILENAMES.contains(cover.getFileName().toString().toLowerCase(java.util.Locale.ROOT))) return;
        try { java.nio.file.Files.deleteIfExists(cover); } catch (Exception ignored) {}
    }

    /** Cherche une pochette dans le dossier : folder.jpg, cover.jpg, front.jpg… */
    public static Path findLocalCover(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        for (String name : LOCAL_COVER_FILENAMES) {
            File f = new File(dir, name);
            if (f.exists() && f.length() > 512) return f.toPath();
        }
        return null;
    }

    // ── Identification vidéo (clips téléchargés dans un conteneur non-audio) ──────────────────

    /**
     * Cascade d'identification indépendante pour un fichier vidéo (webm/vob/mpg/avi/mkv…) —
     * SongRec (Shazam) → AcoustID, même ordre documenté que TaggingWorker.findTags().
     * Écrite à neuf plutôt que réutilisée : findTags() est privée, ~400 lignes, et couplée à des
     * hypothèses inapplicables ici (tags déjà présents sur le fichier, ThreadLocal de session).
     * fpcalc/ffmpeg (dans SongRecClient/AcoustIdClient) n'ont aucune vérification
     * d'extension côté entrée : le fichier vidéo peut leur être passé directement.
     *
     * @return le résultat reconnu, ou {@code null} si rien n'est reconnu — signal pour ne PAS
     *         toucher la vidéo d'origine.
     */
    public static TagInfo identifyFromAudio(File fichier, SongRecClient songRec, AcoustIdClient acoustId,
                                             MusicBrainzClient mb,
                                             java.util.function.Consumer<String> log) throws Exception {
        if (SongRecClient.isAvailable()) {
            log.accept("  SongRec...");
            TagInfo sr = songRec.recognize(fichier);
            if (sr != null && !sr.artist.isBlank() && !sr.title.isBlank()) {
                TagInfo result = enrichViaMusicBrainz(sr, mb, log);
                result.identificationSource = MetadataCache.SOURCE_SONGREC;
                return result;
            }
        }

        if (!Config.get().acoustidKey().isBlank()) {
            log.accept("  AcoustID...");
            List<TagInfo> r = acoustId.identify(fichier);
            if (!r.isEmpty()) {
                TagInfo result = r.get(0);
                result.identificationSource = MetadataCache.SOURCE_ACOUSTID;
                return result;
            }
        }

        return null;
    }

    /** Complète un résultat SongRec brut via une recherche MusicBrainz (MBID, album, piste,
     *  disque…) si elle confirme avec un score ≥ 50 — même seuil que la cascade existante de
     *  TaggingWorker — sinon garde le résultat brut avec score 85. */
    private static TagInfo enrichViaMusicBrainz(TagInfo raw, MusicBrainzClient mb,
                                                 java.util.function.Consumer<String> log) throws Exception {
        List<TagInfo> mbResults = mb.searchRecording(raw.artist, raw.title);
        if (!mbResults.isEmpty() && mbResults.get(0).score >= 50) {
            TagInfo best = mbResults.get(0);
            if (best.album.isBlank()   && !raw.album.isBlank())   best.album   = raw.album;
            if (best.year.isBlank()    && !raw.year.isBlank())    best.year    = raw.year;
            if (best.genre.isBlank()   && !raw.genre.isBlank())   best.genre   = raw.genre;
            if (best.comment.isBlank() && !raw.comment.isBlank()) best.comment = raw.comment;
            best.score = 90;
            log.accept("  → " + best.artist + " – " + best.title + " [" + best.album + "]");
            return best;
        }
        raw.score = 85;
        log.accept("  → " + raw.artist + " – " + raw.title + " (MB non confirmé)");
        return raw;
    }

    /** Enregistre un tagging réussi dans le cache pour éviter les re-lookups. */
    public static void recordSuccess(MetadataCache cache, File fichier, TagInfo written) {
        cache.saveTaggingHistory(written);
        cache.recordFileTagging(fichier.getAbsolutePath(), written.recordingMbid);
    }

    /** Résultat de {@link #saveEntry}. {@code cover} : pochette réellement résolue (ou null si
     *  aucune trouvée) — les appelants qui construisent des suggestions à l'utilisateur (ex.
     *  "Pochette non trouvée") ne peuvent le savoir qu'ICI, pas pendant l'identification. */
    /** {@code duplicateOf} : non nul si le renommage a trouvé le même morceau déjà présent (fichier laissé en place, voir
     *  {@link DuplicateFileException}) ; {@code renameError} contient alors le message lisible. */
    public record SaveResult(TagInfo written, Path cover, Path finalPath, String renameError,
                              boolean durationMismatchMoved, Path duplicateOf) {}

    /**
     * Étape "Enregistrer" partagée (façon Picard : le disque n'est touché qu'ici, jamais pendant
     * l'identification) — écrit les tags, renomme si demandé, enregistre le cache/historique,
     * soumet à MusicBrainz. Consolide ce qui était dupliqué (avec des variantes divergentes, voir
     * les notes de session) dans TaggingWorker/AlbumCompletionWorker/InfoCompleterWorker/
     * MatchDialog — notamment le repli par clé synthétique quand recordingMbid est vide, que
     * l'ancien {@link #recordSuccess} n'avait jamais (contrairement à 3 des 4 copies inline qu'il
     * était censé remplacer).
     *
     * La pochette est résolue ICI, pas pendant l'identification : {@code resolveCover} télécharge
     * dans un fichier TEMPORAIRE (CAA/FanArt) — le résoudre pendant l'identification puis ne
     * l'utiliser que plus tard (potentiellement des heures après, voire une autre session une fois
     * Identifier/Enregistrer découplés) risquerait un fichier temporaire déjà nettoyé par l'OS entre
     * temps. Tout le reste de l'enrichissement (genre, BPM, empreinte, paroles, translittération)
     * ne touche que des champs texte de TagInfo, sans souci de durée de vie — ça reste dans la
     * phase Identifier comme avant.
     *
     * @param scanRoot   racine du dossier scanné (repli si aucune bibliothèque configurée), peut
     *                   être null — même résolution de racine que tous les appelants historiques
     *                   (bibliothèque configurée > scanRoot > dossier parent du fichier)
     * @param maskIndex  index du masque de renommage, ou toute valeur < 0 pour ne pas renommer
     *                   (le caller décide : soit directement -1, soit
     *                   {@code Config.get().autoRenameEnabled() ? Config.get().defaultRenameMask() : -1})
     * @param log        callback optionnel pour les messages de soumission MusicBrainz (peut être null)
     */
    public static SaveResult saveEntry(File fichier, TagInfo ti, CaaClient caa, FanArtClient fanArt,
                                        DeezerClient deezer, DiscogsClient discogs, TagWriter writer,
                                        FileRenamer renamer, MetadataCache cache, MusicBrainzOAuth mbOauth,
                                        Path scanRoot, int maskIndex,
                                        java.util.function.Consumer<String> log) throws Exception {
        Path cover = resolveCover(ti, fichier, caa, fanArt, deezer, cache);
        TagInfo written;
        try {
            // Écriture des tags (réécrit le fichier) : un accès à la fois par disque mécanique — voir DiskIoThrottle. Le réseau
            // (pochette, MusicBrainz) reste hors de cette section : le permis ne couvre que le travail de disque.
            java.util.concurrent.Semaphore diskGate = DiskIoThrottle.acquireFor(fichier);
            try {
                written = writer.write(fichier, ti, cover);
            } finally {
                DiskIoThrottle.release(diskGate);
            }

            // Copie de la pochette en fichier séparé (cover.jpg à côté de la piste) — même logique
            // que l'ancien bloc inline de TaggingWorker.processEntry(), déplacée ici car elle dépend
            // de `cover`, résolu seulement maintenant (voir plus haut).
            if (cover != null && Config.get().bool("cover.save_to_file", false)) {
                try {
                    String fname = Config.get().str("cover.filename", "cover");
                    String ext   = cover.getFileName().toString().toLowerCase().endsWith(".png") ? ".png" : ".jpg";
                    Path dest = fichier.toPath().resolveSibling(fname + ext);
                    if (!java.nio.file.Files.exists(dest) || Config.get().bool("cover.overwrite_file", false)) {
                        SaveJournal.beforeSidecar(dest);
                        java.nio.file.Files.copy(cover, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        SaveJournal.afterWrite(dest.toFile());
                    }
                } catch (Exception ignored) {}
            }

        } finally {
            // La pochette temporaire (CAA/FanArt/Deezer/Shazam) est déjà embarquée dans le fichier
            // audio (writer.write ci-dessus) et copiée en sidecar si demandé (juste au-dessus) — rien
            // ne la relit après ce point (les appelants ne testent que res.cover() == null). La
            // laisser traîner accumulait un fichier temporaire par piste sur toute une bibliothèque.
            // Dans un finally (et non juste après l'appel comme avant ce correctif) : writer.write()
            // lève régulièrement une exception (jaudiotagger M4A/WAV, disque plein...) — sans ça, la
            // pochette téléchargée restait sur toute écriture en échec, fuite de fichiers temporaires
            // qui s'accumule avec le taux d'échec réel observé sur cette bibliothèque.
            if (cover != null) {
                discardTemporaryCover(cover);
            }
        }

        // Paroles synchronisées (.lrc à côté de l'audio, même basename) — même logique/opt-in que
        // la pochette fichier juste au-dessus. Sidecar plutôt qu'un tag embarqué : voir la Javadoc
        // de TagInfo.syncedLyrics pour le pourquoi (support lecteur bien plus large, notamment
        // Plexamp). Écrase sans condition d'"overwrite" séparée (contrairement à la pochette) :
        // un .lrc existant vient forcément d'un enregistrement précédent de CE MÊME fichier, pas
        // d'une source externe à préserver.
        if (!written.syncedLyrics.isBlank() && Config.get().saveLrcFile()) {
            try {
                String name = fichier.getName();
                String stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
                Path lrcPath = fichier.toPath().resolveSibling(stem + ".lrc");
                SaveJournal.beforeSidecar(lrcPath);
                java.nio.file.Files.writeString(lrcPath, written.syncedLyrics);
                SaveJournal.afterWrite(lrcPath.toFile());
            } catch (Exception ignored) {}
        }

        String cacheKey = !written.recordingMbid.isBlank()
                ? written.recordingMbid : MetadataCache.syntheticKey(written.artist, written.title);
        String source = written.identificationSource.isBlank()
                ? MetadataCache.SOURCE_MBID : written.identificationSource;
        cache.saveTaggingHistory(written, cacheKey);
        cache.recordFileTagging(fichier.getAbsolutePath(), cacheKey, source);

        // Soumission AcoustID différée jusqu'ici : avant la séparation Identifier/Enregistrer,
        // TaggingWorker.processEntry() la déclenchait juste après writer.write(), conditionnée à
        // lastFindTagsSource (ThreadLocal, perdu à la fin de l'appel) — désormais persistée dans
        // TagInfo.identificationSource pour survivre à l'écart de temps entre les deux phases.
        // N'existait QUE dans ce pipeline avant ce correctif (ni albumFirstPass, ni
        // AlbumCompletionWorker, ni InfoCompleterWorker, ni MatchDialog ne soumettaient à
        // AcoustID) — centralisé ici, tous les pipelines qui appellent saveEntry() en bénéficient
        // maintenant de façon uniforme.
        // SUPPRIMÉ le 2026-09-20 : cette soumission automatique ne se déclenchait QUE pour les fichiers identifiés
        // PAR AcoustID (source == ACOUSTID) — précisément ceux dont AcoustID connaît déjà l'empreinte pour cet
        // enregistrement — donc une requête (+ un 2e fpcalc) par fichier pour ne rien apporter, à l'inverse de la
        // règle de Picard (ne soumettre que si AcoustID ne relie pas déjà l'empreinte à l'enregistrement : voir
        // AcoustIdSubmitter). La soumission utile reste l'action manuelle "Soumettre fingerprint AcoustID", qui
        // applique ce filtre. Soumettre automatiquement des identifications issues d'une recherche TEXTE (non
        // vérifiées) risquerait au contraire de polluer la base AcoustID de faux liens.

        // Contributions (AcoustID, tags/notes/collection MusicBrainz) : mises en file et envoyées par lots, comme Picard.
        ContributionQueue.offerSaved(fichier, ti, written, log != null ? log : msg -> {});

        Path finalPath = fichier.toPath();
        String renameError = null;
        Path duplicateOf = null;
        // « Morceau seul » (TagInfo.songOnly) : l'album du fichier est gardé faute de parution connue — le renommage par
        // masque le rangerait ailleurs que dans son dossier d'album, piste par piste. On n'y touche donc pas.
        if (maskIndex >= 0 && ti.songOnly && log != null)
            log.accept(I18n.t("  morceau seul : fichier laissé dans son dossier, pas de renommage"));
        if (maskIndex >= 0 && !ti.songOnly) {
            try {
                Path curPath   = fichier.toPath();
                Path oldParent = curPath.getParent();
                String libRoot = Config.get().effectiveLibraryRoot();
                Path root = (!libRoot.isBlank() && java.nio.file.Files.isDirectory(java.nio.file.Paths.get(libRoot)))
                        ? java.nio.file.Paths.get(libRoot)
                        : (scanRoot != null ? scanRoot : oldParent);
                // Déplacement/renommage : permis du disque de DESTINATION (c'est lui qui encaisse les écritures et les créations de
                // dossiers). Réentrant : la comparaison audio faite dans rename() relit des disques sans se bloquer elle-même.
                java.util.concurrent.Semaphore moveGate = DiskIoThrottle.acquireFor(root.toFile());
                Path newPath;
                try {
                    newPath = renamer.rename(curPath, written, maskIndex, root);
                } finally {
                    DiskIoThrottle.release(moveGate);
                }
                if (newPath != null) {
                    finalPath = newPath;
                    // Re-classer l'historique sous le nouveau chemin — sinon le prochain scan/
                    // redémarrage ne reconnaît plus ce fichier comme déjà tagué (loadTaggedPaths()
                    // cherche le chemin ACTUEL) et son statut retombe à PENDING malgré un fichier
                    // parfaitement tagué sur disque. cache.deleteFileHistory() existait déjà pour
                    // ça mais n'était appelée nulle part ; MainFrame.buildRenameJob() (renommage en
                    // masse) le fait correctement, ce pipeline (Enregistrer/BatchProcessor/App CLI)
                    // ne le faisait pas.
                    cache.deleteFileHistory(curPath.toFile().getAbsolutePath());
                    cache.recordFileTagging(newPath.toFile().getAbsolutePath(), cacheKey, source);
                    if (Config.get().deleteEmptyDirsAfterRename()) {
                        FileRenamer.deleteEmptyAncestors(oldParent, root);
                    }
                }
            } catch (DuplicateFileException ex) {
                duplicateOf = ex.existing();
                renameError = ex.getMessage();
                if (log != null) log.accept(ex.getMessage());
            } catch (Exception ex) {
                // FileSystemException sans « reason » renvoie juste « source -> cible » : on ajoute la nature de l'erreur.
                String m = ex.getMessage();
                renameError = m == null ? ex.getClass().getSimpleName()
                        : (ex instanceof java.nio.file.FileSystemException fse && fse.getReason() == null
                                ? m + " (" + ex.getClass().getSimpleName() + ")" : m);
            }
        }

            // Portrait d'artiste (artist.jpg dans le dossier de l'ARTISTE, après le renommage : voir artistPhotoFolder) — opt-in,
            // voir Config.artistPhotoEnabled(). Par défaut, un fichier déjà présent suffit (évite un
            // re-téléchargement à chaque piste du même artiste/album) ; artist_photo.overwrite_file
            // (même esprit que cover.overwrite_file) permet de forcer le remplacement — nécessaire
            // depuis qu'on sait qu'une mauvaise identification passée (mauvais artistMbid) peut avoir
            // écrit la photo d'un artiste sans rapport, sans qu'aucun mécanisme ne la corrige ensuite
            // (voir aussi l'action manuelle "Régénérer le portrait d'artiste").
            if (Config.get().artistPhotoEnabled() && fanArt != null) {
                Path artistPhoto = null;
                try {
                    // Un portrait déjà présent n'est pas re-téléchargé (sauf « écraser ») : on teste AVANT le réseau.
                    Path destDir = artistPhotoFolder(finalPath.toAbsolutePath(), ti);
                    String fname = Config.get().artistPhotoFilename();
                    boolean haveOne = java.nio.file.Files.exists(destDir.resolve(fname + ".jpg"))
                            || java.nio.file.Files.exists(destDir.resolve(fname + ".png"));
                    if (!haveOne || Config.get().artistPhotoOverwrite()) {
                        artistPhoto = fanArt.downloadArtistPhoto(ti, cache);
                        // Repli Discogs (nom exact) quand FanArt n'a rien — le cas le plus courant étant
                        // l'absence d'artistMbid (identification SongRec/texte seule, voir sa javadoc sur
                        // FanArtClient.downloadArtistPhoto) plutôt qu'un artiste réellement sans photo.
                        if (artistPhoto == null && discogs != null) {
                            artistPhoto = discogs.downloadArtistPhotoFallback(ti, cache);
                        }
                        // Dernier repli : Deezer, sans clé ni MBID.
                        if (artistPhoto == null && deezer != null) {
                            artistPhoto = deezer.downloadArtistPhoto(ti, cache);
                        }
                    }
                    if (artistPhoto != null) {
                        String ext   = artistPhoto.getFileName().toString().toLowerCase().endsWith(".png") ? ".png" : ".jpg";
                        Path dest = destDir.resolve(fname + ext);
                        if (!java.nio.file.Files.exists(dest) || Config.get().artistPhotoOverwrite()) {
                            SaveJournal.beforeSidecar(dest);
                            java.nio.file.Files.copy(artistPhoto, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            SaveJournal.afterWrite(dest.toFile());
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (artistPhoto != null) {
                        try { java.nio.file.Files.deleteIfExists(artistPhoto); } catch (Exception ignored) {}
                    }
                }
            }

        // Filet de sécurité APRÈS coup, pas avant : TaggingWorker bloque déjà en SKIPPED tout
        // candidat dont la durée ne correspond pas à MusicBrainz (voir FileEntry.isDurationMismatch)
        // avant même de proposer un taguage automatique — mais un match MANUEL (MatchDialog) passe
        // par ce même saveEntry() sans jamais avoir traversé cette porte, puisque l'utilisateur a
        // délibérément choisi ce candidat. On ne bloque donc jamais ici (le fichier reste TAGGED,
        // ses tags sont écrits normalement) : on se contente de le sortir de la bibliothèque
        // organisée vers le dossier de vérification dédié, pour qu'un écart réel (mauvais rip,
        // mauvaise édition) saute aux yeux sans jamais avoir empêché ou annulé un choix explicite.
        // Sans copie de la durée réelle sur le TagInfo choisi (MatchDialog ne le fait pas,
        // contrairement à TaggingWorker.processEntry() — voir son commentaire), written.durationSec
        // reste à 0 pour un match manuel : isDurationMismatch() renvoie alors toujours false, donc
        // ce filet n'agit jamais sur un choix humain explicite, uniquement sur les cas automatiques
        // qui auraient tout de même échappé à la porte amont (ex. CLI, historique de cache).
        boolean durationMismatchMoved = false;
        if (Config.get().durationMismatchMoveEnabled()
                && com.opentagger.model.FileEntry.isDurationMismatch(written.durationSec, written.mbDurationSec)) {
            String folder = Config.get().durationMismatchMoveFolder();
            if (!folder.isBlank()) {
                try {
                    Path moved = FileRenamer.moveToFolder(finalPath, java.nio.file.Paths.get(folder));
                    if (moved != null) { finalPath = moved; durationMismatchMoved = true; }
                } catch (Exception ignored) {}
            }
        }
        // (Supprimé 2026-09-24, demande utilisateur : "supprime l'écriture dans headphones navidrome, cela fait
        // planter les dockers".) Il y avait ici l'envoi automatique vers Headphones (findAlbum + addArtist +
        // queueAlbum après CHAQUE enregistrement de score >= 90) : sur un lot complet, des milliers d'appels HTTP
        // (un thread virtuel par fichier, chacun attendant jusqu'à 20 s) vers une instance Python mono-processus
        // qui relaie chaque recherche à MusicBrainz — 360 tentatives sur 389 étaient déjà des timeouts lors de la
        // première mesure (2026-08-30). OpenTagger n'écrit plus JAMAIS dans Headphones, et ne lit plus sa base
        // non plus depuis le 2026-09-25 (voir TaggingWorker.findTags(), ex-étape 0.62).

        return new SaveResult(written, cover, finalPath, renameError, durationMismatchMoved, duplicateOf);
    }

    /**
     * Étiquettes envoyées à MusicBrainz : chaque genre séparément, puis l'humeur. Le champ genre
     * sépare ses valeurs par « ; » (« Pop;Rock ») et parfois par « , » : jusqu'au 2026-12-09 seule la
     * virgule était coupée, et MusicBrainz recevait « pop;rock » ou « jazz;swing;traditional pop »
     * comme UNE étiquette. Le genre Discogs « Folk, World, & Country » donnait aussi « & Country ».
     */
    static java.util.List<String> mbTagNames(TagInfo info) {
        java.util.LinkedHashMap<String, String> tags = new java.util.LinkedHashMap<>();
        if (!info.genre.isBlank()) {
            for (String part : info.genre.split("[;,]")) {
                String t = part.trim().replaceFirst("^(?:&|(?i:and)\\s)\\s*", "").trim();
                if (!t.isEmpty()) tags.putIfAbsent(t.toLowerCase(java.util.Locale.ROOT), t);
            }
        }
        if (!info.mood.isBlank()) tags.putIfAbsent(info.mood.trim().toLowerCase(java.util.Locale.ROOT), info.mood.trim());
        return new java.util.ArrayList<>(tags.values());
    }

    private static String foldName(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    /**
     * Dossier où écrire le portrait de l'artiste. Navidrome, Plex et Jellyfin cherchent {@code artist.jpg} dans le
     * dossier de l'ARTISTE (le parent des dossiers d'albums), pas dans celui d'un album : l'ancien emplacement (à côté
     * des pistes) n'était vu par aucun d'eux. Si le dossier parent porte le nom de l'artiste (ou de l'artiste de
     * l'album) — disposition « Artiste/Album/piste » — on l'utilise ; si la piste est directement dans un dossier
     * « Artiste » aussi ; sinon (vrac, compilation, autre disposition) on garde le dossier de la piste.
     */
    public static Path artistPhotoFolder(Path track, TagInfo ti) {
        Path albumDir = track.getParent();
        if (albumDir == null) return track.toAbsolutePath().getParent();
        String a1 = foldName(ti.artist), a2 = foldName(ti.albumArtist);
        Path parent = albumDir.getParent();
        if (parent != null && parent.getFileName() != null) {
            String p = foldName(parent.getFileName().toString());
            if (!p.isEmpty() && (p.equals(a1) || p.equals(a2))) return parent;
        }
        if (albumDir.getFileName() != null) {
            String d = foldName(albumDir.getFileName().toString());
            if (!d.isEmpty() && (d.equals(a1) || d.equals(a2))) return albumDir;
        }
        return albumDir;
    }

    /** Convertit une valeur de rating brute (1-5 ou 1-255) en étoiles 1-5. Retourne 0 si non applicable. */
    static int parseStars(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            int v = Integer.parseInt(raw.trim());
            if (v >= 1 && v <= 5) return v;
            if (v >= 6 && v <= 255) return Math.max(1, Math.min(5, (int) Math.round(v * 5.0 / 255)));
        } catch (NumberFormatException ignored) {}
        return 0;
    }

    /**
     * Translittère l'artiste vers l'alias MusicBrainz dans l'une des locales préférées (par ordre
     * de priorité, voir Config.translateLocales()) si son nom n'est pas en écriture latine (ex.
     * cyrillique, japonais, coréen, chinois, arabe…) et que l'option est activée. {@code
     * aliasCache} évite de refaire le lookup réseau pour le même artiste sur plusieurs pistes —
     * passer une {@code ConcurrentHashMap} si l'appelant tourne dans un pool de threads (voir
     * TaggingWorker).
     */
    public static void translateArtist(TagInfo ti, MusicBrainzClient mb, java.util.Map<String, String> aliasCache) {
        if (!Config.get().translateArtists()) return;
        translateWith(ti, (mbid, name) -> {
            String key = mbid + "\u0000" + name;
            String known = aliasCache.get(key);
            if (known != null) return known;
            String found;
            try { found = mb.lookupArtistAlias(mbid, Config.get().translateLocales(), name); }
            catch (Exception e) { found = null; }
            if (found != null) aliasCache.put(key, found);   // un échec n'est pas retenu : réessayé au morceau suivant
            return found;
        });
    }

    /**
     * L'artiste ET l'artiste de l'album (2026-12-06 : seul le premier l'était — « Jay Chou » rangé sous « 周杰倫 »,
     * « Despina Vandi » sous « Δέσποινα Βανδή »). {@code latinOf} : (identifiant d'artiste, nom actuel) → nom latin, ""
     * s'il n'y en a pas ou si ce nom n'est pas celui de cet artiste, null si on ne sait pas. Le nom de tri n'est remplacé que s'il n'est pas déjà latin (« Nakamori, Akina » reste).
     */
    static void translateWith(TagInfo ti, java.util.function.BiFunction<String, String, String> latinOf) {
        String originalArtist = ti.artist;
        String a = latinName(ti.artist, ti.artistMbid, latinOf);
        if (a != null) {
            ti.artist = a;
            if (ti.artistSort.isBlank() || hasNonLatinChars(ti.artistSort)) ti.artistSort = a;
        }
        String albumMbid = !ti.albumArtistMbid.isBlank() ? ti.albumArtistMbid
                : (ti.albumArtist.equals(originalArtist) ? ti.artistMbid : "");
        String b = latinName(ti.albumArtist, albumMbid, latinOf);
        if (b != null) {
            ti.albumArtist = b;
            if (ti.albumArtistSort.isBlank() || hasNonLatinChars(ti.albumArtistSort)) ti.albumArtistSort = b;
        }
    }

    private static String latinName(String name, String mbid, java.util.function.BiFunction<String, String, String> latinOf) {
        if (mbid == null || mbid.isBlank() || !mostlyNonLatin(name) || severalArtists(name)) return null;
        String latin;
        try { latin = latinOf.apply(mbid.trim(), name); } catch (RuntimeException e) { return null; }
        return latin == null || latin.isBlank() ? null : latin;
    }

    /** « 西住みほ(cv.渕上舞) & 島田愛里寿(cv.竹達彩奈) », « MEDUZA х Becky Hill х Goodboys » (х cyrillique) : plusieurs artistes crédités. L'identifiant n'est que celui du premier ;
     *  son alias à la place de tout le crédit effacerait les autres — le nom reste tel quel. */
    private static final java.util.regex.Pattern SEVERAL_ARTISTS = java.util.regex.Pattern.compile(
            "(?i)\\s[&+x×хХ/]\\s|\\s(?:feat\\.?|ft\\.?|featuring|vs\\.?|with|and|et)\\s|[,、，＆&（(]|\\bcv\\.");

    /** Plus de lettres non latines que latines : « 中森明菜 », « Th エクスプレス » oui ; « Axwell Λ Ingrosso » (le Λ fait partie
     *  du nom — l'essai du 2026-12-06 l'aurait changé en « Angello & Ingrosso »), « DJ Блокnote », « 吴琳Lin » non. */
    static boolean mostlyNonLatin(String name) {
        if (!hasNonLatinChars(name)) return false;
        long latin = name.codePoints().filter(cp -> Character.isLetter(cp) && (cp <= 0x024F || (cp >= 0x1E00 && cp <= 0x1EFF))).count();
        long other = name.codePoints().filter(Character::isLetter).count() - latin;
        return other > latin;
    }

    static boolean severalArtists(String name) {
        return name != null && SEVERAL_ARTISTS.matcher(name).find();
    }

    /**
     * Retourne true si la chaîne contient un caractère non-latin (japonais, coréen, chinois,
     * arabe, cyrillique, hébreu, thaï…). Les caractères latins de base + latin étendu
     * (accents FR, etc.) passent.
     */
    public static boolean hasNonLatinChars(String s) {
        if (s == null || s.isBlank()) return false;
        return s.codePoints().anyMatch(cp -> {
            if (!Character.isLetter(cp)) return false;
            if (cp <= 0x024F) return false;
            if (cp >= 0x1E00 && cp <= 0x1EFF) return false; // accents vietnamiens etc.
            return true; // cyrillique, grec, arabe, CJK, hangul, kana…
        });
    }
}
