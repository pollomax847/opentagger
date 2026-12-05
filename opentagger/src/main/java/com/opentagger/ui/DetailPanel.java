package com.opentagger.ui;

import com.opentagger.I18n;
import com.opentagger.model.TagInfo;

import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Panneau de détail/édition avec 5 onglets — équivalent du Edit Pane de Jaikoz.
 *
 * Onglets :
 *  1. Général     — artiste, album, titre, année, genre, piste, disc
 *  2. Classique   — compositeur, chef, orchestre, work, movement, opus…
 *  3. Contributeurs — lyriciste, producteur, arrangeur, ingénieur
 *  4. Audio       — BPM, tonalité, langue, flags, rating, ISRC
 *  5. Paroles     — zone de texte + URL
 *  6. URLs & IDs  — MB IDs, AcoustID, Discogs, URLs officielles/Wikipedia
 */
public class DetailPanel extends JPanel {

    // ── Onglet 1 — Général ───────────────────────────────────────────────────
    private final JTextField tfTitle        = tf(24);
    private final JTextField tfArtist       = tf(24);
    private final JTextField tfAlbumArtist  = tf(24);
    private final JTextField tfAlbum        = tf(24);
    private final JTextField tfYear         = tf(6);
    private final JTextField tfGenre        = tf(16);
    private final JTextField tfTrack        = tf(5);
    private final JTextField tfTrackTotal   = tf(5);
    private final JTextField tfDiscNo       = tf(5);
    private final JTextField tfDiscTotal    = tf(5);
    // Alimenté par la désambiguïsation MusicBrainz, les tags déjà présents dans le fichier, les
    // descriptions de podcast, et (avant ce correctif) même le label Shazam/SongRec faute d'un
    // champ dédié — écrit dans le fichier (TagWriter → FieldKey.COMMENT/--comment/ffmpeg "comment")
    // mais jamais affiché ni éditable nulle part dans l'appli jusqu'ici.
    private final JTextField tfComment      = tf(24);

    // ── Onglet 2 — Classique ─────────────────────────────────────────────────
    private final JTextField tfComposer          = tf(24);
    private final JTextField tfComposerSort      = tf(24);
    private final JTextField tfConductor         = tf(24);
    private final JTextField tfOrchestra         = tf(24);
    private final JTextField tfEnsemble          = tf(24);
    private final JTextField tfChoir             = tf(24);
    private final JTextField tfWork              = tf(24);
    private final JTextField tfWorkMbid          = tf(36); // largeur d'un UUID MB, comme les autres MBID
    private final JTextField tfMovement          = tf(24);
    private final JTextField tfMovementNo        = tf(5);
    private final JTextField tfMovementTotal     = tf(5);
    private final JTextField tfPart              = tf(24);
    private final JTextField tfPeriod            = tf(16);
    private final JTextField tfOpus              = tf(12);
    private final JTextField tfClassicalCatalog  = tf(12);
    private final JTextField tfClassicalNickname = tf(24);
    private final JTextField tfSection           = tf(24);
    private final JTextField tfOverallWork       = tf(24);
    private final JTextField tfGrouping          = tf(24);
    private final JCheckBox  chkClassical        = new JCheckBox(I18n.t("Musique classique"));

    // ── Onglet 3 — Contributeurs ─────────────────────────────────────────────
    private final JTextField tfLyricist    = tf(24);
    private final JTextField tfProducer    = tf(24);
    private final JTextField tfArranger    = tf(24);
    private final JTextField tfEngineer    = tf(24);
    private final JTextField tfMixer       = tf(24);
    private final JTextField tfDjMixer     = tf(24);
    private final JTextField tfPerformers  = tf(24);
    private final JTextField tfRemixer     = tf(24);
    private final JTextField tfTitleSort       = tf(24);
    private final JTextField tfArtistSort      = tf(24);
    private final JTextField tfAlbumSort       = tf(24);
    private final JTextField tfAlbumArtistSort = tf(24);
    private final JTextField tfConductorSort   = tf(24);
    private final JTextField tfOrchestraSort   = tf(24);

    // ── Onglet 4 — Audio ─────────────────────────────────────────────────────
    private final JTextField tfBpm        = tf(8);
    private final JTextField tfKey        = tf(8);
    private final JTextField tfLanguage   = tf(8);
    private final JTextField tfRating     = tf(5);
    private final JTextField tfIsrc       = tf(16);
    private final JTextField tfAmazonId   = tf(16);
    private final JTextField tfTags       = tf(24);
    private final JCheckBox  chkHD             = new JCheckBox(I18n.t("HD (Hi-Res)"));
    private final JCheckBox  chkLive           = new JCheckBox(I18n.t("Live"));
    private final JCheckBox  chkCompilation    = new JCheckBox(I18n.t("Compilation"));
    private final JCheckBox  chkGreatestHits   = new JCheckBox(I18n.t("Greatest Hits"));
    private final JCheckBox  chkSoundtrack     = new JCheckBox(I18n.t("Bande originale"));
    private final JCheckBox  chkInstrumental   = new JCheckBox(I18n.t("Instrumental"));

    // Mood (lecture seule — remplis par Essentia, non éditables manuellement)
    private final JTextField tfMood            = tf(16);
    private final JTextField tfMoodAggressive  = tf(12);
    private final JTextField tfMoodAcoustic    = tf(12);
    private final JTextField tfMoodElectronic  = tf(12);
    private final JTextField tfMoodHappy       = tf(12);
    private final JTextField tfMoodSad         = tf(12);
    private final JTextField tfMoodRelaxed     = tf(12);
    private final JTextField tfMoodDance       = tf(12);
    private final JTextField tfMoodParty       = tf(12);

    // ── Onglet Pochette ──────────────────────────────────────────────────────
    private final JLabel     lblCoverTab  = new JLabel(I18n.t("Aucune pochette"), SwingConstants.CENTER);
    private final JLabel     lblCoverInfo = new JLabel(" ", SwingConstants.CENTER);
    private Runnable         onCoverClick;

    // ── Onglet Classique — aperçu composé (lecture seule, voir ClassicalDisplay) ────────────
    private final JLabel     lblClassicalSummary = new JLabel(" ");

    // ── Onglet 5 — Paroles ───────────────────────────────────────────────────
    private final JTextArea  taLyrics    = new JTextArea(8, 40);
    private final JTextField tfLyricsUrl = tf(40);

    // ── Onglet 6 — URLs & IDs ────────────────────────────────────────────────
    private final JTextField tfArtistOfficialUrl   = tf(36);
    private final JTextField tfArtistWikipediaUrl  = tf(36);
    private final JTextField tfArtistDiscogsUrl    = tf(36);
    private final JTextField tfArtistRealName      = tf(36);
    // Biographie (Discogs profil → Last.fm bio.summary en repli, voir TagEnrichment.
    // enrichArtistInfo()) — texte potentiellement long, JTextArea comme taLyrics plutôt qu'un
    // JTextField à une ligne.
    private final JTextArea  taArtistBio           = new JTextArea(4, 36);
    private final JTextField tfReleaseOfficialUrl  = tf(36);
    private final JTextField tfReleaseWikipediaUrl = tf(36);
    private final JTextField tfReleaseDiscogsUrl   = tf(36);
    private final JTextField tfRecordingMbid       = tf(36);
    private final JTextField tfReleaseMbid         = tf(36);
    private final JTextField tfReleaseGroupMbid    = tf(36);
    private final JTextField tfArtistMbid          = tf(36);
    private final JTextField tfAlbumArtistMbid     = tf(36);
    private final JTextField tfAcoustidId          = tf(36);
    private final JTextField tfTaggedDate          = tf(12);
    private final JTextField tfDiscogsId           = tf(20);
    private final JTextField tfAppleMusicId        = tf(20);
    private final JTextField tfRoonAlbumTag        = tf(20);
    private final JTextField tfRoonTrackTag        = tf(20);
    // Métadonnées release MusicBrainz — extraites depuis longtemps (barcode/catalogNo/releaseType/
    // originalYear/country/script) ou ajoutées lors de ce correctif (label/releaseStatus/media),
    // mais jamais affichées nulle part dans l'appli avant ce correctif : un utilisateur n'avait
    // aucun moyen de les voir ni de les corriger à la main, malgré leur écriture réelle dans le
    // fichier (TagWriter). Repéré en comparant un fichier taggé par OpenTagger avec le même dans
    // Picard, où tous ces champs sont visibles.
    private final JTextField tfLabel               = tf(30);
    private final JTextField tfCatalogNo           = tf(20);
    private final JTextField tfBarcode             = tf(20);
    private final JTextField tfReleaseStatus       = tf(20);
    private final JTextField tfMedia               = tf(20);
    private final JTextField tfReleaseType         = tf(20);
    private final JTextField tfOriginalYear        = tf(10);
    private final JTextField tfDate                = tf(12);
    // Champs générés depuis com.opentagger.TagFieldRegistry (tags Picard / Discogs / Last.fm / Bandcamp,
    // 2026-09-20) : un JTextField par entrée écrite par la table et dotée d'un libellé, clé = nom du
    // champ TagInfo. Évite d'ajouter à la main 18 champs × 7 emplacements ; sans eux, un TagInfo
    // reconstruit depuis le panneau (édition manuelle) perdrait ces valeurs à l'enregistrement.
    private final java.util.Map<String, JTextField> extraTf = new java.util.LinkedHashMap<>();
    {
        for (com.opentagger.TagFieldRegistry.Entry e : com.opentagger.TagFieldRegistry.ALL)
            if (e.writeHere() && e.label() != null) extraTf.put(e.prop(), tf(24));
    }
    private final JTextField tfOriginalDate        = tf(12);
    private final JTextField tfCountry             = tf(10);
    private final JTextField tfScript              = tf(10);

