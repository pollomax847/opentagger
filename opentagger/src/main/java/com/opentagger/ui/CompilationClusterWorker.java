package com.opentagger.ui;

import com.opentagger.Config;
import com.opentagger.I18n;
import com.opentagger.MetadataCache;
import com.opentagger.MusicBrainzClient;
import com.opentagger.model.FileEntry;
import com.opentagger.model.TagInfo;

import javax.swing.*;
import java.util.*;
import java.util.function.Consumer;

/**
 * Cherche, parmi les pistes déjà tagués (album/artiste studio d'origine), celles dont
 * l'enregistrement existe AUSSI sur une compilation radio française que l'utilisateur possède
 * réellement (ex. "Stars 80", NRJ, Fun Radio, RFM) — un même enregistrement MusicBrainz existe
 * souvent sur PLUSIEURS releases (l'album original ET une ou plusieurs compilations), mais le
 * pipeline d'identification normal n'en retient qu'une seule ("meilleure" release, via
 * {@code MusicBrainzClient.findBestRelease}), jamais la compilation spécifique de l'utilisateur.
 * Demandé le 2026-07-10 après avoir remarqué que ses morceaux de compilations radio se
 * retrouvaient tagués avec l'album studio d'origine.
 *
 * PROACTIF, pas automatique (choix explicite de l'utilisateur, AskUserQuestion) : cette passe ne
 * fait QUE chercher des correspondances et les remonter à {@code doneCallback} sous forme de
 * {@link CompilationMatch} — elle n'écrit RIEN sur le disque ni ne mute aucun {@code FileEntry}.
 * L'écriture réelle se fait ensuite dans {@link CompilationMatchDialog}, après revue et sélection
 * explicite par l'utilisateur (une correspondance de nom de série peut se tromper — un ancien
 * prototype de cet outil écrivait directement et a été révisé après ce constat).
 *
 * Vérifie, pour chaque piste déjà taguée, si son {@code recordingMbid} existe aussi sur une release
 * dont le release-group est marqué "Compilation" par MusicBrainz lui-même (secondary-type officiel,
 * déjà remonté dans {@link MusicBrainzClient.RecordingRelease#secondaryTypes()}) — détection
 * automatique, sans dépendre d'une liste figée. Les noms de série configurés par l'utilisateur
 * ({@link Config#compilationSeriesNames()}, ex. "Stars 80", "NRJ") restent utilisables en plus (par
 * substring sur le titre), pour les rares cas où MusicBrainz ne marquerait pas le secondary-type,
 * mais ne sont plus requis : liste vide = fonctionne quand même, uniquement via le tag MB. Demandé
 * le 2026-07-28 après remarque que la liste manuelle ne couvrait pas les compilations déjà possédées
 * mais absentes de la liste ("ça reste figé"). Séquentiel, même raison que {@link AlbumClusterWorker}
 * (peu de cache-miss réel en pratique sur une bibliothèque déjà taguée) dont cette classe reprend la
 * structure générale.
 */
public class CompilationClusterWorker extends SwingWorker<List<CompilationClusterWorker.CompilationMatch>, String> {

    /** Une correspondance trouvée, pas encore appliquée — voir {@link CompilationMatchDialog}. */
    public record CompilationMatch(FileEntry entry, TagInfo updated, String matchedTitle, TagInfo base) {
        /** Le fichier n'a pas changé depuis la recherche (ni ré-identifié, ni complété, ni réenregistré) : la
         *  correspondance peut être appliquée. La revue peut avoir lieu des heures après la recherche. */
        public boolean stillCurrent() {
            return entry.result == base && entry.status == FileEntry.Status.TAGGED;
        }
    }

    // ── Passages limités (2026-12-06) ────────────────────────────────────────────────────────────────
    // Déclenchée automatiquement pendant le taguage, la recherche ne vérifie que les fichiers tagués pas encore vus
    // pendant cette session (CHECKED), dans la limite d'une durée (budgetMs), en commençant par ceux qui ressemblent
    // à des pistes de compilation. Chaque fichier coûte une ou deux requêtes MusicBrainz (1,1 s chacune, partagées
    // avec le taguage) : un passage complet sur toute la bibliothèque prendrait des jours.
    static final java.util.Set<String> CHECKED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long budgetMs = 0;
    private boolean lastCheckFailed;   // passe séquentielle : un seul fichier vérifié à la fois

