package com.opentagger.ui;

import com.opentagger.*;
import com.opentagger.I18n;
import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;

import javax.swing.*;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Passe complète style Jaikoz — enrichit les champs manquants de fichiers déjà identifiés.
 *
 * Contrairement à TaggingWorker, ne re-identifie pas le morceau (on connaît déjà
 * artiste + titre). Complète uniquement les champs vides :
 *   - album / année  → MB search (titre exact, puis titre nettoyé, puis artiste seul)
 *   - artistMbid     → MB artist search
 *   - genre          → Discogs puis Last.fm
 *   - mood           → Last.fm, sinon Essentia (écoute du fichier, ~20 s — voir étape 3 bis)
 *   - label / code-barres / date / ISRC / BPM / genre (dernier recours) → Deezer (étape 3 ter)
 *   - BPM            → ffmpeg
 *   - paroles        → LyricsClient
 *   - pochette       → repérée ici (embarquée ou non), résolue seulement à l'Enregistrement
 *                      (TagEnrichment.saveEntry(), via SaveWorker — façon Picard, voir
 *                      completeEntry())
 *
 * Ne touche plus le disque : un fichier complété repasse en IDENTIFIED (même s'il était déjà
 * TAGGED) pour attendre un "Enregistrer tout" — voir completeEntry().
 *
 * Parallélisé (un thread-pool, même clé de config "batch.threads" que TaggingWorker/
 * BatchProcessor/AlbumCompletionWorker) — avant ça, cette passe traitait un fichier à la fois
 * malgré exactement le même profil d'appels bloquants (MB, Discogs/Last.fm, BPM ffmpeg, paroles)
 * que TaggingWorker avant sa propre parallélisation. MusicBrainzClient et LastFmClient tiennent
 * un état mutable entre appels (même règle déjà établie ailleurs) — instance fraîche par tâche ;
 * Discogs/Lyrics/BpmDetector sont sans état, et TaggerScript/MetadataCache sont protégés en
 * interne par leurs propres synchronized — tous restent des champs partagés, comme dans
 * TaggingWorker.
 */
public class InfoCompleterWorker extends SwingWorker<Void, FileEntry> {

    private final List<FileEntry>        entries;
    private final Consumer<String>       onProgress;
    private final Consumer<FileEntry>    onUpdate;
    private final BiConsumer<Integer,Integer> onCount; // (done, total)

    private final DiscogsClient     discogs = new DiscogsClient();
    private final LocalCorrector    corrector = new LocalCorrector();
    private final TaggerScript      taggerScript = new TaggerScript();
    private final java.util.Map<String, String> aliasCache = new ConcurrentHashMap<>();
    private final LyricsClient      lyrics  = new LyricsClient();
    private final BpmDetector       bpmDet  = new BpmDetector();
    // Sans état d'appel-à-appel ; le nombre d'analyses simultanées est limité dans EssentiaClient
    // lui-même (sémaphore partagé avec TaggingWorker).
    private final EssentiaClient    essentia = new EssentiaClient();
    // Sans état d'appel-à-appel (cadence des requêtes = statique dans DeezerClient) : partagé.
    private final DeezerClient      deezer  = new DeezerClient();
    private final boolean essentiaEnabled = EssentiaClient.isOnPath();
    // Instance unique partagée entre threads, même choix que TaggingWorker.replayGain (voir son
    // commentaire) : ReplayGainAnalyzer n'a pas d'état d'appel-à-appel, contrairement à
    // MusicBrainzClient/LastFmClient (instance fraîche par tâche, voir plus bas).
    private final com.opentagger.ReplayGainAnalyzer replayGain = new com.opentagger.ReplayGainAnalyzer();

    private final boolean bpmEnabled   = BpmDetector.isAvailable();
    // ReplayGain : disponibilité figée à la construction (coûteux à tester), mais le RÉGLAGE est relu à chaque fichier — le « Mode Express » agit ainsi tout de suite, sans relancer la passe en cours.
    private final boolean rgAvailable  = com.opentagger.ReplayGainAnalyzer.isAvailable();
    private boolean rgEnabled() { return rgAvailable && Config.get().replayGainEnabled(); }

    private final AtomicInteger doneCount = new AtomicInteger();

    // Champ plutôt que variable locale de doInBackground() — même raison que TaggingWorker.pool/
    // AlbumCompletionWorker.pool (voir leurs commentaires) : sans ça, stopNow() n'interromprait
    // que le thread de doInBackground(), pas les tâches déjà soumises au pool.
    private volatile ExecutorService pool;

    // Pool de connexions SQLite — une par thread, réutilisée pour tous ses fichiers plutôt qu'une
    // par fichier (voir SaveWorker.cachePool pour le diagnostic complet, 2026-08-17 : NMT a montré
    // la catégorie "Other" grimper à 6+ Go sur ce même anti-motif "une connexion par fichier",
    // introduit ici le même jour — 2026-07-29 — que dans SaveWorker, jamais mesuré côté natif).
    private final java.util.concurrent.BlockingQueue<MetadataCache> cachePool =
            new java.util.concurrent.LinkedBlockingQueue<>();

