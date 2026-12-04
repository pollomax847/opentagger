package com.opentagger;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.opentagger.ui.WorkerHub;

/**
 * Surveillance mémoire de l'appli elle-même, avec redémarrage AUTOMATIQUE et PROPRE avant
 * qu'earlyoom ne tue le processus sans préavis — demande utilisateur (2026-08-18) après une fuite
 * mémoire native (catégorie JVM NMT "Other") qui a résisté à 4 correctifs différents (pool de
 * connexions SQLite, cache scan_cache partagé, MALLOC_ARENA_MAX) sans qu'aucun ne règle la cause
 * racine. Plutôt que de continuer à deviner, transforme un crash imprévisible — qui avait déjà
 * emporté 2 fenêtres VSCode et un processus node avec lui la nuit précédente — en un redémarrage
 * contrôlé : rien à perdre, l'auto-save écrit déjà au fil de l'eau.
 *
 * Lecture directe de /proc/self/status et /proc/meminfo — toujours accessible au PROCESSUS
 * LUI-MÊME même quand des outils externes (jcmd depuis un autre processus) échouent pour des
 * raisons d'espace de noms (constaté en direct cette nuit sur plusieurs PID).
 */
public final class SelfHealthMonitor {

    private SelfHealthMonitor() {}

    // Seuils volontairement bien EN DESSOUS de la zone où earlyoom intervenait en pratique (RSS
    // observé 10-12 Go avant kill, mémoire système disponible sous ~10% déclenchait son SIGTERM)
    // — marge large pour que le redémarrage propre ait toujours le temps de se terminer avant que
    // le système ne devienne critique.
    // Relevé de 8 à 12 Go (2026-08-18) : avec une bibliothèque à 812k entrées scan_cache, chaque
    // redémarrage coûte ~30 min de rechargement complet (voir MetadataCache.loadScanCacheMap()) —
    // à 8 Go, la fuite (toujours pas résolue au niveau code, voir le long historique d'essais dans
    // ce fichier) redéclenchait un nouveau redémarrage après seulement quelques minutes de travail
    // réel, laissant l'appli quasi bloquée en boucle de rechargement sans jamais atteindre une
    // sauvegarde. earlyoom tuait historiquement vers 10-12 Go de RSS — 12 Go laisse encore une
    // marge avant ce point, plus fine qu'avant mais jugée acceptable par l'utilisateur en échange
    // de nettement plus de temps de taguage réel entre deux redémarrages.
    // 2026-12-04 : une vraie cause de la croissance mémoire trouvée — une police dérivée créée à chaque
    // cellule dessinée en vue arborescence (~2 Go de tas en 26 min), corrigée via ui.UiFonts.
    private static final long   RSS_LIMIT_KB          = 12L * 1024 * 1024; // 12 Go
    // Mémoire système : même règle qu'earlyoom (il ne tue que si la RAM disponible ET le swap libre sont
    // TOUS LES DEUX sous 10 %), avec un peu d'avance. Avant le 2026-12-04, la règle était « RAM disponible
    // < 15 % » seule : 6 redémarrages en 31 h (12-03 10:45 → 12-04 17:33) à 3,7-14,7 % de RAM disponible
    // alors que la moitié du swap était libre — earlyoom n'aurait rien tué, et chaque redémarrage
    // rescannait toute la bibliothèque (plainte utilisateur : « l'app reboot sans arrêt quand le cpu et la
    // ram sont très sollicités »). Sans swap, seul le seuil RAM compte (earlyoom fait pareil).
    private static final double MIN_AVAILABLE_PERCENT = 12.0;             // RAM disponible, système
    private static final double MIN_SWAP_FREE_PERCENT = 20.0;             // swap libre, système
    // Au-dessous de ce seuil, on note seulement dans le journal (une fois par épisode) — utile pour
    // expliquer une lenteur, sans relancer.
    private static final double WARN_AVAILABLE_PERCENT = 15.0;
    // Le déclencheur "mémoire système basse" n'a de sens que si CETTE appli en est une cause notable :
    // earlyoom tue le plus gros consommateur, pas une appli de 200 Mo. Trouvé en direct le 2026-09-20 à 13:04 :
    // Picard (8,2 Go de RSS, lancé en parallèle) faisait passer la mémoire disponible sous 15 % ; OpenTagger,
    // à ~200 Mo, s'est "relancé préventivement" pour rien — sans libérer un octet côté système, en perdant son
    // travail en cours (chaque redémarrage = rechargement complet de la bibliothèque).
    private static final long   SYSTEM_LOW_MIN_OWN_RSS_KB = 3L * 1024 * 1024; // 3 Go
    // Jamais avant ce délai après démarrage — filet de sécurité contre une boucle de redémarrages
    // rapides si quelque chose cause un RSS élevé dès le lancement (ne devrait jamais arriver en
    // pratique, mais un correctif qui se retournerait en boucle infinie serait pire que le
    // problème d'origine).
    private static final long   MIN_UPTIME_MS = 5 * 60_000;