    // ── Callbacks ────────────────────────────────────────────────────────────
    private Runnable onApply;

    // ── Mode multi-sélection ─────────────────────────────────────────────────
    private boolean           multiMode    = false;
    // Checkboxes à valeurs hétérogènes dans la sélection (ne pas écraser)
    private final Set<JCheckBox> indetermCbs = new HashSet<>();

    // ─────────────────────────────────────────────────────────────────────────

    // Index de l'onglet Pochette dans le JTabbedPane ci-dessous — utilisé par
    // MainFrame (via onPochetteTabActive) pour masquer la vignette permanente d'en-tête
    // (coverSection) quand cet onglet est actif : elle affiche la MÊME image en double, en plus
    // petit, juste au-dessus — repéré à l'écran comme donnant une impression "brouillon"/redondante.
    public static final int POCHETTE_TAB_INDEX = 1;
    private java.util.function.Consumer<Boolean> onPochetteTabActive;

    public void setOnPochetteTabActive(java.util.function.Consumer<Boolean> callback) {
        onPochetteTabActive = callback;
    }

    public DetailPanel() {
        super(new BorderLayout());
        JTabbedPane tabs = new JTabbedPane(JTabbedPane.TOP, JTabbedPane.SCROLL_TAB_LAYOUT);
        // Quatre onglets au lieu de sept (2026-12-05, « on affiche trop d'information de partout ») : les quatre onglets
        // rarement ouverts (Classique, Contributeurs, Audio / Mood, URLs & IDs) sont réunis dans « Détails », une seule
        // fiche avec un intertitre par partie. Aucun champ retiré.
        tabs.addTab(I18n.t("Général"),       buildGeneralTab());
        tabs.addTab(I18n.t("Pochette"),      buildPochetteTab());
        tabs.addTab(I18n.t("Paroles"),       buildLyricsTab());
        tabs.addTab(I18n.t("Détails"),       buildDetailsTab());
        tabs.addChangeListener(e -> {
            if (onPochetteTabActive != null)
                onPochetteTabActive.accept(tabs.getSelectedIndex() == POCHETTE_TAB_INDEX);
        });
        add(tabs, BorderLayout.CENTER);

        // Champs mood en lecture seule
        for (JTextField tf : new JTextField[]{
            tfMood, tfMoodAggressive, tfMoodAcoustic, tfMoodElectronic,
            tfMoodHappy, tfMoodSad, tfMoodRelaxed, tfMoodDance, tfMoodParty}) {
            tf.setEditable(false);
            tf.putClientProperty("FlatLaf.style", "foreground: $Label.disabledForeground");
        }
        // Champs MB IDs en lecture seule — tfWorkMbid ajouté ici : il était éditable par erreur
        // (seul MBID du panneau à ne pas être dans cette liste) alors que collect() ne l'a jamais
        // relu vers TagInfo.workMbid — un utilisateur qui le modifiait voyait sa saisie disparaître
        // silencieusement au clic "Appliquer", sans aucune erreur ni message.
        for (JTextField tf : new JTextField[]{
            tfRecordingMbid, tfReleaseMbid, tfReleaseGroupMbid,
            tfArtistMbid, tfAlbumArtistMbid, tfAcoustidId, tfWorkMbid, tfTaggedDate}) {
            tf.setEditable(false);
            tf.putClientProperty("FlatLaf.style", "foreground: $Label.disabledForeground");
        }
    }

    public void setOnApply(Runnable r) { this.onApply = r; }

    // ── Remplissage depuis TagInfo ────────────────────────────────────────────

    public void populate(TagInfo t) {
        multiMode = false;
        indetermCbs.clear();
        clearHighlights();
        // Général
        set(tfTitle,        t.title);
        set(tfArtist,       t.artist);
        set(tfAlbumArtist,  t.albumArtist);
        set(tfAlbum,        t.album);
        set(tfYear,         t.year);
        set(tfGenre,        t.genre);
        set(tfTrack,        t.track);
        set(tfTrackTotal,   t.trackTotal);
        set(tfDiscNo,       t.discNo);
        set(tfDiscTotal,    t.discTotal);
        set(tfComment,      t.comment);

        // Classique
        lblClassicalSummary.setText(com.opentagger.model.ClassicalDisplay.summarize(t));
        set(tfComposer,          t.composer);
        set(tfComposerSort,      t.composerSort);
        set(tfConductor,         t.conductor);
        set(tfOrchestra,         t.orchestra);
        set(tfEnsemble,          t.ensemble);
        set(tfChoir,             t.choir);
        set(tfWork,              t.work);
        set(tfWorkMbid,          t.workMbid);
        set(tfMovement,          t.movement);
        set(tfMovementNo,        t.movementNo);
        set(tfMovementTotal,     t.movementTotal);
        set(tfPart,              t.part);
        set(tfPeriod,            t.period);
        set(tfOpus,              t.opus);
        set(tfClassicalCatalog,  t.classicalCatalog);
        set(tfClassicalNickname, t.classicalNickname);
        set(tfSection,           t.section);
        set(tfOverallWork,       t.overallWork);
        set(tfGrouping,          t.grouping);
        chkClassical.setSelected("1".equals(t.isClassical));

        // Contributeurs
        set(tfLyricist,       t.lyricist);
        set(tfProducer,       t.producer);
        set(tfArranger,       t.arranger);
        set(tfEngineer,       t.engineer);
        set(tfMixer,          t.mixer);
        set(tfDjMixer,        t.djMixer);
        set(tfPerformers,     t.performers);
        set(tfRemixer,        t.remixer);
        set(tfTitleSort,      t.titleSort);
        set(tfArtistSort,     t.artistSort);
        set(tfAlbumSort,      t.albumSort);
        set(tfAlbumArtistSort, t.albumArtistSort);
        set(tfConductorSort,  t.conductorSort);
        set(tfOrchestraSort,  t.orchestraSort);

        // Audio / Mood
        set(tfBpm,       t.bpm);
        set(tfKey,       t.initialKey);
        set(tfLanguage,  t.language);
        set(tfRating,    t.rating);
        set(tfIsrc,      t.isrc);
        set(tfAmazonId,  t.amazonId);
        set(tfTags,      t.tags);
        chkHD          .setSelected("1".equals(t.isHD));
        chkLive        .setSelected("1".equals(t.isLive));
        chkCompilation .setSelected("1".equals(t.isCompilation));
        chkGreatestHits.setSelected("1".equals(t.isGreatestHits));
        chkSoundtrack  .setSelected("1".equals(t.isSoundtrack));
        chkInstrumental.setSelected("1".equals(t.isInstrumental));
        set(tfMood,           t.mood);
        set(tfMoodAggressive, t.moodAggressive);
        set(tfMoodAcoustic,   t.moodAcoustic);
        set(tfMoodElectronic, t.moodElectronic);
        set(tfMoodHappy,      t.moodHappy);
        set(tfMoodSad,        t.moodSad);
        set(tfMoodRelaxed,    t.moodRelaxed);
        set(tfMoodDance,      t.moodDanceability);
        set(tfMoodParty,      t.moodParty);

        // Paroles
        taLyrics.setText(t.lyrics);
        taLyrics.setCaretPosition(0);
        set(tfLyricsUrl, t.lyricsUrl);

        // URLs & IDs
        set(tfArtistOfficialUrl,   t.artistOfficialUrl);
        set(tfArtistWikipediaUrl,  t.artistWikipediaUrl);
        set(tfArtistDiscogsUrl,    t.artistDiscogsUrl);
        set(tfArtistRealName,      t.artistRealName);
        taArtistBio.setText(t.artistBio);
        taArtistBio.setCaretPosition(0);
        set(tfReleaseOfficialUrl,  t.releaseOfficialUrl);
        set(tfReleaseWikipediaUrl, t.releaseWikipediaUrl);
        set(tfReleaseDiscogsUrl,   t.releaseDiscogsUrl);
        set(tfRecordingMbid,       t.recordingMbid);
        set(tfReleaseMbid,         t.releaseMbid);
        set(tfReleaseGroupMbid,    t.releaseGroupMbid);
        set(tfArtistMbid,          t.artistMbid);
        set(tfAlbumArtistMbid,     t.albumArtistMbid);
        set(tfAcoustidId,          t.acoustidId);
        set(tfTaggedDate,          t.taggedDate);
        set(tfDiscogsId,           t.discogsId);
        set(tfAppleMusicId,        t.appleMusicId);
        set(tfRoonAlbumTag,        t.roonAlbumTag);
        set(tfRoonTrackTag,        t.roonTrackTag);
        set(tfLabel,               t.label);
        set(tfCatalogNo,           t.catalogNo);
        set(tfBarcode,             t.barcode);
        set(tfReleaseStatus,       t.releaseStatus);
        set(tfMedia,               t.media);
        set(tfReleaseType,         t.releaseType);
        set(tfOriginalYear,        t.originalYear);
        set(tfDate,                t.date);
        for (var en : extraTf.entrySet()) set(en.getValue(), com.opentagger.TagFieldRegistry.get(t, en.getKey()));
        set(tfOriginalDate,        t.originalDate);
        set(tfCountry,             t.country);
        set(tfScript,              t.script);
    }

