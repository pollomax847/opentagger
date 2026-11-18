package com.opentagger.ui;

import com.opentagger.Config;
import com.opentagger.I18n;
import com.opentagger.SongKongLog;
import com.opentagger.SongKongLog.Entry;
import com.opentagger.SongKongLog.Kind;
import com.opentagger.SongKongLog.Run;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableColumnModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Onglet « SongKong » des Rapports de la bibliothèque : les journaux de SongKong lus par OpenTagger (demande utilisateur
 * 2026-11-18). En haut les tâches de SongKong (la plus récente d'abord), en bas le journal d'activité de celles qui sont
 * sélectionnées : album reconnu (et son score), album écarté (et pourquoi), fichier illisible, fichier effacé comme
 * doublon, rangement, erreur de SongKong. LECTURE SEULE — voir {@link SongKongLog}.
 *
 * <p>Onglet d'une fenêtre existante plutôt que nouvelle entrée de menu (« trop d'outils dans l'appli », 2026-09-20).
 * Rien à préparer à la main : le dossier de SongKong est trouvé tout seul ({@code ~/.songkong}) et la dernière tâche
 * est ouverte d'office.
 */
public class SongKongPanel extends JPanel {

    private static final DateTimeFormatter RUN_FMT   = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter ENTRY_FMT = DateTimeFormatter.ofPattern("dd/MM/yy HH:mm:ss");

    private final Runnable onClose;

    private final JLabel       lblHeader  = new JLabel(" ");
    private final RunsModel    runsModel  = new RunsModel();
    private final JTable       runsTable  = new JTable(runsModel);
    private final EntriesModel entriesModel = new EntriesModel();
    private final JTable       entriesTable = new JTable(entriesModel);
    private final TableRowSorter<EntriesModel> sorter = new TableRowSorter<>(entriesModel);
    private final JComboBox<KindChoice> cbKind = new JComboBox<>();
    private final JTextField   tfSearch   = new JTextField(18);
    private final JLabel       lblCount   = new JLabel(" ");
    private final JLabel       lblSelected = new JLabel(" ");
    private final JButton      btnFolder  = new JButton(I18n.t("Ouvrir le dossier"));
    private final JButton      btnLink    = new JButton(I18n.t("Voir la publication"));
    private final JButton      btnReport  = new JButton(I18n.t("Rapport SongKong complet"));
    private final JButton      btnChoose  = new JButton(I18n.t("Choisir le dossier de SongKong…"));
    private final Timer        searchDebounce;

    private Path songKongFolder;
    // Compteurs de génération (EDT seulement) : une lecture lancée avant un autre clic ne doit jamais écraser le résultat récent.
    private int runsGen, entriesGen, selectedGen;
    private boolean updatingCombo;

    /** Onglet de {@link LibraryReportsDialog}. */
    public SongKongPanel(Runnable onClose) {
        this.onClose = onClose;

        // ── Tâches ──
        runsTable.setRowHeight(22);
        runsTable.setShowHorizontalLines(false);
        runsTable.setIntercellSpacing(new Dimension(0, 0));
        runsTable.getTableHeader().setReorderingAllowed(false);
        runsTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        runsTable.setAutoCreateRowSorter(true);
        runsTable.setDefaultRenderer(LocalDateTime.class, timeRenderer(RUN_FMT));
        runsTable.setDefaultRenderer(Long.class, new DefaultTableCellRenderer() {
            { setHorizontalAlignment(RIGHT); }
            @Override protected void setValue(Object v) { setText(v instanceof Long n ? MainFrame.number(n) : ""); }
        });
        TableColumnModel rcm = runsTable.getColumnModel();
        setColWidth(rcm, 0, 120, 110, 140); // Début
        setColWidth(rcm, 1, 170, 120, 220); // Tâche
        setColWidth(rcm, 2, 330, 150, 900); // Dossier
        setColWidth(rcm, 3, 75,  60,  100); // Durée
        for (int c = 4; c <= 7; c++) setColWidth(rcm, c, 85, 60, 110);
        runsTable.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) loadEntries(); });

        JLabel runsHint = new JLabel(I18n.t("Cliquez une tâche pour lire son journal — Ctrl+clic ou Ctrl+A pour en lire plusieurs à la fois."));
        runsHint.putClientProperty("FlatLaf.style", "foreground: #888888; font: 11 $defaultFont");
        JPanel top = new JPanel(new BorderLayout(0, 4));
        top.setBorder(new EmptyBorder(8, 12, 4, 12));
        top.add(lblHeader, BorderLayout.NORTH);
        JScrollPane runsScroll = new JScrollPane(runsTable);
        runsScroll.setPreferredSize(new Dimension(600, 170));
        top.add(runsScroll, BorderLayout.CENTER);
        top.add(runsHint, BorderLayout.SOUTH);

        // ── Journal ──
        entriesTable.setRowSorter(sorter);
        entriesTable.setRowHeight(22);
        entriesTable.setShowHorizontalLines(false);
        entriesTable.setIntercellSpacing(new Dimension(0, 0));
        entriesTable.getTableHeader().setReorderingAllowed(false);
        entriesTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        entriesTable.setDefaultRenderer(LocalDateTime.class, timeRenderer(ENTRY_FMT));
        entriesTable.setDefaultRenderer(Kind.class, new KindRenderer());
        entriesTable.setDefaultRenderer(String.class, new TooltipRenderer());
        entriesTable.setDefaultRenderer(Integer.class, new DefaultTableCellRenderer() {
            { setHorizontalAlignment(RIGHT); }
            @Override protected void setValue(Object v) { setText(v instanceof Integer n && !n.equals(EntriesModel.NO_SCORE) ? n.toString() : ""); }
        });
        TableColumnModel ecm = entriesTable.getColumnModel();
        setColWidth(ecm, 0, 120, 110, 140); // Heure
        setColWidth(ecm, 1, 125, 100, 170); // Type
        setColWidth(ecm, 2, 380, 150, 1200); // Dossier ou fichier
        setColWidth(ecm, 3, 420, 150, 2000); // Détail
        setColWidth(ecm, 4, 60,  50,  80);   // Score
        entriesTable.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) onEntrySelected(); });
        entriesTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && entriesTable.rowAtPoint(e.getPoint()) >= 0) openSelectedFolder();
            }
        });

        cbKind.addActionListener(e -> { if (!updatingCombo) applyFilter(); });
        searchDebounce = new Timer(250, e -> applyFilter());
        searchDebounce.setRepeats(false);
        tfSearch.putClientProperty("JTextField.placeholderText", I18n.t("Chercher un artiste, un album, un dossier…"));
        tfSearch.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e)  { searchDebounce.restart(); }
            @Override public void removeUpdate(DocumentEvent e)  { searchDebounce.restart(); }
            @Override public void changedUpdate(DocumentEvent e) { searchDebounce.restart(); }
        });
        JPanel filters = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        filters.add(new JLabel(I18n.t("Afficher :")));
        filters.add(cbKind);
        filters.add(Box.createHorizontalStrut(10));
        filters.add(tfSearch);
        JPanel journal = new JPanel(new BorderLayout(0, 6));
        journal.setBorder(new EmptyBorder(4, 12, 0, 12));
        journal.add(filters, BorderLayout.NORTH);
        journal.add(new JScrollPane(entriesTable), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, journal);
        split.setResizeWeight(0.3);
        split.setBorder(null);

        setLayout(new BorderLayout(0, 0));
        add(split, BorderLayout.CENTER);
        add(buildFooter(), BorderLayout.SOUTH);

        updateButtons();
        loadRuns();
    }

    /** Relit la liste des tâches (appelé quand on revient sur l'onglet) — le journal affiché ne bouge pas si rien n'a changé. */
    void refresh() { loadRuns(); }

    // ── Chargement ───────────────────────────────────────────────────────────────────────────────

    private void loadRuns() {
        int gen = ++runsGen;
        Thread.ofVirtual().name("songkong-runs").start(() -> {
            Path folder = SongKongLog.folder();
            List<Run> runs;
            String error = null;
            try { runs = SongKongLog.runs(folder); }
            catch (Exception e) { runs = List.of(); error = e.getMessage(); }
            boolean running = SongKongLog.isRunning();
            List<Run> fRuns = runs;
            String fError = error;
            SwingUtilities.invokeLater(() -> { if (gen == runsGen) showRuns(folder, fRuns, running, fError); });
            // Puis les dossiers des vieilles tâches (absentes de l'index de SongKong), lus dans leurs rapports : lent à froid.
            if (runs.stream().anyMatch(r -> r.folder().isEmpty())) {
                List<Run> full = SongKongLog.withFolders(runs);
                SwingUtilities.invokeLater(() -> { if (gen == runsGen) runsModel.replaceSameRuns(full); });
            }
        });
    }

    private void showRuns(Path folder, List<Run> runs, boolean running, String error) {
        songKongFolder = folder;
        btnChoose.setVisible(runs.isEmpty());
        if (runs.isEmpty()) {
            lblHeader.setText(error != null
                    ? I18n.t("Impossible de lire les rapports de SongKong dans %s : %s", folder, error)
                    : I18n.t("Aucun rapport SongKong dans %s. Si SongKong range ses données ailleurs, choisissez son dossier en bas.", folder));
        } else {
            Run last = runs.get(0);
            String header = I18n.t("SongKong (%s) : %s tâches — dernière : %s, %s", folder,
                    MainFrame.number(runs.size()), I18n.t(last.taskLabel()), formatTime(last.end() != null ? last.end() : last.start(), RUN_FMT));
            if (running) header += "   ·   " + I18n.t("SongKong travaille en ce moment : le journal de sa tâche en cours n'apparaîtra qu'à la fin.");
            lblHeader.setText(header);
        }
        if (runs.equals(runsModel.runs)) return;   // rien de neuf : garder le journal affiché tel quel

        Set<String> keep = new HashSet<>();
        for (Run r : selectedRuns()) keep.add(r.name());
        runsModel.set(runs);
        ListSelectionModel sel = runsTable.getSelectionModel();
        sel.setValueIsAdjusting(true);
        for (int v = 0; v < runsTable.getRowCount(); v++) {
            if (keep.contains(runsModel.runs.get(runsTable.convertRowIndexToModel(v)).name())) sel.addSelectionInterval(v, v);
        }
        if (runsTable.getSelectedRowCount() == 0 && runsTable.getRowCount() > 0) sel.setSelectionInterval(0, 0);
        sel.setValueIsAdjusting(false);
        if (runs.isEmpty()) loadEntries();
    }

    private List<Run> selectedRuns() {
        List<Run> out = new ArrayList<>();
        for (int v : runsTable.getSelectedRows()) {
            int m = runsTable.convertRowIndexToModel(v);
            if (m >= 0 && m < runsModel.runs.size()) out.add(runsModel.runs.get(m));
        }
        return out;
    }

    private void loadEntries() {
        int gen = ++entriesGen;
        List<Run> runs = selectedRuns();
        if (runs.isEmpty()) {
            entriesModel.set(List.of());
            rebuildKindCombo();
            lblCount.setText(" ");
            updateButtons();
            return;
        }
        lblCount.setText(I18n.t("Lecture du journal de SongKong…"));
        Thread.ofVirtual().name("songkong-journal").start(() -> {
            List<Row> rows = new ArrayList<>();
            int missing = 0, i = 0;
            String error = null;
            for (Run r : runs) {
                if (gen != entriesGen) return;   // un autre clic entre-temps
                int done = ++i;
                if (runs.size() > 3) SwingUtilities.invokeLater(() -> {
                    if (gen == entriesGen) lblCount.setText(I18n.t("Lecture des journaux de SongKong… %d / %d", done, runs.size()));
                });
                try {
                    List<Entry> es = SongKongLog.journal(r);
                    if (es.isEmpty() && !Files.exists(r.journal())) missing++;
                    for (Entry e : es) rows.add(new Row(r, e));
                } catch (Exception ex) {
                    error = r.name() + " : " + ex.getMessage();
                }
            }
            int fMissing = missing;
            String fError = error;
            SwingUtilities.invokeLater(() -> {
                if (gen != entriesGen) return;
                entriesModel.set(rows);
                rebuildKindCombo();
                applyFilter();
                if (fError != null) lblCount.setText(I18n.t("Journal illisible (%s)", fError));
                else if (rows.isEmpty()) lblCount.setText(fMissing > 0
                        ? I18n.t("Cette tâche n'a pas de journal (SongKong ne l'a pas écrit, ou elle a été interrompue).")
                        : I18n.t("Journal vide : SongKong n'a rien signalé pour cette tâche."));
            });
        });
    }

    // ── Filtre ───────────────────────────────────────────────────────────────────────────────────

    private record KindChoice(Kind kind, int count) {
        @Override public String toString() {
            return (kind == null ? I18n.t("Tout") : I18n.t(kind.label)) + " (" + MainFrame.number(count) + ")";
        }
    }

    private void rebuildKindCombo() {
        KindChoice prev = (KindChoice) cbKind.getSelectedItem();
        Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
        for (Row r : entriesModel.rows) counts.merge(r.e().kind(), 1, Integer::sum);
        updatingCombo = true;
        try {
            cbKind.removeAllItems();
            cbKind.addItem(new KindChoice(null, entriesModel.rows.size()));
            KindChoice reselect = null;
            for (Kind k : Kind.values()) {
                Integer n = counts.get(k);
                if (n == null) continue;
                KindChoice c = new KindChoice(k, n);
                cbKind.addItem(c);
                if (prev != null && prev.kind() == k) reselect = c;
            }
            cbKind.setSelectedIndex(0);
            if (reselect != null) cbKind.setSelectedItem(reselect);
        } finally {
            updatingCombo = false;
        }
    }

    private void applyFilter() {
        KindChoice choice = (KindChoice) cbKind.getSelectedItem();
        Kind kind = choice == null ? null : choice.kind();
        String q = tfSearch.getText().trim().toLowerCase(Locale.ROOT);
        if (kind == null && q.isEmpty()) sorter.setRowFilter(null);
        else sorter.setRowFilter(new RowFilter<EntriesModel, Integer>() {
            @Override public boolean include(RowFilter.Entry<? extends EntriesModel, ? extends Integer> row) {
                SongKongLog.Entry e = entriesModel.rows.get(row.getIdentifier()).e();
                if (kind != null && e.kind() != kind) return false;
                if (q.isEmpty()) return true;
                return (e.path() != null && e.path().toLowerCase(Locale.ROOT).contains(q))
                        || e.detail().toLowerCase(Locale.ROOT).contains(q);
            }
        });
        int shown = entriesTable.getRowCount(), total = entriesModel.rows.size();
        lblCount.setText(shown == total
                ? I18n.t("%s entrées dans le journal", MainFrame.number(total))
                : I18n.t("%s entrées affichées sur %s", MainFrame.number(shown), MainFrame.number(total)));
        updateButtons();
    }

    // ── Sélection et actions ─────────────────────────────────────────────────────────────────────

    private Row selectedRow() {
        int v = entriesTable.getSelectedRow();
        if (v < 0) return null;
        int m = entriesTable.convertRowIndexToModel(v);
        return m >= 0 && m < entriesModel.rows.size() ? entriesModel.rows.get(m) : null;
    }

    private void updateButtons() {
        Row r = selectedRow();
        btnFolder.setEnabled(r != null && r.e().path() != null);
        btnLink.setEnabled(r != null && r.e().link() != null);
        btnReport.setEnabled(r != null || !selectedRuns().isEmpty());
    }

    private void onEntrySelected() {
        updateButtons();
        Row r = selectedRow();
        int gen = ++selectedGen;
        if (r == null || r.e().path() == null) { lblSelected.setText(" "); return; }
        String path = r.e().path();
        lblSelected.setText(path);
        // Existe-t-il encore ? (hors EDT : un stat sur le MyBook peut prendre une demi-seconde)
        Thread.ofVirtual().name("songkong-stat").start(() -> {
            boolean exists = Files.exists(Paths.get(path));
            SwingUtilities.invokeLater(() -> {
                if (gen != selectedGen) return;
                lblSelected.setText((exists ? "✓ " + I18n.t("existe encore") : "✗ " + I18n.t("n'existe plus à cet endroit")) + " — " + path);
            });
        });
    }

    private void openSelectedFolder() {
        Row r = selectedRow();
        if (r == null || r.e().path() == null) return;
        Path p = Paths.get(r.e().path());
        Thread.ofVirtual().name("songkong-open").start(() -> {
            Path dir = Files.isDirectory(p) ? p : p.getParent();
            if (dir == null || !Files.isDirectory(dir)) {
                SwingUtilities.invokeLater(() -> lblSelected.setText("✗ " + I18n.t("Ce dossier n'existe plus : déplacé ou effacé depuis — %s", p)));
                return;
            }
            openExternally(dir.toString(), false);
        });
    }

    private void openLink() {
        Row r = selectedRow();
        if (r != null && r.e().link() != null) Thread.ofVirtual().start(() -> openExternally(r.e().link(), true));
    }

    private void openReport() {
        Row r = selectedRow();
        Run run = r != null ? r.run() : selectedRuns().stream().findFirst().orElse(null);
        if (run == null) return;
        Thread.ofVirtual().start(() -> {
            if (!Files.isRegularFile(run.report())) {
                SwingUtilities.invokeLater(() -> lblSelected.setText("✗ " + I18n.t("Rapport introuvable : %s", run.report())));
                return;
            }
            openExternally(run.report().toString(), false);
        });
    }

    /** Hors EDT. Desktop d'abord, sinon l'outil du système (Desktop n'est pas toujours pris en charge sous Linux). */
    private void openExternally(String target, boolean url) {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop d = Desktop.getDesktop();
                if (url && d.isSupported(Desktop.Action.BROWSE)) { d.browse(URI.create(target)); return; }
                if (!url && d.isSupported(Desktop.Action.OPEN)) { d.open(new File(target)); return; }
            }
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            ProcessBuilder pb;
            if (os.contains("win"))      pb = url ? new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", target)
                                                  : new ProcessBuilder("explorer.exe", target);
            else if (os.contains("mac")) pb = new ProcessBuilder("open", target);
            else                         pb = new ProcessBuilder("xdg-open", target);
            pb.start();
        } catch (Exception ex) {
            // Jamais de fenêtre modale ici (gel réel de l'EDT sur un JOptionPane, 2026-09-22 — voir MainFrame « Révéler ») :
            // une ligne de texte suffit.
            System.out.println("[OT] SongKong : ouverture impossible — " + target + " — " + ex.getMessage());
            SwingUtilities.invokeLater(() -> lblSelected.setText("✗ " + I18n.t("Impossible d'ouvrir : %s", ex.getMessage())));
        }
    }

    private void chooseFolder() {
        JFileChooser fc = new JFileChooser(songKongFolder != null ? songKongFolder.toFile() : null);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setFileHidingEnabled(false);   // ~/.songkong est un dossier caché
        fc.setDialogTitle(I18n.t("Dossier de données de SongKong (celui qui contient « Reports »)"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Config.get().set("songkong.folder", fc.getSelectedFile().getAbsolutePath());
        loadRuns();
    }

    private JPanel buildFooter() {
        JButton btnRefresh = new JButton(I18n.t("Rafraîchir"));
        JButton btnClose   = new JButton(I18n.t("Fermer"));
        btnRefresh.addActionListener(e -> { loadRuns(); loadEntries(); });
        btnClose.addActionListener(e -> onClose.run());
        btnFolder.addActionListener(e -> openSelectedFolder());
        btnLink.addActionListener(e -> openLink());
        btnReport.addActionListener(e -> openReport());
        btnChoose.addActionListener(e -> chooseFolder());
        btnChoose.setVisible(false);
        btnFolder.setToolTipText(I18n.t("Ouvrir dans le gestionnaire de fichiers le dossier dont parle cette ligne (double-clic : pareil)"));
        btnLink.setToolTipText(I18n.t("Ouvrir dans le navigateur l'album MusicBrainz ou Discogs cité par SongKong"));
        btnReport.setToolTipText(I18n.t("Ouvrir dans le navigateur le rapport complet de SongKong pour cette tâche"));

        JPanel p = new JPanel(new BorderLayout(0, 6));
        p.setBorder(new CompoundBorder(
            new MatteBorder(1, 0, 0, 0, UIManager.getColor("Separator.foreground")),
            new EmptyBorder(8, 12, 8, 12)));
        JLabel hint = new JLabel(I18n.t("Lecture seule : OpenTagger lit les rapports de SongKong, il n'y change rien."));
        hint.putClientProperty("FlatLaf.style", "foreground: #888888; font: 11 $defaultFont");
        lblSelected.putClientProperty("FlatLaf.style", "font: 11 $defaultFont");
        JPanel info = new JPanel(new GridLayout(0, 1, 0, 2));
        info.add(lblCount);
        info.add(lblSelected);
        info.add(hint);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(btnChoose);
        buttons.add(btnFolder);
        buttons.add(btnLink);
        buttons.add(btnReport);
        buttons.add(btnRefresh);
        buttons.add(btnClose);
        p.add(info,    BorderLayout.NORTH);
        p.add(buttons, BorderLayout.SOUTH);
        return p;
    }

    // ── Modèles et rendus ────────────────────────────────────────────────────────────────────────

    private record Row(Run run, Entry e) {}

    private static final class RunsModel extends AbstractTableModel {
        private static final String[] COLS = {
            I18n.t("Début"), I18n.t("Tâche"), I18n.t("Dossier"), I18n.t("Durée"),
            I18n.t("Chargés"), I18n.t("Reconnus"), I18n.t("Enregistrés"), I18n.t("Effacés")
        };
        List<Run> runs = List.of();

        void set(List<Run> r) { runs = r; fireTableDataChanged(); }

        /** Mêmes tâches, champs complétés : mise à jour sur place, la sélection (donc le journal affiché) ne bouge pas. */
        void replaceSameRuns(List<Run> r) {
            if (r.size() != runs.size()) return;
            for (int i = 0; i < r.size(); i++) if (!r.get(i).name().equals(runs.get(i).name())) return;
            runs = r;
            if (!r.isEmpty()) fireTableRowsUpdated(0, r.size() - 1);
        }

        @Override public int getRowCount()    { return runs.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? LocalDateTime.class : c >= 4 ? Long.class : String.class; }
        @Override public Object getValueAt(int r, int c) {
            Run run = runs.get(r);
            return switch (c) {
                case 0 -> run.start();
                case 1 -> I18n.t(run.taskLabel()) + (run.preview() ? " " + I18n.t("(aperçu)") : "");
                case 2 -> run.folder();
                case 3 -> run.duration();
                case 4 -> count(run.loaded());
                case 5 -> count(run.musicBrainz());
                case 6 -> count(run.saved());
                default -> count(run.deleted());
            };
        }
        private static Long count(String s) {
            try { return s == null || s.isBlank() ? null : Long.parseLong(s.replaceAll("[\\s,.\u00a0\u202f]", "")); }
            catch (NumberFormatException e) { return null; }
        }
    }

    private static final class EntriesModel extends AbstractTableModel {
        private static final String[] COLS = {I18n.t("Heure"), I18n.t("Type"), I18n.t("Dossier ou fichier"), I18n.t("Détail"), I18n.t("Score")};
        static final Integer NO_SCORE = Integer.MAX_VALUE;
        List<Row> rows = List.of();

        void set(List<Row> r) { rows = r; fireTableDataChanged(); }

        @Override public int getRowCount()    { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }
        @Override public Class<?> getColumnClass(int c) {
            return c == 0 ? LocalDateTime.class : c == 1 ? Kind.class : c == 4 ? Integer.class : String.class;
        }
        @Override public Object getValueAt(int r, int c) {
            Entry e = rows.get(r).e();
            return switch (c) {
                case 0 -> e.time();
                case 1 -> e.kind();
                case 2 -> e.path() == null ? "" : e.path();
                case 3 -> e.detail();
                // Sans score → MAX_VALUE (affiché vide) : le tri croissant met les PLUS FAIBLES scores en tête, pas les lignes
                // sans score (DefaultRowSorter place toujours null en premier, quel que soit le comparateur).
                default -> e.score() == null ? NO_SCORE : e.score();
            };
        }
    }

    private static String formatTime(LocalDateTime t, DateTimeFormatter f) { return t == null ? "" : f.format(t); }

    private static DefaultTableCellRenderer timeRenderer(DateTimeFormatter f) {
        return new DefaultTableCellRenderer() {
            @Override protected void setValue(Object v) { setText(v instanceof LocalDateTime t ? f.format(t) : ""); }
        };
    }

    private static final class TooltipRenderer extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int r, int c) {
            super.getTableCellRendererComponent(t, v, sel, foc, r, c);
            String s = v == null ? "" : v.toString();
            setToolTipText(s.length() > 40 ? s : null);
            return this;
        }
    }

    private static final class KindRenderer extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int r, int c) {
            super.getTableCellRendererComponent(t, v instanceof Kind k ? I18n.t(k.label) : "", sel, foc, r, c);
            if (!sel && v instanceof Kind k) {
                Color col = switch (k) {
                    case DELETED, UNREADABLE -> new Color(0xE0, 0x7B, 0x00);
                    case ERROR               -> new Color(0xD9, 0x53, 0x4F);
                    case REJECTED            -> new Color(0x88, 0x88, 0x88);
                    case MATCHED             -> new Color(0x3C, 0x9D, 0x4F);
                    case MOVED               -> new Color(0x4A, 0x88, 0xC7);
                    case OTHER               -> t.getForeground();
                };
                setForeground(col);
            }
            return this;
        }
    }

    private static void setColWidth(TableColumnModel cm, int col, int pref, int min, int max) {
        cm.getColumn(col).setPreferredWidth(pref);
        cm.getColumn(col).setMinWidth(min);
        cm.getColumn(col).setMaxWidth(max);
    }
}
