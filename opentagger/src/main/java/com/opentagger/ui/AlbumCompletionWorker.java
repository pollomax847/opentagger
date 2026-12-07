package com.opentagger.ui;

import com.opentagger.I18n;
import com.opentagger.DiscogsClient;
import com.opentagger.LastFmClient;
import com.opentagger.LocalCorrector;
import com.opentagger.MetadataCache;
import com.opentagger.MusicBrainzClient;
import com.opentagger.MusicBrainzClient.ReleaseTracklist;
import com.opentagger.MusicBrainzClient.ReleaseTrack;
import com.opentagger.TagEnrichment;
import com.opentagger.TaggerScript;
import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;

import javax.swing.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Complète les albums partiellement tagués (ou identifiés, pas encore enregistrés).
 *
 * Algorithme :
 * 1. Groupe les fichiers TAGGED ou IDENTIFIED par releaseMbid (ancres également valables tant
 *    qu'elles ne viennent pas d'une identification texte, voir plus bas).
 * 2. Pour chaque release, récupère la tracklist complète sur MusicBrainz.
 * 3. Identifie les pistes absentes du groupe.
 * 4. Cherche parmi les fichiers SKIPPED/PENDING ceux dont le titre correspond.
 * 5. Identifie les fichiers trouvés avec les métadonnées exactes de la piste (statut IDENTIFIED,
 *    pas encore écrit sur le disque — voir TagEnrichment.saveEntry(), appelé plus tard par
 *    SaveWorker via "Enregistrer tout", façon Picard).
 *
 * Parallélisé par release (un thread-pool, même clé de config "batch.threads" que
 * TaggingWorker/BatchProcessor) — avant ça, cette passe traitait un fichier à la fois avec un
 * lookup MB + enrichissement genre/pochette + empreinte AcoustID + écriture (chaîne de repli M4A
 * comprise) + soumission MB + renommage par fichier, entièrement séquentiel ; sur une grosse
 * bibliothèque avec beaucoup d'albums incomplets détectés, ça pouvait bloquer la passe pendant
 * des heures (constaté en direct : ~48 min sans terminer, bloquant toute nouvelle session de
 * taguage via la garde mutuelle-exclusion de MainFrame). MusicBrainzClient et LastFmClient tiennent
 * un état mutable entre appels (déjà documenté pour TaggingWorker) — instance fraîche par tâche ;
 * DiscogsClient/TaggerScript sont sans état, partagés tels quels. candidateIndex est mutable et
 * partagé entre toutes les releases (un même fichier candidat ne doit être réclamé que par UNE
 * piste) — "trouver + retirer" est donc rendu atomique via synchronized sur la map, pour éviter
 * que deux releases traitées en parallèle ne réclament le même fichier.
 */
public class AlbumCompletionWorker extends SwingWorker<Void, String> {

    private final FileTableModel  tableModel;
    private final Consumer<String>  statusCallback;
    private final Consumer<FileEntry> onUpdate;
    private final Runnable          doneCallback;
    // Barre de progression partagée (bas-droite de MainFrame) — absente jusqu'ici, contrairement à
    // TaggingWorker/SaveWorker/InfoCompleterWorker (retour utilisateur, 2026-08-10 : "verrifie les
    // logs pas de journal... et on ne sait pas combien il reste"). Unité = release/album traité
    // (pas piste individuelle) : c'est déjà l'unité de parallélisation (voir la Javadoc de la
    // classe) et celle du résumé final ("X album(s) analysé(s)"), cohérent avec le reste du worker.
    private final java.util.function.BiConsumer<Integer, Integer> onProgress;
    private volatile int totalReleases = 0;

    // Genre (Discogs/Last.fm) — la tracklist MB n'en fournit pas, donc "ancre MB fiable" ne
    // dispensait pas de cet enrichissement ; jusqu'ici absent, les fichiers complétés par ce
    // worker sortaient sans genre, contrairement aux fichiers tagués par TaggingWorker/
    // InfoCompleterWorker/MatchDialog. La pochette est désormais résolue à l'Enregistrement
    // (TagEnrichment.saveEntry(), via SaveWorker), plus ici — voir processRelease().
    private final DiscogsClient  discogs = new DiscogsClient();
    private final LocalCorrector corrector = new LocalCorrector();
    private final TaggerScript   taggerScript = new TaggerScript();

    private final AtomicInteger matched  = new AtomicInteger();
    private final AtomicInteger releases = new AtomicInteger();
    private final AtomicInteger deferred = new AtomicInteger();

    // ── Créneaux (2026-12-06) ─────────────────────────────────────────────────────────────────────────
    // Lancée automatiquement entre deux lots de taguage (MainFrame.onTaggingDone), la complétion ne doit pas
    // arrêter le taguage des heures : chaque créneau a une durée (budgetMs) et reprend là où le précédent
    // s'est arrêté. Mémoire de session : parution → {nombre d'ancres au moment de la vérification, quand}.
    // Une parution dont le nombre d'ancres a changé, ou jamais vérifiée, passe avant les autres.
    static final Map<String, long[]> CHECKED = new ConcurrentHashMap<>();
    /** Source d'identification des fichiers TAGUÉS (une requête SQLite par fichier) : lue une fois par session. */
    private static final Map<String, String> SOURCE_BY_PATH = new ConcurrentHashMap<>();
    private static volatile int lastCandidateCount = -1;
    private volatile boolean leavePendingToTagging = false;
    private long budgetMs = 0;              // 0 : pas de limite (lancement depuis le menu)
    private volatile long deadline = 0;

    /** Créneau limité à {@code minutes} (lancement automatique) ; sans appel, la passe va jusqu'au bout. */
    public AlbumCompletionWorker slot(int minutes) {
        this.budgetMs = Math.max(0, minutes) * 60_000L;
        return this;
    }
    private final Map<String, String> aliasCache = new ConcurrentHashMap<>();

    // Champ plutôt que variable locale de doInBackground() — même raison que TaggingWorker.pool
    // (voir son commentaire) : sans ça, completionWorker.cancel(true) (le "annuler" self-toggle de
    // MainFrame.completeAlbums()) n'interrompait que le thread de doInBackground(), pas les
    // releases déjà en cours de traitement dans le pool.
    private volatile ExecutorService pool;

    public AlbumCompletionWorker(FileTableModel tableModel,
                                 Consumer<String> statusCallback, Consumer<FileEntry> onUpdate,
                                 Runnable doneCallback) {
        this(tableModel, statusCallback, onUpdate, doneCallback, null);
    }

    public AlbumCompletionWorker(FileTableModel tableModel,
                                 Consumer<String> statusCallback, Consumer<FileEntry> onUpdate,
                                 Runnable doneCallback,
                                 java.util.function.BiConsumer<Integer, Integer> onProgress) {
        this.tableModel     = tableModel;
        this.statusCallback = statusCallback;
        this.onUpdate       = onUpdate;
        this.doneCallback   = doneCallback;
        this.onProgress     = onProgress;
    }

    /** À appeler à la place de cancel(true) directement (SwingWorker.cancel() est final) — voir
     *  TaggingWorker.stopNow(), même raison et même correctif. */
    public void stopNow() {
        ExecutorService p = pool;
        if (p != null) p.shutdownNow();
        cancel(true);
    }

