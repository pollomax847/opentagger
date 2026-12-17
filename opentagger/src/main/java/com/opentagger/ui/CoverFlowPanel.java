package com.opentagger.ui;

import com.opentagger.I18n;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Carrousel de pochettes façon iTunes/Finder — pochette centrale droite, voisines tournées vers le
 * centre avec reflet, glissement animé entre albums. Vraie perspective (2026-12-17) : une pochette
 * tournée est dessinée en bandes verticales, chacune à la hauteur que lui donne sa profondeur — un
 * seul drawImage/AffineTransform ne sait pas faire de trapèze. L'ancien cisaillement (shear) donnait
 * des parallélogrammes penchés qui se chevauchaient (retour utilisateur « regarde le mode cover flow »).
 *
 * Le décodage/reflet de chaque pochette est entièrement pris en charge par
 * {@link CoverFlowThumbnailCache} et mis en cache — {@link #paintComponent} ne fait jamais plus
 * qu'un {@code drawImage} par vignette visible (≤9), le travail coûteux est découplé du rendu par
 * frame (voir le plan, "Points de vigilance perf").
 */
public class CoverFlowPanel extends JComponent {

    /** Un album affiché dans le carrousel. {@code representativeFile} est une copie figée au moment
     *  de l'instantané (pas une référence vivante vers FileEntry.currentPath, qui peut changer sous
     *  nos pieds si un renommage a lieu pendant que Cover Flow est ouvert). */
    public record AlbumTile(String groupKey, String title, String artist, File representativeFile,
                            String releaseMbid, String releaseGroupMbid) {
        public AlbumTile(String groupKey, String title, String artist, File representativeFile) {
            this(groupKey, title, artist, representativeFile, "", "");
        }
    }

    public interface SelectionListener { void onSelectionChanged(AlbumTile tile, int index, int total); }

    private static final int MAX_VISIBLE_RANGE = 4;   // ≤9 vignettes dessinées
    private static final int CACHE_WINDOW      = 6;   // fenêtre de préchargement, plus large que l'affichage
    private static final double EDGE_SCALE     = 0.80;   // taille d'une voisine (avant perspective) / pochette centrale
    private static final double TILT_MAX       = Math.toRadians(58);
    private static final double FOCAL          = 2.4;    // distance de l'œil, en tailles de pochette
    private static final double FIRST_OFFSET   = 0.82;   // axe de la 1re voisine, en tailles de pochette centrale
    private static final double STEP           = 0.30;   // écart entre voisines suivantes (elles se recouvrent, comme une pile)
    private static final float  EDGE_ALPHA     = 0.35f;
    private static final double EASE           = 0.25;

    private final CoverFlowThumbnailCache cache = new CoverFlowThumbnailCache();
    private final Timer animTimer = new Timer(30, this::onTick);

    private List<AlbumTile> visible  = List.of();
    private int    targetIndex     = 0;
    private double displayPosition = 0;
    private Integer lastWindowAnchor = null;

    private final Map<Integer, Rectangle> lastPaintedBounds = new java.util.HashMap<>();

    /** Voisine déjà dessinée en perspective. Au-delà de la première, toutes les voisines ont la même inclinaison et la
     *  même taille, à l'arrêt comme pendant un glissement (elles ne font que se décaler) : redessiner leurs ~150 bandes
     *  à chaque image coûtait ~25 ms par image, presque tout le budget de l'animation (30 ms). */
    private record Warped(BufferedImage composite, int size, double tilt, BufferedImage img, Polygon cover, int axis, int cy) {}
    private final Map<String, Warped> warped = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Warped> e) { return size() > 12; }
    };
    private SelectionListener selectionListener;

    public CoverFlowPanel() {
        setOpaque(true);
        setPreferredSize(new Dimension(760, 420));
        cache.setOnLoaded(this::repaint);
        installInteractions();
    }

    public void setSelectionListener(SelectionListener l) { this.selectionListener = l; }

    // ── Données ──────────────────────────────────────────────────────────────

    public void setAlbums(List<AlbumTile> tiles) {
        visible  = new ArrayList<>(tiles);
        targetIndex = 0;
        displayPosition = 0;
        lastWindowAnchor = null;
        updateCacheWindowIfNeeded();
        fireSelectionChanged();
        repaint();
    }

    public void dispose() {
        animTimer.stop();
        cache.shutdown();
    }

    // ── Navigation ───────────────────────────────────────────────────────────

    private void setTarget(int idx) {
        if (visible.isEmpty()) return;
        int clamped = Math.max(0, Math.min(visible.size() - 1, idx));
        if (clamped == targetIndex) return;
        targetIndex = clamped;
        if (!animTimer.isRunning()) animTimer.start();
        fireSelectionChanged();
    }

    private void fireSelectionChanged() {
        if (selectionListener == null) return;
        AlbumTile tile = (!visible.isEmpty() && targetIndex < visible.size()) ? visible.get(targetIndex) : null;
        selectionListener.onSelectionChanged(tile, targetIndex, visible.size());
    }

    private void onTick(ActionEvent e) {
        double diff = targetIndex - displayPosition;
        if (Math.abs(diff) < 0.01) {
            displayPosition = targetIndex;
            animTimer.stop();
        } else {
            displayPosition += diff * EASE;
        }
        updateCacheWindowIfNeeded();
        repaint();
    }

    // ── Chargement fenêtré des vignettes ────────────────────────────────────

    private void updateCacheWindowIfNeeded() {
        int anchor = (int) Math.round(displayPosition);
        if (lastWindowAnchor != null && lastWindowAnchor == anchor) return;
        lastWindowAnchor = anchor;
        LinkedHashMap<String, AlbumTile> window = new LinkedHashMap<>();
        addIfInRange(window, anchor);
        for (int dist = 1; dist <= CACHE_WINDOW; dist++) {
            addIfInRange(window, anchor + dist);
            addIfInRange(window, anchor - dist);
        }
        cache.requestWindow(window);
    }

    private void addIfInRange(LinkedHashMap<String, AlbumTile> window, int idx) {
        if (idx >= 0 && idx < visible.size()) {
            AlbumTile t = visible.get(idx);
            window.put(t.groupKey(), t);
        }
    }

    // ── Rendu ────────────────────────────────────────────────────────────────

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        int w = getWidth(), h = getHeight();
        // Fond pris dans le thème (Rétro : brun) au lieu d'un gris-bleu fixe qui jurait avec le reste de la fenêtre.
        Color base = UIManager.getColor("Panel.background");
        if (base == null) base = new Color(0x202225);
        g2.setPaint(new GradientPaint(0, 0, base, 0, h, darker(base, 0.35)));
        g2.fillRect(0, 0, w, h);

        lastPaintedBounds.clear();
        if (visible.isEmpty()) {
            drawEmptyMessage(g2, w, h);
            g2.dispose();
            return;
        }

        int lo = Math.max(0, (int) Math.floor(displayPosition) - MAX_VISIBLE_RANGE);
        int hi = Math.min(visible.size() - 1, (int) Math.ceil(displayPosition) + MAX_VISIBLE_RANGE);
        List<Integer> order = new ArrayList<>();
        for (int i = lo; i <= hi; i++) order.add(i);
        // Du bord vers le centre (recouvrement correct) : la vignette la plus proche du centre est
        // dessinée en dernier, donc au-dessus.
        order.sort((a, b) -> Double.compare(dist(b), dist(a)));

        // Taille de la pochette centrale tirée de la place réelle (avant : plafond fixe ×2,2 d'une taille « dialogue »,
        // pochette posée trop bas et reflet coupé par le bas du panneau).
        double size = coverSize(w, h);
        double cy   = h * 0.40;      // centre vertical des pochettes : reflet et titre tiennent dessous
        double cx   = w / 2.0;

        for (int idx : order) {
            double d  = idx - displayPosition;
            double ad = Math.abs(d);
            float alpha = tileAlpha(ad);
            if (alpha <= 0.02f) continue;

            String key = visible.get(idx).groupKey();
            BufferedImage composite = cache.compositeFor(key);
            double x = tileX(d, cx, size), tileSize = size * tileScale(ad), tilt = tileTilt(d);
            Rectangle r = ad >= 1
                    ? paintWarped(g2, key, composite, x, cy, tileSize, tilt, 1f - alpha)
                    : paintTile(g2, composite, x, cy, tileSize, tilt, 1f - alpha);
            lastPaintedBounds.put(idx, r);
        }
        drawCaption(g2, w, cy + size / 2, size);
        g2.dispose();
    }

    /** Côté de la pochette centrale : ~56 % de la hauteur, sans dépasser un tiers de la largeur. */
    static double coverSize(int w, int h) {
        return Math.max(80, Math.min(h * 0.56, w * 0.33));
    }

    /**
     * Dessine {@code img} (pochette + reflet, voir CoverFlowThumbnailCache) centrée sur l'axe vertical {@code axisX},
     * pochette de côté {@code size} centrée sur {@code cy}, tournée de {@code tilt} radians autour de cet axe (signe :
     * côté de l'écran ; le bord tourné vers le centre s'éloigne), assombrie de {@code shade} (0 à 1).
     * La pochette reste OPAQUE (assombrie, pas transparente) : une voisine semi-transparente laissait voir celle de
     * derrière à travers elle (images fantômes). Seul le reflet garde de la transparence. Bandes jointives (bords
     * arrondis une seule fois, partagés par deux bandes voisines) : aucun recouvrement, donc aucune rayure.
     * @return la zone occupée par la pochette (sans le reflet), pour les clics.
     */
    static Rectangle paintTile(Graphics2D g2, BufferedImage img, double axisX, double cy, double size, double tilt, float shade) {
        int srcW = img.getWidth(), srcH = img.getHeight();
        int coverH = srcW;                               // pochette carrée en haut, reflet dessous
        double withReflection = (double) srcH / srcW;    // 1,5
        Composite opaque = g2.getComposite();
        Composite faded = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, 1f - shade));
        Color dark = new Color(0f, 0f, 0f, Math.max(0f, Math.min(1f, shade)));
        double cos = Math.cos(Math.abs(tilt)), sin = Math.sin(Math.abs(tilt)), side = Math.signum(tilt);
        double focal = size * FOCAL;
        // De face : une seule bande. Tournée : une bande toutes les ~2 px à l'écran.
        int strips = Math.abs(tilt) < 1e-3 ? 1 : Math.max(6, (int) Math.ceil(size * cos / 2));
        int[] edge = new int[strips + 1];
        for (int i = 0; i <= strips; i++) {
            double x = ((double) i / strips - 0.5) * size;
            edge[i] = (int) Math.round(axisX + x * cos * perspective(focal, side * x * sin));
        }
        int top = Integer.MAX_VALUE, bottom = Integer.MIN_VALUE;
        for (int i = 0; i < strips; i++) {
            if (edge[i + 1] <= edge[i]) continue;
            double xm = ((i + 0.5) / strips - 0.5) * size;
            double colH = size * perspective(focal, side * xm * sin);
            int y0 = (int) Math.round(cy - colH / 2);
            int yMid = (int) Math.round(y0 + colH);
            int y1 = (int) Math.round(y0 + colH * withReflection);
            int sx0 = (int) Math.floor((double) i / strips * srcW);
            int sx1 = Math.max(sx0 + 1, (int) Math.ceil((double) (i + 1) / strips * srcW));
            g2.setComposite(opaque);
            g2.drawImage(img, edge[i], y0, edge[i + 1], yMid, sx0, 0, sx1, coverH, null);
            if (shade > 0.01f) { g2.setColor(dark); g2.fillRect(edge[i], y0, edge[i + 1] - edge[i], yMid - y0); }
            g2.setComposite(faded);
            g2.drawImage(img, edge[i], yMid, edge[i + 1], y1, sx0, coverH, sx1, srcH, null);
            top = Math.min(top, y0);
            bottom = Math.max(bottom, yMid);
        }
        g2.setComposite(opaque);
        if (top > bottom) return new Rectangle((int) axisX, (int) cy, 0, 0);
        return new Rectangle(edge[0], top, edge[strips] - edge[0], bottom - top);
    }

    /** Comme {@link #paintTile}, depuis une image mise en cache (voir {@link Warped}) ; l'assombrissement est un
     *  quadrilatère noir posé sur la pochette (ses bords haut et bas sont droits en perspective). */
    private Rectangle paintWarped(Graphics2D g2, String key, BufferedImage composite, double axisX, double cy,
                                  double size, double tilt, float shade) {
        int s = (int) Math.round(size);
        Warped wp = warped.get(key);
        if (wp == null || wp.composite() != composite || wp.size() != s || wp.tilt() != tilt) {
            int bw = s + 4, above = (int) Math.ceil(0.62 * s) + 2, bh = above + (int) Math.ceil(1.25 * s) + 2;
            BufferedImage img = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
            Graphics2D gi = img.createGraphics();
            gi.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            paintTile(gi, composite, bw / 2.0, above, s, tilt, 0f);
            gi.dispose();
            wp = new Warped(composite, s, tilt, img, coverOutline(bw / 2.0, above, s, tilt), bw / 2, above);
            warped.put(key, wp);
        }
        int ox = (int) Math.round(axisX) - wp.axis(), oy = (int) Math.round(cy) - wp.cy();
        g2.drawImage(wp.img(), ox, oy, null);
        Polygon outline = new Polygon(wp.cover().xpoints, wp.cover().ypoints, wp.cover().npoints);
        outline.translate(ox, oy);
        if (shade > 0.01f) {
            g2.setColor(new Color(0f, 0f, 0f, Math.min(1f, shade)));
            g2.fillPolygon(outline);
        }
        return outline.getBounds();
    }

    /** Contour de la pochette tournée (sans le reflet) : un trapèze, bord tourné vers le centre plus petit. */
    static Polygon coverOutline(double axisX, double cy, double size, double tilt) {
        double cos = Math.cos(Math.abs(tilt)), sin = Math.sin(Math.abs(tilt)), side = Math.signum(tilt);
        double focal = size * FOCAL;
        Polygon p = new Polygon();
        double[] xs = {-0.5 * size, 0.5 * size};
        for (int k = 0; k < 4; k++) {
            double x = xs[k == 0 || k == 3 ? 0 : 1];
            double pr = perspective(focal, side * x * sin);
            int sx = (int) Math.round(axisX + x * cos * pr);
            int sy = (int) Math.round(k < 2 ? cy - size * pr / 2 : cy + size * pr / 2);
            p.addPoint(sx, sy);
        }
        return p;
    }

    /** Grossissement d'un point à la profondeur {@code z} (z > 0 : vers l'œil). */
    private static double perspective(double focal, double z) { return focal / (focal - z); }

    /** Titre et artiste de l'album centré, sous sa pochette (dans le reflet, comme iTunes). */
    private void drawCaption(Graphics2D g2, int w, double coverBottom, double size) {
        int idx = (int) Math.round(displayPosition);
        if (idx < 0 || idx >= visible.size()) return;
        AlbumTile t = visible.get(idx);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        Font f = getFont() != null ? getFont() : UIManager.getFont("Label.font");
        Color fg = UIManager.getColor("Label.foreground");
        if (fg == null) fg = new Color(0xE6E6E6);
        int y = (int) Math.round(coverBottom + size * 0.16);
        y = drawCentered(g2, UiFonts.derive(f, Font.BOLD, 15f), fg, t.title(), w, y);
        drawCentered(g2, UiFonts.derive(f, Font.PLAIN, 13f), new Color(fg.getRed(), fg.getGreen(), fg.getBlue(), 170),
                t.artist(), w, y + 4);
    }

    private static int drawCentered(Graphics2D g2, Font font, Color c, String text, int w, int y) {
        if (text == null || text.isBlank() || font == null) return y;
        g2.setFont(font);
        FontMetrics fm = g2.getFontMetrics();
        String s = text;
        while (s.length() > 1 && fm.stringWidth(s + "…") > w - 40) s = s.substring(0, s.length() - 1);
        if (!s.equals(text)) s = s + "…";
        int x = (w - fm.stringWidth(s)) / 2;
        g2.setColor(new Color(0, 0, 0, 160));                 // ombre : lisible même sur le reflet d'une pochette claire
        g2.drawString(s, x + 1, y + fm.getAscent() + 1);
        g2.setColor(c);
        g2.drawString(s, x, y + fm.getAscent());
        return y + fm.getHeight();
    }

    private static Color darker(Color c, double by) {
        double k = 1 - by;
        return new Color((int) (c.getRed() * k), (int) (c.getGreen() * k), (int) (c.getBlue() * k));
    }

    private double dist(int idx) { return Math.abs(idx - displayPosition); }

    private static double tileScale(double ad) {
        if (ad <= 1) return 1.0 - (1.0 - EDGE_SCALE) * ad;
        return EDGE_SCALE;
    }

    /** Axe vertical de la vignette à {@code d} albums du centre ({@code size} : pochette centrale). */
    static double tileX(double d, double centerX, double size) {
        double ad = Math.abs(d), side = Math.signum(d);
        if (ad <= 1) return centerX + d * FIRST_OFFSET * size;
        return centerX + side * (FIRST_OFFSET + (ad - 1) * STEP) * size;
    }

    /** Rotation : nulle au centre, pleine dès la première voisine (signe = côté). */
    static double tileTilt(double d) {
        return Math.signum(d) * TILT_MAX * Math.min(1.0, Math.abs(d));
    }

    private float tileAlpha(double ad) {
        if (ad >= MAX_VISIBLE_RANGE) return 0f;
        return (float) (1.0 - (1.0 - EDGE_ALPHA) * (ad / MAX_VISIBLE_RANGE));
    }

    private void drawEmptyMessage(Graphics2D g2, int w, int h) {
        g2.setColor(new Color(0x888888));
        g2.setFont(UiFonts.derive(getFont(), Font.PLAIN, 14f));
        String msg = I18n.t("Aucun album identifié ou tagué à afficher");
        FontMetrics fm = g2.getFontMetrics();
        g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, h / 2);
    }

    // ── Interactions ─────────────────────────────────────────────────────────

    private void installInteractions() {
        setFocusable(true);
        InputMap im = getInputMap(WHEN_FOCUSED);
        ActionMap am = getActionMap();
        im.put(KeyStroke.getKeyStroke("LEFT"),  "cf.prev");
        im.put(KeyStroke.getKeyStroke("RIGHT"), "cf.next");
        im.put(KeyStroke.getKeyStroke("HOME"),  "cf.first");
        im.put(KeyStroke.getKeyStroke("END"),   "cf.last");
        am.put("cf.prev",  action(e -> setTarget(targetIndex - 1)));
        am.put("cf.next",  action(e -> setTarget(targetIndex + 1)));
        am.put("cf.first", action(e -> setTarget(0)));
        am.put("cf.last",  action(e -> setTarget(visible.size() - 1)));

        addMouseWheelListener(e -> setTarget(targetIndex + (e.getWheelRotation() > 0 ? 1 : -1)));
        addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { requestFocusInWindow(); }
            @Override public void mouseClicked(MouseEvent e) {
                Integer best = null;
                double bestDist = Double.MAX_VALUE;
                for (Map.Entry<Integer, Rectangle> en : lastPaintedBounds.entrySet()) {
                    if (en.getValue().contains(e.getPoint())) {
                        double dd = dist(en.getKey());
                        if (dd < bestDist) { bestDist = dd; best = en.getKey(); }
                    }
                }
                if (best != null) setTarget(best);
            }
        });
    }

    private AbstractAction action(java.util.function.Consumer<ActionEvent> body) {
        return new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { body.accept(e); }
        };
    }
}