    /**
     * Mode multi-sélection : affiche les valeurs communes, laisse vide les champs hétérogènes.
     * En mode multi, collect() n'écrase QUE les champs non vides du formulaire.
     */
    public void populateMulti(List<TagInfo> tags) {
        multiMode = true;
        indetermCbs.clear();
        clearHighlights();
        // Général
        setM(tfTitle,       tags, t -> t.title);
        setM(tfArtist,      tags, t -> t.artist);
        setM(tfAlbumArtist, tags, t -> t.albumArtist);
        setM(tfAlbum,       tags, t -> t.album);
        setM(tfYear,        tags, t -> t.year);
        setM(tfGenre,       tags, t -> t.genre);
        setM(tfTrack,       tags, t -> t.track);
        setM(tfTrackTotal,  tags, t -> t.trackTotal);
        setM(tfDiscNo,      tags, t -> t.discNo);
        setM(tfDiscTotal,   tags, t -> t.discTotal);
        setM(tfComment,     tags, t -> t.comment);
        // Classique
        setMLabel(lblClassicalSummary, tags, com.opentagger.model.ClassicalDisplay::summarize);
        setM(tfComposer,          tags, t -> t.composer);
        setM(tfComposerSort,      tags, t -> t.composerSort);
        setM(tfConductor,         tags, t -> t.conductor);
        setM(tfOrchestra,         tags, t -> t.orchestra);
        setM(tfEnsemble,          tags, t -> t.ensemble);
        setM(tfChoir,             tags, t -> t.choir);
        setM(tfWork,              tags, t -> t.work);
        setM(tfWorkMbid,          tags, t -> t.workMbid);
        setM(tfMovement,          tags, t -> t.movement);
        setM(tfMovementNo,        tags, t -> t.movementNo);
        setM(tfMovementTotal,     tags, t -> t.movementTotal);
        setM(tfPart,              tags, t -> t.part);
        setM(tfPeriod,            tags, t -> t.period);
        setM(tfOpus,              tags, t -> t.opus);
        setM(tfClassicalCatalog,  tags, t -> t.classicalCatalog);
        setM(tfClassicalNickname, tags, t -> t.classicalNickname);
        setM(tfSection,           tags, t -> t.section);
        setM(tfOverallWork,       tags, t -> t.overallWork);
        setM(tfGrouping,          tags, t -> t.grouping);
        setMCb(chkClassical, tags, t -> "1".equals(t.isClassical));
        // Contributeurs
        setM(tfLyricist,       tags, t -> t.lyricist);
        setM(tfProducer,       tags, t -> t.producer);
        setM(tfArranger,       tags, t -> t.arranger);
        setM(tfEngineer,       tags, t -> t.engineer);
        setM(tfMixer,          tags, t -> t.mixer);
        setM(tfDjMixer,        tags, t -> t.djMixer);
        setM(tfPerformers,     tags, t -> t.performers);
        setM(tfRemixer,        tags, t -> t.remixer);
        setM(tfTitleSort,      tags, t -> t.titleSort);
        setM(tfArtistSort,     tags, t -> t.artistSort);
        setM(tfAlbumSort,      tags, t -> t.albumSort);
        setM(tfAlbumArtistSort, tags, t -> t.albumArtistSort);
        setM(tfConductorSort,  tags, t -> t.conductorSort);
        setM(tfOrchestraSort,  tags, t -> t.orchestraSort);
        // Audio
        setM(tfBpm,      tags, t -> t.bpm);
        setM(tfKey,      tags, t -> t.initialKey);
        setM(tfLanguage, tags, t -> t.language);
        setM(tfRating,   tags, t -> t.rating);
        setM(tfIsrc,     tags, t -> t.isrc);
        setM(tfAmazonId, tags, t -> t.amazonId);
        setM(tfTags,     tags, t -> t.tags);
        setMCb(chkHD,           tags, t -> "1".equals(t.isHD));
        setMCb(chkLive,         tags, t -> "1".equals(t.isLive));
        setMCb(chkCompilation,  tags, t -> "1".equals(t.isCompilation));
        setMCb(chkGreatestHits, tags, t -> "1".equals(t.isGreatestHits));
        setMCb(chkSoundtrack,   tags, t -> "1".equals(t.isSoundtrack));
        setMCb(chkInstrumental, tags, t -> "1".equals(t.isInstrumental));
        // Métadonnées release — contrairement aux URLs/IDs juste en dessous (laissées vides : trop
        // spécifiques à chaque piste pour qu'une "valeur commune" ait un sens), label/catalogue/
        // code-barres/statut/support/année d'origine/pays/script sont des attributs de la RELEASE,
        // donc typiquement identiques sur toute une sélection multiple (un album entier) — même
        // traitement que Album/Année/Genre juste au-dessus.
        setM(tfLabel,         tags, t -> t.label);
        setM(tfCatalogNo,     tags, t -> t.catalogNo);
        setM(tfBarcode,       tags, t -> t.barcode);
        setM(tfReleaseStatus, tags, t -> t.releaseStatus);
        setM(tfMedia,         tags, t -> t.media);
        setM(tfReleaseType,   tags, t -> t.releaseType);
        setM(tfOriginalYear,  tags, t -> t.originalYear);
        setM(tfDate,          tags, t -> t.date);
        for (var en : extraTf.entrySet()) {
            final String prop = en.getKey();
            setM(en.getValue(), tags, t -> com.opentagger.TagFieldRegistry.get(t, prop));
        }
        setM(tfOriginalDate,  tags, t -> t.originalDate);
        setM(tfCountry,       tags, t -> t.country);
        setM(tfScript,        tags, t -> t.script);
        // Paroles, IDs — laisser vide en mode multi
        taLyrics.setText("");
        set(tfLyricsUrl, "");
        taArtistBio.setText("");
        for (JTextField tf : new JTextField[]{
            tfArtistOfficialUrl, tfArtistWikipediaUrl, tfArtistDiscogsUrl, tfArtistRealName,
            tfReleaseOfficialUrl, tfReleaseWikipediaUrl, tfReleaseDiscogsUrl,
            tfRecordingMbid, tfReleaseMbid, tfReleaseGroupMbid, tfArtistMbid, tfAlbumArtistMbid,
            tfAcoustidId, tfDiscogsId, tfAppleMusicId, tfRoonAlbumTag, tfRoonTrackTag, tfTaggedDate}) {
            tf.setText("");
        }
    }

    // ── Helpers pour le mode multi ────────────────────────────────────────────

    private void setM(JTextField tf, List<TagInfo> tags, Function<TagInfo, String> getter) {
        Set<String> vals = new HashSet<>();
        for (TagInfo t : tags) vals.add(getter.apply(t));
        if (vals.size() == 1) {
            tf.setText(vals.iterator().next());
            tf.putClientProperty("JTextField.placeholderText", null);
        } else {
            tf.setText("");
            tf.putClientProperty("JTextField.placeholderText", I18n.t("— valeurs multiples —"));
        }
    }

    /** Même idiome que setM() ci-dessus mais pour un JLabel calculé (pas d'édition, pas de
     *  placeholder — juste le texte "— valeurs multiples —" en toutes lettres) : utilisé pour
     *  lblClassicalSummary, dérivé de PLUSIEURS champs à la fois plutôt qu'un simple getter. */
    private void setMLabel(JLabel lbl, List<TagInfo> tags, Function<TagInfo, String> getter) {
        Set<String> vals = new HashSet<>();
        for (TagInfo t : tags) vals.add(getter.apply(t));
        lbl.setText(vals.size() == 1 ? vals.iterator().next() : I18n.t("— valeurs multiples —"));
    }

    private void setMCb(JCheckBox cb, List<TagInfo> tags, Function<TagInfo, Boolean> getter) {
        Set<Boolean> vals = new HashSet<>();
        for (TagInfo t : tags) vals.add(getter.apply(t));
        if (vals.size() == 1) {
            cb.setSelected(vals.iterator().next());
        } else {
            cb.setSelected(false);
            indetermCbs.add(cb);
        }
    }