    @Override
    protected Void doInBackground() throws Exception {
        // ── 1. Collecter les releases depuis les fichiers TAGGED ou IDENTIFIED ───
        // releaseMbid → {recordingMbid → FileEntry}
        Map<String, Map<String, FileEntry>> releaseGroups = new LinkedHashMap<>();

        List<FileEntry> candidates = new ArrayList<>(); // SKIPPED/PENDING à compléter
        // (release, enregistrement) → TOUS les fichiers qui portent ce morceau dans cette release. releaseGroups n'en garde qu'un
        // par enregistrement ; les copies supplémentaires forment le réservoir de doublons (voir surplusCopies).
        Map<String, List<FileEntry>> copiesByKey = new LinkedHashMap<>();

        // Ouvrir le cache ici pour vérifier la source d'identification des ancres TAGGED
        MetadataCache cacheForSrc = new MetadataCache();
        try {
            // allEntries() : sinon un filtre actif au moment du lancement de "Passe complète
            // album" masquait des ancres TAGGED/IDENTIFIED et des candidats SKIPPED/PENDING hors
            // vue — la complétion ratait des albums pourtant présents dans la bibliothèque (même
            // classe de bug que le "round 13" de MainFrame/RenamePreviewDialog).
            // Un taguage en cours garde ses fichiers PENDING (il peut les prendre à tout moment) : voir WorkerHub.conflictsWith.
            boolean[] tagging = { false };
            if (javax.swing.SwingUtilities.isEventDispatchThread())
                tagging[0] = WorkerHub.get().current(WorkerHub.TaskKind.TAGGING).isPresent();
            else
                javax.swing.SwingUtilities.invokeAndWait(() -> tagging[0] = WorkerHub.get().current(WorkerHub.TaskKind.TAGGING).isPresent());
            leavePendingToTagging = tagging[0];
            for (FileEntry e : tableModel.snapshot()) {
                // IDENTIFIED accepté comme ancre au même titre que TAGGED : porte déjà les mêmes
                // données d'identification complètes (releaseMbid/recordingMbid), juste pas
                // encore écrites sur le disque — inutile d'attendre "Enregistrer tout" pour
                // pouvoir compléter les albums correspondants en mémoire.
                if (e.status == FileEntry.Status.TAGGED || e.status == FileEntry.Status.IDENTIFIED) {
                    // N'utiliser comme ancre de release que les fichiers identifiés par source FIABLE.
                    // SOURCE_TEXT = recherche texte = releaseMbid potentiellement faux → faux positifs.
                    // SOURCE_GROUP_PIN exclu aussi (2026-09-19, audit dédié compilations/coffrets) :
                    // sa propre Javadoc (MetadataCache.java) dit explicitement que SEULE une piste du
                    // groupe a été vérifiée, les autres suivent SANS vérification individuelle — une
                    // ancre construite là-dessus propagerait une éventuelle mauvaise release épinglée
                    // à TOUTE la bibliothèque via findCandidate() plus bas (portée bien plus large
                    // qu'un simple dossier scindé, voir le garde-fou de TaggingWorker pour le contexte
                    // complet du risque). Pour TAGGED, la source vient du cache SQLite (renseigné à
                    // l'Enregistrement) ; pour IDENTIFIED (jamais passé par cache.recordFileTagging(),
                    // qui n'a lieu qu'à l'Enregistrement), elle vient directement du TagInfo en
                    // mémoire — voir TagInfo.identificationSource, persisté par tous les pipelines
                    // d'identification.
                    String source;
                    if (e.status == FileEntry.Status.TAGGED) {
                        String path = (e.currentPath != null ? e.currentPath : e.file.toPath()).toString();
                        source = e.result != null && !e.result.identificationSource.isBlank()
                                ? e.result.identificationSource
                                : SOURCE_BY_PATH.computeIfAbsent(path, k -> {
                                    String v = cacheForSrc.getFileTaggingSource(k);
                                    return v == null ? "" : v;
                                });
                    } else {
                        source = e.result != null ? e.result.identificationSource : null;
                    }
                    if (MetadataCache.SOURCE_TEXT.equals(source) || MetadataCache.SOURCE_GROUP_PIN.equals(source)
                            || source == null || source.isBlank()) continue;

                    TagInfo ref    = e.result != null ? e.result : e.current;
                    String rMbid   = ref != null ? ref.releaseMbid   : "";
                    String recMbid = ref != null ? ref.recordingMbid : "";
                    if (!rMbid.isBlank() && !recMbid.isBlank()) {
                        releaseGroups
                            .computeIfAbsent(rMbid, k -> new LinkedHashMap<>())
                            .put(recMbid, e);
                        copiesByKey.computeIfAbsent(rMbid + "|" + recMbid, k -> new ArrayList<>()).add(e);
                    }
                } else if (e.status == FileEntry.Status.SKIPPED || e.status == FileEntry.Status.PENDING) {
                    // Pas un fichier en ré-identification forcée : il est dans la file justement parce que ses tags
                    // (titre compris) sont douteux, et l'écoute va trancher. Pas un fichier dont le scan n'a pas
                    // encore lu les tags.
                    if (e.forceReidentify || e.awaitingScan) continue;
                    if (leavePendingToTagging && e.status == FileEntry.Status.PENDING) continue;
                    candidates.add(e);
                }
            }
        } finally {
            cacheForSrc.close();
        }

        if (releaseGroups.isEmpty()) {
            publish(I18n.t("Aucun album identifié parmi les fichiers tagués/identifiés."));
            return null;
        }
        // Réservoir de doublons : dans une même release, les copies d'un même enregistrement au-delà de la meilleure. Elles ne manquent
        // à personne là où elles sont, et peuvent combler la même piste manquante d'UN AUTRE album (une chanson présente sur plusieurs
        // compilations). Rien n'est copié ni supprimé : la copie est réaffectée, donc déplacée à l'enregistrement.
        final Map<String, List<SurplusCopy>> surplus = new ConcurrentHashMap<>();
        if (com.opentagger.Config.get().bool("completion.use_duplicates", true)) {
            for (Map.Entry<String, List<FileEntry>> en : copiesByKey.entrySet()) {
                if (en.getValue().size() < 2) continue;
                String[] k = en.getKey().split("\\|", 2);
                for (FileEntry extra : surplusCopies(en.getValue(), AlbumCompletionWorker::fileSize))
                    surplus.computeIfAbsent(k[1], x -> new ArrayList<>()).add(new SurplusCopy(extra, k[0]));
            }
        }
        if (candidates.isEmpty() && surplus.isEmpty()) {
            publish(I18n.t("Aucun fichier SKIPPED/PENDING à compléter."));
            return null;
        }

        // Ordre de passage : parutions jamais vérifiées (ou dont les ancres ont changé) d'abord, et parmi elles celles
        // rangées dans un dossier qui contient aussi des fichiers non identifiés (le cas le plus fréquent d'une piste
        // retrouvable) ; puis les autres, la plus anciennement vérifiée d'abord.
        Set<java.nio.file.Path> candidateDirs = new HashSet<>();
        for (FileEntry e : candidates) {
            java.nio.file.Path p = (e.currentPath != null ? e.currentPath : e.file.toPath()).getParent();
            if (p != null) candidateDirs.add(p);
        }
        Map<String, Set<java.nio.file.Path>> dirsOf = new HashMap<>();
        for (Map.Entry<String, Map<String, FileEntry>> g : releaseGroups.entrySet()) {
            Set<java.nio.file.Path> dirs = new HashSet<>();
            for (FileEntry a : g.getValue().values()) {
                java.nio.file.Path p = (a.currentPath != null ? a.currentPath : a.file.toPath()).getParent();
                if (p != null) dirs.add(p);
            }
            dirsOf.put(g.getKey(), dirs);
        }
        Map<String, Integer> anchors = new HashMap<>();
        Map<String, Boolean> besideCandidates = new HashMap<>();
        for (Map.Entry<String, Map<String, FileEntry>> g : releaseGroups.entrySet()) {
            anchors.put(g.getKey(), g.getValue().size());
            besideCandidates.put(g.getKey(), !java.util.Collections.disjoint(dirsOf.get(g.getKey()), candidateDirs));
        }
        List<String> order = releaseOrder(anchors, besideCandidates, CHECKED);
        long due = order.stream().filter(r -> isDue(r, anchors.get(r), CHECKED)).count();
        if (budgetMs > 0 && due == 0 && candidates.size() == lastCandidateCount) {
            publish(I18n.t("Complétion des albums : rien de nouveau depuis le dernier créneau (%d album(s) déjà vérifié(s), %d fichier(s) non identifié(s))",
                    releaseGroups.size(), candidates.size()));
            return null;
        }
        lastCandidateCount = candidates.size();

        totalReleases = order.size();
        publish(I18n.t("Analyse de %d album(s) — %d fichier(s) à récupérer possible(s), %d doublon(s) en réserve…",
                releaseGroups.size(), candidates.size(), surplus.values().stream().mapToInt(List::size).sum())
                + (budgetMs > 0 ? I18n.t(" (créneau de %d min, %d album(s) pas encore vérifié(s))", budgetMs / 60_000, due) : ""));

        // Index titre normalisé → FileEntry pour les candidats. Partagé entre toutes les tâches
        // parallèles ci-dessous — accès protégé par synchronized (voir processRelease).
        // N'appelle PLUS AudioFileIO.read() par candidat : e.current a déjà été rempli au scan
        // (MainFrame.loadDirectory()/loadSingleFile()) avec les tags exacts du fichier — les
        // relire ici referait le même travail pour rien. Avant ce fix, cette étape (un
        // AudioFileIO.read() par candidat, même en parallèle) pouvait à elle seule prendre
        // plusieurs minutes sur une grosse bibliothèque, avant même que le traitement par release
        // ne démarre — observé en direct via jstack, "Tout tagger" semblait bloqué ici alors que le
        // vrai traitement par release n'avait pas encore commencé. Étant maintenant du pur accès
        // mémoire (pas d'I/O), plus besoin de thread-pool du tout.
        // Map<String, FileEntry> avant ce correctif : un put() sur le même titre normalisé
        // écrasait silencieusement le candidat précédent. Or plusieurs candidats DIFFÉRENTS
        // partagent très souvent le même titre normalisé ("Intro", "Outro", "Interlude", "Skit"
        // existent sur d'innombrables albums différents) — avec plusieurs fichiers "01 - Intro.mp3"
        // non identifiés provenant d'albums différents dans la bibliothèque, un seul restait
        // joignable par cette passe ; les autres devenaient invisibles, sans le moindre message.
        Map<String, List<FileEntry>> candidateIndex = new ConcurrentHashMap<>();
        for (FileEntry e : candidates) {
            if (isCancelled()) break;
            java.nio.file.Path p = e.currentPath != null ? e.currentPath : e.file.toPath();
            // Plus de Files.exists() ici : un stat par fichier non identifié (des dizaines de milliers, 0,3 à 0,5 s
            // chacun sur MyBook quand le disque est chargé) prenait plus que tout le créneau. Vérifié seulement pour le
            // fichier retenu (processRelease).
            String t = (e.current != null && e.current.title != null) ? e.current.title.trim() : "";
            if (t.isBlank()) t = filenameTitle(p.getFileName().toString());
            String key = normalize(t);
            // ArrayList simple, pas une variante thread-safe : tous les accès (lecture ET
            // suppression) se font plus bas sous synchronized(candidateIndex) — cette boucle de
            // construction, elle, tourne avant tout traitement parallèle.
            if (!key.isBlank())
                candidateIndex.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }

        // ── 2. Pour chaque release (en parallèle), récupérer la tracklist et compléter
        MetadataCache cache = new MetadataCache();
        try {
            int threads = Math.max(1, com.opentagger.Config.get().batchThreads());
            pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>();

            deadline = budgetMs > 0 ? System.currentTimeMillis() + budgetMs : 0;
            for (String relMbid : order) {
                if (isCancelled()) break;
                Map<String, FileEntry> found = releaseGroups.get(relMbid);
                futures.add(pool.submit(() -> processRelease(
                        relMbid, found, cache, candidateIndex, surplus, new MusicBrainzClient(), new LastFmClient())));
            }

            // WorkerHub.awaitAll() au lieu d'une boucle f.get() nue (2026-09-19, audit dédié
            // "blocages silencieux") : sans timeout, un seul item bloqué (appel réseau non borné,
            // sous-processus qui ne rend jamais la main) gèle ce thread doInBackground() pour
            // toujours — et comme ALBUM_COMPLETION bloque explicitement TAGGING dans
            // WorkerHub.conflictsWith(), ça peut geler tout le re-taguage en cours sans la moindre
            // trace, exactement la même signature que le bug FileRenamer/CROSS_DEVICE_COPY_LIMIT
            // trouvé plus tôt aujourd'hui — mais ici un vrai garde-fou existait déjà, juste jamais
            // branché à cet appelant.
            WorkerHub.awaitAll(pool, futures, WorkerHub.defaultFutureTimeoutSec());
        } finally {
            cache.close();
        }
        publish(I18n.t("Complétion des albums : %d album(s) vérifié(s), %d piste(s) retrouvée(s)", releases.get(), matched.get())
                + (deferred.get() > 0 ? I18n.t(" — créneau écoulé, %d album(s) au prochain créneau", deferred.get()) : ""));
        return null;
    }

