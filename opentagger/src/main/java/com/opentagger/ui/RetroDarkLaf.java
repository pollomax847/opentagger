package com.opentagger.ui;

import com.formdev.flatlaf.FlatDarkLaf;

/**
 * Thème « Rétro » (2026-12-05, demande de l'utilisateur : « un autre style, un peu rétro mais pas trop ») : la façade
 * d'une chaîne hi-fi des années 70 — brun chaud, texte crème, accent ambre — sur la base du thème sombre FlatLaf.
 * Les couleurs sont dans {@code RetroDarkLaf.properties} (même paquet), que FlatLaf lit tout seul pour une sous-classe.
 */
public class RetroDarkLaf extends FlatDarkLaf {
    public static final String NAME = "Rétro";

    @Override public String getName() { return NAME; }
}