    private static final long START_TIME_MS = System.currentTimeMillis();
    private static volatile boolean restarting = false;

    public static void start() {
        javax.swing.Timer t = new javax.swing.Timer(60_000, e -> check());
        t.setRepeats(true);
        t.start();
    }

    private static volatile boolean lowMemoryLogged = false;

    private static void check() {
        if (restarting) return;
        if (System.currentTimeMillis() - START_TIME_MS < MIN_UPTIME_MS) return;
        try {
            long rssKb = readOwnRssKb();
            long[] mem = parseMeminfo(Files.readString(Path.of("/proc/meminfo"), StandardCharsets.UTF_8));
            String reason = restartReason(rssKb, mem[0], mem[1], mem[2], mem[3]);
            if (reason != null) {
                System.out.println("[OT] ⚠ SelfHealthMonitor : redémarrage préventif — " + reason);
                restart();
                return;
            }
            double availPct = percent(mem[1], mem[0]);
            boolean low = availPct >= 0 && availPct < WARN_AVAILABLE_PERCENT;
            if (low && !lowMemoryLogged) {
                System.out.printf("[OT] SelfHealthMonitor : mémoire système basse (%.1f %% disponible, swap libre %.0f %%, "
                        + "appli %.1f Go) — pas de redémarrage tant que le swap a de la marge%n",
                        availPct, swapFreePercent(mem[2], mem[3]), rssKb / 1024.0 / 1024.0);
            }
            lowMemoryLogged = low;
        } catch (Exception ignored) {
            // Ne doit jamais perturber l'appli — un souci de lecture /proc n'est pas assez grave
            // pour justifier une action, on retentera au prochain cycle (60s).
        }
    }

    /**
     * Raison d'un redémarrage préventif, ou null s'il n'y a pas lieu d'en faire un. Valeurs en kio ;
     * -1 = inconnu (jamais de redémarrage sur une valeur inconnue).
     */
    static String restartReason(long rssKb, long memTotalKb, long memAvailableKb, long swapTotalKb, long swapFreeKb) {
        if (rssKb > 0 && rssKb > RSS_LIMIT_KB)
            return String.format("RSS appli = %.1f Go (limite %.1f Go)",
                    rssKb / 1024.0 / 1024.0, RSS_LIMIT_KB / 1024.0 / 1024.0);
        double availPct = percent(memAvailableKb, memTotalKb);
        if (availPct < 0 || availPct >= MIN_AVAILABLE_PERCENT) return null;
        if (rssKb < SYSTEM_LOW_MIN_OWN_RSS_KB) return null;            // pas nous le problème
        double swapPct = swapFreePercent(swapTotalKb, swapFreeKb);
        if (swapPct < 0 || swapPct >= MIN_SWAP_FREE_PERCENT) return null; // le swap a encore de la marge
        return String.format("mémoire système disponible = %.1f %% (seuil %.0f %%) et swap libre = %.0f %% (seuil %.0f %%)",
                availPct, MIN_AVAILABLE_PERCENT, swapPct, MIN_SWAP_FREE_PERCENT);
    }

    private static double percent(long part, long total) {
        if (total <= 0 || part < 0) return -1;
        return 100.0 * part / total;
    }

    /** Pas de swap du tout = 0 % libre (comme earlyoom) : seule la RAM compte alors. */
    private static double swapFreePercent(long swapTotalKb, long swapFreeKb) {
        if (swapTotalKb == 0) return 0;
        return percent(swapFreeKb, swapTotalKb);
    }

