package com.opentagger.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * File d'attente d'une ré-identification de TOUTE la bibliothèque (demande de l'utilisateur, 2026-12-09 : « tout
 * réidentifier », ~560 000 fichiers, des mois de taguage) : ~/.opentagger/reidentify_queue.txt, un chemin par ligne.
 *
 * reidentify_request.txt n'est pas fait pour une telle taille : chaque fichier traité réécrit la liste des fichiers
 * pris (ReidentifyInFlight, ~70 Mo par écriture) et chaque prise parcourt et marque tout le tableau sur l'EDT. La
 * file est donc servie par tranches : une tranche devient la demande quand la précédente est presque finie. La
 * demande garde ses règles : audio d'abord, tags existants ignorés, fichier laissé à sa place avec ses tags en cas
 * d'échec.
 */
final class ReidentifyQueue {
    static final String QUEUE = "reidentify_queue.txt";
    static final String MISSING = "reidentify_queue.introuvables.txt";

    record Taken(int requested, int missing, int left) {}

    private ReidentifyQueue() {}

    /**
     * Passe les {@code n} prochains chemins existants de la file dans la demande {@code request} (qui ne doit pas
     * exister) et réécrit la file sans eux. Les chemins qui n'existent plus (fichier déplacé ou supprimé depuis la
     * création de la file) vont dans {@link #MISSING}, à côté de la file. File vide : supprimée.
     */
    static Taken takeChunk(Path queue, Path request, int n, Predicate<String> exists) throws IOException {
        List<String> lines = Files.readAllLines(queue, StandardCharsets.UTF_8);
        List<String> chunk = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        int i = 0;
        for (; i < lines.size() && chunk.size() < n; i++) {
            String p = lines.get(i).trim();
            if (p.isEmpty()) continue;
            if (exists.test(p)) chunk.add(p); else missing.add(p);
        }
        List<String> rest = lines.subList(i, lines.size());
        if (!missing.isEmpty()) {
            Files.write(queue.resolveSibling(MISSING), missing, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        if (!chunk.isEmpty()) {
            Path tmp = request.resolveSibling(request.getFileName() + ".tmp");
            Files.write(tmp, chunk, StandardCharsets.UTF_8);
            Files.move(tmp, request, StandardCopyOption.ATOMIC_MOVE);
        }
        if (rest.isEmpty()) {
            Files.deleteIfExists(queue);
        } else {
            Path tmp = queue.resolveSibling(queue.getFileName() + ".tmp");
            Files.write(tmp, rest, StandardCharsets.UTF_8);
            Files.move(tmp, queue, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        return new Taken(chunk.size(), missing.size(), (int) rest.stream().filter(s -> !s.isBlank()).count());
    }
}