    /** Passage limité à {@code minutes} ; sans appel (menu), tous les fichiers tagués sont vérifiés. */
    public CompilationClusterWorker slot(int minutes) {
        this.budgetMs = Math.max(0, minutes) * 60_000L;
        return this;
    }

    static String checkKey(FileEntry e, TagInfo r) {
        java.nio.file.Path p = e.currentPath != null ? e.currentPath : e.file.toPath();
        return p + "|" + r.recordingMbid + "|" + r.album + "|" + r.releaseMbid;
    }

    /** Ressemble à une piste de compilation : artiste d'album « Various Artists », case compilation, ou album / dossier
     *  qui porte un des noms de série des Réglages. */
    static boolean looksLikeCompilationTrack(FileEntry e, String[] seriesNames) {
        TagInfo r = e.result;
        if (r == null) return false;   // remis à ré-identifier entre-temps
        if (isVariousArtists(r.albumArtist) || "1".equals(r.isCompilation)) return true;
        java.nio.file.Path p = e.currentPath != null ? e.currentPath : e.file.toPath();
        String where = ((r.album == null ? "" : r.album) + " / " + (p.getParent() == null ? "" : p.getParent().getFileName()))
                .toLowerCase(Locale.ROOT);
        for (String series : seriesNames) {
            String s = series.trim().toLowerCase(Locale.ROOT);
            if (s.length() >= 3 && where.contains(s)) return true;
        }
        return false;
    }

    private final FileTableModel   tableModel;
    private final Consumer<String> statusCallback;
    private final Consumer<String> logLine;
    private final Consumer<List<CompilationMatch>> doneCallback;
    // Barre de progression partagée (bas-droite de MainFrame) — absente jusqu'ici, même trou que
    // AlbumCompletionWorker/AlbumClusterWorker (retour utilisateur, 2026-08-10). Unité = fichier
    // TAGGED réellement examiné par checkEntry() (pas allEntries() en entier, qui inclut aussi
    // tout ce qui n'est pas encore tagué — le dénominateur doit refléter le vrai travail restant,
    // pas la taille totale de la bibliothèque chargée).
    private final java.util.function.BiConsumer<Integer, Integer> onProgress;

    /** logLine : ajoute une ligne PERSISTANTE au panneau Journal (contrairement à statusCallback,
     *  écrasé à chaque nouveau message) — avant ce correctif, cette passe n'avait aucune trace
     *  consultable après coup, chaque correspondance/erreur clignotait une fraction de seconde
     *  dans la barre de statut puis disparaissait, écrasée par la suivante (retour utilisateur :
     *  "recherche compilation n'a pas de journal"). */
    public CompilationClusterWorker(FileTableModel tableModel, Consumer<String> statusCallback,
                                     Consumer<String> logLine,
                                     Consumer<List<CompilationMatch>> doneCallback) {
        this(tableModel, statusCallback, logLine, doneCallback, null);
    }

    public CompilationClusterWorker(FileTableModel tableModel, Consumer<String> statusCallback,
                                     Consumer<String> logLine,
                                     Consumer<List<CompilationMatch>> doneCallback,
                                     java.util.function.BiConsumer<Integer, Integer> onProgress) {
        this.tableModel     = tableModel;
        this.statusCallback = statusCallback;
        this.logLine        = logLine;
        this.doneCallback   = doneCallback;
        this.onProgress     = onProgress;
    }