    /** Lit les valeurs des champs et les écrit dans un TagInfo existant. */
    public void collect(TagInfo t) {
        if (multiMode) {
            // Mode lot : n'écraser QUE les champs non vides
            String v;
            if (!(v = g(tfTitle)).isBlank())        t.title        = v;
            if (!(v = g(tfArtist)).isBlank())       t.artist       = v;
            if (!(v = g(tfAlbumArtist)).isBlank())  t.albumArtist  = v;
            if (!(v = g(tfAlbum)).isBlank())        t.album        = v;
            if (!(v = g(tfYear)).isBlank())         t.year         = v;
            if (!(v = g(tfGenre)).isBlank())        t.genre        = v;
            if (!(v = g(tfTrack)).isBlank())        t.track        = v;
            if (!(v = g(tfTrackTotal)).isBlank())   t.trackTotal   = v;
            if (!(v = g(tfDiscNo)).isBlank())       t.discNo       = v;
            if (!(v = g(tfDiscTotal)).isBlank())    t.discTotal    = v;
            if (!(v = g(tfComment)).isBlank())      t.comment      = v;
            if (!(v = g(tfLabel)).isBlank())        t.label        = v;
            if (!(v = g(tfCatalogNo)).isBlank())    t.catalogNo    = v;
            if (!(v = g(tfBarcode)).isBlank())      t.barcode      = v;
            if (!(v = g(tfReleaseStatus)).isBlank()) t.releaseStatus = v;
            if (!(v = g(tfMedia)).isBlank())        t.media        = v;
            if (!(v = g(tfReleaseType)).isBlank())  t.releaseType  = v;
            if (!(v = g(tfOriginalYear)).isBlank()) t.originalYear = v;
            if (!(v = g(tfDate)).isBlank())         t.date         = v;
            for (var en : extraTf.entrySet())
                if (!(v = g(en.getValue())).isBlank()) com.opentagger.TagFieldRegistry.put(t, en.getKey(), v);
            if (!(v = g(tfOriginalDate)).isBlank()) t.originalDate = v;
            if (!(v = g(tfCountry)).isBlank())      t.country      = v;
            if (!(v = g(tfScript)).isBlank())       t.script       = v;
            if (!(v = g(tfComposer)).isBlank())     t.composer     = v;
            if (!(v = g(tfConductor)).isBlank())    t.conductor    = v;
            if (!(v = g(tfOrchestra)).isBlank())    t.orchestra    = v;
            if (!(v = g(tfEnsemble)).isBlank())     t.ensemble     = v;
            if (!(v = g(tfChoir)).isBlank())        t.choir        = v;
            if (!(v = g(tfWork)).isBlank())         t.work         = v;
            // Champs classiques manquants ici jusqu'à ce correctif : affichés et éditables en
            // mode lot (populateMulti) mais jamais relus — une valeur tapée puis "Appliquer"
            // en sélection multiple n'était silencieusement jamais écrite sur aucun fichier.
            if (!(v = g(tfMovement)).isBlank())         t.movement         = v;
            if (!(v = g(tfMovementNo)).isBlank())       t.movementNo       = v;
            if (!(v = g(tfMovementTotal)).isBlank())    t.movementTotal    = v;
            if (!(v = g(tfPart)).isBlank())              t.part             = v;
            if (!(v = g(tfPeriod)).isBlank())       t.period       = v;
            if (!(v = g(tfOpus)).isBlank())         t.opus         = v;
            if (!(v = g(tfClassicalCatalog)).isBlank())  t.classicalCatalog  = v;
            if (!(v = g(tfClassicalNickname)).isBlank()) t.classicalNickname = v;
            if (!(v = g(tfSection)).isBlank())           t.section           = v;
            if (!(v = g(tfOverallWork)).isBlank())       t.overallWork       = v;
            if (!(v = g(tfGrouping)).isBlank())     t.grouping     = v;
            if (!(v = g(tfLyricist)).isBlank())     t.lyricist     = v;
            if (!(v = g(tfProducer)).isBlank())     t.producer     = v;
            if (!(v = g(tfArranger)).isBlank())     t.arranger     = v;
            if (!(v = g(tfBpm)).isBlank())              t.bpm              = v;
            if (!(v = g(tfKey)).isBlank())              t.initialKey       = v;
            if (!(v = g(tfLanguage)).isBlank())         t.language         = v;
            if (!(v = g(tfRating)).isBlank())           t.rating           = v;
            if (!(v = g(tfIsrc)).isBlank())             t.isrc             = v;
            if (!(v = g(tfTags)).isBlank())             t.tags             = v;
            if (!(v = g(tfComposerSort)).isBlank())     t.composerSort     = v;
            if (!(v = g(tfConductorSort)).isBlank())    t.conductorSort    = v;
            if (!(v = g(tfOrchestraSort)).isBlank())    t.orchestraSort    = v;
            if (!(v = g(tfEngineer)).isBlank())         t.engineer         = v;
            if (!(v = g(tfMixer)).isBlank())            t.mixer            = v;
            if (!(v = g(tfDjMixer)).isBlank())          t.djMixer          = v;
            if (!(v = g(tfPerformers)).isBlank())       t.performers       = v;
            if (!(v = g(tfRemixer)).isBlank())          t.remixer          = v;
            if (!(v = g(tfTitleSort)).isBlank())        t.titleSort        = v;
            if (!(v = g(tfArtistSort)).isBlank())       t.artistSort       = v;
            if (!(v = g(tfAlbumSort)).isBlank())        t.albumSort        = v;
            if (!(v = g(tfAlbumArtistSort)).isBlank())  t.albumArtistSort  = v;
            if (!(v = g(tfAmazonId)).isBlank())         t.amazonId         = v;
            if (!(v = g(tfLyricsUrl)).isBlank())        t.lyricsUrl        = v;
            // Paroles et URLs/IDs externes : populateMulti() les vide volontairement en mode multi
            // ("Paroles, IDs — laisser vide en mode multi") mais aucun champ n'est jamais désactivé
            // (setEnabled) — ils restent pleinement éditables. Manquaient ici jusqu'à ce correctif :
            // un utilisateur qui tapait des paroles ou collait un tag Roon sur une sélection
            // multiple, puis cliquait "Appliquer", voyait sa saisie silencieusement jamais écrite
            // sur aucun des fichiers sélectionnés (même bug que les champs classiques ci-dessus,
            // recyclé sur un autre groupe de champs).
            if (!(v = taLyrics.getText()).isBlank())          t.lyrics               = v;
            if (!(v = g(tfArtistOfficialUrl)).isBlank())      t.artistOfficialUrl    = v;
            if (!(v = g(tfArtistWikipediaUrl)).isBlank())     t.artistWikipediaUrl   = v;
            if (!(v = g(tfArtistDiscogsUrl)).isBlank())       t.artistDiscogsUrl     = v;
            if (!(v = g(tfArtistRealName)).isBlank())         t.artistRealName       = v;
            if (!(v = taArtistBio.getText()).isBlank())       t.artistBio            = v;
            if (!(v = g(tfReleaseOfficialUrl)).isBlank())     t.releaseOfficialUrl   = v;
            if (!(v = g(tfReleaseWikipediaUrl)).isBlank())    t.releaseWikipediaUrl  = v;
            if (!(v = g(tfReleaseDiscogsUrl)).isBlank())      t.releaseDiscogsUrl    = v;
            if (!(v = g(tfDiscogsId)).isBlank())              t.discogsId            = v;
            if (!(v = g(tfAppleMusicId)).isBlank())           t.appleMusicId         = v;
            if (!(v = g(tfRoonAlbumTag)).isBlank())           t.roonAlbumTag         = v;
            if (!(v = g(tfRoonTrackTag)).isBlank())           t.roonTrackTag         = v;
            // MBIDs/AcoustID restent volontairement non collectés, comme en mode fichier unique
            // (lecture seule).
            // Checkboxes : ne toucher que celles à valeur homogène
            if (!indetermCbs.contains(chkClassical))
                t.isClassical    = chkClassical.isSelected()    ? "1" : "0";
            if (!indetermCbs.contains(chkHD))
                t.isHD           = chkHD.isSelected()           ? "1" : "0";
            if (!indetermCbs.contains(chkLive))
                t.isLive         = chkLive.isSelected()         ? "1" : "0";
            if (!indetermCbs.contains(chkCompilation))
                t.isCompilation  = chkCompilation.isSelected()  ? "1" : "0";
            if (!indetermCbs.contains(chkGreatestHits))
                t.isGreatestHits = chkGreatestHits.isSelected() ? "1" : "0";
            if (!indetermCbs.contains(chkSoundtrack))
                t.isSoundtrack   = chkSoundtrack.isSelected()   ? "1" : "0";
            if (!indetermCbs.contains(chkInstrumental))
                t.isInstrumental = chkInstrumental.isSelected() ? "1" : "0";
            return;
        }
        // ── Mode fichier unique (comportement normal) ─────────────────────
        t.title        = g(tfTitle);
        t.artist       = g(tfArtist);
        t.albumArtist  = g(tfAlbumArtist);
        t.album        = g(tfAlbum);
        t.year         = g(tfYear);
        t.genre        = g(tfGenre);
        t.track        = g(tfTrack);
        t.trackTotal   = g(tfTrackTotal);
        t.discNo       = g(tfDiscNo);
        t.discTotal    = g(tfDiscTotal);
        t.comment      = g(tfComment);

        t.label          = g(tfLabel);
        t.catalogNo      = g(tfCatalogNo);
        t.barcode        = g(tfBarcode);
        t.releaseStatus  = g(tfReleaseStatus);
        t.media          = g(tfMedia);
        t.releaseType    = g(tfReleaseType);
        t.originalYear   = g(tfOriginalYear);
        t.date           = g(tfDate);
        for (var en : extraTf.entrySet()) com.opentagger.TagFieldRegistry.put(t, en.getKey(), g(en.getValue()));
        t.originalDate   = g(tfOriginalDate);
        t.country        = g(tfCountry);
        t.script         = g(tfScript);

        t.composer         = g(tfComposer);
        t.composerSort     = g(tfComposerSort);
        t.conductor        = g(tfConductor);
        t.orchestra        = g(tfOrchestra);
        t.ensemble         = g(tfEnsemble);
        t.choir            = g(tfChoir);
        t.work             = g(tfWork);
        t.movement         = g(tfMovement);
        t.movementNo       = g(tfMovementNo);
        t.movementTotal    = g(tfMovementTotal);
        t.part             = g(tfPart);
        t.period           = g(tfPeriod);
        t.opus             = g(tfOpus);
        t.classicalCatalog = g(tfClassicalCatalog);
        t.classicalNickname = g(tfClassicalNickname);
        t.section          = g(tfSection);
        t.overallWork      = g(tfOverallWork);
        t.grouping         = g(tfGrouping);
        t.isClassical      = chkClassical.isSelected() ? "1" : "0";

        t.lyricist         = g(tfLyricist);
        t.producer         = g(tfProducer);
        t.arranger         = g(tfArranger);
        t.engineer         = g(tfEngineer);
        t.mixer            = g(tfMixer);
        t.djMixer          = g(tfDjMixer);
        t.performers       = g(tfPerformers);
        t.remixer          = g(tfRemixer);
        t.titleSort        = g(tfTitleSort);
        t.artistSort       = g(tfArtistSort);
        t.albumSort        = g(tfAlbumSort);
        t.albumArtistSort  = g(tfAlbumArtistSort);
        t.conductorSort    = g(tfConductorSort);
        t.orchestraSort    = g(tfOrchestraSort);

        t.bpm           = g(tfBpm);
        t.initialKey    = g(tfKey);
        t.language      = g(tfLanguage);
        t.rating        = g(tfRating);
        t.isrc          = g(tfIsrc);
        t.amazonId      = g(tfAmazonId);
        t.tags          = g(tfTags);
        t.isHD          = chkHD.isSelected()          ? "1" : "0";
        t.isLive        = chkLive.isSelected()         ? "1" : "0";
        t.isCompilation = chkCompilation.isSelected()  ? "1" : "0";
        t.isGreatestHits = chkGreatestHits.isSelected() ? "1" : "0";
        t.isSoundtrack  = chkSoundtrack.isSelected()   ? "1" : "0";
        t.isInstrumental = chkInstrumental.isSelected() ? "1" : "0";

        t.lyrics    = taLyrics.getText();
        t.lyricsUrl = g(tfLyricsUrl);

        t.artistOfficialUrl   = g(tfArtistOfficialUrl);
        t.artistWikipediaUrl  = g(tfArtistWikipediaUrl);
        t.artistDiscogsUrl    = g(tfArtistDiscogsUrl);
        t.artistRealName      = g(tfArtistRealName);
        t.artistBio           = taArtistBio.getText();
        t.releaseOfficialUrl  = g(tfReleaseOfficialUrl);
        t.releaseWikipediaUrl = g(tfReleaseWikipediaUrl);
        t.releaseDiscogsUrl   = g(tfReleaseDiscogsUrl);
        t.discogsId           = g(tfDiscogsId);
        t.appleMusicId        = g(tfAppleMusicId);
        t.roonAlbumTag        = g(tfRoonAlbumTag);
        t.roonTrackTag        = g(tfRoonTrackTag);
        // MB IDs et AcoustID : lecture seule, non modifiés
    }