    /** Parution à vérifier en priorité : jamais vérifiée pendant cette session, ou son nombre d'ancres a changé. */
    static boolean isDue(String release, Integer anchorCount, Map<String, long[]> checked) {
        long[] c = checked.get(release);
        return c == null || anchorCount == null || c[0] != anchorCount;
    }

    /** Ordre de passage des parutions (voir doInBackground). */
    static List<String> releaseOrder(Map<String, Integer> anchors, Map<String, Boolean> besideCandidates, Map<String, long[]> checked) {
        List<String> out = new ArrayList<>(anchors.keySet());
        out.sort(Comparator
                .comparing((String r) -> !isDue(r, anchors.get(r), checked))
                .thenComparing(r -> !Boolean.TRUE.equals(besideCandidates.get(r)))
                .thenComparingLong(r -> { long[] c = checked.get(r); return c == null ? 0L : c[1]; }));
        return out;
    }

    /** Traite une release entière : tracklist + toutes ses pistes manquantes. Appelé en parallèle,
     *  un thread par release, depuis le pool créé dans doInBackground(). */
    private void processRelease(String relMbid, Map<String, FileEntry> found, MetadataCache cache,
                                 Map<String, List<FileEntry>> candidateIndex,
                                 Map<String, List<SurplusCopy>> surplus,
                                 MusicBrainzClient mb, LastFmClient lastFm) {
        if (isCancelled()) return;
        if (deadline > 0 && System.currentTimeMillis() > deadline) { deferred.incrementAndGet(); return; }

        ReleaseTracklist tl = fetchTracklist(cache, relMbid, mb);
        if (tl == null) return;
        CHECKED.put(relMbid, new long[] { found.size(), System.currentTimeMillis() });
        int done = releases.incrementAndGet();
        if (onProgress != null) onProgress.accept(done, totalReleases);

        publish(I18n.t("Album : %s (%d piste(s) trouvée(s) / %d au total)",
                tl.album(), found.size(), tl.tracks().size()));

        // Avant ce correctif, une piste manquante sans AUCUN candidat correspondant nulle part
        // dans la bibliothèque était simplement ignorée en silence — impossible de savoir, à la
        // fin, LESQUELLES précisément manquaient encore (seulement le compte de départ ci-dessus).
        List<String> stillMissing = new ArrayList<>();

        // Une seule fois par release (comme TrackMatcher.findBestTrack en interne) — ReleaseTrack
        // ne connaît que son propre n° de disque, pas le total de la release.
        int releaseDiscTotal = tl.tracks().stream()
                .mapToInt(MusicBrainzClient.ReleaseTrack::disc).max().orElse(0);

        // Dossiers où sont rangées les pistes déjà reconnues de cette parution : un fichier posé à côté d'elles est très
        // probablement de cet album, un fichier ailleurs dans la bibliothèque demande plus de preuves (voir plausible()).
        Set<java.nio.file.Path> anchorDirs = new HashSet<>();
        for (FileEntry a : found.values()) {
            java.nio.file.Path p = a.currentPath != null ? a.currentPath : a.file.toPath();
            if (p.getParent() != null) anchorDirs.add(p.getParent());
        }

        for (ReleaseTrack track : tl.tracks()) {
            if (isCancelled()) break;
            if (found.containsKey(track.recordingMbid())) continue; // déjà là

            // Chercher dans les candidats par titre, et le réclamer immédiatement : "trouver +
            // retirer" doit être atomique, sinon deux releases traitées en parallèle peuvent
            // réclamer le même fichier candidat.
            FileEntry hit;
            FileEntry.Status claimedStatus;
            TagInfo claimedResult;
            boolean fromSurplus = false;
            synchronized (candidateIndex) {
                // D'abord une copie en réserve du MÊME enregistrement (preuve exacte), puis la recherche par titre parmi les non reconnus.
                hit = claimSurplus(surplus, track.recordingMbid(), relMbid, track.title(), track.artist(), track.lengthMs(),
                        (refused, why) -> publish(why == Refusal.LENGTH
                                ? I18n.t("  ✗ doublon %s non réaffecté à « %s » : il dure %s, la piste « %s » %s (autre version)",
                                        refused.filename(), tl.album(), minSec(durationSec(refused)), track.title(),
                                        minSec(track.lengthMs() > 0 ? Math.round(track.lengthMs() / 1000f)
                                                : refused.result != null ? refused.result.mbDurationSec : 0))
                                : I18n.t("  ✗ doublon %s non réaffecté à « %s » : son nom ne correspond pas au titre « %s » (identification douteuse)",
                                        refused.filename(), tl.album(), track.title())));
                fromSurplus = hit != null;
                if (hit == null) hit = findCandidate(candidateIndex, track, releaseDiscTotal, anchorDirs);
                if (hit == null) {
                    stillMissing.add((track.trackNo() > 0 ? track.trackNo() + ". " : "") + track.title());
                    continue;
                }
                claimedStatus = hit.status;
                claimedResult = hit.result;
                // Retire hit de la liste qui le contient réellement (le titre normalisé qui a
                // servi à le trouver peut différer de celui d'un doublon partageant la même clé).
                for (List<FileEntry> bucket : candidateIndex.values()) {
                    if (bucket.remove(hit)) break;
                }
            }
            java.nio.file.Path hitPath = hit.currentPath != null ? hit.currentPath : hit.file.toPath();
            if (!fromSurplus && !java.nio.file.Files.exists(hitPath)) {   // déplacé ou supprimé depuis le scan
                stillMissing.add((track.trackNo() > 0 ? track.trackNo() + ". " : "") + track.title());
                continue;
            }

            // Construire le TagInfo complet
            TagInfo ti = new TagInfo();
            ti.title           = track.title();
            ti.artist          = track.artist();
            ti.albumArtist     = tl.albumArtist();
            ti.albumArtistSort = tl.albumArtistSort();
            ti.album           = tl.album();
            ti.year            = tl.year();
            ti.track           = track.trackNo() > 0 ? String.valueOf(track.trackNo()) : "";
            ti.trackTotal      = track.trackTotal() > 0 ? String.valueOf(track.trackTotal()) : "";
            ti.discNo          = track.disc()  > 0 ? String.valueOf(track.disc())  : "";
            ti.releaseMbid     = tl.releaseMbid();
            ti.releaseGroupMbid= tl.releaseGroupMbid();
            ti.recordingMbid   = track.recordingMbid();
            ti.releaseTrackMbid= track.trackMbid();
            ti.discSubtitle    = track.discTitle();
            ti.artistMbid      = track.artistMbid();
            ti.isCompilation   = tl.isCompilation() ? "1" : "";
            // Champs de PARUTION (pays, label, code-barres, statut, date complète, type de parution,
            // langue...) : ce chemin n'en recopiait aucun — voir TagInfo.applyReleaseLevelFrom().
            ti.applyReleaseLevelFrom(tl.releaseMeta());
            ti.score           = 100;

            // Translittération artiste (si nom non-Latin et option activée) — même logique
            // partagée que TaggingWorker.
            TagEnrichment.translateArtist(ti, mb, aliasCache);

            java.nio.file.Path writePath = hit.currentPath != null ? hit.currentPath : hit.file.toPath();

            // Script tagger utilisateur — même logique partagée que TaggingWorker/BatchProcessor/
            // App/InfoCompleterWorker.
            taggerScript.apply(ti);

            // detectClassical() (remplit ti.isClassical, la case "Musique classique" du panneau)
            // était absent de ce pipeline — TaggingWorker/BatchProcessor/MatchDialog/App.java
            // l'appellent via LocalCorrector.correct(), mais AlbumCompletionWorker n'a jamais eu de
            // LocalCorrector du tout. enrichClassicalWork() (juste en dessous) contourne déjà le
            // problème pour les DONNÉES (basé sur la présence d'un Work MB, pas sur isClassical),
            // mais la case à cocher elle-même pouvait rester décochée à tort si aucun Work MB
            // n'était trouvé.
            corrector.detectClassical(ti);

            // Genre (Discogs/Last.fm) — la tracklist MB n'en fournit pas, il faut le chercher
            // comme les autres pipelines. La pochette, elle, n'est plus résolue ici : façon
            // Picard, l'identification ne touche jamais le disque (ni la pochette — téléchargée
            // dans un fichier temporaire — ni les tags) ; voir TagEnrichment.saveEntry(), appelé
            // plus tard par SaveWorker ("Enregistrer tout").
            TagEnrichment.enrichGenre(ti, discogs, lastFm, cache);
            // No-op ici en pratique : la tracklist MB (ReleaseTrack) ne porte pas de workMbid,
            // seulement recordingMbid — ajouté quand même pour cohérence avec les autres pipelines
            // et pour rester correct si ReleaseTrack gagne un jour ce champ.
            TagEnrichment.enrichClassicalWork(ti, mb, cache);
            // Infos artiste (biographie/vrai nom/URLs) — jamais câblé dans ce pipeline avant ce
            // correctif (même divergence qu'InfoCompleterWorker).
            TagEnrichment.enrichArtistInfo(ti, discogs, lastFm, cache);

            // Empreinte AcoustID : calculée systématiquement après toute identification
            // réussie (TaggingWorker/BatchProcessor/App/MatchDialog le font déjà, comme
            // Picard) — un fichier retrouvé via la tracklist d'album est identifié tout
            // aussi sûrement (score 100 ci-dessus). Reste ici : pur calcul local (fpcalc), ne
            // touche pas le disque du fichier lui-même.
            if (com.opentagger.Config.get().saveAcoustidFingerprints() && ti.acoustidFingerprint.isBlank()
                    && com.opentagger.FpcalcInstaller.isAvailable()) {
                try {
                    ti.acoustidFingerprint = com.opentagger.Fingerprinter.compute(writePath.toFile()).fingerprint();
                } catch (Exception ignored) {}
            }
            ti.identificationSource = MetadataCache.SOURCE_MBID;

            // Muter hit/tableModel SUR l'EDT : ce FileEntry est aussi comparé en
            // direct par le TableRowSorter depuis l'EDT, et une mutation concurrente
            // pendant un tri casse le contrat de Comparator (déjà vu 697× en 3 jours).
            final FileEntry hitFinal = hit;
            final FileEntry.Status statusWas = claimedStatus;
            final TagInfo resultWas = claimedResult;
            SwingUtilities.invokeLater(() -> {
                // Le taguage (ou une ré-identification demandée, la Passe complète) a pu prendre ce fichier entre-temps :
                // son résultat l'emporte, la piste n'est pas appliquée.
                if (hitFinal.status != statusWas || hitFinal.result != resultWas || hitFinal.forceReidentify) {
                    log(I18n.t("  %s : modifié entre-temps par une autre tâche — piste « %s » non appliquée",
                            hitFinal.filename(), ti.title));
                    return;
                }
                hitFinal.result  = ti;
                hitFinal.status  = FileEntry.Status.IDENTIFIED;
                hitFinal.message = "";
                tableModel.update(hitFinal);
                // Manquait entièrement au Journal jusqu'ici : ce worker ne publiait que du texte
                // (publish(String), voir process() plus bas) — aucun FileEntry n'était jamais
                // transmis à MainFrame.appendLog(), contrairement à TaggingWorker/InfoCompleterWorker.
                // Résultat : les pistes retrouvées par complétion d'album étaient invisibles dans le
                // Journal (juste un message dans la barre de statut, écrasé aussitôt).
                if (onUpdate != null) onUpdate.accept(hitFinal);
            });

            publish(fromSurplus
                    ? I18n.t("  ✓ doublon %s réaffecté → « %s », piste %d \"%s\" (identifié, pas encore enregistré)",
                            hit.filename(), tl.album(), track.trackNo(), track.title())
                    : I18n.t("  ✓ %s → piste %d \"%s\" (identifié, pas encore enregistré)",
                            hit.filename(), track.trackNo(), track.title()));
            matched.incrementAndGet();
        }

        if (!stillMissing.isEmpty()) {
            publish(I18n.t("  ⚠ %s : album toujours incomplet — %d piste(s) introuvable(s) dans la bibliothèque : %s",
                    tl.album(), stillMissing.size(), String.join(", ", stillMissing)));
        }
    }

