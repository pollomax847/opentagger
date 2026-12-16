package com.opentagger.ui;

import com.opentagger.I18n;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.util.List;
import java.util.function.Supplier;
import javax.swing.JComponent;
import javax.swing.Timer;
import javax.swing.UIManager;

/**
 * Carte « En cours » de la colonne de droite (2026-12-05, choisie par l'utilisateur à la place du tableau qui suivait le
 * fichier traité, de la pochette qui changeait et de la barre de progression orange) : les fichiers traités en ce moment,
 * chacun avec son étape et une petite barre fixe, puis une ligne par tâche (taguage, enregistrement…).
 *
 * Volontairement calme : rien ne glisse ni ne clignote. La carte est relue une fois par seconde et ne se redessine que
 * si quelque chose a changé ; une ligne garde sa place tant que son fichier est en cours.
 */
public class NowTaggingCard extends JComponent {

    private static final int PAD = 12, ROW_H = 38, ROW_H_COMPACT = 32, TITLE_H = 26, TASK_H = 18, ICON = 22, BAR_W = 70;

    /** Autant de lignes que de fichiers tagués en parallèle (batch.threads) — 2026-12-06, demande utilisateur : « 12 fichiers »
     *  annoncés mais 4 affichés (la limite à 4 venait du style « Rétro » du 2026-12-05). Au-delà, « et N autre(s) ». */
    static int fullRows() {
        return Math.max(4, com.opentagger.Config.get().batchThreads());
    }

    /** Lignes montrées quand un fichier est sélectionné. Avec 12 lignes (~450 px), la carte repoussait le détail du fichier
     *  hors de l'écran : titre, artiste, album… n'apparaissaient plus pendant le taguage (signalé le 2026-12-16). */
    static final int ROWS_WITH_DETAIL = 3;

    private boolean compact;

    int maxRows() {
        return compact ? ROWS_WITH_DETAIL : fullRows();
    }

    /** Vrai quand le détail d'un fichier est affiché sous la carte : la carte se réduit pour lui laisser la place. */
    void setCompact(boolean compact) {
        if (this.compact == compact) return;
        this.compact = compact;
        revalidate();
        repaint();
    }

    /** Lignes un peu plus serrées dès qu'il y en a plus de 4, ou que le détail d'un fichier est affiché en dessous. */
    private int rowH() {
        return compact || items.size() > 4 ? ROW_H_COMPACT : ROW_H;
    }

    private final Supplier<List<String>> tasks;
    private List<NowTagging.Item> items = List.of();
    private List<String> taskLines = List.of();
    private long seenVersion = -1;

    /** @param tasks lignes « Taguage · 604 / 28 588 · ~3 min restantes », une par tâche active (vide : aucune) */
    public NowTaggingCard(Supplier<List<String>> tasks) {
        this.tasks = tasks;
        setOpaque(false);
        setVisible(false);
        new Timer(1000, e -> refresh()).start();
    }

    /** Relit l'état ; ne touche à l'affichage que s'il a changé. */
    void refresh() {
        long v = NowTagging.version();
        List<String> t = tasks.get();
        if (v == seenVersion && t.equals(taskLines)) return;
        seenVersion = v;
        List<NowTagging.Item> now = NowTagging.snapshot();
        boolean sizeChanged = rowsShown(now) != rowsShown(items) || now.isEmpty() != items.isEmpty()
                || t.size() != taskLines.size();
        items = now;
        taskLines = t;
        boolean show = !items.isEmpty() || !t.isEmpty();
        if (show != isVisible() || sizeChanged) {
            setVisible(show);
            revalidate();
        }
        repaint();
    }

    int rowsShown(List<NowTagging.Item> l) {
        int max = maxRows();
        return l.size() <= max ? l.size() : max + 1;   // + une ligne « et N autres »
    }

    @Override public Dimension getPreferredSize() {
        int rows = rowsShown(items);
        int h = PAD + TITLE_H + rows * rowH() + (rows > maxRows() ? -rowH() + TASK_H : 0)
                + (taskLines.isEmpty() ? 0 : 9 + taskLines.size() * TASK_H) + PAD;
        if (items.isEmpty()) h = PAD + TITLE_H + 2 + taskLines.size() * TASK_H + PAD;
        return new Dimension(260, h);
    }

    @Override public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    @Override protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Color fg = color("Label.foreground", new Color(0xDFE1E5));
            Color muted = mix(fg, color("Panel.background", new Color(0x2B2D30)), 0.45);
            Color cardBg = mix(color("Panel.background", new Color(0x2B2D30)), fg, 0.06);
            Color track = mix(cardBg, fg, 0.12);
            Color accent = ThemeManager.ACCENT;

