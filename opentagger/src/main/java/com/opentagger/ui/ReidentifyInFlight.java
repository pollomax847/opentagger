package com.opentagger.ui;

import com.opentagger.Config;
import com.opentagger.model.FileEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Fichiers d'une demande reidentify_request.txt déjà PRIS (retirés de la demande) mais pas encore traités :
 * reidentify_request.encours.txt. Jusqu'ici un redémarrage les perdait — la demande ne les contenait plus et le lot
 * qui devait les traiter était parti avec l'appli (vu le 2026-12-06 : ~900 fichiers sur une demande de 4 300, sur
 * trois redémarrages). Le fichier est vidé au fil des traitements ; au démarrage suivant ce qui reste est remis dans
 * la demande.
 */
final class ReidentifyInFlight {
    private static final Object LOCK = new Object();
    private static final LinkedHashSet<String> PATHS = new LinkedHashSet<>();
    private static Path override;

    private ReidentifyInFlight() {}

    static Path file() {
        return override != null ? override : Paths.get(Config.configDir(), "reidentify_request.encours.txt");
    }

    /** Tests : fichier ailleurs que dans ~/.opentagger. */
    static void useFileForTests(Path p) {
        synchronized (LOCK) { override = p; PATHS.clear(); }
    }

    /** Fichiers pris dans la demande : à reprendre si l'appli s'arrête avant de les avoir traités. */
    static void taken(Collection<String> paths) {
        if (paths.isEmpty()) return;
        synchronized (LOCK) {
            if (PATHS.addAll(paths)) save();
        }
    }

    /** Ré-identification de ce fichier terminée (identifié ou non). */
    static void done(FileEntry e) {
        synchronized (LOCK) {
            boolean changed = PATHS.remove(e.file.getAbsolutePath());
            if (e.currentPath != null) changed |= PATHS.remove(e.currentPath.toString());
            if (changed) save();
        }
    }

    /** Au démarrage : ce que la session précédente avait pris sans le traiter. Le fichier est supprimé. */
    static List<String> leftovers() {
        synchronized (LOCK) {
            Path f = file();
            if (!Files.isRegularFile(f)) return List.of();
            try {
                List<String> out = new ArrayList<>();
                for (String l : Files.readAllLines(f)) if (!l.isBlank()) out.add(l.trim());
                Files.deleteIfExists(f);
                return out;
            } catch (IOException ex) {
                System.out.println("[OT] Ré-identification : " + f + " illisible — " + ex.getMessage());
                return List.of();
            }
        }
    }

    private static void save() {
        Path f = file();
        try {
            if (PATHS.isEmpty()) {
                Files.deleteIfExists(f);
                return;
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, new ArrayList<>(PATHS));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            System.out.println("[OT] Ré-identification : " + f + " non mis à jour — " + ex.getMessage());
        }
    }
}