    public InfoCompleterWorker(List<FileEntry> entries,
                               Consumer<String> onProgress,
                               Consumer<FileEntry> onUpdate,
                               BiConsumer<Integer,Integer> onCount) {
        this.entries    = entries;
        this.onProgress = onProgress;
        this.onUpdate   = onUpdate;
        this.onCount    = onCount;
    }

    /** À appeler à la place de cancel(true) directement (SwingWorker.cancel() est final) — voir
     *  TaggingWorker.stopNow(), même raison et même correctif. */
    /** Fin de créneau (MainFrame.autoCompleteIncomplete) : les fichiers en cours finissent normalement, aucun autre n'est
     *  commencé — contrairement à stopNow(), rien n'est interrompu au milieu d'un ffmpeg/Essentia. */
    private volatile boolean stopTakingNew = false;
    public void stopTakingNew() { stopTakingNew = true; }

    /** Fichiers déjà passés dans une Passe complète de cette session, avec le MBID d'enregistrement qu'ils portaient
     *  (2026-12-11) : sans ça, chaque passe repartait du début de la bibliothèque et refaisait les mêmes fichiers (ceux dont
     *  les paroles ou l'humeur restent introuvables restent « incomplets » pour toujours) — la passe ne finissait jamais et
     *  bloquait la ré-identification 9 h+. Un fichier ré-identifié vers un autre enregistrement est repris. */
    private static final java.util.Map<String, String> TRIED = new ConcurrentHashMap<>();
    public static boolean alreadyTried(String path, TagInfo ti) {
        String rec = TRIED.get(path);
        return rec != null && rec.equals(ti == null ? "" : ti.recordingMbid);
    }

    public void stopNow() {
        ExecutorService p = pool;
        if (p != null) p.shutdownNow();
        cancel(true);
    }

    @Override
    protected Void doInBackground() throws Exception {
        int total = entries.size();

        int threads = Math.max(1, Config.get().batchThreads());
        pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new java.util.ArrayList<>();

        // Une connexion par thread (voir cachePool) plutôt qu'une par fichier.
        for (int i = 0; i < threads; i++) cachePool.add(new MetadataCache());

        try {
            for (int i = 0; i < entries.size(); i++) {
                if (isCancelled()) break;
                final FileEntry entry  = entries.get(i);
                final int       fileIdx = i + 1;
                // Connexion empruntée au pool (une par thread, jamais partagée entre threads en
                // même temps — voir cachePool) : garde l'absence de verrou partagé du correctif
                // 2026-07-29 sans payer le coût mémoire natif d'une connexion par fichier.
                futures.add(pool.submit(() -> {
                    MetadataCache taskCache = cachePool.poll();
                    if (taskCache == null) taskCache = new MetadataCache(); // filet de sécurité
                    try {
                        processOne(entry, fileIdx, total, new MusicBrainzClient(), new LastFmClient(), taskCache);
                    } finally {
                        cachePool.offer(taskCache);
                    }
                }));
            }

            // WorkerHub.awaitAll() au lieu d'une boucle f.get() nue (2026-09-19, audit dédié
            // "blocages silencieux") — voir AlbumCompletionWorker pour le même correctif et son
            // pourquoi complet : sans timeout, un seul item bloqué gèle ce thread pour toujours,
            // sans la moindre trace.
            WorkerHub.awaitAll(pool, futures, WorkerHub.defaultFutureTimeoutSec());
        } finally {
            for (MetadataCache c : cachePool) c.close();
        }
        return null;
    }

    /** Traite un fichier. Appelé en parallèle, une tâche par fichier, depuis le pool créé dans
     *  doInBackground(). */
    private void processOne(FileEntry entry, int fileIdx, int total,
                             MusicBrainzClient mb, LastFmClient lastFm, MetadataCache cache) {
        if (isCancelled() || stopTakingNew) return;

        File fichier = entry.currentPath != null
                ? entry.currentPath.toFile()
                : entry.file;

        onProgress.accept(I18n.t("[%s/%s] %s", fileIdx, total, fichier.getName()));

        if (!fichier.exists()) {
            log(I18n.t("▶ SKIP %s (fichier introuvable)", fichier.getName()));
            onCount.accept(doneCount.incrementAndGet(), total);
            publish(entry);
            return;
        }

        CURRENT_FILE.set(fichier.getName());
        log(I18n.t("▶ COMPLÉTER %s", fichier.getName()));

        try {
            completeEntry(entry, fichier, mb, lastFm, cache);
        } catch (Exception ex) {
            log(I18n.t("  ✗ erreur: %s", ex.getMessage()));
        }
        TagInfo after = entry.result;
        TRIED.put(fichier.getAbsolutePath(), after == null ? "" : after.recordingMbid);

        onCount.accept(doneCount.incrementAndGet(), total);
        publish(entry);
    }