    @Override
    protected List<CompilationMatch> doInBackground() throws Exception {
        String[] seriesNames = Config.get().compilationSeriesNames();
        List<CompilationMatch> matches = new ArrayList<>();
        MetadataCache cache = new MetadataCache();
        try {
            List<FileEntry> candidates = new ArrayList<>();
            int alreadyChecked = 0;
            for (FileEntry entry : tableModel.snapshot()) {
                TagInfo r = entry.result;
                if (entry.status == FileEntry.Status.TAGGED && r != null && !r.recordingMbid.isBlank()) {
                    if (budgetMs > 0 && CHECKED.contains(checkKey(entry, r))) { alreadyChecked++; continue; }
                    candidates.add(entry);
                }
            }
            if (budgetMs > 0) {
                // Pistes qui ressemblent à des pistes de compilation d'abord (tri stable : l'ordre du tableau sinon).
                List<FileEntry> first = new ArrayList<>(), rest = new ArrayList<>();
                for (FileEntry e : candidates) (looksLikeCompilationTrack(e, seriesNames) ? first : rest).add(e);
                candidates = new ArrayList<>(first);
                candidates.addAll(rest);
            }
            long deadline = budgetMs > 0 ? System.currentTimeMillis() + budgetMs : 0;
            int total = candidates.size();
            int done  = 0;
            // Comptage manquant jusqu'à ce correctif — le résultat final ("N correspondance(s)
            // trouvée(s)") était loggé, mais jamais la TAILLE du lot vérifié : impossible de
            // distinguer "0 candidat examiné" (rien d'anormal, rien à vérifier) de "25000+ candidats
            // examinés, 0 trouvé" (suspect) depuis l'extérieur — trouvé en direct 2026-08-31, le
            // taguage.auto_save_enabled + le scan marquant directement les fichiers déjà tagués
            // (sans passer par le pipeline d'identification visible) pouvaient produire un très
            // grand bassin de candidats sans que rien ne le signale.
            if (logLine != null) logLine.accept(I18n.t("  %d fichier(s) tagué(s) à vérifier", total)
                    + (budgetMs > 0 ? I18n.t(" (%d déjà vérifié(s) pendant cette session, passage de %d min)", alreadyChecked, budgetMs / 60_000) : ""));
            for (FileEntry entry : candidates) {
                if (isCancelled()) break;
                if (deadline > 0 && System.currentTimeMillis() > deadline) {
                    if (logLine != null) logLine.accept(I18n.t("  temps du passage écoulé : %d vérifié(s), %d au prochain passage", done, total - done));
                    break;
                }
                // La ré-identification de toute la bibliothèque (2026-12-09) remet des fichiers TAGGED à zéro
                // (result = null) pendant que cette recherche tourne : trois passages arrêtés net par une
                // NullPointerException. Un fichier remis à ré-identifier est simplement sauté.
                TagInfo base = entry.result;
                if (base == null || entry.status != FileEntry.Status.TAGGED) { done++; continue; }
                String key = checkKey(entry, base);
                lastCheckFailed = false;
                CompilationMatch match = checkEntry(entry, base, seriesNames, cache, new MusicBrainzClient());
                if (match != null) matches.add(match);
                if (!lastCheckFailed) CHECKED.add(key);
                done++;
                if (onProgress != null) onProgress.accept(done, total);
            }
        } finally {
            cache.close();
        }
        return matches;
    }