    @Override
    protected void process(List<String> chunks) {
        // Chaque message publish() (résumé d'album, piste retrouvée, erreur tracklist...) doit
        // rester visible dans le Journal, pas seulement flasher dans la barre de statut — avant ce
        // correctif, SEUL le dernier message de chaque lot batché par SwingWorker atteignait
        // statusCallback (la barre de statut, écrasée en continu) ; tout le reste du lot était
        // perdu sans laisser de trace. Aggravé ici par le traitement en parallèle par release (un
        // thread par album, voir la Javadoc de la classe), qui produit des lots de plusieurs
        // messages à la fois bien plus souvent qu'un traitement séquentiel — retour utilisateur :
        // "pas d'info dans le journal ce que l'application trouve".
        for (String s : chunks) log(s);
        if (!chunks.isEmpty()) statusCallback.accept(chunks.get(chunks.size() - 1));
    }

    private static void log(String msg) {
        System.out.println("[OT " + java.time.LocalTime.now().toString().substring(0, 8) + "] " + msg);
        System.out.flush();
    }

    @Override
    protected void done() {
        if (!isCancelled()) {
            // Une exception dans doInBackground() restait muette (SwingWorker la garde pour get(), jamais appelé ici).
            try { get(); }
            catch (java.util.concurrent.ExecutionException ex) {
                Throwable c = ex.getCause() != null ? ex.getCause() : ex;
                log(I18n.t("Complétion des albums : arrêtée sur une erreur — %s", c));
                c.printStackTrace(System.out);
            } catch (Exception ignored) {}
            statusCallback.accept(I18n.t(
                "Complétion albums — %d album(s) analysé(s), %d piste(s) récupérée(s)",
                releases.get(), matched.get()));
        }
        if (doneCallback != null) doneCallback.run();
    }