    private static long readOwnRssKb() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.UTF_8)) {
            if (line.startsWith("VmRSS:")) {
                Matcher m = DIGITS.matcher(line);
                if (m.find()) return Long.parseLong(m.group(1));
            }
        }
        return -1;
    }

    /** {MemTotal, MemAvailable, SwapTotal, SwapFree} en kio, -1 si absent. */
    static long[] parseMeminfo(String text) {
        long[] r = {-1, -1, -1, -1};
        for (String line : text.split("\n")) {
            if (line.startsWith("MemTotal:"))          r[0] = extractKb(line);
            else if (line.startsWith("MemAvailable:")) r[1] = extractKb(line);
            else if (line.startsWith("SwapTotal:"))    r[2] = extractKb(line);
            else if (line.startsWith("SwapFree:"))     r[3] = extractKb(line);
        }
        return r;
    }

    private static final Pattern DIGITS = Pattern.compile("(\\d+)");

    private static long extractKb(String line) {
        Matcher m = DIGITS.matcher(line);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    /**
     * Relance un processus identique (mêmes arguments JVM, même jar ; variables d'environnement
     * comme MALLOC_ARENA_MAX héritées automatiquement par ProcessBuilder, pas besoin de les
     * répéter) AVANT de quitter le processus actuel — jamais l'inverse, pour ne jamais laisser 0
     * instance active même brièvement. Annule proprement les tâches en cours d'abord (voir
     * WorkerHub) plutôt que de couper la JVM en plein milieu d'une écriture de fichier.
     */
    private static void restart() {
        restarting = true;
        try {
            try { WorkerHub.get().cancelAll(); } catch (Exception ignored) {}
            try { Thread.sleep(2000); } catch (InterruptedException ignored) {} // laisser les écritures en cours se terminer

            // Supervisé par systemd (INVOCATION_ID est posé pour tout processus d'une unité) : NE PAS relancer soi-même.
            // Le processus fils créé ci-dessous appartiendrait au cgroup de l'unité, et systemd — voyant le processus
            // principal se terminer en code 0 — arrête l'unité en tuant tout le cgroup, fils compris ET sans jamais la
            // redémarrer (Restart=on-failure ne s'applique pas à un code 0) : c'est exactement ce qui s'est passé le
            // 2026-09-20 à 13:04, l'appli est restée éteinte. Sortie en code non nul → systemd relance proprement
            // après RestartSec (unité opentagger.service, StartLimitBurst protège d'une boucle).
            if (System.getenv("INVOCATION_ID") != null) {
                System.out.println("[OT] Sortie (code 75) — systemd relance l'appli (Restart=on-failure)");
                System.out.flush();
                System.exit(75);
            }

            List<String> cmd = buildRelaunchCommand();
            System.out.println("[OT] Relance : " + String.join(" ", cmd));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectOutput(nextLogFile());
            pb.redirectErrorStream(true);
            pb.start();
        } catch (Exception e) {
            System.out.println("[OT] ⚠ SelfHealthMonitor : échec de la relance, l'appli continue "
                    + "sans redémarrage (mieux qu'un arrêt sans successeur) : " + e);
            restarting = false;
            return;
        }
        // Laisser le nouveau process le temps de démarrer avant de couper celui-ci — évite une
        // fenêtre où plus aucun processus n'est actif pour reprendre le taguage en cours.
        try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
        System.exit(0);
    }

    private static List<String> buildRelaunchCommand() throws Exception {
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments()); // -Xmx6g, -Xms512m…
        cmd.add("-jar");
        cmd.add(currentJarPath());
        return cmd;
    }

    private static String currentJarPath() throws Exception {
        return new File(SelfHealthMonitor.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).getAbsolutePath();
    }

    private static File nextLogFile() {
        // Nom distinct (horodatage) — ne doit jamais écraser le journal du process qui vient de
        // se terminer, utile pour repérer après coup qu'un redémarrage automatique a eu lieu.
        // Dans ~/.opentagger/logs (comme la sortie console du lanceur ~/.local/bin/opentagger), pas
        // dans le dossier courant : depuis que l'appli est lancée comme une appli normale (plus par
        // systemd, 2026-09-28), le dossier courant est celui du bureau/menu, souvent $HOME.
        File dir = new File(Config.configDir(), "logs");
        dir.mkdirs();
        return new File(dir, "restart-auto-" + System.currentTimeMillis() + ".log");
    }
}