    public void clear() {
        clearHighlights();
        // Le placeholder « — valeurs multiples — » d'une sélection multiple précédente restait affiché dans TOUS les champs
        // une fois la sélection vidée (capture du 2026-10-15 : « Sélectionnez un fichier… » au-dessus de onze champs
        // « valeurs multiples »).
        for (JTextField tf : allTextFields()) { tf.setText(""); tf.putClientProperty("JTextField.placeholderText", null); }
        taLyrics.setText("");
        taArtistBio.setText("");
        for (JCheckBox cb : new JCheckBox[]{
            chkClassical, chkHD, chkLive, chkCompilation,
            chkGreatestHits, chkSoundtrack, chkInstrumental}) {
            cb.setSelected(false);
        }
    }

    // ── Construction des onglets ─────────────────────────────────────────────

    private JScrollPane buildGeneralTab() {
        Map<String, JComponent> fields = new LinkedHashMap<>();
        fields.put(I18n.t("Titre :"),          tfTitle);
        fields.put(I18n.t("Artiste :"),        tfArtist);
        fields.put(I18n.t("Artiste album :"),  tfAlbumArtist);
        fields.put(I18n.t("Album :"),          tfAlbum);
        fields.put(I18n.t("Année :"),          tfYear);
        fields.put(I18n.t("Genre :"),          tfGenre);
        // « 3 / 12 » sur une ligne plutôt que Piste + Total pistes sur deux (idem pour les disques).
        fields.put(I18n.t("Piste :"),          pair(tfTrack, tfTrackTotal));
        fields.put(I18n.t("Disque :"),         pair(tfDiscNo, tfDiscTotal));
        fields.put(I18n.t("Commentaire :"),    tfComment);
        return scroll(formPanel(fields));
    }