    // ── Réservoir de doublons ────────────────────────────────────────────────

    /** Une copie en trop d'un enregistrement dans la release {@code originRelease} : elle ne manque à personne là où elle est. */
    record SurplusCopy(FileEntry entry, String originRelease) {}

    /** Copies à mettre en réserve parmi les fichiers qui portent le même enregistrement dans la même release : toutes sauf la meilleure
     *  ({@code quality} le plus grand ; à égalité, la première reste). */
    static List<FileEntry> surplusCopies(List<FileEntry> sameRecordingSameRelease, java.util.function.ToLongFunction<FileEntry> quality) {
        if (sameRecordingSameRelease == null || sameRecordingSameRelease.size() < 2) return List.of();
        FileEntry keeper = sameRecordingSameRelease.get(0);
        long best = quality.applyAsLong(keeper);
        for (FileEntry e : sameRecordingSameRelease) {
            long q = quality.applyAsLong(e);
            if (q > best) { best = q; keeper = e; }
        }
        List<FileEntry> out = new ArrayList<>();
        for (FileEntry e : sameRecordingSameRelease) if (e != keeper) out.add(e);
        return out;
    }

    /** Retire et renvoie une copie en réserve de {@code recordingMbid} qui vient d'une AUTRE release que {@code forRelease}. */
    static FileEntry claimSurplus(Map<String, List<SurplusCopy>> surplus, String recordingMbid, String forRelease) {
        return claimSurplus(surplus, recordingMbid, forRelease, null, null);
    }

    /**
     * Idem, mais une copie dont le NOM de fichier contredit le titre de la piste n'est pas prise ({@code refused} est
     * prévenu). Une copie en réserve n'est « le même enregistrement » que si son identification est juste ; or c'est
     * justement parmi les copies d'un même enregistrement que s'accumulent les fichiers mal reconnus. Vu le 2026-12-06,
     * premier créneau réel : « La Zarra - Sans moi (Lyrics video) » (reconnu « My Salsa » de Franglish) donné à
     * « NRJ Music Awards 2020 » comme « My Salsa », « Mi Gna » donné à « NRJ Hit Music Only 2019 » comme « Tu ne le vois
     * pas » ; les 7 autres du même créneau avaient le bon titre dans leur nom.
     */
    static FileEntry claimSurplus(Map<String, List<SurplusCopy>> surplus, String recordingMbid, String forRelease,
                                  String trackTitle, java.util.function.Consumer<FileEntry> refused) {
        return claimSurplus(surplus, recordingMbid, forRelease, trackTitle, null, refused);
    }

    static FileEntry claimSurplus(Map<String, List<SurplusCopy>> surplus, String recordingMbid, String forRelease,
                                  String trackTitle, String trackArtist, java.util.function.Consumer<FileEntry> refused) {
        return claimSurplus(surplus, recordingMbid, forRelease, trackTitle, trackArtist, 0,
                refused == null ? null : (e, why) -> refused.accept(e));
    }

    /** Pourquoi une copie en réserve n'a pas été donnée à une piste. */
    enum Refusal { NAME, LENGTH }

