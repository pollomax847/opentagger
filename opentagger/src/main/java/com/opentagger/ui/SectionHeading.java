package com.opentagger.ui;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.Locale;
import javax.swing.JComponent;
import javax.swing.UIManager;

/**
 * Intertitre discret (2026-12-05, style rétro) : le nom de la partie en petites capitales espacées, couleur atténuée,
 * suivi d'un filet fin jusqu'au bord — comme les sérigraphies d'une façade d'appareil. Remplace les « ─── Tris ─── »
 * et les bandeaux pleins (« MÉTADONNÉES », « POCHETTE ») qui pesaient plus lourd que leur contenu.
 */
public class SectionHeading extends JComponent {

    private final String text;

    public SectionHeading(String text) {
        this.text = text == null ? "" : text.toUpperCase(Locale.ROOT);
        setOpaque(false);
    }

    private Font headingFont() {
        Font base = UIManager.getFont("Label.font");
        return UiFonts.caps(base != null ? base : getFont(), 10f);
    }

    @Override public Dimension getPreferredSize() {
        FontMetrics fm = getFontMetrics(headingFont());
        return new Dimension(fm.stringWidth(text) + 24, fm.getHeight() + 2);
    }

    @Override public Dimension getMinimumSize() {
        return new Dimension(10, getPreferredSize().height);
    }

    @Override public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    static Color muted() {
        Color fg = UIManager.getColor("Label.foreground"), bg = UIManager.getColor("Panel.background");
        if (fg == null || bg == null) return Color.GRAY;
        return NowTaggingCard.mix(fg, bg, 0.45);
    }

    @Override protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setFont(headingFont());
            FontMetrics fm = g.getFontMetrics();
            int y = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
            g.setColor(muted());
            g.drawString(text, 0, y);
            int x = text.isEmpty() ? 0 : fm.stringWidth(text) + 10;
            if (x < getWidth()) {
                Color line = UIManager.getColor("Separator.foreground");
                g.setColor(line != null ? line : muted());
                int ly = y - (fm.getAscent() - fm.getDescent()) / 2;
                g.drawLine(x, ly, getWidth() - 1, ly);
            }
        } finally {
            g.dispose();
        }
    }
}
