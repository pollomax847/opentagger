package com.opentagger.ui;

import java.awt.Font;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Polices dérivées (gras, autre taille) partagées, pour les renderers et les paint().
 *
 * <p>Pourquoi : la police de l'interface (Inter, chargée par FlatLaf) est une police « créée ».
 * Chaque {@code font.deriveFont(Font.BOLD)} sur une telle police fabrique un nouveau
 * {@code sun.font.CompositeFont}, avec son propre cache de glyphes (mémoire Java + mémoire native).
 * Appelé dans un renderer de tableau, c'était un nouvel objet par cellule dessinée : 534 805
 * CompositeFont (~2 Go) mesurés le 2026-12-04 dans le tas de l'appli, 26 min après le lancement —
 * le tas montait à son maximum (8 Go), la mémoire du système passait sous 15 % et
 * {@link com.opentagger.SelfHealthMonitor} relançait l'appli, qui rescannait tout.
 *
 * <p>Ici chaque dérivation n'est faite qu'une fois et la même instance est rendue ensuite, donc
 * une seule police (et un seul cache de glyphes) par style. Appelé surtout depuis l'EDT ;
 * synchronisé quand même, le coût est négligeable.
 */
public final class UiFonts {
    private UiFonts() {}

    private record Key(Font base, int style, float size) {}

    /** Borné : si le thème ou le zoom change, les anciennes polices finissent par sortir. */
    private static final int MAX = 64;
    private static final Map<Key, Font> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Font> eldest) { return size() > MAX; }
    };

    /** Comme {@code base.deriveFont(style)}, mais toujours la même instance pour une même entrée. */
    public static Font derive(Font base, int style) {
        if (base == null) return null;
        return derive(base, style, base.getSize2D());
    }

    /** Comme {@code base.deriveFont(style, size)}, mais toujours la même instance pour une même entrée. */
    public static Font derive(Font base, int style, float size) {
        if (base == null) return null;
        if (base.getStyle() == style && base.getSize2D() == size) return base;
        Key key = new Key(base, style, size);
        synchronized (CACHE) {
            Font f = CACHE.get(key);
            if (f == null) {
                f = base.deriveFont(style, size);
                CACHE.put(key, f);
            }
            return f;
        }
    }

    // ── Touche rétro (2026-12-05) : chiffres en police à chasse fixe, intertitres en petites capitales espacées ──

    private static volatile Font monoBase;

    /** Police à chasse fixe pour les nombres et le nom de l'appli — la première disponible d'une courte liste, sinon la
     *  police « Monospaced » de Java. Cherchée une seule fois. */
    public static Font mono(int style, float size) {
        Font base = monoBase;
        if (base == null) {
            String family = Font.MONOSPACED;
            try {
                java.util.Set<String> have = java.util.Set.of(java.awt.GraphicsEnvironment
                        .getLocalGraphicsEnvironment().getAvailableFontFamilyNames());
                for (String f : new String[]{"JetBrains Mono", "IBM Plex Mono", "DejaVu Sans Mono",
                        "Cascadia Mono", "Consolas", "Menlo", "Liberation Mono"}) {
                    if (have.contains(f)) { family = f; break; }
                }
            } catch (Throwable ignored) { /* environnement sans polices : Monospaced */ }
            base = monoBase = new Font(family, Font.PLAIN, 12);
        }
        return derive(base, style, size);
    }

    private static final Map<Font, Font> CAPS = new java.util.HashMap<>();

    /** Police des intertitres en capitales : gras, petite taille, lettres légèrement espacées (une étiquette
     *  d'appareil plutôt qu'un titre). Mise en cache comme {@link #derive}. */
    public static Font caps(Font base, float size) {
        Font bold = derive(base, Font.BOLD, size);
        if (bold == null) return null;
        synchronized (CAPS) {
            return CAPS.computeIfAbsent(bold, b -> b.deriveFont(java.util.Map.of(
                    java.awt.font.TextAttribute.TRACKING, 0.08f)));
        }
    }

    static int cachedCount() {
        synchronized (CACHE) { return CACHE.size(); }
    }
}