    /**
     * Idem, avec en plus la durée de la piste visée ({@code trackMs}, 0 = inconnue) : une copie dont la durée s'en écarte de
     * plus de {@link #MAX_LENGTH_GAP_SEC} n'est pas cette piste, quelle que soit son identification — même règle que
     * plausible() pour les fichiers retrouvés par leur titre. Vu le 2026-12-07 : « Five More Hours (Extended) » (4:47)
     * donné à « NRJ Summer Hits Only 2015 » (3:32), clips « Despacito » (+53 s), « Like Glue » (+21 s), « Love Generation »
     * (+13 s) donnés à des compilations — 4 des 57 recasements de la nuit.
     */
    static FileEntry claimSurplus(Map<String, List<SurplusCopy>> surplus, String recordingMbid, String forRelease,
                                  String trackTitle, String trackArtist, int trackMs,
                                  java.util.function.BiConsumer<FileEntry, Refusal> refused) {
        if (surplus == null || recordingMbid == null || recordingMbid.isBlank()) return null;
        List<SurplusCopy> list = surplus.get(recordingMbid);
        if (list == null) return null;
        for (java.util.Iterator<SurplusCopy> it = list.iterator(); it.hasNext(); ) {
            SurplusCopy c = it.next();
            if (c.originRelease().equals(forRelease)) continue;
            if (trackTitle != null && !fileNameAgrees(c.entry().file.getName(), trackTitle, trackArtist)) {
                if (refused != null) refused.accept(c.entry(), Refusal.NAME);
                continue;
            }
            int sec = durationSec(c.entry());
            // Piste sans durée sur cette parution : celle de l'enregistrement identifié, le même (recordingMbid égal).
            int target = trackMs > 0 ? Math.round(trackMs / 1000f)
                    : c.entry().result != null ? Math.max(0, c.entry().result.mbDurationSec) : 0;
            if (sec > 0 && target > 0 && Math.abs(sec - target) > MAX_LENGTH_GAP_SEC) {
                if (refused != null) refused.accept(c.entry(), Refusal.LENGTH);
                continue;
            }
            it.remove();
            return c.entry();
        }
        return null;
    }

    /** Durée lue dans le fichier (scan), sinon celle notée à l'identification ; 0 si inconnue. */
    static int durationSec(FileEntry e) {
        if (e.current != null && e.current.durationSec > 0) return e.current.durationSec;
        return e.result != null ? Math.max(0, e.result.durationSec) : 0;
    }

    static String minSec(int sec) { return String.format("%d:%02d", sec / 60, sec % 60); }

    /** Vrai sauf si le nom du fichier porte un vrai titre, différent de {@code trackTitle} (parenthèses, crochets et
     *  featuring ignorés des deux côtés : « (Clip officiel) », « (2) », « ft. X »). Un nom sans titre exploitable
     *  (« 07.mp3 », « Track 05 ») ne contredit rien. */
    static boolean fileNameAgreesWithTitle(String fileName, String trackTitle) {
        String raw = filenameTitle(fileName);
        // Une autre VERSION écrite dans le nom (« [D Karaoke] », « (Live) », « (Remix) ») que la piste n'a pas : un autre
        // enregistrement, même si l'identification dit le contraire (vu le 2026-12-06 : « Things Aren't Funny Anymore
        // [D Karaoke] » donné à « 40 #1 Hits »). « (Mono) », « (Album Version) », « (Clip officiel) » ne comptent pas.
        if (com.opentagger.MatchScorer.versionAgreement(raw, trackTitle) < 1) return false;
        String f = titleCore(raw), t = titleCore(trackTitle);
        if (f.isEmpty() || t.isEmpty() || isGenericTitle(f)) return true;
        if (titleAgrees(f, t)) return true;
        // filenameTitle() lit « X - Y » comme « Artiste - Titre » : « 217 Breakaway - Stereo » donnait « Stereo ». Le nom
        // entier (sans numéro ni extension) est donc essayé aussi.
        int dot = fileName.lastIndexOf('.');
        String whole = titleCore((dot > 0 ? fileName.substring(0, dot) : fileName).replaceAll("^\\d{1,3}[\\s.\\-_]+", ""));
        return !whole.isEmpty() && titleAgrees(whole, t);
    }

    private static boolean titleAgrees(String f, String t) {
        if (f.equals(t) || (" " + f + " ").contains(" " + t + " ") || (" " + t + " ").contains(" " + f + " ")) return true;
        // « Breakaway » / « Break Away »
        String fs = f.replace(" ", ""), ts = t.replace(" ", "");
        if (ts.length() >= 6 && fs.startsWith(ts) || fs.length() >= 6 && ts.startsWith(fs)) return true;
        return com.opentagger.TrackMatcher.titleSimilarity(f, t) >= 0.8 || wordsCovered(f, t);
    }

    /** {@link #fileNameAgreesWithTitle} et, si le nom porte un artiste (« Artiste - Titre »), qu'il ne soit pas un tout autre
     *  artiste que celui de la piste : « 13 - Martin Solveig - My Love » n'est pas « My Love » de Justin Timberlake (vu le
     *  2026-12-06, même titre, autre chanson). Un seul mot en commun suffit (« J.J. Goldman » / « Jean-Jacques Goldman »). */
    static boolean fileNameAgrees(String fileName, String trackTitle, String trackArtist) {
        if (!fileNameAgreesWithTitle(fileName, trackTitle)) return false;
        String nameArtist = filenameArtist(fileName);
        // « 217 Breakaway - Stereo » : ce qui est avant « - » est le titre, pas un artiste.
        String na = titleCore(nameArtist), t = titleCore(trackTitle);
        if (!na.isEmpty() && !t.isEmpty() && titleAgrees(na, t)) return true;
        return !artistsClearlyDiffer(nameArtist, trackArtist);
    }

    static boolean artistsClearlyDiffer(String fromName, String trackArtist) {
        if (fromName == null || trackArtist == null || !fromName.matches(".*\\p{L}.*") || trackArtist.isBlank()) return false;
        if (TaggingWorker.isGenericTag(fromName) || CompilationClusterWorker.isVariousArtists(fromName)
                || CompilationClusterWorker.isVariousArtists(trackArtist)) return false;
        if (com.opentagger.MatchScorer.artistScore(fromName, trackArtist) >= 0.5) return false;
        java.util.Set<String> a = new java.util.HashSet<>(), b = new java.util.HashSet<>();
        for (String w : com.opentagger.AlbumMatcher.norm(fromName.replace(".", "")).split(" ")) if (w.length() >= 3) a.add(w);
        for (String w : com.opentagger.AlbumMatcher.norm(trackArtist.replace(".", "")).split(" ")) if (w.length() >= 3) b.add(w);
        a.removeAll(java.util.Set.of("the", "and", "feat", "les", "dj"));
        if (a.isEmpty()) return false;
        for (String w : a) if (b.contains(w)) return false;
        return true;
    }

    /** Trois mots de la piste sur quatre dans le nom, à une faute près par mot : « Gunfight At The Ok Coral » /
     *  « Gunfight at O.K. Corral ». */
    static boolean wordsCovered(String f, String t) {
        String[] tw = t.split(" "), fw = f.split(" ");
        if (tw.length < 2) return false;
        int hit = 0;
        for (String w : tw)
            for (String x : fw)
                if (w.equals(x) || (w.length() >= 4 && x.length() >= 4 && oneEditApart(w, x))) { hit++; break; }
        return hit * 4 >= tw.length * 3;
    }