    private CompilationMatch checkEntry(FileEntry entry, TagInfo base, String[] seriesNames,
                                         MetadataCache cache, MusicBrainzClient mb) {
        String recordingMbid = base.recordingMbid;
        try {
            List<MusicBrainzClient.RecordingRelease> releases =
                    fetchRecordingReleasesCached(cache, recordingMbid, mb);
            MusicBrainzClient.RecordingRelease match = findSeriesMatch(
                    onlyPlausibleCompilations(releases, base.album, seriesNames), seriesNames);
            if (match == null) return null;

            MusicBrainzClient.ReleaseTracklist tracklist =
                    fetchTracklistCached(cache, match.releaseId(), mb);

            // « Greatest Hits » de blink-182, « Rêves » de Grégory Lemarchal : MusicBrainz les type « Compilation » alors qu'ils
            // sont d'UN artiste — leur imposer « Various Artists » comme artiste d'album serait faux. Seule une release dont
            // l'artiste est lui-même « Various Artists » est une compilation au sens d'iTunes/Plex. Sans tracklist (réseau),
            // on ne propose rien plutôt que de deviner.
            if (tracklist == null || !isVariousArtists(tracklist.albumArtist())) return null;

            TagInfo updated = base.copy();
            relinkToRelease(updated, tracklist, match.releaseTitle(), match.releaseId());

            if (tracklist != null) {
                int maxDisc = tracklist.tracks().stream()
                        .mapToInt(MusicBrainzClient.ReleaseTrack::disc).max().orElse(0);
                for (var t : tracklist.tracks()) {
                    if (!recordingMbid.equals(t.recordingMbid())) continue;
                    if (t.trackNo() > 0)    updated.track      = String.valueOf(t.trackNo());
                    if (t.trackTotal() > 0) updated.trackTotal = String.valueOf(t.trackTotal());
                    if (maxDisc > 1 && t.disc() > 0) {
                        updated.discNo    = String.valueOf(t.disc());
                        updated.discTotal = String.valueOf(maxDisc);
                    }
                    updated.releaseTrackMbid = t.trackMbid() == null ? "" : t.trackMbid();
                    break;
                }
            }

            // Rien à proposer si le fichier a déjà exactement ces 4 champs — sans ce contrôle,
            // une compilation déjà correctement reliée lors d'un run précédent (ou par ce run
            // lui-même, ré-évaluée) remontait quand même comme "correspondance trouvée" avec la
            // MÊME valeur des deux côtés de la flèche dans le dialogue de revue : bruit inutile
            // dans une liste de 1500+ entrées, et laissait croire qu'il restait du travail à
            // faire alors que non. Trouvé en direct (2026-08-06) : un second passage sur une
            // bibliothèque déjà largement reliée proposait très majoritairement des "correspondances"
            // qui étaient en réalité déjà en place.
            boolean unchanged = match.releaseTitle().equals(base.album)
                    && Config.get().vaName().equals(base.albumArtist)
                    && "1".equals(base.isCompilation)
                    && match.releaseId().equals(base.releaseMbid);
            if (unchanged) return null;

            // Pays affiché quand connu — permet de vérifier au fil du journal que la préférence
            // releases.preferred_countries est bien respectée quand plusieurs compilations
            // candidates existaient pour ce même enregistrement (voir findSeriesMatch()).
            String foundMsg = match.country() != null && !match.country().isBlank()
                    ? I18n.t("  trouvé : %s → %s (%s)", entry.filename(), match.releaseTitle(), match.country())
                    : I18n.t("  trouvé : %s → %s", entry.filename(), match.releaseTitle());
            publish(foundMsg);
            if (logLine != null) logLine.accept(foundMsg);
            return new CompilationMatch(entry, updated, match.releaseTitle(), base);
        } catch (Exception e) {
            lastCheckFailed = true;   // pas marqué « vérifié » : retenté au passage suivant
            String errMsg = I18n.t("  compilation erreur (%s) : %s", entry.filename(), e.getMessage());
            publish(errMsg);
            if (logLine != null) logLine.accept(errMsg);
            return null;
        }
    }