            int w = getWidth() - 2 * 10, x0 = 10;
            g.setColor(cardBg);
            int arc = ThemeManager.isRetro() ? 6 : 12;   // rétro : angles à peine adoucis
            g.fill(new RoundRectangle2D.Float(x0, 6, w, getHeight() - 10, arc, arc));

            Font base = getFont() != null ? getFont() : UIManager.getFont("Label.font");
            Font title = UiFonts.caps(base, 10f);
            Font main = UiFonts.derive(base, Font.PLAIN, 12f);
            Font small = UiFonts.derive(base, Font.PLAIN, 11f);

            int x = x0 + PAD, right = x0 + w - PAD;
            int y = 6 + PAD;

            // En-tête : « EN COURS » à gauche, le nombre de fichiers à droite.
            g.setFont(title);
            g.setColor(muted);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(I18n.t("EN COURS"), x, y + fm.getAscent());
            String count = items.isEmpty() ? I18n.t("en attente du prochain fichier")
                    : items.size() == 1 ? I18n.t("1 fichier") : I18n.t("%d fichiers", items.size());
            g.drawString(count, right - fm.stringWidth(count), y + fm.getAscent());
            y += TITLE_H;

            int max = maxRows(), rowH = rowH();
            int shown = Math.min(items.size(), max);
            for (int i = 0; i < shown; i++) {
                NowTagging.Item it = items.get(i);
                // Petite vignette neutre : une note sur fond d'accent atténué (aucune lecture de pochette sur le disque).
                g.setColor(mix(cardBg, accent, 0.30));
                g.fill(new RoundRectangle2D.Float(x, y + 3, ICON, ICON, 6, 6));
                g.setColor(accent);
                g.setFont(small);
                FontMetrics fs = g.getFontMetrics();
                g.drawString("♪", x + (ICON - fs.stringWidth("♪")) / 2, y + 3 + (ICON + fs.getAscent() - fs.getDescent()) / 2);

                int tx = x + ICON + 10;
                g.setFont(main);
                g.setColor(fg);
                FontMetrics fmm = g.getFontMetrics();
                g.drawString(ellipsize(it.who(), fmm, right - tx), tx, y + fmm.getAscent() + 1);

                g.setFont(small);
                g.setColor(muted);
                FontMetrics fms = g.getFontMetrics();
                int by = y + 17;
                int barX = right - BAR_W;
                g.drawString(ellipsize(it.stage().label(), fms, barX - tx - 8), tx, by + fms.getAscent());
                int barY = by + fms.getAscent() / 2 + 1;
                g.setColor(track);
                g.fill(new RoundRectangle2D.Float(barX, barY, BAR_W, 4, 4, 4));
                g.setColor(accent);
                g.fill(new RoundRectangle2D.Float(barX, barY, (float) (BAR_W * it.stage().fraction), 4, 4, 4));
                y += rowH;
            }
            if (items.size() > max) {
                g.setFont(small);
                g.setColor(muted);
                FontMetrics fms = g.getFontMetrics();
                g.drawString(I18n.t("et %d autre(s)", items.size() - max), x + ICON + 10, y + fms.getAscent());
                y += TASK_H;
            }

            if (!taskLines.isEmpty()) {
                if (!items.isEmpty()) {
                    y += 2;
                    g.setColor(track);
                    g.setStroke(new BasicStroke(1f));
                    g.drawLine(x, y, right, y);
                    y += 7;
                }
                g.setFont(small);
                FontMetrics fms = g.getFontMetrics();
                for (String line : taskLines) {
                    g.setColor(muted);
                    g.drawString(ellipsize(line, fms, right - x), x, y + fms.getAscent());
                    y += TASK_H;
                }
            }
        } finally {
            g.dispose();
        }
    }

    static String ellipsize(String s, FontMetrics fm, int max) {
        if (s == null) return "";
        if (max <= 0) return "";
        if (fm.stringWidth(s) <= max) return s;
        String dots = "…";
        int end = s.length();
        while (end > 0 && fm.stringWidth(s.substring(0, end) + dots) > max) end--;
        return s.substring(0, end).stripTrailing() + dots;
    }

    private static Color color(String key, Color fallback) {
        Color c = UIManager.getColor(key);
        return c != null ? c : fallback;
    }

    /** Mélange de a vers b (t = 0 : a, t = 1 : b). */
    static Color mix(Color a, Color b, double t) {
        return new Color((int) Math.round(a.getRed() + (b.getRed() - a.getRed()) * t),
                (int) Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
                (int) Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * t));
    }
}