    private static boolean oneEditApart(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 1) return false;
        int i = 0, j = 0, edits = 0;
        while (i < a.length() && j < b.length()) {
            if (a.charAt(i) == b.charAt(j)) { i++; j++; continue; }
            if (++edits > 1) return false;
            if (a.length() > b.length()) i++;
            else if (b.length() > a.length()) j++;
            else { i++; j++; }
        }
        return edits + (a.length() - i) + (b.length() - j) <= 1;
    }

    private static String titleCore(String s) {
        if (s == null) return "";
        String t = com.opentagger.MatchScorer.withoutFeaturing(s.replaceAll("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]", " ").trim());
        // « O.K. » = « OK »
        return com.opentagger.AlbumMatcher.norm(t.replace("&", " and ").replaceAll("['’‘ʼ`´.]", ""));
    }

    private static long fileSize(FileEntry e) {
        try { return java.nio.file.Files.size(e.currentPath != null ? e.currentPath : e.file.toPath()); }
        catch (Exception ex) { return 0L; }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private ReleaseTracklist fetchTracklist(MetadataCache cache, String relMbid, MusicBrainzClient mb) {
        String cacheKey = "release:" + relMbid;
        try {
            String cached = cache.getLookup(cacheKey);
            if (cached != null) {
                ReleaseTracklist tl = mb.parseReleaseFromCache(cached);
                if (tl != null) return tl;
            }
            ReleaseTracklist tl = mb.lookupRelease(relMbid);
            if (tl != null) {
                String raw = mb.lastRawJson();
                if (!raw.isBlank()) cache.putLookup(cacheKey, raw);
            }
            return tl;
        } catch (Exception e) {
            publish(I18n.t("  ⚠ Impossible de récupérer la tracklist : %s", e.getMessage()));
            return null;
        }
    }

    /** Doit être appelé avec le verrou sur candidateIndex déjà tenu par l'appelant. */
    /**
     * Trouve le meilleur fichier candidat pour UNE piste manquante donnée. Avant ce correctif
     * (2026-07-28, suite à un doute exprimé par l'utilisateur en comparant avec Picard) : une
     * cascade de 3 paliers indépendants (titre exact → inclusion → ≥70% de mots partagés) qui
     * s'arrêtait au PREMIER candidat "compatible artiste" rencontré à chaque palier — jamais de
     * vrai classement entre plusieurs candidats plausibles, et surtout AUCUNE prise en compte de
     * la durée, alors que c'est le signal le plus fort pour départager deux titres qui se
     * ressemblent (ex. deux chansons nommées pareil par deux artistes différents, l'une en 2min,
     * l'autre en 5min). Repris maintenant sur {@link TrackMatcher#scoreTrack}, le même score
     * pondéré (titre+durée+artiste+n°piste+n°disque) que Picard utilise et que le pipeline
     * d'identification principal utilise déjà ailleurs dans ce projet — les 3 anciens paliers
     * servent maintenant seulement à RASSEMBLER les candidats plausibles (pré-filtrage nécessaire :
     * scorer TOUS les fichiers SKIPPED/PENDING contre CHAQUE piste manquante serait bien trop
     * coûteux sur une grosse bibliothèque), plus un vrai argmax + seuil décide ENSUITE, au lieu de
     * s'arrêter au premier qui répond à peu près. Avant le score, plausible() écarte DUREMENT tout
     * candidat dont le titre complet, l'artiste ou la durée ne concorde pas (voir sa Javadoc : le
     * score pondéré seul, avec son seuil de 0,4, laissait passer « Light » pour « Green Light »).
     */
    private FileEntry findCandidate(Map<String, List<FileEntry>> index,
                                     MusicBrainzClient.ReleaseTrack track, int releaseDiscTotal,
                                     Set<java.nio.file.Path> anchorDirs) {
        String norm = normalize(track.title());
        if (norm.isBlank()) return null;
        // Piste MB au titre générique ("Unknown", "Track 5"...) : rare sur une vraie release
        // cataloguée mais pas impossible (bootlegs, field recordings) — un candidat SKIPPED tout
        // aussi mal nommé (dictaphone) matcherait sinon même en correspondance "exacte".
        if (isGenericTitle(norm)) return null;

        // Rassemble TOUS les candidats plausibles des 3 anciens paliers (au lieu de retourner au
        // premier trouvé) — un Set pour dédoublonner un même FileEntry apparu dans plusieurs paliers.
        java.util.LinkedHashSet<FileEntry> pool = new java.util.LinkedHashSet<>();
        List<FileEntry> exact = index.get(norm);
        if (exact != null) pool.addAll(exact);
        for (Map.Entry<String, List<FileEntry>> e : index.entrySet()) {
            String k = e.getKey();
            if ((k.contains(norm) && norm.length() >= 12) || (norm.contains(k) && k.length() >= 12))
                pool.addAll(e.getValue());
        }
        String[] trackWords = norm.split("\\s+");
        if (trackWords.length >= 2) {
            int minShared = Math.max(1, (int) (trackWords.length * 0.7));
            for (Map.Entry<String, List<FileEntry>> e : index.entrySet()) {
                if (countSharedWords(trackWords, e.getKey().split("\\s+")) >= minShared)
                    pool.addAll(e.getValue());
            }
        }
        if (pool.isEmpty()) return null;

        double threshold = com.opentagger.Config.get().trackMatchingThreshold();
        FileEntry best = null;
        double bestScore = -1.0;
        for (FileEntry c : pool) {
            java.nio.file.Path cPath = c.currentPath != null ? c.currentPath : c.file.toPath();
            // Même repli que la construction de l'index ci-dessus (doInBackground()) : un candidat
            // SKIPPED/PENDING a très souvent un titre de tag vide (c'est justement pour ça qu'il
            // n'a pas été identifié normalement) — sans repli sur le nom de fichier, scoreTrack()
            // ignorerait silencieusement la composante titre (poids 22, la plus lourde) pour la
            // quasi-totalité des candidats réels.
            String candTitle = (c.current != null && c.current.title != null && !c.current.title.isBlank())
                    ? c.current.title
                    : filenameTitle(cPath.getFileName().toString());
            String candArtist = (c.current != null && c.current.artist != null && !c.current.artist.isBlank())
                    ? c.current.artist
                    : filenameArtist(cPath.getFileName().toString());
            int candSec = c.current != null ? c.current.durationSec : 0;
            boolean sameFolder = cPath.getParent() != null && anchorDirs.contains(cPath.getParent());
            // Les tags passent avant le nom pour candTitle ; mais un nom qui désigne un autre morceau ou un autre artiste est une
            // contradiction (vu le 2026-12-06 : « 57 - Dj Trance - Stand by Me » donné à « Adagio for Strings » sur la foi de ses tags).
            if (!fileNameAgrees(cPath.getFileName().toString(), track.title(), track.artist())) continue;
            if (!plausible(candTitle, candArtist, candSec, sameFolder, c.status == FileEntry.Status.SKIPPED,
                    track.title(), track.artist(), track.lengthMs())) continue;
            TagInfo candTags = new TagInfo();
            candTags.title = candTitle;
            if (c.current != null) {
                candTags.artist     = c.current.artist;
                candTags.track      = c.current.track;
                candTags.trackTotal = c.current.trackTotal;
                candTags.discNo     = c.current.discNo;
                candTags.discTotal  = c.current.discTotal;
            }
            int durMs = (c.current != null && c.current.durationSec > 0) ? c.current.durationSec * 1000 : -1;
            double score = com.opentagger.TrackMatcher.scoreTrack(candTags, track, durMs, releaseDiscTotal);
            if (score > bestScore) { bestScore = score; best = c; }
        }
        return bestScore >= threshold ? best : null;
    }

    // ── Peut-on donner cette piste à ce fichier sans l'avoir écouté ? ───────────────────────────────

    /** Écart de durée au-delà duquel ce n'est plus le même enregistrement (une « radio edit » et la version album
     *  diffèrent presque toujours de bien plus). */
    static final int MAX_LENGTH_GAP_SEC = 10;
    /** Ressemblance minimale des titres COMPLETS (versions comprises) : « Light » / « Green Light » = 0,71,
     *  « Tik Tok (Fred Falke Radio Edit) » / « Tik Tok » = 0,56, « When the Last Curtain Falls » / « When the Curtain
     *  Falls » = 0,91. */
    static final double MIN_TITLE_SIMILARITY = 0.92;

    /**
     * Vrai si le fichier peut recevoir cette piste sur la seule foi de son nom, de son artiste et de sa durée.
     *
     * <p>Avant le 2026-12-05, un mot en commun suffisait à mettre un fichier dans la liste (1 mot sur 2, 2 sur 3), le
     * nom de version était retiré avant comparaison, l'artiste n'était vérifié que s'il était dans les tags, et le seuil
     * final (0,4, celui de Picard pour choisir une piste DANS une parution déjà reconnue à l'écoute) acceptait le reste.
     * Le résultat était noté 100 et marqué comme une identification MusicBrainz. Vu en direct sur une passe de 637
     * pistes, dont environ la moitié fausses : « Je Porte Mon Coeur Sur Ma Main » (Elsa) → « Sur ma joue », « Light » →
     * « Green Light », « Burn » → « Ganja Burn », « Tik Tok (Fred Falke Radio Edit) » → « Tik Tok », « Barbra Streisand
     * (HK Mix) » → « (Afrojack Ducky Mix) ». Et les fichiers PENDING (pas encore écoutés) étaient pris dans toute la
     * bibliothèque avant que l'empreinte audio ne passe.
     *
     * <p>Maintenant : le titre complet doit être le même (version comprise) ; l'artiste et la durée, quand on les
     * connaît, doivent concorder ; un fichier qui n'est pas rangé à côté des pistes déjà reconnues de l'album doit avoir
     * à la fois un artiste ET une durée qui concordent ; et un fichier pas encore écouté n'est pris que s'il est dans le
     * dossier de l'album (sinon l'empreinte audio, plus sûre, s'en chargera à son tour).
     *
     * <p>Remplace aussi l'ancien garde-fou artiste (« Mercy » de Madame Monsieur réclamé par un fichier de Shawn Mendes,
     * trouvé sur « 110 Hits Été 2018 ») qui ne regardait pas l'artiste écrit dans le nom du fichier.
     */
    static boolean plausible(String candTitle, String candArtist, int candSec, boolean sameFolder, boolean audioTried,
                             String trackTitle, String trackArtist, int trackMs) {
        if (!sameTitle(candTitle, trackTitle)) return false;
        if (!audioTried && !sameFolder) return false;
        Boolean artistOk = artistAgrees(candArtist, trackArtist);
        Boolean lengthOk = candSec > 0 && trackMs > 0
                ? Math.abs(candSec - Math.round(trackMs / 1000f)) <= MAX_LENGTH_GAP_SEC : null;
        if (Boolean.FALSE.equals(artistOk) || Boolean.FALSE.equals(lengthOk)) return false;
        return sameFolder || (artistOk != null && lengthOk != null);
    }

    /** Même titre, version comprise (« (Radio Edit) », « (X Remix) », « (Live) ») ; le featuring final ne compte pas. */
    static boolean sameTitle(String a, String b) {
        if (a == null || b == null) return false;
        String na = titleKey(com.opentagger.MatchScorer.withoutFeaturing(a));
        String nb = titleKey(com.opentagger.MatchScorer.withoutFeaturing(b));
        if (na.isEmpty() || nb.isEmpty()) return false;
        if (!na.equals(nb) && com.opentagger.TrackMatcher.titleSimilarity(na, nb) < MIN_TITLE_SIMILARITY) return false;
        return com.opentagger.MatchScorer.versionAgreement(a, b) >= 1;
    }

    private static String titleKey(String s) {
        return com.opentagger.AlbumMatcher.norm(s.replace("&", " and ").replaceAll("['’‘ʼ`´]", ""));
    }

    /** {@code null} si l'un des deux artistes est inconnu (vide, « Various Artists », « Artiste inconnu »…). */
    static Boolean artistAgrees(String cand, String expected) {
        if (cand == null || expected == null || cand.isBlank() || expected.isBlank()) return null;
        if (TaggingWorker.isGenericTag(cand) || CompilationClusterWorker.isVariousArtists(cand)) return null;
        if (com.opentagger.MatchScorer.artistScore(cand, expected) >= 0.8) return true;
        // « Beatles » / « The Beatles », « Elsa » / « Elsa Lunghini » : l'un contient l'autre, mot pour mot.
        String a = com.opentagger.AlbumMatcher.norm(cand), b = com.opentagger.AlbumMatcher.norm(expected);
        String shorter = a.length() <= b.length() ? a : b, longer = shorter == a ? b : a;
        return shorter.length() >= 4 && (" " + longer + " ").contains(" " + shorter + " ");
    }

    /** « 02 - Elsa - Je porte… » → « Elsa » ; « Artiste - Album - 12 - Titre » → « Artiste » ; rien sans « - ». */
    static String filenameArtist(String filename) {
        int dot = filename.lastIndexOf('.');
        String name = dot > 0 ? filename.substring(0, dot) : filename;
        name = name.replaceAll("^\\d{1,3}[\\s.\\-_]+", "");
        int sep = name.indexOf(" - ");
        return sep > 0 ? name.substring(0, sep).trim() : "";
    }

    private int countSharedWords(String[] a, String[] b) {
        Set<String> setB = new HashSet<>(Arrays.asList(b));
        int count = 0;
        for (String w : a) if (setB.contains(w)) count++;
        return count;
    }

    // Mots sans aucun pouvoir discriminant dans un titre (dictaphone/téléphone : "Recording 001",
    // "Titre_Inconnu", "Musique_29007"...) — un fichier ou une piste ainsi nommé(e) n'est presque
    // jamais un vrai titre catalogué sur MusicBrainz. Laisser deux titres "se ressembler" alors que
    // les deux sont génériques (ex. une piste MB vaguement titrée "Recording 001" et un fichier
    // candidat dictaphone du même nom) revient à faire confiance à du bruit textuel plutôt qu'à une
    // vraie correspondance. Partagé avec TaggingWorker.matchFileToTrack() (même risque, extrait ici
    // pour éviter que ce garde-fou existe dans un seul des deux appariements piste↔fichier du projet
    // — trouvé lors d'un audit ultérieur : ce fix n'avait été appliqué qu'à TaggingWorker jusque-là).
    static final java.util.Set<String> GENERIC_TITLE_WORDS = java.util.Set.of(
            "recording", "rec", "track", "piste", "titre", "title", "inconnu", "unknown",
            "untitled", "download", "audio", "voice", "memo", "musique", "daily", "sound", "clip");

    static boolean isGenericTitle(String normTitle) {
        if (normTitle.isBlank()) return false; // le cas "aucun titre" est géré séparément
        for (String w : normTitle.split("\\s+")) {
            if (w.isEmpty()) continue;
            if (w.chars().allMatch(Character::isDigit)) continue; // un numéro seul est ignoré
            if (!GENERIC_TITLE_WORDS.contains(w)) return false; // mot informatif → pas générique
        }
        return true;
    }

    static String normalize(String s) {
        if (s == null) return "";
        s = s.toLowerCase();
        // Retirer "(feat. X)", "[feat. X]", "(remix)", etc.
        s = s.replaceAll("\\s*\\(feat\\.?.*?\\)", "");
        s = s.replaceAll("\\s*\\[feat\\.?.*?\\]", "");
        s = s.replaceAll("\\s*\\(.*?(?:remix|edit|version|mix|radio|extended|live|karaoke).*?\\)", "");
        // Retirer caractères spéciaux
        s = s.replaceAll("[^a-z0-9 ]", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    static String filenameTitle(String filename) {
        // Retire l'extension
        int dot = filename.lastIndexOf('.');
        String name = dot > 0 ? filename.substring(0, dot) : filename;
        // « Artiste - Album - 12 - Titre » (noms donnés par OpenTagger et songrec-rename) : le titre est après le numéro
        java.util.regex.Matcher numbered = java.util.regex.Pattern.compile("^.+? - \\d{1,3} - (.+)$").matcher(name);
        if (numbered.matches()) return numbered.group(1).trim();
        // Retire le numéro de piste en tête : "03 - " ou "03."
        name = name.replaceAll("^\\d{1,3}[\\s.\\-_]+", "");
        // Retire "Artiste - " en tête si présent
        name = name.replaceAll("^[^-]+ - ", "");
        return name.trim();
    }
}