    /**
     * Relie la piste à la compilation : TOUT le contexte de parution vient de cette compilation. Avant (jusqu'au
     * 2026-12-06), seuls l'album, l'artiste d'album, la case compilation et l'identifiant de parution changeaient :
     * l'identifiant d'artiste d'album, le groupe de parution, le type, le pays, le code-barres, le label… restaient ceux de
     * l'album studio (« Memories » relié à « NRJ Hit Music Only 2010 » gardait l'identifiant de David Guetta comme artiste
     * d'album et le type « album » de « One Love »).
     */
    static void relinkToRelease(TagInfo updated, MusicBrainzClient.ReleaseTracklist tl, String releaseTitle, String releaseId) {
        updated.album            = releaseTitle;
        updated.albumArtist      = Config.get().vaName();
        updated.albumArtistSort  = Config.get().vaName();
        updated.isCompilation    = "1";
        updated.releaseMbid      = releaseId;
        updated.releaseTrackMbid = "";
        String[] releaseLevel = { "albumArtistMbid", "releaseGroupMbid", "releaseType", "releaseStatus", "country", "barcode",
                "label", "catalogNo", "script", "media", "amazonId", "date", "originalReleaseMbid", "releaseOfficialUrl",
                "releaseWikipediaUrl", "releaseDiscogsUrl", "discogsId", "discogsMasterId", "discogsFormat", "discId" };
        for (String f : releaseLevel) {
            try { TagInfo.class.getField(f).set(updated, ""); }
            catch (ReflectiveOperationException e) { throw new IllegalStateException("TagInfo." + f, e); }
        }
        updated.isLive = ""; updated.isSoundtrack = ""; updated.isGreatestHits = "";
        if (tl == null) return;
        updated.albumArtistMbid  = nz(tl.albumArtistMbid());
        if (!nz(tl.albumArtistSort()).isBlank()) updated.albumArtistSort = tl.albumArtistSort();
        updated.releaseGroupMbid = nz(tl.releaseGroupMbid());
        updated.releaseType      = nz(tl.releaseType());
        updated.releaseStatus    = nz(tl.releaseStatus());
        updated.country          = nz(tl.country());
        updated.barcode          = nz(tl.barcode());
        updated.label            = nz(tl.label());
        updated.catalogNo        = nz(tl.catalogNo());
        updated.script           = nz(tl.script());
        if (!nz(tl.year()).isBlank()) updated.year = tl.year();   // l'année de l'album = celle de la compilation
        updated.applyReleaseLevelFrom(tl.releaseMeta());
        updated.isCompilation    = "1";
    }

    private static String nz(String s) { return s == null ? "" : s; }

