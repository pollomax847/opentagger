package com.opentagger.ui;

import com.formdev.flatlaf.FlatLightLaf;

/**
 * Variante claire du thème « Rétro » : papier crème, encre brune, accent orange brûlé. Couleurs dans
 * {@code RetroLightLaf.properties} (même paquet). Voir {@link RetroDarkLaf}.
 */
public class RetroLightLaf extends FlatLightLaf {
    public static final String NAME = "Rétro clair";

    @Override public String getName() { return NAME; }
}