    private void completeEntry(FileEntry entry, File fichier, MusicBrainzClient mb, LastFmClient lastFm,
                                MetadataCache cache) throws Exception {
        // Lire le TagInfo actuel depuis e.result ou depuis le fichier
        // COPIE de entry.result, jamais modifiée sur place : un Enregistrement peut tourner en même
        // temps (voir WorkerHub.conflictsWith, SAVE ∥ INFO_COMPLETER) et lire ce même TagInfo —
        // le résultat complété n'est publié qu'en fin de traitement, sur l'EDT (étape 8).
        final TagInfo base = entry.result;   // ce qui a été complété : publié seulement si rien d'autre ne l'a remplacé entre-temps
        TagInfo ti = base != null ? base.copy() : readTagsFromFile(fichier);
        if (ti == null || (ti.artist.isBlank() && ti.title.isBlank())) {
            log(I18n.t("  ignoré (artiste+titre vides)"));
            return;
        }

        boolean changed = false;

        // ── 1. MusicBrainz : album, année, IDs ────────────────────────────
        // Condition allégée : déclencher uniquement si données essentielles manquantes.
        // recordingMbid inclus : sans lui, un fichier avec artistMbid/album/year déjà remplis
        // (identifié par SongRec/texte sans jamais avoir été confirmé par une recherche MB) ne
        // relançait jamais cette recherche, alors que c'est justement recordingMbid.isBlank() qui
        // déclenche le badge "⚠ MBID d'enregistrement manquant" dans TaggingWorker.buildSuggestions.
        // country/releaseType/originalYear ajoutés au déclencheur (2026-09-01, rattrapage demandé
        // par l'utilisateur) : ces 3 champs restaient vides sur la quasi-totalité de la bibliothèque
        // déjà taguée, y compris des fichiers par ailleurs complets (album/year/artistMbid/
        // recordingMbid déjà remplis) — le raccourci "tags MB existants" de TaggingWorker ne les a
        // jamais récupérés puisqu'il ne refait pas de recherche MB. Les drapeaux isSoundtrack/isLive/
        // isGreatestHits/isCompilation n'ont pas besoin d'un déclencheur dédié : ils profitent de la
        // même recherche MB ci-dessous via fillFlag(), déclenchée par ces 3 champs.
        boolean needsMb = ti.album.isBlank() || ti.year.isBlank()
                || ti.artistMbid.isBlank()   || ti.recordingMbid.isBlank()
                || ti.country.isBlank()      || ti.releaseType.isBlank() || ti.originalYear.isBlank();
        if (needsMb) {
            TagInfo mbr = null;
            final int fileSec = ti.durationSec > 0 ? ti.durationSec
                    : (entry.current != null ? entry.current.durationSec : 0);

            // Lookup direct si recordingMbid connu → plus rapide et précis que text search
            // Tout résultat (lookup par MBID comme recherche texte) doit nommer le même artiste ET le même titre
            // que le fichier avant qu'on en recopie quoi que ce soit — voir SameSong (2026-11-07). Avant : le MBID
            // déjà présent était cru sans vérification (les MBID des tags sont souvent faux), et la recherche texte
            // prenait le 1er résultat sur la seule note MusicBrainz (relative : ~100 pour le premier, même quand
            // c'est un autre morceau). Résultat réel : « Taylor Swift – Style » complété avec l'artiste de
            // l'album, le tri, l'ISRC et les dates de « 2Pac – Thug Style ».
            if (!ti.recordingMbid.isBlank()) {
                log(I18n.t("  MB lookup: %s", ti.recordingMbid));
                TagInfo full = mb.lookupRecording(ti.recordingMbid);
                if (full != null && !full.title.isBlank()) {
                    if (SameSong.matches(ti.artist, ti.title, full.artist, full.title)
                            && lengthContradicts(fileSec, full.mbDurationSec)) {
                        log(I18n.t("  MB lookup ⚠ %s – %s dure %s, le fichier %s : ce n'est pas cet enregistrement, ignoré",
                                full.artist, full.title, mmss(full.mbDurationSec), mmss(fileSec)));
                    } else if (SameSong.matches(ti.artist, ti.title, full.artist, full.title)) {
                        mbr = full;
                        log(I18n.t("  MB lookup→ %s – %s [%s %s]", full.artist, full.title, full.album, full.year));
                    } else {
                        log(I18n.t("  MB lookup ⚠ %s – %s ne correspond pas au fichier (%s – %s) : ignoré",
                                full.artist, full.title, ti.artist, ti.title));
                    }
                }
            }

            // Fallback : recherche texte si lookup échoue ou MBID absent — seulement si le fichier dit clairement
            // qui il est (artiste et titre non vides, non génériques) : sinon aucun résultat ne peut être vérifié.
            if (mbr == null && !SameSong.verifiable(ti.artist, ti.title)) {
                log(I18n.t("  MB search ignorée : artiste ou titre manquant, impossible de vérifier un résultat"));
            } else if (mbr == null) {
                log(I18n.t("  MB search: '%s' / '%s'", ti.artist, ti.title));
                mbr = mbLookup(mb, ti, ti.title, fileSec);
                // Seulement le featuring : retirer une parenthèse de version (« (Fort Romeau Remix) ») complétait le
                // fichier avec l'album, l'année et les identifiants d'une AUTRE version — voir MatchScorer.withoutFeaturing().
                String clean = MatchScorer.withoutFeaturing(ti.title);
                if (mbr == null && !clean.equals(ti.title.trim())) {
                    log(I18n.t("  MB search (nettoyé): '%s'", clean));
                    mbr = mbLookup(mb, ti, clean, fileSec);
                }
                if (mbr == null && !ti.title.isBlank()) {
                    // Dernier essai avec titre tronqué — seuil plus élevé (90%)
                    // pour éviter d'accepter un enregistrement différent partageant les 2 premiers mots
                    String[] words = ti.title.split("\\s+");
                    if (words.length > 1) {
                        String short1 = words[0] + " " + words[1];
                        TagInfo candidate = mbLookupStrict(mb, ti, short1, 90, fileSec);
                        if (candidate != null && titlesSimilar(ti.title, candidate.title)) {
                            mbr = candidate;
                            log(I18n.t("  MB search (titre court): '%s'", short1));
                        }
                    }
                }
            }

            if (mbr != null) {
                log(I18n.t("  MB trouvé: %s – %s [%s %s]", mbr.artist, mbr.title, mbr.album, mbr.year));
                // Un seul résumé listant les champs réellement remplis plutôt que 20 fillBlank()
                // muets — sans ça, un fichier qui repassait "✓ complété" ne disait jamais QUOI
                // avait été trouvé, seulement l'enregistrement MB apparié (retour utilisateur).
                List<String> filled = new ArrayList<>();
                if (fillBlank(ti, "album",             mbr.album))            filled.add("album");
                if (fillBlank(ti, "year",              mbr.year))             filled.add("year");
                if (fillBlank(ti, "track",             mbr.track))            filled.add("track");
                if (fillBlank(ti, "trackTotal",        mbr.trackTotal))       filled.add("trackTotal");
                if (fillBlank(ti, "discNo",            mbr.discNo))           filled.add("discNo");
                if (fillBlank(ti, "albumArtist",       mbr.albumArtist))      filled.add("albumArtist");
                if (fillBlank(ti, "albumArtistSort",   mbr.albumArtistSort))  filled.add("albumArtistSort");
                if (fillBlank(ti, "artistSort",        mbr.artistSort))       filled.add("artistSort");
                if (fillBlank(ti, "artistMbid",        mbr.artistMbid))       filled.add("artistMbid");
                if (fillBlank(ti, "releaseMbid",       mbr.releaseMbid))      filled.add("releaseMbid");
                if (fillBlank(ti, "releaseGroupMbid",  mbr.releaseGroupMbid)) filled.add("releaseGroupMbid");
                if (fillBlank(ti, "recordingMbid",     mbr.recordingMbid))    filled.add("recordingMbid");
                if (fillBlank(ti, "work",              mbr.work))             filled.add("work");
                if (fillBlank(ti, "workMbid",          mbr.workMbid))         filled.add("workMbid");
                if (fillBlank(ti, "isrc",              mbr.isrc))             filled.add("isrc");
                if (fillBlank(ti, "language",          mbr.language))        filled.add("language");
                if (fillBlank(ti, "script",            mbr.script))           filled.add("script");
                if (fillBlank(ti, "country",           mbr.country))          filled.add("country");
                if (fillBlank(ti, "releaseType",       mbr.releaseType))      filled.add("releaseType");
                if (fillBlank(ti, "originalYear",      mbr.originalYear))     filled.add("originalYear");
                if (fillBlank(ti, "date",              mbr.date))             filled.add("date");
                if (fillBlank(ti, "originalDate",      mbr.originalDate))     filled.add("originalDate");
                if (fillBlank(ti, "artists",           mbr.artists))          filled.add("artists");
                if (fillBlank(ti, "artistsSort",       mbr.artistsSort))      filled.add("artistsSort");
                if (fillFlag(ti, "isSoundtrack",       mbr.isSoundtrack))     filled.add("isSoundtrack");
                if (fillFlag(ti, "isLive",             mbr.isLive))           filled.add("isLive");
                if (fillFlag(ti, "isGreatestHits",     mbr.isGreatestHits))   filled.add("isGreatestHits");
                if (fillFlag(ti, "isCompilation",      mbr.isCompilation))    filled.add("isCompilation");
                if (!filled.isEmpty()) { log(I18n.t("  ✎ rempli: %s", String.join(", ", filled))); changed = true; }
            } else if (ti.artistMbid.isBlank()) {
                // Fallback minimal : artistMbid pour la pochette
                log(I18n.t("  MB artist search: '%s'", ti.artist));
                String amid = mb.searchArtistMbid(ti.artist);
                if (!amid.isBlank()) {
                    ti.artistMbid = amid;
                    log(I18n.t("  artistMbid←MB: %s", amid));
                    changed = true;
                }
            }
        }

        // ── 2. Genre ──────────────────────────────────────────────────────
        String genreBefore = ti.genre;
        TagEnrichment.enrichGenre(ti, discogs, lastFm, cache);
        if (!ti.genre.equals(genreBefore)) { log(I18n.t("  genre=%s", ti.genre)); changed = true; }

        // ── 2a. Infos artiste (biographie/vrai nom/URLs) — jamais câblé dans ce pipeline avant
        // ce correctif (même divergence que d'habitude entre InfoCompleterWorker et les 6 autres
        // pipelines d'enrichissement, voir TaggingWorker/BatchProcessor/App.java/MatchDialog).
        String artistInfoBefore = ti.artistBio + "|" + ti.artistRealName + "|" + ti.artistDiscogsUrl
                + "|" + ti.artistOfficialUrl + "|" + ti.artistWikipediaUrl;
        TagEnrichment.enrichArtistInfo(ti, discogs, lastFm, cache);
        String artistInfoAfter = ti.artistBio + "|" + ti.artistRealName + "|" + ti.artistDiscogsUrl
                + "|" + ti.artistOfficialUrl + "|" + ti.artistWikipediaUrl;
        if (!artistInfoAfter.equals(artistInfoBefore)) changed = true;

        // ── 2b. Opus/Catalogue/Mouvement/Œuvre globale (classique) ─────────
        // detectClassical() (remplit ti.isClassical, la case "Musique classique" du panneau) était
        // absent de ce pipeline — TaggingWorker/BatchProcessor/MatchDialog/App.java l'appellent via
        // LocalCorrector.correct(), mais InfoCompleterWorker n'a jamais eu de LocalCorrector du
        // tout. enrichClassicalWork() (juste en dessous) contourne déjà le problème pour les DONNÉES
        // (basé sur la présence d'un Work MB, pas sur isClassical), mais la case à cocher elle-même
        // pouvait rester décochée à tort si aucun Work MB n'était trouvé.
        String classicalBefore = ti.isClassical + "|" + ti.opus + "|" + ti.classicalCatalog + "|" + ti.movementNo + "|" + ti.overallWork;
        corrector.detectClassical(ti);
        TagEnrichment.enrichClassicalWork(ti, mb, cache);
        String classicalAfter  = ti.isClassical + "|" + ti.opus + "|" + ti.classicalCatalog + "|" + ti.movementNo + "|" + ti.overallWork;
        if (!classicalAfter.equals(classicalBefore)) { log(I18n.t("  œuvre=%s opus=%s", ti.overallWork, ti.opus)); changed = true; }

        // ── 3. Mood ───────────────────────────────────────────────────────
        if (ti.mood.isBlank()) {
            try { lastFm.enrichMood(ti, cache); if (!ti.mood.isBlank()) { log(I18n.t("  mood←lastfm=%s", ti.mood)); changed = true; } } catch (Exception ignored) {}
        }

        // ── 3 bis. Essentia : humeur par l'écoute du fichier (et BPM/tonalité s'ils manquent) ──
        // Last.fm refuse la clé depuis ~2026-12-05 (« Pro Required ») : sans cette étape, la passe
        // ne trouvait plus d'humeur que dans les tags MB/Discogs. Avant l'étape BPM (4) : le BPM
        // d'Essentia, plus précis, évite alors le détecteur ffmpeg. Les tags du fichier ne sont
        // relus que si ti vient d'une identification (base) — sinon ti EST déjà ce qu'il y a sur
        // le disque — et seulement ici, quand une analyse de ~20 s est en jeu.
        if (essentiaEnabled && EssentiaClient.needsListening(ti, null)) {
            TagInfo onDisk = ti;
            if (base != null) {
                try { onDisk = TagReader.read(fichier); } catch (Exception e) { onDisk = null; }
            }
            if (EssentiaClient.needsListening(ti, onDisk)) {
                TagInfo heard = new TagInfo();
                String failed = essentia.analyze(fichier.getAbsolutePath(), heard);
                if (failed != null) {
                    log(I18n.t("  essentia : échec (%s)", failed));
                } else {
                    List<String> filled = EssentiaClient.fillBlanks(heard, ti, onDisk);
                    if (!filled.isEmpty()) {
                        log(I18n.t("  mood←essentia=%s (rempli : %s)", ti.mood, String.join(", ", filled)));
                        changed = true;
                    }
                }
            }
        }

        // ── 3 ter. Deezer : label, code-barres, date, ISRC, BPM, genre — seulement les champs vides ──
        // Ajouté le 2026-12-07 à la demande de l'utilisateur. Après Essentia (son BPM, mesuré sur le
        // fichier, passe avant celui de Deezer) et avant le détecteur BPM ffmpeg (étape 4). Les verrous
        // (même artiste/titre, même durée ±3 s, même album pour les champs d'album) sont dans
        // DeezerClient.find() — un fichier sans durée connue n'est cherché que par son ISRC.
        if (blank(ti.isrc) || blank(ti.bpm) || blank(ti.label) || blank(ti.barcode)
                || blank(ti.year) || blank(ti.date) || blank(ti.genre)) {
            int fileSec = ti.durationSec > 0 ? ti.durationSec
                    : (entry.current != null ? entry.current.durationSec : 0);
            try {
                DeezerClient.Found dz = deezer.find(ti, fileSec, cache);
                if (dz == null) {
                    log(I18n.t("  Deezer : aucun morceau sûr (même artiste, même titre, même durée)"));
                } else {
                    List<String> filled = DeezerClient.fill(ti, dz.track(), dz.album());
                    String where = JsonText.of(dz.track().path("album").path("title"), "");
                    if (!filled.isEmpty()) {
                        log(I18n.t("  Deezer (%s) → « %s » : rempli %s", dz.how(), where, String.join(", ", filled)));
                        changed = true;
                    } else {
                        log(I18n.t("  Deezer (%s) → « %s » : rien de plus", dz.how(), where));
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            } catch (Exception ex) {
                log(I18n.t("  Deezer : échec (%s)", ex.getMessage()));
            }
        }

        // ── 3c. Mots-clés (mêmes tags Last.fm que ci-dessus, voir enrichTags()) ─
        if (ti.tags.isBlank()) {
            try { lastFm.enrichTags(ti, cache); if (!ti.tags.isBlank()) changed = true; } catch (Exception ignored) {}
        }

        // ── 3b. Translittération artiste (si nom non-Latin et option activée) ───
        String artistBeforeTranslit = ti.artist;
        TagEnrichment.translateArtist(ti, mb, aliasCache);
        if (!ti.artist.equals(artistBeforeTranslit)) {
            log(I18n.t("  translit: %s → %s", artistBeforeTranslit, ti.artist));
            changed = true;
        }

        // ── 4. BPM ────────────────────────────────────────────────────────
        if (ti.bpm.isBlank() && bpmEnabled) {
            int bpm = bpmDet.detect(fichier.getAbsolutePath());
            if (bpm > 0) { ti.bpm = String.valueOf(bpm); log(I18n.t("  bpm=%s", bpm)); changed = true; }
        }

        // ── 4b. ReplayGain — absent de ce pipeline jusqu'à ce correctif (2026-09-13), ajouté au
        // même moment que le "Mode Express" (voir Config.setExpressMode()) : c'est le seul des 3
        // réglages coupés par ce mode qui n'avait ENCORE aucune passe de rattrapage (photo d'artiste
        // → "Rafraîchir tags..." ; paroles/genre/bio → déjà juste au-dessus/en-dessous dans ce même
        // fichier). Ne fait QUE peupler les champs ici (comme BPM/paroles ci-dessus) — l'écriture
        // réelle sur le fichier attend, comme le reste de cette passe, un futur "Enregistrer tout".
        if (ti.replayGainTrackGain.isBlank() && rgEnabled()) {
            try {
                com.opentagger.ReplayGainAnalyzer.RGResult rg = replayGain.analyze(fichier.getAbsolutePath());
                if (rg != null) {
                    ti.replayGainTrackGain = rg.trackGain();
                    ti.replayGainTrackPeak = rg.trackPeak();
                    log(I18n.t("  replaygain=%s", rg.trackGain()));
                    changed = true;
                }
            } catch (Exception ignored) {}
        }

        // ── 5. Paroles ─────────────────────────────────────────────────────
        if (ti.lyrics.isBlank()) {
            try {
                String before = ti.lyrics;
                lyrics.enrich(ti);
                if (!ti.lyrics.equals(before)) { log(I18n.t("  lyrics trouvées")); changed = true; }
            } catch (Exception ignored) {}
        }

        // ── 6. Pochette : vérifier seulement si une pochette est déjà embarquée (lecture locale,
        // pas de réseau) — la résolution réelle (CAA/local/fanart) est différée à
        // l'Enregistrement (TagEnrichment.saveEntry(), via SaveWorker), façon Picard : elle
        // télécharge dans un fichier temporaire qui ne survivrait pas à un Enregistrer différé
        // (potentiellement des heures plus tard, voire une autre session). `coverMissing` sert
        // seulement à décider si ce fichier mérite d'être proposé à l'enregistrement même quand
        // aucun champ texte n'a changé (avant, une pochette trouvée suffisait à elle seule à
        // déclencher l'écriture).
        boolean coverMissing = !hasCoverInFile(fichier);

        // ── 7. Script tagger utilisateur (avant le test de changement : un script
        // activé est une modification intentionnelle même si non détectable par diff) ──
        if (taggerScript.apply(ti)) changed = true;

        // ── 8. Plus d'écriture ici — façon Picard, l'identification (et cette passe de
        // complétion, qui en est une variante) ne touche jamais le disque. Un fichier déjà
        // TAGGED redevient IDENTIFIED (à nouveau "non enregistré") si de nouvelles informations
        // ont été trouvées, jusqu'à ce qu'un futur "Enregistrer tout" les écrive — cache,
        // renommage et soumission MB attendent tous TagEnrichment.saveEntry(), appelé plus tard
        // par SaveWorker.
        if (changed || coverMissing) {
            final TagInfo finalTi = ti;
            // Muter entry SUR l'EDT, pas ici : ce FileEntry est aussi lu par le TableRowSorter
            // en direct depuis l'EDT, et une mutation concurrente pendant un tri casse le
            // contrat de Comparator (déjà vu 697× en 3 jours dans TaggingWorker — même défaut).
            // Résultat remplacé pendant la complétion (complétion d'album qui réaffecte la piste, ré-identification,
            // enregistrement — voir WorkerHub.conflictsWith) : la copie complétée est périmée, on ne l'écrit pas par-dessus.
            SwingUtilities.invokeLater(() -> {
                if (entry.result != base) {
                    System.out.println("[OT] Passe complète : " + entry.filename()
                            + " modifié entre-temps par une autre tâche — complétion non appliquée (refaite à la prochaine passe).");
                    return;
                }
                entry.result  = finalTi;
                entry.status  = FileEntry.Status.IDENTIFIED;
                entry.message = "";
            });
            // Distingue le cas où RIEN de textuel n'a été trouvé mais coverMissing a quand même
            // déclenché le passage en IDENTIFIED — "✓ complété" y était trompeur (rien n'a été
            // rempli, voir retour utilisateur), le fichier attend juste une pochette potentielle
            // à l'Enregistrement (voir commentaire de coverMissing ci-dessus).
            log(changed
                ? I18n.t("  ✓ complété, en attente d'enregistrement")
                : I18n.t("  ○ pochette manquante (recherchée à l'enregistrement) — rien d'autre à compléter"));
        } else {
            log(I18n.t("  — déjà complet, rien à faire"));
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Cherche dans MB et retourne le premier résultat vérifié (score ≥ 70), sinon null. */
    private TagInfo mbLookup(MusicBrainzClient mb, TagInfo file, String title, int fileSec) {
        return mbLookupStrict(mb, file, title, 70, fileSec);
    }

    /**
     * Cherche dans MB (artiste du fichier + {@code title}) et retourne le premier résultat de score ≥ minScore qui
     * est bien le morceau du fichier ({@link #isSameSong} : même artiste ET même titre que le fichier, comparés au
     * titre COMPLET du fichier, pas au titre raccourci de la requête). Les résultats suivants sont aussi regardés :
     * le bon morceau n'est pas toujours le premier.
     */
    private TagInfo mbLookupStrict(MusicBrainzClient mb, TagInfo file, String title, int minScore, int fileSec) {
        try {
            for (TagInfo r : mb.searchRecording(file.artist, title)) {
                if (r.score < minScore) continue;
                if (lengthContradicts(fileSec, r.mbDurationSec)) {
                    log(I18n.t("  MB search ⚠ %s – %s écarté : dure %s, le fichier %s", r.artist, r.title,
                            mmss(r.mbDurationSec), mmss(fileSec)));
                    continue;
                }
                if (isSameSong(file, r)) return r;
                log(I18n.t("  MB search ⚠ %s – %s écarté : ce n'est pas %s – %s", r.artist, r.title, file.artist, file.title));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Vrai si le fichier et l'enregistrement MusicBrainz ne peuvent pas être le même son : plus d'une minute ET plus d'un
     * quart d'écart. Vu en direct le 2026-12-05 : une vidéo YouTube de 25 min dont un autre outil avait rempli les tags
     * avec « T. Rex – Talking to a Critic » (une interview d'une minute) était complétée avec l'album, la parution et le
     * genre de T. Rex, parce que l'artiste et le titre du fichier concordaient avec ce MBID. Une durée inconnue (0) ne
     * contredit rien.
     */
    static boolean lengthContradicts(int fileSec, int mbSec) {
        if (fileSec <= 0 || mbSec <= 0) return false;
        int d = Math.abs(fileSec - mbSec);
        return d > 60 && d > 0.25 * Math.max(fileSec, mbSec);
    }

    private static String mmss(int sec) {
        return sec <= 0 ? "?" : String.format("%d:%02d", sec / 60, sec % 60);
    }

    /** Package-privé pour les tests : le résultat {@code r} décrit-il le morceau du fichier {@code file} ? */
    static boolean isSameSong(TagInfo file, TagInfo r) {
        return SameSong.matches(file.artist, file.title, r.artist, r.title);
    }

    /** Retourne true si deux titres partagent ≥ 60% de leurs mots (après normalisation). */
    private static boolean titlesSimilar(String a, String b) {
        if (a == null || b == null) return false;
        String[] wa = a.toLowerCase().replaceAll("[^a-z0-9 ]", " ").trim().split("\\s+");
        String[] wb = b.toLowerCase().replaceAll("[^a-z0-9 ]", " ").trim().split("\\s+");
        if (wa.length == 0 || wb.length == 0) return false;
        java.util.Set<String> setB = new java.util.HashSet<>(java.util.Arrays.asList(wb));
        int shared = 0;
        for (String w : wa) if (setB.contains(w)) shared++;
        return shared >= Math.max(1, (int)(wa.length * 0.6));
    }

    /** Remplit un champ vide. Retourne true si modifié. */
    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private boolean fillBlank(TagInfo ti, String field, String value) {
        if (value == null || value.isBlank()) return false;
        try {
            var f = TagInfo.class.getField(field);
            String cur = (String) f.get(ti);
            if (cur == null || cur.isBlank()) { f.set(ti, value); return true; }
        } catch (Exception ignored) {}
        return false;
    }

    /** Variante de fillBlank() pour les drapeaux "0"/"1" (isSoundtrack, isLive, isGreatestHits…) :
     *  ces champs valent "0" par défaut dans TagInfo, donc fillBlank() (qui teste isBlank()) ne les
     *  remplit jamais — "0" n'est pas vide. Ne fait passer "0"→"1" que si MB confirme le drapeau ;
     *  ne redescend jamais un "1" (posé manuellement ou par une passe précédente) vers "0". */
    private boolean fillFlag(TagInfo ti, String field, String value) {
        if (!"1".equals(value)) return false;
        try {
            var f = TagInfo.class.getField(field);
            String cur = (String) f.get(ti);
            if (!"1".equals(cur)) { f.set(ti, "1"); return true; }
        } catch (Exception ignored) {}
        return false;
    }

    /** Lit les tags essentiels depuis le fichier (artist, title, album, year, mbids…). */
    private TagInfo readTagsFromFile(File f) {
        // Opus/AAC/WV/APE : jaudiotagger ne sait pas les lire du tout (voir FfmpegTagIO).
        if (com.opentagger.FfmpegTagIO.handles(f)) return com.opentagger.FfmpegTagIO.read(f);
        try {
            AudioFile af = AudioFileIO.read(f);
            Tag tag = af.getTag();
            if (tag == null) return null;
            TagInfo ti = new TagInfo();
            // isGenericIdentityValue() : ne jamais faire confiance à un artiste/titre/album déjà
            // cassé sur le fichier ("1", "Unknown Artist"...) — sans ce garde, une valeur poubelle
            // déjà présente se recopiait telle quelle à chaque complétion, indéfiniment (bug réel
            // trouvé le 2026-08-13 : TPE1=ARTIST="1" sur un fichier par ailleurs bien identifié).
            String rawArtist      = tag.getFirst(FieldKey.ARTIST);
            String rawTitle       = tag.getFirst(FieldKey.TITLE);
            String rawAlbum       = tag.getFirst(FieldKey.ALBUM);
            String rawAlbumArtist = tag.getFirst(FieldKey.ALBUM_ARTIST);
            ti.artist          = TagInfo.isGenericIdentityValue(rawArtist)      ? "" : rawArtist;
            ti.title           = TagInfo.isGenericIdentityValue(rawTitle)       ? "" : rawTitle;
            ti.album           = TagInfo.isGenericIdentityValue(rawAlbum)       ? "" : rawAlbum;
            ti.albumArtist     = TagInfo.isGenericIdentityValue(rawAlbumArtist) ? "" : rawAlbumArtist;
            ti.setYearFromRaw(tag.getFirst(FieldKey.YEAR));
            ti.track           = tag.getFirst(FieldKey.TRACK);
            ti.genre           = tag.getFirst(FieldKey.GENRE);
            ti.bpm             = tag.getFirst(FieldKey.BPM);
            ti.mood            = tag.getFirst(FieldKey.MOOD);
            ti.lyrics          = tag.getFirst(FieldKey.LYRICS);
            ti.trackTotal       = tag.getFirst(FieldKey.TRACK_TOTAL);
            ti.discNo           = tag.getFirst(FieldKey.DISC_NO);
            ti.discTotal        = tag.getFirst(FieldKey.DISC_TOTAL);
            ti.artistSort       = tag.getFirst(FieldKey.ARTIST_SORT);
            ti.albumArtistSort  = tag.getFirst(FieldKey.ALBUM_ARTIST_SORT);
            ti.isrc             = tag.getFirst(FieldKey.ISRC);
            ti.language         = tag.getFirst(FieldKey.LANGUAGE);
            ti.script           = tag.getFirst(FieldKey.SCRIPT);
            ti.artistMbid       = tag.getFirst(FieldKey.MUSICBRAINZ_ARTISTID);
            ti.releaseMbid      = tag.getFirst(FieldKey.MUSICBRAINZ_RELEASEID);
            ti.recordingMbid    = tag.getFirst(FieldKey.MUSICBRAINZ_TRACK_ID);
            ti.releaseGroupMbid = tag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID);
            // Nettoyer les nulls
            var cls = TagInfo.class;
            for (var fld : cls.getFields()) {
                if (fld.getType() == String.class && fld.get(ti) == null)
                    fld.set(ti, "");
            }
            return ti;
        } catch (Exception e) { return null; }
    }

    /** Vérifie si le fichier a déjà une pochette embarquée. */
    private boolean hasCoverInFile(File f) {
        try {
            AudioFile af = AudioFileIO.read(f);
            Tag tag = af.getTag();
            return tag != null && tag.getFirstArtwork() != null;
        } catch (Exception e) { return false; }
    }

    @Override
    protected void process(List<FileEntry> chunks) {
        for (FileEntry e : chunks) onUpdate.accept(e);
    }

    // Même raison que TaggingWorker.CURRENT_FILE (préfixe de traçabilité par fichier malgré
    // plusieurs threads parallèles partageant ce même log() static) — ajouté ici aussi le
    // 2026-08-12 en repérant un cas suspect ("Or Songwriting Process...mp3", un titre de podcast,
    // suivi d'une ligne "MB trouvé: James Blunt..." impossible à rattacher avec certitude à CE
    // fichier précis sans préfixe, à cause de l'entrelacement des threads).
    private static final ThreadLocal<String> CURRENT_FILE = new ThreadLocal<>();

    private static void log(String msg) {
        String ctx = CURRENT_FILE.get();
        String prefix = ctx != null ? "[" + ctx + "] " : "";
        System.out.println("[OT " + java.time.LocalTime.now().toString().substring(0, 8) + "] " + prefix + msg);
        System.out.flush();
    }
}