    /** Deux champs côte à côte séparés par « / » (numéro / total). */
    private static JPanel pair(JTextField a, JTextField b) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setOpaque(false);
        GridBagConstraints c = new GridBagConstraints();
        c.fill = GridBagConstraints.HORIZONTAL;
        c.weightx = 1;
        p.add(a, c);
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        JLabel slash = new JLabel("/");
        slash.setBorder(new EmptyBorder(0, 8, 0, 8));
        p.add(slash, c);
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        p.add(b, c);
        a.setColumns(4);
        b.setColumns(4);
        return p;
    }

    /** Onglet « Détails » : parution et identifiants, contributeurs, audio, classique — une fiche, un intertitre par
     *  partie (anciennement quatre onglets). */
    private JScrollPane buildDetailsTab() {
        List<Map.Entry<String, JComponent>> rows = new java.util.ArrayList<>();
        rows.addAll(idsFields().entrySet());
        rows.add(Map.entry(I18n.t("─── Contributeurs ───"), sep()));
        rows.addAll(contribFields().entrySet());
        rows.add(Map.entry(I18n.t("─── Audio ───"), sep()));
        rows.addAll(audioFields().entrySet());
        rows.add(Map.entry(I18n.t("─── Classique ───"), sep()));
        rows.addAll(classicalFields().entrySet());
        return scroll(formPanel(rows));
    }

    private Map<String, JComponent> classicalFields() {
        Map<String, JComponent> fields = new LinkedHashMap<>();
        lblClassicalSummary.putClientProperty("FlatLaf.style", "font: bold 12 $defaultFont");
        fields.put(I18n.t("Aperçu :"),             lblClassicalSummary);
        fields.put(I18n.t("Est classique :"),     chkClassical);
        fields.put(I18n.t("Compositeur :"),       tfComposer);
        fields.put(I18n.t("Tri compositeur :"),   tfComposerSort);
        fields.put(I18n.t("Chef d'orchestre :"),  tfConductor);
        fields.put(I18n.t("Orchestre :"),         tfOrchestra);
        fields.put(I18n.t("Ensemble :"),          tfEnsemble);
        fields.put(I18n.t("Chœur :"),             tfChoir);
        fields.put(I18n.t("Œuvre (Work) :"),      tfWork);
        fields.put(I18n.t("MB Work ID :"),        tfWorkMbid);
        fields.put(I18n.t("Mouvement :"),         tfMovement);
        fields.put(I18n.t("Nº mouvement :"),      tfMovementNo);
        fields.put(I18n.t("Total mouvements :"),  tfMovementTotal);
        fields.put(I18n.t("Partie :"),            tfPart);
        fields.put(I18n.t("Période :"),           tfPeriod);
        fields.put(I18n.t("Opus :"),              tfOpus);
        fields.put(I18n.t("Catalogue :"),         tfClassicalCatalog);
        fields.put(I18n.t("Surnom :"),            tfClassicalNickname);
        fields.put(I18n.t("Section (opéra) :"),   tfSection);
        fields.put(I18n.t("Œuvre globale :"),     tfOverallWork);
        fields.put(I18n.t("Grouping (iTunes) :"), tfGrouping);
        return fields;
    }

    private Map<String, JComponent> contribFields() {
        Map<String, JComponent> fields = new LinkedHashMap<>();
        fields.put(I18n.t("Parolier :"),           tfLyricist);
        fields.put(I18n.t("Producteur :"),         tfProducer);
        fields.put(I18n.t("Arrangeur :"),          tfArranger);
        fields.put(I18n.t("Ingénieur son :"),      tfEngineer);
        fields.put(I18n.t("Mixage :"),             tfMixer);
        fields.put(I18n.t("DJ Mixer :"),           tfDjMixer);
        fields.put(I18n.t("Interprètes (solistes) :"), tfPerformers);
        fields.put(I18n.t("Remixeur :"),               tfRemixer);
        fields.put(I18n.t("─── Tris ───"),         sep());
        fields.put(I18n.t("Tri titre :"),          tfTitleSort);
        fields.put(I18n.t("Tri artiste :"),        tfArtistSort);
        fields.put(I18n.t("Tri album :"),          tfAlbumSort);
        fields.put(I18n.t("Tri artiste album :"),  tfAlbumArtistSort);
        fields.put(I18n.t("Tri chef :"),           tfConductorSort);
        fields.put(I18n.t("Tri orchestre :"),      tfOrchestraSort);
        return fields;
    }

    private Map<String, JComponent> audioFields() {
        Map<String, JComponent> fields = new LinkedHashMap<>();
        fields.put(I18n.t("BPM :"),               tfBpm);
        fields.put(I18n.t("Tonalité :"),           tfKey);
        fields.put(I18n.t("Langue :"),             tfLanguage);
        fields.put(I18n.t("Note (Rating) :"),      tfRating);
        fields.put(I18n.t("ISRC :"),               tfIsrc);
        fields.put(I18n.t("Amazon ID :"),          tfAmazonId);
        fields.put(I18n.t("Mots-clés :"),          tfTags);
        fields.put(I18n.t("─── Caractéristiques ───"), sep());
        fields.put("",                     chkHD);
        fields.put(" ",                    chkLive);
        fields.put("  ",                   chkCompilation);
        fields.put("   ",                  chkGreatestHits);
        fields.put("    ",                 chkSoundtrack);
        fields.put("     ",                chkInstrumental);
        fields.put(I18n.t("─── Mood (Essentia) ───"), sep());
        fields.put(I18n.t("Mood général :"),       tfMood);
        fields.put(I18n.t("Agressif :"),           tfMoodAggressive);
        fields.put(I18n.t("Acoustique :"),         tfMoodAcoustic);
        fields.put(I18n.t("Électronique :"),       tfMoodElectronic);
        fields.put(I18n.t("Joyeux :"),             tfMoodHappy);
        fields.put(I18n.t("Triste :"),             tfMoodSad);
        fields.put(I18n.t("Relaxant :"),           tfMoodRelaxed);
        fields.put(I18n.t("Dansant :"),            tfMoodDance);
        fields.put(I18n.t("Festif :"),             tfMoodParty);
        return fields;
    }

    // ── Pochette ─────────────────────────────────────────────────────────────

    public void setOnCoverClick(Runnable r) { onCoverClick = r; }

    public void setCoverIcon(java.awt.image.BufferedImage img) {
        if (img == null) { clearCover(); return; }
        int w = img.getWidth(), h = img.getHeight();
        int max = 280;
        double ratio = Math.min((double) max / w, (double) max / h);
        int sw = (int)(w * ratio), sh = (int)(h * ratio);
        java.awt.Image scaled = img.getScaledInstance(sw, sh, java.awt.Image.SCALE_SMOOTH);
        lblCoverTab.setIcon(new ImageIcon(scaled));
        lblCoverTab.setText("");
        lblCoverInfo.setText(I18n.t("%d × %d px", w, h));
    }

    public void clearCover() {
        lblCoverTab.setIcon(null);
        lblCoverTab.setText(I18n.t("Aucune pochette"));
        lblCoverInfo.setText(" ");
    }

    private JPanel buildPochetteTab() {
        lblCoverTab.putClientProperty("FlatLaf.style", "foreground: $Label.disabledForeground");
        lblCoverInfo.putClientProperty("FlatLaf.style", "foreground: $Label.disabledForeground; font: 10 $defaultFont");
        lblCoverTab.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        lblCoverTab.setToolTipText(I18n.t("Double-clic pour gérer la pochette"));
        lblCoverTab.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2 && onCoverClick != null) onCoverClick.run();
            }
        });

        // GridBagLayout à une seule cellule (weightx/weighty=1, anchor CENTER par défaut) plutôt
        // que BoxLayout + vertical glue avant/après : ce dernier centre correctement seulement si
        // LUI-MÊME reçoit sa hauteur réelle disponible, ce qui n'est pas garanti une fois imbriqué
        // dans le JTabbedPane (qui se dimensionne sur l'onglet le plus haut, ex. Classique/Audio-
        // Mood) + le JScrollPane du panneau de détail — repéré à l'écran : la pochette apparaissait
        // décalée vers le bas plutôt que centrée, l'espace en trop n'étant pas réparti également
        // entre les deux glues. Un GridBagLayout à une cellule centre de façon fiable quel que soit
        // l'espace alloué, sans dépendre de ce partage de "slack" entre composants.
        JPanel coverGroup = new JPanel();
        coverGroup.setLayout(new BoxLayout(coverGroup, BoxLayout.Y_AXIS));
        lblCoverTab.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        lblCoverInfo.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        coverGroup.add(lblCoverTab);
        coverGroup.add(Box.createVerticalStrut(8));
        coverGroup.add(lblCoverInfo);

        JPanel center = new JPanel(new GridBagLayout());
        center.setBorder(new EmptyBorder(20, 20, 10, 20));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 1; gbc.weighty = 1;
        center.add(coverGroup, gbc);

        JButton btnChange = new JButton(I18n.t("Changer la pochette…"));
        btnChange.addActionListener(e -> { if (onCoverClick != null) onCoverClick.run(); });
        JPanel btnRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.CENTER));
        btnRow.add(btnChange);

        JPanel p = new JPanel(new java.awt.BorderLayout());
        p.add(center, java.awt.BorderLayout.CENTER);
        p.add(btnRow,  java.awt.BorderLayout.SOUTH);
        return p;
    }

    private JPanel buildLyricsTab() {
        JPanel p = new JPanel(new BorderLayout(0, 6));
        p.setBorder(new EmptyBorder(10, 14, 10, 14));

        JPanel urlRow = new JPanel(new BorderLayout(8, 0));
        urlRow.add(new JLabel(I18n.t("URL paroles :")), BorderLayout.WEST);
        urlRow.add(tfLyricsUrl, BorderLayout.CENTER);

        taLyrics.setLineWrap(true);
        taLyrics.setWrapStyleWord(true);
        taLyrics.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

        p.add(urlRow,                  BorderLayout.NORTH);
        p.add(new JScrollPane(taLyrics), BorderLayout.CENTER);
        // Retourner directement le panneau — la textarea a déjà son propre JScrollPane.
        // L'ancien wrapper JScrollPane(p, NEVER, NEVER) était inutile et pouvait rogner
        // le champ URL si la fenêtre était trop petite.
        return p;
    }

    private Map<String, JComponent> idsFields() {
        Map<String, JComponent> fields = new LinkedHashMap<>();
        fields.put(I18n.t("─── Parution ───"), sep());
        fields.put(I18n.t("Label discographique :"),   tfLabel);
        fields.put(I18n.t("N° de catalogue :"),         tfCatalogNo);
        fields.put(I18n.t("Code-barres :"),             tfBarcode);
        fields.put(I18n.t("Statut de la parution :"),   tfReleaseStatus);
        fields.put(I18n.t("Support :"),                 tfMedia);
        fields.put(I18n.t("Type de parution :"),        tfReleaseType);
        fields.put(I18n.t("Année d'origine :"),         tfOriginalYear);
        fields.put(I18n.t("Date de parution :"),        tfDate);
        for (com.opentagger.TagFieldRegistry.Entry e : com.opentagger.TagFieldRegistry.ALL)
            if (extraTf.containsKey(e.prop()) && e.writeHere() && e.label() != null)
                fields.put(I18n.t(e.label()), extraTf.get(e.prop()));
        fields.put(I18n.t("Date d'origine :"),          tfOriginalDate);
        fields.put(I18n.t("Pays :"),                    tfCountry);
        fields.put(I18n.t("Script :"),                  tfScript);
        fields.put(I18n.t("─── URLs artiste ───"),    sep());
        fields.put(I18n.t("Site officiel :"),          tfArtistOfficialUrl);
        fields.put(I18n.t("Wikipedia artiste :"),      tfArtistWikipediaUrl);
        fields.put(I18n.t("Discogs artiste :"),        tfArtistDiscogsUrl);
        fields.put(I18n.t("Vrai nom :"),               tfArtistRealName);
        fields.put(I18n.t("Biographie :"),             bioArea());
        fields.put(I18n.t("─── URLs release ───"),     sep());
        fields.put(I18n.t("Site officiel release :"),  tfReleaseOfficialUrl);
        fields.put(I18n.t("Wikipedia release :"),      tfReleaseWikipediaUrl);
        fields.put(I18n.t("Discogs release :"),        tfReleaseDiscogsUrl);
        fields.put(I18n.t("─── IDs MusicBrainz ───"),  sep());
        fields.put(I18n.t("Recording MBID :"),         tfRecordingMbid);
        fields.put(I18n.t("Release MBID :"),           tfReleaseMbid);
        fields.put(I18n.t("Release Group MBID :"),     tfReleaseGroupMbid);
        fields.put(I18n.t("Artist MBID :"),            tfArtistMbid);
        fields.put(I18n.t("Release Artist MBID :"),    tfAlbumArtistMbid);
        fields.put(I18n.t("─── Autres IDs ───"),       sep());
        fields.put(I18n.t("AcoustID :"),               tfAcoustidId);
        fields.put(I18n.t("Discogs ID :"),             tfDiscogsId);
        fields.put(I18n.t("Apple Music ID :"),         tfAppleMusicId);
        fields.put(I18n.t("Roon Album Tag :"),         tfRoonAlbumTag);
        fields.put(I18n.t("Roon Track Tag :"),         tfRoonTrackTag);
        fields.put(I18n.t("─── OpenTagger ───"),       sep());
        fields.put(I18n.t("Tagué par OpenTagger le :"), tfTaggedDate);
        return fields;
    }

    // ── Footer avec bouton Appliquer ─────────────────────────────────────────

    public JPanel buildFooter() {
        JButton btnApply = new JButton(I18n.t("Appliquer les modifications"));
        btnApply.addActionListener(e -> { if (onApply != null) onApply.run(); });
        JPanel p = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        p.setBorder(new MatteBorder(1, 0, 0, 0, UIManager.getColor("Separator.foreground")));
        p.add(btnApply);
        return p;
    }

    // ── Helpers UI ───────────────────────────────────────────────────────────

    private JTextField tf(int cols) {
        JTextField tf = new JTextField(cols);
        return tf;
    }

    /** Marqueur d'intertitre pour {@link #formPanel} (le libellé de la ligne devient l'intertitre). Marqué par une
     *  propriété et non plus reconnu à son type JLabel : l'aperçu classique, un vrai JLabel, était pris pour un
     *  intertitre et n'apparaissait jamais. */
    private JLabel sep() {
        JLabel l = new JLabel(" ");
        l.putClientProperty(SEP_KEY, Boolean.TRUE);
        return l;
    }

    private static final String SEP_KEY = "opentagger.sectionSeparator";

    /** taArtistBio dans son propre JScrollPane borné — formPanel() ne fait qu'un fill=HORIZONTAL
     *  sur ses composants (voir sa boucle), une JTextArea nue y prendrait sa hauteur préférée sans
     *  jamais pouvoir défiler si le texte dépasse ses 4 lignes visibles. */
    private JScrollPane bioArea() {
        taArtistBio.setLineWrap(true);
        taArtistBio.setWrapStyleWord(true);
        JScrollPane sp = new JScrollPane(taArtistBio,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setPreferredSize(new java.awt.Dimension(1, 70));
        return sp;
    }

    private JScrollPane scroll(JPanel p) {
        JScrollPane sp = new JScrollPane(p);
        sp.setBorder(null);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        return sp;
    }

    private JPanel formPanel(Map<String, JComponent> fields) {
        return formPanel(new java.util.ArrayList<>(fields.entrySet()));
    }

    private JPanel formPanel(List<Map.Entry<String, JComponent>> fields) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(new EmptyBorder(8, 14, 8, 14));
        int row = 0;
        for (Map.Entry<String, JComponent> e : fields) {
            String    label = e.getKey();
            JComponent comp = e.getValue();
            boolean   isSep = Boolean.TRUE.equals(comp.getClientProperty(SEP_KEY));

            GridBagConstraints lc = new GridBagConstraints();
            lc.gridx = 0; lc.gridy = row;
            lc.anchor = GridBagConstraints.WEST;
            lc.insets = new Insets(isSep ? (row == 0 ? 2 : 14) : 2, 4, isSep ? 4 : 2, 8);

            if (isSep) {
                // Séparateur visuel — s'étend sur 2 colonnes
                lc.gridwidth = 2;
                lc.fill = GridBagConstraints.HORIZONTAL;
                lc.weightx = 1.0;
                p.add(new SectionHeading(label.replace("─", "").trim()), lc);
            } else if (comp instanceof JCheckBox) {
                lc.gridwidth = 2;
                p.add(comp, lc);
            } else {
                p.add(new JLabel(label), lc);
                GridBagConstraints fc = new GridBagConstraints();
                fc.gridx = 1; fc.gridy = row;
                fc.fill = GridBagConstraints.HORIZONTAL;
                fc.weightx = 1.0;
                fc.insets = new Insets(2, 0, 2, 4);
                p.add(comp, fc);
            }
            row++;
        }
        // Remplisseur pour coller les champs en haut
        GridBagConstraints filler = new GridBagConstraints();
        filler.gridy = row; filler.weighty = 1.0; filler.fill = GridBagConstraints.VERTICAL;
        p.add(Box.createVerticalGlue(), filler);
        return p;
    }

    private void set(JTextField tf, String val) {
        tf.setText(val != null ? val : "");
        // Efface le placeholder "— valeurs multiples —" laissé par un setM() précédent (mode
        // multi-sélection) — sinon il reste accroché au composant et refait surface dès qu'un
        // fichier suivant, affiché seul, a ce même champ vide (vu en prod : "Disque"/"Total
        // disques" affichant "— valeurs multiples —" pour un fichier unique après un lot édité).
        tf.putClientProperty("JTextField.placeholderText", null);
    }
    private String g(JTextField tf) { return tf.getText().trim(); }

    // ── Preview couleur avant / après tagger ─────────────────────────────────
    // Vert foncé : champ vide qui a reçu une valeur (nouvelle donnée)
    // Ambre foncé : champ non vide dont la valeur a changé (donnée mise à jour)
    private static final Color HL_NEW     = new Color(28, 100, 52);
    private static final Color HL_CHANGED = new Color(115, 70, 10);

    /**
     * Compare les valeurs actuelles des champs avec {@code before} et colore
     * en vert les champs nouveaux, en ambre les champs remplacés.
     * Appelé par MainFrame après populate() sur une entrée TAGGED.
     */
    public void highlightChanges(TagInfo before) {
        if (before == null) { clearHighlights(); return; }
        // Général
        hl(tfTitle,       g(tfTitle),       before.title);
        hl(tfArtist,      g(tfArtist),      before.artist);
        hl(tfAlbumArtist, g(tfAlbumArtist), before.albumArtist);
        hl(tfAlbum,       g(tfAlbum),       before.album);
        hl(tfYear,        g(tfYear),        before.year);
        hl(tfGenre,       g(tfGenre),       before.genre);
        hl(tfTrack,       g(tfTrack),       before.track);
        hl(tfTrackTotal,  g(tfTrackTotal),  before.trackTotal);
        hl(tfDiscNo,      g(tfDiscNo),      before.discNo);
        hl(tfDiscTotal,   g(tfDiscTotal),   before.discTotal);
        hl(tfComment,     g(tfComment),     before.comment);
        // Métadonnées release
        hl(tfLabel,         g(tfLabel),         before.label);
        hl(tfCatalogNo,     g(tfCatalogNo),     before.catalogNo);
        hl(tfBarcode,       g(tfBarcode),       before.barcode);
        hl(tfReleaseStatus, g(tfReleaseStatus), before.releaseStatus);
        hl(tfMedia,         g(tfMedia),         before.media);
        hl(tfReleaseType,   g(tfReleaseType),   before.releaseType);
        hl(tfOriginalYear,  g(tfOriginalYear),  before.originalYear);
        hl(tfDate,          g(tfDate),          before.date);
        for (var en : extraTf.entrySet()) hl(en.getValue(), g(en.getValue()), com.opentagger.TagFieldRegistry.get(before, en.getKey()));
        hl(tfOriginalDate,  g(tfOriginalDate),  before.originalDate);
        hl(tfCountry,       g(tfCountry),       before.country);
        hl(tfScript,        g(tfScript),        before.script);
        // Classique
        hl(tfComposer,          g(tfComposer),          before.composer);
        hl(tfComposerSort,      g(tfComposerSort),      before.composerSort);
        hl(tfConductor,         g(tfConductor),         before.conductor);
        hl(tfOrchestra,         g(tfOrchestra),         before.orchestra);
        hl(tfEnsemble,          g(tfEnsemble),          before.ensemble);
        hl(tfChoir,             g(tfChoir),             before.choir);
        hl(tfWork,              g(tfWork),              before.work);
        hl(tfMovement,          g(tfMovement),          before.movement);
        hl(tfMovementNo,        g(tfMovementNo),        before.movementNo);
        hl(tfMovementTotal,     g(tfMovementTotal),     before.movementTotal);
        hl(tfPart,              g(tfPart),              before.part);
        hl(tfPeriod,            g(tfPeriod),            before.period);
        hl(tfOpus,              g(tfOpus),              before.opus);
        hl(tfClassicalCatalog,  g(tfClassicalCatalog),  before.classicalCatalog);
        hl(tfClassicalNickname, g(tfClassicalNickname), before.classicalNickname);
        hl(tfSection,           g(tfSection),           before.section);
        hl(tfOverallWork,       g(tfOverallWork),       before.overallWork);
        hl(tfGrouping,          g(tfGrouping),          before.grouping);
        hlBool(chkClassical,    chkClassical.isSelected(), "1".equals(before.isClassical));
        // Contributeurs
        hl(tfLyricist,        g(tfLyricist),        before.lyricist);
        hl(tfProducer,        g(tfProducer),        before.producer);
        hl(tfArranger,        g(tfArranger),        before.arranger);
        hl(tfEngineer,        g(tfEngineer),        before.engineer);
        hl(tfMixer,           g(tfMixer),           before.mixer);
        hl(tfDjMixer,         g(tfDjMixer),         before.djMixer);
        hl(tfPerformers,      g(tfPerformers),      before.performers);
        hl(tfRemixer,         g(tfRemixer),         before.remixer);
        hl(tfTitleSort,       g(tfTitleSort),       before.titleSort);
        hl(tfArtistSort,      g(tfArtistSort),      before.artistSort);
        hl(tfAlbumSort,       g(tfAlbumSort),       before.albumSort);
        hl(tfAlbumArtistSort, g(tfAlbumArtistSort), before.albumArtistSort);
        hl(tfConductorSort,   g(tfConductorSort),   before.conductorSort);
        hl(tfOrchestraSort,   g(tfOrchestraSort),   before.orchestraSort);
        // Audio
        hl(tfBpm,       g(tfBpm),      before.bpm);
        hl(tfKey,       g(tfKey),      before.initialKey);
        hl(tfLanguage,  g(tfLanguage), before.language);
        hl(tfRating,    g(tfRating),   before.rating);
        hl(tfIsrc,      g(tfIsrc),     before.isrc);
        hl(tfAmazonId,  g(tfAmazonId), before.amazonId);
        hl(tfTags,      g(tfTags),     before.tags);
        hlBool(chkHD,            chkHD.isSelected(),            "1".equals(before.isHD));
        hlBool(chkLive,          chkLive.isSelected(),          "1".equals(before.isLive));
        hlBool(chkCompilation,   chkCompilation.isSelected(),   "1".equals(before.isCompilation));
        hlBool(chkGreatestHits,  chkGreatestHits.isSelected(),  "1".equals(before.isGreatestHits));
        hlBool(chkSoundtrack,    chkSoundtrack.isSelected(),    "1".equals(before.isSoundtrack));
        hlBool(chkInstrumental,  chkInstrumental.isSelected(),  "1".equals(before.isInstrumental));
        // Mood (lecture seule — remplis par Essentia)
        hl(tfMood,           g(tfMood),           before.mood);
        hl(tfMoodAggressive, g(tfMoodAggressive), before.moodAggressive);
        hl(tfMoodAcoustic,   g(tfMoodAcoustic),   before.moodAcoustic);
        hl(tfMoodElectronic, g(tfMoodElectronic), before.moodElectronic);
        hl(tfMoodHappy,      g(tfMoodHappy),      before.moodHappy);
        hl(tfMoodSad,        g(tfMoodSad),        before.moodSad);
        hl(tfMoodRelaxed,    g(tfMoodRelaxed),    before.moodRelaxed);
        hl(tfMoodDance,      g(tfMoodDance),      before.moodDanceability);
        hl(tfMoodParty,      g(tfMoodParty),      before.moodParty);
        // Paroles
        hlArea(taLyrics, taLyrics.getText(), before.lyrics);
        hl(tfLyricsUrl, g(tfLyricsUrl), before.lyricsUrl);
        // Infos artiste
        hlArea(taArtistBio, taArtistBio.getText(), before.artistBio);
        hl(tfArtistRealName, g(tfArtistRealName), before.artistRealName);
    }

    /** Remet tous les champs à leur couleur par défaut. */
    public void clearHighlights() {
        Color defTf = UIManager.getColor("TextField.background");
        Color defTa = UIManager.getColor("TextArea.background");
        Color defCb = UIManager.getColor("CheckBox.foreground");
        if (defTf == null) defTf = new Color(60, 63, 65);
        if (defTa == null) defTa = new Color(60, 63, 65);
        for (JTextField tf : allTextFields()) {
            if (tf.isEditable()) tf.setBackground(defTf);
            // les champs read-only (MB IDs, mood) restent avec leur propre bg
        }
        if (taLyrics != null) taLyrics.setBackground(defTa);
        if (taArtistBio != null) taArtistBio.setBackground(defTa);
        if (defCb != null) {
            for (JCheckBox cb : new JCheckBox[]{
                    chkClassical, chkHD, chkLive, chkCompilation,
                    chkGreatestHits, chkSoundtrack, chkInstrumental}) {
                cb.setForeground(defCb);
            }
        }
    }

    private void hl(JTextField tf, String nv, String ov) {
        ov = (ov != null) ? ov : "";
        if (nv.equals(ov)) {
            if (tf.isEditable()) tf.setBackground(UIManager.getColor("TextField.background"));
        } else if (ov.isBlank()) {
            tf.setBackground(HL_NEW);
        } else {
            tf.setBackground(HL_CHANGED);
        }
    }

    private void hlBool(JCheckBox cb, boolean nv, boolean ov) {
        if (nv != ov) cb.setForeground(HL_NEW);
        else {
            Color def = UIManager.getColor("CheckBox.foreground");
            if (def != null) cb.setForeground(def);
        }
    }

    private void hlArea(JTextArea ta, String nv, String ov) {
        ov = (ov != null) ? ov : "";
        if (nv.equals(ov)) {
            ta.setBackground(UIManager.getColor("TextArea.background"));
        } else if (ov.isBlank()) {
            ta.setBackground(HL_NEW);
        } else {
            ta.setBackground(HL_CHANGED);
        }
    }

    private JTextField[] allTextFields() {
        java.util.List<JTextField> all = new java.util.ArrayList<>(java.util.Arrays.asList(allBaseTextFields()));
        all.addAll(extraTf.values());
        return all.toArray(new JTextField[0]);
    }

    private JTextField[] allBaseTextFields() {
        return new JTextField[]{
            tfTitle, tfArtist, tfAlbumArtist, tfAlbum, tfYear, tfGenre,
            tfTrack, tfTrackTotal, tfDiscNo, tfDiscTotal, tfComment,
            tfComposer, tfComposerSort, tfConductor, tfOrchestra, tfEnsemble, tfChoir,
            tfWork, tfWorkMbid, tfMovement, tfMovementNo, tfMovementTotal,
            tfPart, tfPeriod, tfOpus, tfClassicalCatalog, tfClassicalNickname,
            tfSection, tfOverallWork, tfGrouping,
            tfLyricist, tfProducer, tfArranger, tfEngineer, tfMixer, tfDjMixer, tfPerformers, tfRemixer,
            tfTitleSort, tfArtistSort, tfAlbumSort, tfAlbumArtistSort,
            tfConductorSort, tfOrchestraSort,
            tfBpm, tfKey, tfLanguage, tfRating, tfIsrc, tfAmazonId, tfTags,
            tfMood, tfMoodAggressive, tfMoodAcoustic, tfMoodElectronic,
            tfMoodHappy, tfMoodSad, tfMoodRelaxed, tfMoodDance, tfMoodParty,
            tfLyricsUrl,
            tfArtistOfficialUrl, tfArtistWikipediaUrl, tfArtistDiscogsUrl, tfArtistRealName,
            tfReleaseOfficialUrl, tfReleaseWikipediaUrl, tfReleaseDiscogsUrl,
            tfRecordingMbid, tfReleaseMbid, tfReleaseGroupMbid, tfArtistMbid, tfAlbumArtistMbid,
            tfAcoustidId, tfDiscogsId, tfAppleMusicId, tfRoonAlbumTag, tfRoonTrackTag, tfTaggedDate,
            tfLabel, tfCatalogNo, tfBarcode, tfReleaseStatus, tfMedia,
            tfReleaseType, tfOriginalYear, tfDate, tfOriginalDate, tfCountry, tfScript
        };
    }
}
