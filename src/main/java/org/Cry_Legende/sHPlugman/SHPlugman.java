package org.Cry_Legende.sHPlugman;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.slf4j.Logger;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Plugin(
    id = "shplugman",
    name = "SHPlugman",
    version = "1.0",
    description = "Charge, décharge et recharge les plugins du proxy sans le redémarrer.",
    authors = {"Cry_Legende"}
)
public class SHPlugman {

    static final String ID = "shplugman";
    private static final String ADMIN = "shplugman.admin";
    private static final List<String> SOUS_COMMANDES = List.of("load", "unload", "reload", "info", "list");
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    /** Sections de config.yml propres à chaque serveur : les exemples du jar n'y sont jamais ajoutés. */
    private static final String[] CONTENUS_CONFIG = {"jamais-a-chaud"};

    /** Réglages du dernier chargement valide, remplacés d'un bloc. */
    record Reglages(Set<String> jamaisAChaud, int delaiEvenement, int delaiTaches, Map<String, String> messages) {
    }

    static final class ErreurConfig extends Exception {
        final String fichier;

        ErreurConfig(String fichier, String message, Throwable cause) {
            super(message, cause);
            this.fichier = fichier;
        }
    }

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dossier;
    /** Fil de SHPlugman : toutes les opérations y passent, l'une après l'autre, hors des fils du réseau. */
    private final ExecutorService fil = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SHPlugman");
        t.setDaemon(true);
        return t;
    });
    /** Opération qui modifie les plugins en cours, {@code null} sinon. */
    private final AtomicReference<String> enCours = new AtomicReference<>();
    private volatile Reglages reglages;
    private Operations operations;

    @Inject
    public SHPlugman(ProxyServer proxy, Logger logger, @DataDirectory Path dossier) {
        this.proxy = proxy;
        this.logger = logger;
        this.dossier = dossier;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent event) {
        try {
            reglages = lire();
        } catch (ErreurConfig e) {
            reglages = parDefaut();
            logger.error("Configuration illisible ({} : {}), valeurs par defaut jusqu'a /shplugman reload", e.fichier,
                e.getMessage());
        }
        Velocite velocite = Velocite.resoudre(proxy);
        Supplier<Reglages> actuels = () -> reglages;
        // Même dossier que celui que Velocity lit au démarrage (plugins/, relatif au dossier du proxy)
        Path dossierPlugins = dossier.getParent() != null ? dossier.getParent() : Path.of("plugins");
        operations = new Operations(proxy, logger, velocite, dossierPlugins, actuels);
        CommandMeta meta = proxy.getCommandManager().metaBuilder("shplugman").plugin(this).build();
        proxy.getCommandManager().register(meta, new Commande());
        if (velocite.pret()) {
            logger.info("Chargement a chaud pret (Velocity {})", proxy.getVersion().getVersion());
        } else {
            logger.error("Velocity {} non pris en charge, chargement a chaud refuse. Manque : {}",
                proxy.getVersion().getVersion(), String.join(", ", velocite.manquants));
        }
        if (!velocite.nettoyagesAbsents.isEmpty()) {
            logger.warn("Nettoyage partiel des plugins decharges (liberes plus tard par Velocity). Absent : {}",
                String.join(", ", velocite.nettoyagesAbsents));
        }
        fil.execute(operations::noterJarsAuDemarrage);
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        fil.shutdownNow();
    }

    // ------------------------------------------------------------------ commande

    private final class Commande implements SimpleCommand {

        @Override
        public void execute(Invocation invocation) {
            CommandSource source = invocation.source();
            String[] args = invocation.arguments();
            String sous = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            if (!SOUS_COMMANDES.contains(sous) || !peut(source, sous)) {
                envoyer(source, "usage", "{sous-commandes}", String.join("|", permises(source)));
                return;
            }
            String par = source instanceof Player p ? p.getUsername() : "console";
            switch (sous) {
                case "load" -> {
                    if (args.length < 2) {
                        envoyer(source, "usage-load");
                    } else {
                        lancer(source, "chargement de " + args[1], () -> operations.charger(args[1], par));
                    }
                }
                case "unload" -> {
                    if (args.length < 2) {
                        envoyer(source, "usage-unload");
                    } else {
                        lancer(source, "déchargement de " + args[1], () -> operations.decharger(args[1], par));
                    }
                }
                case "reload" -> {
                    if (args.length < 2) {
                        recharger(source);
                    } else {
                        boolean avecUtilisateurs = false;
                        for (int i = 2; i < args.length; i++) {
                            avecUtilisateurs |= args[i].equalsIgnoreCase("-d");
                        }
                        boolean d = avecUtilisateurs;
                        lancer(source, "rechargement de " + args[1], () -> operations.recharger(args[1], d, par));
                    }
                }
                case "info" -> {
                    if (args.length < 2) {
                        envoyer(source, "usage-info");
                    } else {
                        consulter(source, () -> operations.info(args[1]));
                    }
                }
                default -> consulter(source, operations::liste);
            }
        }

        // Sans aucun droit d'admin, Velocity ne l'exécute pas et passe la commande au serveur de jeu
        @Override
        public boolean hasPermission(Invocation invocation) {
            return !permises(invocation.source()).isEmpty();
        }

        /** Complétion depuis la mémoire seulement : elle tourne sur les fils du réseau. */
        @Override
        public List<String> suggest(Invocation invocation) {
            CommandSource source = invocation.source();
            String[] args = invocation.arguments();
            if (args.length <= 1) {
                String tape = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
                return permises(source).stream().filter(s -> s.startsWith(tape)).toList();
            }
            String sous = args[0].toLowerCase(Locale.ROOT);
            if (!SOUS_COMMANDES.contains(sous) || !peut(source, sous)) {
                return List.of();
            }
            String tape = args[args.length - 1].toLowerCase(Locale.ROOT);
            List<String> choix = new ArrayList<>();
            if (args.length == 2 && sous.equals("load")) {
                choix.addAll(operations.suggestionsJars());
            } else if (args.length == 2 && !sous.equals("list")) {
                Set<String> ids = new TreeSet<>();
                proxy.getPluginManager().getPlugins().forEach(c -> {
                    if (c.getDescription().getSource().isPresent()) {
                        ids.add(c.getDescription().getId());
                    }
                });
                choix.addAll(ids);
            } else if (args.length == 3 && sous.equals("reload")) {
                choix.add("-d");
            }
            return choix.stream().filter(c -> c.toLowerCase(Locale.ROOT).startsWith(tape)).toList();
        }
    }

    /** Opération qui modifie les plugins : une seule à la fois, sur le fil de SHPlugman. */
    private void lancer(CommandSource source, String quoi, Supplier<Operations.Rapport> travail) {
        if (!enCours.compareAndSet(null, quoi)) {
            envoyer(source, "occupe", "{operation}", String.valueOf(enCours.get()));
            return;
        }
        try {
            fil.execute(() -> {
                try {
                    envoyer(source, travail.get());
                } catch (RuntimeException | LinkageError e) {
                    logger.error("Erreur pendant {}", quoi, e);
                    envoyer(source, "erreur-interne", "{erreur}", Operations.message(e));
                } finally {
                    enCours.set(null);
                }
            });
        } catch (RuntimeException e) {
            enCours.set(null);
            envoyer(source, "erreur-interne", "{erreur}", Operations.message(e));
        }
    }

    /** Lecture seule (info, list) : sur le fil de SHPlugman, après l'opération en cours s'il y en a une. */
    private void consulter(CommandSource source, Supplier<Operations.Rapport> travail) {
        fil.execute(() -> {
            try {
                envoyer(source, travail.get());
            } catch (RuntimeException | LinkageError e) {
                logger.error("Erreur de lecture", e);
                envoyer(source, "erreur-interne", "{erreur}", Operations.message(e));
            }
        });
    }

    private List<String> permises(CommandSource source) {
        List<String> liste = new ArrayList<>();
        for (String sous : SOUS_COMMANDES) {
            if (peut(source, sous)) {
                liste.add(sous);
            }
        }
        return liste;
    }

    // Velocity ne propage pas les enfants d'un nœud : le parent est testé aussi
    private static boolean peut(CommandSource source, String sous) {
        return source.hasPermission(ADMIN + "." + sous) || source.hasPermission(ADMIN);
    }

    private void recharger(CommandSource source) {
        Reglages nouveaux;
        try {
            nouveaux = lire();
        } catch (ErreurConfig e) {
            logger.error("Rechargement refuse, ancienne configuration gardee ({} : {})", e.fichier, e.getMessage());
            envoyer(source, "config-erreur", "{fichier}", e.fichier, "{erreur}", e.getMessage());
            return;
        }
        reglages = nouveaux;
        logger.info("Configuration rechargee (jamais a chaud : {})", String.join(", ", nouveaux.jamaisAChaud()));
        envoyer(source, "config-ok");
    }

    // ------------------------------------------------------------------ textes

    private void envoyer(CommandSource source, Operations.Rapport rapport) {
        for (Operations.Ligne ligne : rapport.lignes) {
            envoyer(source, ligne.cle(), ligne.remplacements());
        }
    }

    private void envoyer(CommandSource source, String cle, String... remplacements) {
        String texte = texte(reglages.messages(), cle);
        if (texte.isEmpty()) {
            return;
        }
        for (int i = 0; i + 1 < remplacements.length; i += 2) {
            texte = texte.replace(remplacements[i], remplacements[i + 1]);
        }
        source.sendMessage(LEGACY.deserialize(texte));
    }

    /** Texte de messages.yml ; une clé absente du fichier du serveur prend le texte du jar. */
    private String texte(Map<String, String> messages, String cle) {
        String texte = messages.get(cle);
        return texte != null ? texte : messagesDuJar().getOrDefault(cle, cle);
    }

    // ------------------------------------------------------------------ configuration

    private Reglages parDefaut() {
        return new Reglages(Set.of("luckperms", "litebans", "sonar", "viaversion", ID), 30, 5, messagesDuJar());
    }

    /** Lit les deux fichiers et valide tout avant de rendre les nouveaux réglages. */
    private Reglages lire() throws ErreurConfig {
        Map<String, Object> config = lireFichier("config.yml");
        Map<String, String> messages = messagesDuJar();
        lireFichier("messages.yml").forEach((cle, valeur) -> {
            if (valeur != null) {
                messages.put(cle, String.valueOf(valeur));
            }
        });
        return analyser(config, messages);
    }

    /** Réglages tirés du config.yml déjà lu ; séparé de la lecture des fichiers pour les tests. */
    static Reglages analyser(Map<String, Object> config, Map<String, String> messages) throws ErreurConfig {
        Set<String> jamais = new TreeSet<>();
        Object liste = config.get("jamais-a-chaud");
        if (liste instanceof List<?> l) {
            l.forEach(id -> {
                if (id != null && !String.valueOf(id).isBlank()) {
                    jamais.add(String.valueOf(id).trim().toLowerCase(Locale.ROOT));
                }
            });
        } else if (liste != null) {
            throw new ErreurConfig("config.yml", "jamais-a-chaud doit être une liste d'id de plugins", null);
        }
        Map<?, ?> delais = config.get("delais") instanceof Map<?, ?> m ? m : Map.of();
        int evenement = entier(delais, "evenement-secondes", 30);
        int taches = entier(delais, "taches-secondes", 5);
        if (evenement < 1 || evenement > 600) {
            throw new ErreurConfig("config.yml", "delais.evenement-secondes doit valoir de 1 à 600", null);
        }
        if (taches < 0 || taches > 120) {
            throw new ErreurConfig("config.yml", "delais.taches-secondes doit valoir de 0 à 120", null);
        }
        return new Reglages(Set.copyOf(jamais), evenement, taches, Map.copyOf(messages));
    }

    private static int entier(Map<?, ?> section, String cle, int defaut) throws ErreurConfig {
        Object v = section.get(cle);
        if (v == null) {
            return defaut;
        }
        if (!(v instanceof Number n)) {
            throw new ErreurConfig("config.yml", "delais." + cle + " doit être un nombre", null);
        }
        return n.intValue();
    }

    /** Textes du messages.yml du jar : valeurs par défaut des clés absentes du fichier du serveur. */
    private Map<String, String> messagesDuJar() {
        Map<String, String> resultat = new HashMap<>();
        try (InputStream in = getClass().getResourceAsStream("/messages.yml")) {
            if (in != null) {
                Object lu = new Yaml().load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                if (lu instanceof Map<?, ?> map) {
                    map.forEach((cle, valeur) -> {
                        if (cle != null && valeur != null) {
                            resultat.put(String.valueOf(cle), String.valueOf(valeur));
                        }
                    });
                }
            }
        } catch (IOException | RuntimeException e) {
            logger.error("messages.yml du jar illisible", e);
        }
        return resultat;
    }

    /**
     * Lit un fichier du dossier du plugin, créé depuis le jar s'il manque. Les options présentes dans le fichier du
     * jar mais absentes de celui du serveur y sont ajoutées, avec leurs commentaires ; le reste du fichier ne change pas.
     */
    private Map<String, Object> lireFichier(String nom) throws ErreurConfig {
        try {
            if (Files.notExists(dossier)) {
                Files.createDirectories(dossier);
                Fichiers.commeLeDossier(dossier);
            }
            Path fichier = dossier.resolve(nom);
            byte[] jar;
            try (InputStream defaut = getClass().getResourceAsStream("/" + nom)) {
                if (defaut == null) {
                    throw new IOException(nom + " absent du jar");
                }
                jar = defaut.readAllBytes();
            }
            if (Files.notExists(fichier)) {
                Files.write(fichier, jar);
                Fichiers.commeLeDossier(fichier);
            }
            String texte = Files.readString(fichier, StandardCharsets.UTF_8);
            if (!texte.isEmpty() && texte.charAt(0) == '﻿') {
                texte = texte.substring(1);
            }
            Map<String, Object> contenu = new Yaml().load(texte);
            if (contenu == null) {
                throw new ErreurConfig(nom, "fichier vide", null);
            }
            FusionYaml.Resultat fusion = FusionYaml.completer(texte, new String(jar, StandardCharsets.UTF_8),
                List.of(nom.equals("config.yml") ? CONTENUS_CONFIG : new String[0]));
            if (fusion.erreur != null) {
                logger.warn("{} : options nouvelles non ajoutees ({})", nom, fusion.erreur);
            } else if (!fusion.ajouts.isEmpty()) {
                try {
                    Files.writeString(fichier, fusion.texte, StandardCharsets.UTF_8);
                    contenu = new Yaml().load(fusion.texte);
                    logger.info("{} : {} option(s) ajoutee(s) : {}", nom, fusion.ajouts.size(),
                        String.join(", ", fusion.ajouts));
                } catch (IOException e) {
                    logger.warn("{} : ecriture impossible, options nouvelles non ajoutees ({})", nom, e.getMessage());
                }
            }
            return contenu;
        } catch (IOException e) {
            throw new ErreurConfig(nom, e.getMessage(), e);
        } catch (RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            throw new ErreurConfig(nom, message.lines().findFirst().orElse(message), e);
        }
    }
}