    static boolean isVariousArtists(String albumArtist) {
        if (albumArtist == null) return false;
        String a = albumArtist.trim().toLowerCase(Locale.ROOT);
        return a.contains("various artists") || a.equals("va") || a.contains("artistes variés")
            || a.contains("artistes varies") || a.equals(Config.get().vaName().trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isCompilationType(MusicBrainzClient.RecordingRelease r) {
        return r.secondaryTypes() != null
                && r.secondaryTypes().stream().anyMatch(t -> t.equalsIgnoreCase("Compilation"));
    }

    /** Une piste présente sur une compilation n'en est pas pour autant « de » cette compilation : sur un
     *  échantillon réel (400 enregistrements du cache), 65 % figurent sur au moins une compilation alors
     *  qu'ils ont aussi leur album d'origine — les proposer tous réécrirait l'album d'un titre rangé dans
     *  son album studio (« Revoir un printemps » → « Meth &amp; Red in da House »). On ne garde donc les
     *  compilations que si (a) l'enregistrement n'existe QUE sur des compilations, ou (b) l'album actuel du
     *  fichier est déjà l'une d'elles (on ne fait alors que compléter artiste d'album / MBID), ou (c) la
     *  release correspond à une série saisie par l'utilisateur dans les Réglages (choix explicite). */
    static List<MusicBrainzClient.RecordingRelease> onlyPlausibleCompilations(
            List<MusicBrainzClient.RecordingRelease> releases, String currentAlbum, String[] seriesNames) {
        boolean hasStudio = releases.stream().anyMatch(r -> !isCompilationType(r));
        if (!hasStudio) return releases;
        String cur = currentAlbum == null ? "" : currentAlbum.trim();
        // Même titre qu'un album/single NON compilation où figure aussi l'enregistrement (« Let's Groove », « Boule de
        // flipper » : une compilation homonyme existe) : le fichier est très probablement dans celui-là, on n'y touche pas.
        final String curKey = cur;
        boolean sameTitleStudio = !cur.isEmpty() && releases.stream()
                .anyMatch(r -> !isCompilationType(r) && r.releaseTitle().trim().equalsIgnoreCase(curKey));
        if (sameTitleStudio) cur = "";
        List<MusicBrainzClient.RecordingRelease> kept = new ArrayList<>();
        for (MusicBrainzClient.RecordingRelease r : releases) {
            if (isCompilationType(r) && !cur.isEmpty() && r.releaseTitle().trim().equalsIgnoreCase(cur)) kept.add(r);
            else if (!isCompilationType(r) && matchesSeries(r, seriesNames)) kept.add(r);
        }
        return kept;
    }

    private static boolean matchesSeries(MusicBrainzClient.RecordingRelease r, String[] seriesNames) {
        String title = r.releaseTitle().toLowerCase(Locale.ROOT);
        String group = r.releaseGroupTitle().toLowerCase(Locale.ROOT);
        for (String series : seriesNames) {
            String s = series.trim().toLowerCase(Locale.ROOT);
            if (!s.isBlank() && (title.contains(s) || group.contains(s))) return true;
        }
        return false;
    }

    /** Cherche, parmi TOUTES les releases marquées "Compilation" par MusicBrainz lui-même
     *  (secondary-type officiel du release-group — détection automatique, aucune liste requise) ou
     *  dont le titre (ou celui de son release-group) contient, insensible à la casse, un des noms
     *  de série éventuellement configurés par l'utilisateur (complément optionnel), celle dont le
     *  pays correspond le mieux à {@code releases.preferred_countries} — même réglage déjà utilisé
     *  ailleurs dans l'appli (choix de release lors de l'identification normale, traduction) pour
     *  privilégier un pays/une langue. Absent jusqu'à ce correctif : la toute première compilation
     *  trouvée était retenue sans égard au pays, même si une compilation mieux alignée avec le pays
     *  favori de l'utilisateur existait plus loin dans la liste — retour utilisateur (2026-09-01) :
     *  "je choisis un pays favori dans les préférences, ça doit aussi s'appliquer aux compilations".
     *  Repli sur la première trouvée (ordre MB d'origine) si aucune candidate n'a de pays connu ou
     *  si aucune préférence n'est configurée — comportement identique à avant dans ce cas. */
    private static MusicBrainzClient.RecordingRelease findSeriesMatch(
            List<MusicBrainzClient.RecordingRelease> releases, String[] seriesNames) {
        String[] preferredCountries = Config.get().preferredCountries();
        List<MusicBrainzClient.RecordingRelease> candidates = new ArrayList<>();
        for (MusicBrainzClient.RecordingRelease r : releases) {
            if (r.secondaryTypes() != null
                    && r.secondaryTypes().stream().anyMatch(t -> t.equalsIgnoreCase("Compilation"))) {
                candidates.add(r);
                continue;
            }
            String title = r.releaseTitle().toLowerCase(Locale.ROOT);
            String groupTitle = r.releaseGroupTitle().toLowerCase(Locale.ROOT);
            for (String series : seriesNames) {
                String s = series.trim().toLowerCase(Locale.ROOT);
                if (s.isBlank()) continue;
                if (title.contains(s) || groupTitle.contains(s)) { candidates.add(r); break; }
            }
        }
        if (candidates.isEmpty()) return null;
        if (preferredCountries.length == 0) return candidates.get(0);

        MusicBrainzClient.RecordingRelease best = null;
        int bestRank = Integer.MAX_VALUE;
        for (MusicBrainzClient.RecordingRelease r : candidates) {
            String country = r.country();
            if (country == null || country.isBlank()) continue;
            for (int i = 0; i < preferredCountries.length; i++) {
                if (preferredCountries[i].trim().equalsIgnoreCase(country.trim()) && i < bestRank) {
                    best = r;
                    bestRank = i;
                    break;
                }
            }
        }
        return best != null ? best : candidates.get(0);
    }

    @Override
    protected void process(List<String> chunks) {
        if (!chunks.isEmpty()) statusCallback.accept(chunks.get(chunks.size() - 1));
    }

    @Override
    protected void done() {
        List<CompilationMatch> matches = List.of();
        if (!isCancelled()) {
            try { matches = get(); }
            catch (java.util.concurrent.ExecutionException ex) {
                // Avant : exception avalée, la passe semblait juste ne rien trouver.
                Throwable c = ex.getCause() != null ? ex.getCause() : ex;
                if (logLine != null) logLine.accept(I18n.t("  recherche arrêtée sur une erreur — %s", c));
                c.printStackTrace(System.out);
            } catch (Exception ignored) {}
            String summary = I18n.t("Grouper par compilations — %d correspondance(s) trouvée(s).", matches.size());
            statusCallback.accept(summary);
            if (logLine != null) logLine.accept(summary);
        }
        if (doneCallback != null) doneCallback.accept(matches);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Même motif que AlbumClusterWorker.fetchTracklistCached() — copie délibérée plutôt que
     *  partagée, cf. le commentaire de classe de AlbumClusterWorker sur ce choix. */
    private static MusicBrainzClient.ReleaseTracklist fetchTracklistCached(
            MetadataCache cache, String releaseMbid, MusicBrainzClient mb) {
        String cacheKey = "release:" + releaseMbid;
        try {
            String cached = cache.getLookup(cacheKey);
            if (cached != null) {
                MusicBrainzClient.ReleaseTracklist tl = mb.parseReleaseFromCache(cached);
                if (tl != null) return tl;
            }
            MusicBrainzClient.ReleaseTracklist tl = mb.lookupRelease(releaseMbid);
            if (tl != null) {
                String raw = mb.lastRawJson();
                if (!raw.isBlank()) cache.putLookup(cacheKey, raw);
            }
            return tl;
        } catch (Exception e) {
            return null;
        }
    }

    /** Même motif que fetchTracklistCached() ci-dessus — évite de repayer le rate-limit MB (1,1s
     *  entre requêtes) pour un recording déjà vérifié lors d'une exécution précédente, ex. après
     *  ajout d'une nouvelle série dans les Réglages sans avoir touché aux autres pistes. */
    private static List<MusicBrainzClient.RecordingRelease> fetchRecordingReleasesCached(
            MetadataCache cache, String recordingMbid, MusicBrainzClient mb) throws Exception {
        String cacheKey = "recording-releases:" + recordingMbid;
        String cached = cache.getLookup(cacheKey);
        // cached != null suffit seul : une entrée EXISTE, qu'elle représente 0 ou N releases, donc
        // fiable telle quelle — le test précédent (!parsed.isEmpty()) ignorait un résultat cache
        // légitimement vide (recording sans autre release, OU échec définitif désormais mis en cache
        // via lastHttpErrorStatus, voir MusicBrainzClient.lookupRecordingReleases()) et repartait
        // en réseau à chaque appel malgré un cache déjà rempli — trouvé en direct (2026-08-20) via un
        // recording qui échouait en 301 sur le mirror : le correctif d'écriture seul ne suffisait
        // pas tant que la lecture continuait de contourner le cache pour ce même cas.
        if (cached != null) {
            return mb.parseRecordingReleasesFromCache(cached);
        }
        List<MusicBrainzClient.RecordingRelease> releases = mb.lookupRecordingReleases(recordingMbid);
        // Bug trouvé en direct (2026-08-15) : ne mettait en cache QUE si releases non vide — or
        // lookupRecordingReleases() renvoie exactement la même liste vide, que ce soit un recording
        // qui a légitimement 0 release, OU un échec réseau complet (getWithRetry() null sur 301/400/
        // timeout — lastRawJson() reste alors "" par défaut, un NOUVEAU MusicBrainzClient() étant
        // créé par entrée dans doInBackground(), donc jamais de valeur périmée d'un autre recording).
        // Sans distinction, un recording qui échoue en permanence (ex. lien 301 non suivi côté
        // mirror codeshy) n'était JAMAIS mis en cache et se re-questionnait à CHAQUE exécution — 332
        // requêtes gaspillées vers le même recording sur cette seule session, la fréquence ayant
        // explosé depuis que l'auto-enregistrement (donc "Grouper par compilations" auto-déclenché
        // après chaque sauvegarde) tourne en continu. !raw.isBlank() suffit seul comme condition :
        // vrai UNIQUEMENT si une réponse serveur a réellement été reçue (releases vide y compris).
        String raw = mb.lastRawJson();
        if (!raw.isBlank()) cache.putLookup(cacheKey, raw);
        return releases;
    }
}
