package org.Cry_Legende.sHPlugman;

import com.google.inject.CreationException;
import com.google.inject.Module;
import com.google.inject.ProvisionException;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.Continuation;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginDescription;
import com.velocitypowered.api.plugin.meta.PluginDependency;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import org.slf4j.Logger;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Chargement, déchargement et rechargement des plugins du proxy. Tout passe par le fil de SHPlugman, une opération à
 * la fois. Chaque opération vérifie tout avant de toucher un plugin et rend un {@link Rapport} : les lignes de
 * messages.yml à envoyer à celui qui l'a demandée.
 */
final class Operations {

    private static final DateTimeFormatter HEURE = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault());
    private static final int FILS_AFFICHES = 6;

    /** Une ligne de réponse : clé de messages.yml et remplacements ({cle}, valeur, {cle}, valeur…). */
    record Ligne(String cle, String... remplacements) {
    }

    /** Réponse d'une opération. */
    static final class Rapport {
        final List<Ligne> lignes = new ArrayList<>();

        Rapport ligne(String cle, String... remplacements) {
            lignes.add(new Ligne(cle, remplacements));
            return this;
        }
    }

    /** Un jar de plugins/ et ce qu'en dit le chargeur de Velocity ({@code description} nulle : jar illisible). */
    record Jar(Path chemin, Object cle, long taille, long modifie, PluginDescription description, String erreur) {
        String nom() {
            return chemin.getFileName().toString();
        }

        boolean declare(String id) {
            return description != null && (description.getId().equals(id) || Fournis.de(description).contains(id));
        }
    }

    private record Charge(Instant quand, String par) {
    }

    private record EtatFichier(Object cle, long taille, long modifie) {
    }

    private record Ancien(String plugin, WeakReference<ClassLoader> chargeur) {
    }

    private record Livraison(int ecoutes, Throwable erreur, boolean delaiDepasse) {
    }

    private record Installation(PluginContainer conteneur, boolean delaiDepasse) {
    }

    /** Ce qu'un déchargement a retiré, et ce qui est resté. */
    private record Retrait(String plugin, int ecoutes, List<String> commandes, int taches, Throwable erreurArret,
                           boolean arretTropLong, boolean executeurForce, List<String> fils, List<String> restes) {
    }

    static final class EchecChargement extends Exception {
        final String etape;

        EchecChargement(String etape, Throwable cause) {
            super(cause);
            this.etape = etape;
        }
    }

    private final ProxyServer proxy;
    private final Logger logger;
    private final Velocite velocite;
    private final Path dossierPlugins;
    private final Supplier<SHPlugman.Reglages> reglages;
    /** Commandes inscrites sans plugin pendant le chargement d'un plugin : retirées avec lui. */
    private final Map<PluginContainer, Set<CommandMeta>> adoptees = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<String, Charge> aChaud = new ConcurrentHashMap<>();
    private final Map<String, EtatFichier> fichiers = new ConcurrentHashMap<>();
    private final List<Ancien> anciens = new CopyOnWriteArrayList<>();
    private final Map<Path, Jar> cacheJars = new HashMap<>();
    /** Noms des jars et ids non chargés, pour la complétion (lue sur les fils du réseau, jamais recalculée là). */
    private volatile List<String> suggestionsJars = List.of();

    Operations(ProxyServer proxy, Logger logger, Velocite velocite, Path dossierPlugins,
               Supplier<SHPlugman.Reglages> reglages) {
        this.proxy = proxy;
        this.logger = logger;
        this.velocite = velocite;
        this.dossierPlugins = dossierPlugins;
        this.reglages = reglages;
    }

    List<String> suggestionsJars() {
        return suggestionsJars;
    }

    /** Au démarrage : retient l'état du jar de chaque plugin, pour signaler dans info un jar changé depuis. */
    void noterJarsAuDemarrage() {
        for (PluginContainer c : proxy.getPluginManager().getPlugins()) {
            c.getDescription().getSource().ifPresent(source -> noterFichier(c.getDescription().getId(), source));
        }
        try {
            scanner();
        } catch (Throwable e) {
            logger.warn("Lecture de {} impossible : {}", dossierPlugins, message(e));
        }
    }

    // ------------------------------------------------------------------ load

    Rapport charger(String arg, String par) {
        Rapport r = new Rapport();
        if (!velocite.pret()) {
            return nonSupporte(r);
        }
        if (refuseProtege(arg.toLowerCase(Locale.ROOT), r)) {
            return r;
        }
        List<Jar> jars;
        try {
            jars = scanner();
        } catch (Throwable e) {
            return r.ligne("erreur-dossier", "{erreur}", message(e));
        }
        List<Jar> designes = designes(jars, arg);
        if (designes.isEmpty()) {
            return r.ligne("refus-jar-introuvable", "{nom}", arg);
        }
        Jar jar = designes.getFirst();
        if (jar.description() == null) {
            return r.ligne("refus-jar-illisible", "{jar}", jar.nom(), "{erreur}", jar.erreur());
        }
        PluginDescription d = jar.description();
        String id = d.getId();
        if (refuseProtege(id, r)) {
            return r;
        }
        for (String nom : idsDe(d)) {
            Optional<PluginContainer> deja = proxy.getPluginManager().getPlugin(nom);
            if (deja.isPresent()) {
                PluginContainer c = deja.get();
                return r.ligne("refus-deja-charge", "{plugin}", c.getDescription().getId(), "{version}", version(c),
                    "{jar}", jarDe(c));
            }
        }
        List<Jar> memes = jars.stream().filter(j -> idsDe(d).stream().anyMatch(j::declare)).toList();
        if (memes.size() > 1) {
            return r.ligne("refus-doublon", "{plugin}", id, "{jars}", noms(memes));
        }
        List<String> manquantes = dependancesManquantes(d, disponibles(Set.of(), Set.of()));
        if (!manquantes.isEmpty()) {
            return r.ligne("refus-dependances-manquantes", "{plugin}", id, "{manquants}", String.join(", ", manquantes));
        }
        long debut = System.nanoTime();
        try {
            Installation ins = installer(jar.chemin(), par);
            String ms = ms(debut);
            r.ligne("load-ok", "{plugin}", id, "{version}", version(ins.conteneur()), "{jar}", jar.nom(), "{ms}", ms);
            if (ins.delaiDepasse()) {
                r.ligne("load-init-delai", "{plugin}", id, "{secondes}", String.valueOf(reglages.get().delaiEvenement()));
            }
            logger.info("{} a charge {} {} depuis {} ({} ms)", par, id, version(ins.conteneur()), jar.nom(), ms);
        } catch (EchecChargement e) {
            echec(r, id, e);
            logger.warn("{} : chargement de {} rate ({} : {})", par, id, e.etape, message(e.getCause()));
        }
        return r;
    }

    // ------------------------------------------------------------------ unload

    Rapport decharger(String arg, String par) {
        Rapport r = new Rapport();
        if (!velocite.pret()) {
            return nonSupporte(r);
        }
        if (refuseProtege(arg.toLowerCase(Locale.ROOT), r)) {
            return r;
        }
        PluginContainer c = plugin(arg);
        if (c == null) {
            return r.ligne("refus-inconnu", "{nom}", arg);
        }
        if (refuseAToucher(c, r)) {
            return r;
        }
        String id = c.getDescription().getId();
        Set<String> utilisateurs = utilisateurs(id);
        if (!utilisateurs.isEmpty()) {
            return r.ligne("refus-utilise-unload", "{plugin}", id, "{utilisateurs}", String.join(", ", utilisateurs));
        }
        String version = version(c);
        long debut = System.nanoTime();
        Retrait ret = retirer(c, true);
        String ms = ms(debut);
        r.ligne("unload-ok", "{plugin}", id, "{version}", version, "{ms}", ms, "{ecoutes}", String.valueOf(ret.ecoutes()),
            "{commandes}", liste(ret.commandes()), "{taches}", String.valueOf(ret.taches()));
        avertissements(r, ret);
        nonAttribuees(r);
        logger.info("{} a decharge {} {} ({} ms : {} ecoute(s), commandes {}, {} tache(s))", par, id, version, ms,
            ret.ecoutes(), ret.commandes(), ret.taches());
        return r;
    }

    // ------------------------------------------------------------------ reload

    Rapport recharger(String arg, boolean avecUtilisateurs, String par) {
        Rapport r = new Rapport();
        if (!velocite.pret()) {
            return nonSupporte(r);
        }
        if (refuseProtege(arg.toLowerCase(Locale.ROOT), r)) {
            return r;
        }
        PluginContainer cible = plugin(arg);
        if (cible == null) {
            return r.ligne("refus-inconnu", "{nom}", arg);
        }
        if (refuseAToucher(cible, r)) {
            return r;
        }
        String id = cible.getDescription().getId();
        Set<String> utilisateurs = utilisateurs(id);
        if (!utilisateurs.isEmpty() && !avecUtilisateurs) {
            return r.ligne("refus-utilise-reload", "{plugin}", id, "{utilisateurs}", String.join(", ", utilisateurs));
        }
        Map<String, PluginContainer> ensemble = new LinkedHashMap<>();
        ensemble.put(id, cible);
        for (String u : utilisateurs) {
            PluginContainer c = plugin(u);
            Rapport raison = new Rapport();
            if (c == null || refuseAToucher(c, raison)) {
                r.ligne("refus-utilisateur", "{plugin}", id, "{utilisateur}", u);
                r.lignes.addAll(raison.lignes);
                return r;
            }
            ensemble.put(u, c);
        }

        // Jars sur le disque, cherchés par id : un jar renommé (nouvelle version) est trouvé
        List<Jar> jars;
        try {
            jars = scanner();
        } catch (Throwable e) {
            return r.ligne("erreur-dossier", "{erreur}", message(e));
        }
        Map<String, Jar> nouveaux = new LinkedHashMap<>();
        for (Map.Entry<String, PluginContainer> e : ensemble.entrySet()) {
            String p = e.getKey();
            List<Jar> siens = jars.stream().filter(j -> j.description() != null && j.description().getId().equals(p))
                .toList();
            if (siens.size() > 1) {
                return r.ligne("refus-doublon", "{plugin}", p, "{jars}", noms(siens));
            }
            if (siens.isEmpty()) {
                Path source = e.getValue().getDescription().getSource().orElse(null);
                Optional<Jar> illisible = jars.stream()
                    .filter(j -> j.description() == null && source != null && j.chemin().equals(source)).findFirst();
                if (illisible.isPresent()) {
                    return r.ligne("refus-jar-illisible", "{jar}", illisible.get().nom(), "{erreur}",
                        illisible.get().erreur());
                }
                return r.ligne("refus-pas-de-jar", "{plugin}", p);
            }
            nouveaux.put(p, siens.getFirst());
        }

        // Dépendances des nouveaux jars : chargées hors de l'ensemble, ou rechargées avec lui
        Set<String> anciensIds = new HashSet<>();
        ensemble.values().forEach(c -> anciensIds.addAll(idsDe(c.getDescription())));
        Set<String> nouveauxIds = new HashSet<>();
        nouveaux.values().forEach(j -> nouveauxIds.addAll(idsDe(j.description())));
        Set<String> disponibles = disponibles(anciensIds, nouveauxIds);
        for (Jar j : nouveaux.values()) {
            List<String> manquantes = dependancesManquantes(j.description(), disponibles);
            if (!manquantes.isEmpty()) {
                return r.ligne("refus-dependances-manquantes", "{plugin}", j.description().getId(), "{manquants}",
                    String.join(", ", manquantes));
            }
            for (String nom : idsDe(j.description())) {
                Optional<PluginContainer> autre = proxy.getPluginManager().getPlugin(nom);
                if (autre.isPresent() && !ensemble.containsValue(autre.get())) {
                    return r.ligne("refus-deja-charge", "{plugin}", autre.get().getDescription().getId(),
                        "{version}", version(autre.get()), "{jar}", jarDe(autre.get()));
                }
            }
        }
        List<String> ordreChargement;
        List<String> ordreRetrait;
        try {
            Map<String, Set<String>> depsNouveaux = new TreeMap<>();
            Map<String, Set<String>> fournisNouveaux = new TreeMap<>();
            nouveaux.forEach((p, j) -> {
                depsNouveaux.put(p, idsDependances(j.description()));
                fournisNouveaux.put(p, new HashSet<>(Fournis.de(j.description())));
            });
            ordreChargement = Dependances.ordreDeChargement(depsNouveaux, fournisNouveaux);
            Map<String, Set<String>> depsAnciens = new TreeMap<>();
            Map<String, Set<String>> fournisAnciens = new TreeMap<>();
            ensemble.forEach((p, c) -> {
                depsAnciens.put(p, idsDependances(c.getDescription()));
                fournisAnciens.put(p, new HashSet<>(Fournis.de(c.getDescription())));
            });
            ordreRetrait = new ArrayList<>(Dependances.ordreDeChargement(depsAnciens, fournisAnciens));
            Collections.reverse(ordreRetrait);
        } catch (IllegalStateException e) {
            return r.ligne("refus-circulaire", "{erreur}", e.getMessage());
        }

        // Tout est vérifié : déchargement (utilisateurs d'abord), puis chargement dans l'ordre des dépendances
        String versionAvant = version(cible);
        String jarAvant = jarDe(cible);
        long debut = System.nanoTime();
        List<Retrait> retraits = new ArrayList<>();
        for (String p : ordreRetrait) {
            retraits.add(retirer(ensemble.get(p), true));
        }
        List<String> recharges = new ArrayList<>();
        List<String> rates = new ArrayList<>();
        Set<String> idsRates = new HashSet<>();
        List<Ligne> echecs = new ArrayList<>();
        String versionApres = "?";
        for (String p : ordreChargement) {
            Jar j = nouveaux.get(p);
            List<String> bloquantes = j.description().getDependencies().stream()
                .filter(dep -> !dep.isOptional() && idsRates.contains(dep.getId())).map(PluginDependency::getId).toList();
            if (!bloquantes.isEmpty()) {
                rates.add(p);
                idsRates.addAll(idsDe(j.description()));
                echecs.add(new Ligne("reload-bloque", "{plugin}", p, "{dependances}", String.join(", ", bloquantes)));
                continue;
            }
            try {
                Installation ins = installer(j.chemin(), par);
                recharges.add(p);
                if (p.equals(id)) {
                    versionApres = version(ins.conteneur());
                }
                if (ins.delaiDepasse()) {
                    echecs.add(new Ligne("load-init-delai", "{plugin}", p, "{secondes}",
                        String.valueOf(reglages.get().delaiEvenement())));
                }
            } catch (EchecChargement e) {
                rates.add(p);
                idsRates.addAll(idsDe(j.description()));
                Rapport echec = new Rapport();
                echec(echec, p, e);
                echecs.addAll(echec.lignes);
                logger.warn("{} : rechargement de {} rate ({} : {})", par, p, e.etape, message(e.getCause()));
            }
        }
        String ms = ms(debut);
        Jar jarApres = nouveaux.get(id);
        if (rates.isEmpty()) {
            r.ligne("reload-ok", "{plugin}", id, "{avant}", versionAvant, "{apres}", versionApres, "{jar}",
                jarApres.nom(), "{ms}", ms);
            if (ensemble.size() > 1) {
                List<String> autres = new ArrayList<>(ordreChargement);
                autres.remove(id);
                r.ligne("reload-utilisateurs", "{plugins}", String.join(", ", autres));
            }
        } else {
            r.ligne("reload-partiel", "{plugin}", id, "{decharges}", String.join(", ", ordreRetrait), "{recharges}",
                recharges.isEmpty() ? "aucun" : String.join(", ", recharges), "{rates}", String.join(", ", rates),
                "{ms}", ms);
        }
        r.lignes.addAll(echecs);
        for (Retrait ret : retraits) {
            r.ligne("reload-detail", "{plugin}", ret.plugin(), "{ecoutes}", String.valueOf(ret.ecoutes()), "{commandes}",
                liste(ret.commandes()), "{taches}", String.valueOf(ret.taches()));
            avertissements(r, ret);
        }
        nonAttribuees(r);
        logger.info("{} a recharge {} {} -> {} ({} -> {}, {} ms){}{}", par, id, versionAvant, versionApres, jarAvant,
            jarApres.nom(), ms, ensemble.size() > 1 ? ", avec " + String.join(", ", utilisateurs) : "",
            rates.isEmpty() ? "" : ", non recharges : " + String.join(", ", rates));
        return r;
    }

    // ------------------------------------------------------------------ info, list

    Rapport info(String arg) {
        Rapport r = new Rapport();
        PluginContainer c = plugin(arg);
        if (c == null) {
            if (velocite.pret()) {
                try {
                    List<Jar> designes = designes(scanner(), arg);
                    if (!designes.isEmpty()) {
                        Jar j = designes.getFirst();
                        if (j.description() == null) {
                            return r.ligne("refus-jar-illisible", "{jar}", j.nom(), "{erreur}", j.erreur());
                        }
                        return r.ligne("info-non-charge", "{plugin}", j.description().getId(), "{jar}", j.nom(),
                            "{version}", j.description().getVersion().orElse("?"));
                    }
                } catch (Throwable e) {
                    return r.ligne("erreur-dossier", "{erreur}", message(e));
                }
            }
            return r.ligne("refus-inconnu", "{nom}", arg);
        }
        PluginDescription d = c.getDescription();
        String id = d.getId();
        r.ligne("info-titre", "{plugin}", id, "{nom}", d.getName().orElse(id), "{version}", version(c), "{auteurs}",
            d.getAuthors().isEmpty() ? "?" : String.join(", ", d.getAuthors()));
        Path source = d.getSource().orElse(null);
        if (source == null) {
            r.ligne("info-sans-jar");
        } else {
            EtatFichier avant = fichiers.get(id);
            EtatFichier maintenant = etat(source);
            String cle = maintenant == null ? "info-jar-absent"
                : avant != null && !avant.equals(maintenant) ? "info-jar-modifie" : "info-jar";
            r.ligne(cle, "{jar}", source.getFileName().toString());
        }
        Charge charge = aChaud.get(id);
        r.ligne(charge == null ? "info-charge-demarrage" : "info-charge-a-chaud", "{date}",
            charge == null ? "" : HEURE.format(charge.quand()), "{par}", charge == null ? "" : charge.par());
        List<String> deps = new ArrayList<>();
        for (PluginDependency dep : d.getDependencies()) {
            String texte = dep.getId();
            if (dep.isOptional()) {
                texte += " (facultatif)";
            }
            if (!proxy.getPluginManager().isLoaded(dep.getId())) {
                texte += " (absent)";
            }
            deps.add(texte);
        }
        r.ligne("info-dependances", "{dependances}", deps.isEmpty() ? "aucune" : String.join(", ", deps));
        Set<String> utilisateurs = utilisateurs(id);
        r.ligne("info-utilisateurs", "{utilisateurs}", utilisateurs.isEmpty() ? "aucun" : String.join(", ", utilisateurs));
        String ecoutes = "?";
        if (velocite.pret()) {
            try {
                ecoutes = String.valueOf(velocite.compterEcoutes(c));
            } catch (ReflectiveOperationException | RuntimeException e) {
                // reste « ? »
            }
        }
        Object instance = c.getInstance().orElse(null);
        int taches = 0;
        if (instance != null) {
            try {
                taches = proxy.getScheduler().tasksByPlugin(instance).size();
            } catch (RuntimeException e) {
                // plugin sans instance inscrite
            }
        }
        List<String> commandes = new ArrayList<>();
        for (CommandMeta m : commandesDe(c, instance)) {
            commandes.add("/" + m.getAliases().iterator().next());
        }
        r.ligne("info-contenu", "{ecoutes}", ecoutes, "{taches}", String.valueOf(taches), "{commandes}", liste(commandes));
        if (id.equals(SHPlugman.ID) || reglages.get().jamaisAChaud().contains(id)) {
            r.ligne("info-jamais-a-chaud");
        }
        return r;
    }

    Rapport liste() {
        Rapport r = new Rapport();
        List<PluginContainer> plugins = new ArrayList<>(proxy.getPluginManager().getPlugins());
        plugins.sort(Comparator.comparing(c -> c.getDescription().getId()));
        r.ligne("list-titre", "{nombre}", String.valueOf(plugins.size()));
        Set<String> jamais = reglages.get().jamaisAChaud();
        for (PluginContainer c : plugins) {
            String id = c.getDescription().getId();
            String cle = id.equals(SHPlugman.ID) || jamais.contains(id) ? "list-plugin-jamais"
                : aChaud.containsKey(id) ? "list-plugin-a-chaud" : "list-plugin";
            r.ligne(cle, "{plugin}", id, "{version}", version(c), "{jar}", jarDe(c));
        }
        if (velocite.pret()) {
            try {
                List<String> libres = new ArrayList<>();
                List<String> autres = new ArrayList<>();
                List<String> illisibles = new ArrayList<>();
                for (Jar j : scanner()) {
                    if (j.description() == null) {
                        illisibles.add(j.nom());
                        continue;
                    }
                    Optional<PluginContainer> charge = proxy.getPluginManager().getPlugin(j.description().getId());
                    if (charge.isEmpty()) {
                        libres.add(j.nom() + " (" + j.description().getId() + ")");
                    } else if (!j.chemin().equals(charge.get().getDescription().getSource().orElse(null))) {
                        autres.add(j.nom() + " (" + j.description().getId() + " " + j.description().getVersion().orElse("?")
                            + ")");
                    }
                }
                if (!libres.isEmpty()) {
                    r.ligne("list-jars-libres", "{jars}", String.join(", ", libres));
                }
                if (!autres.isEmpty()) {
                    r.ligne("list-jars-autres", "{jars}", String.join(", ", autres));
                }
                if (!illisibles.isEmpty()) {
                    r.ligne("list-jars-illisibles", "{jars}", String.join(", ", illisibles));
                }
            } catch (Throwable e) {
                r.ligne("erreur-dossier", "{erreur}", message(e));
            }
        } else {
            r.ligne("list-non-supporte", "{manquants}", String.join(", ", velocite.manquants));
        }
        anciens.removeIf(a -> a.chargeur().get() == null);
        if (!anciens.isEmpty()) {
            Map<String, Integer> parPlugin = new TreeMap<>();
            anciens.forEach(a -> parPlugin.merge(a.plugin(), 1, Integer::sum));
            List<String> textes = new ArrayList<>();
            parPlugin.forEach((p, n) -> textes.add(n > 1 ? p + " ×" + n : p));
            r.ligne("list-anciens", "{nombre}", String.valueOf(anciens.size()), "{plugins}", String.join(", ", textes));
        }
        return r;
    }

    // ------------------------------------------------------------------ chargement d'un jar

    /**
     * Crée et inscrit le plugin du jar exactement comme Velocity au démarrage, puis lui livre ProxyInitializeEvent.
     * En cas d'échec, tout ce qui a été fait est défait avant de lever l'exception.
     */
    private Installation installer(Path chemin, String par) throws EchecChargement {
        String etape = "lecture du jar";
        Map<String, CommandMeta> commandesAvant = commandesParAlias();
        List<ClassLoader> chargeursAvant;
        try {
            chargeursAvant = velocite.chargeursDePlugins();
        } catch (ReflectiveOperationException e) {
            throw new EchecChargement(etape, e);
        }
        PluginContainer conteneur = null;
        boolean inscrit = false;
        try {
            Object chargeur = velocite.nouveauChargeur(dossierPlugins);
            PluginDescription candidat = velocite.lireCandidat(chargeur, chemin);
            etape = "chargement des classes";
            PluginDescription description = velocite.creerDescription(chargeur, candidat);
            conteneur = velocite.nouveauConteneur(description);
            etape = "module Guice";
            Module module = velocite.creerModule(chargeur, conteneur);
            etape = "création de l'instance";
            List<PluginContainer> conteneurs = new ArrayList<>();
            for (PluginContainer c : proxy.getPluginManager().getPlugins()) {
                if (c.getDescription().getSource().isPresent()) {
                    conteneurs.add(c);
                }
            }
            conteneurs.add(conteneur);
            velocite.creerPlugin(chargeur, conteneur, module, new ModuleCommun(proxy, conteneurs));
            Object instance = conteneur.getInstance().orElseThrow(() -> new IllegalStateException("aucune instance"));
            etape = "inscription";
            velocite.inscrirePlugin(conteneur);
            inscrit = true;
            velocite.inscrireEcoutes(conteneur, instance);
        } catch (Throwable e) {
            if (inscrit) {
                retirer(conteneur, false);
            } else {
                fermerNouveauxChargeurs(chargeursAvant);
            }
            throw new EchecChargement(etape, e);
        }
        Livraison init = livrer(conteneur, new ProxyInitializeEvent());
        adopterCommandes(conteneur, commandesAvant);
        if (init.erreur() != null) {
            retirer(conteneur, true);
            throw new EchecChargement("ProxyInitializeEvent", init.erreur());
        }
        String id = conteneur.getDescription().getId();
        aChaud.put(id, new Charge(Instant.now(), par));
        noterFichier(id, chemin);
        return new Installation(conteneur, init.delaiDepasse());
    }

    /** Ferme les chargeurs de classes créés par un chargement raté avant l'inscription du plugin. */
    private void fermerNouveauxChargeurs(List<ClassLoader> avant) {
        try {
            for (ClassLoader cl : velocite.chargeursDePlugins()) {
                if (avant.stream().noneMatch(a -> a == cl)) {
                    if (cl instanceof URLClassLoader u) {
                        u.close();
                    }
                    velocite.oublierChargeur(cl);
                }
            }
        } catch (IOException | ReflectiveOperationException | RuntimeException e) {
            logger.warn("Chargeur de classes d'un chargement rate non ferme : {}", message(e));
        }
    }

    /** Les commandes inscrites sans plugin pendant ce chargement sont rattachées au plugin chargé. */
    private void adopterCommandes(PluginContainer conteneur, Map<String, CommandMeta> avant) {
        Set<CommandMeta> nouvelles = Collections.newSetFromMap(new IdentityHashMap<>());
        commandesParAlias().forEach((alias, meta) -> {
            if (meta.getPlugin() == null && avant.get(alias) != meta) {
                nouvelles.add(meta);
            }
        });
        if (!nouvelles.isEmpty()) {
            adoptees.put(conteneur, nouvelles);
        }
    }

    private Map<String, CommandMeta> commandesParAlias() {
        CommandManager cm = proxy.getCommandManager();
        Map<String, CommandMeta> parAlias = new HashMap<>();
        for (String alias : cm.getAliases()) {
            CommandMeta m = cm.getCommandMeta(alias);
            if (m != null) {
                parAlias.put(alias, m);
            }
        }
        return parAlias;
    }

    // ------------------------------------------------------------------ livraison d'un événement à un seul plugin

    /**
     * Appelle les écoutes de ce plugin seul pour cet événement, dans l'ordre de Velocity, sous leurs trois formes
     * (simple, Continuation, EventTask). Une écoute différée a {@code delais.evenement-secondes} pour finir.
     */
    private Livraison livrer(PluginContainer conteneur, Object evenement) {
        String id = conteneur.getDescription().getId();
        String nomEvenement = evenement.getClass().getSimpleName();
        List<Velocite.Inscription> liste;
        try {
            liste = velocite.inscriptions(conteneur, evenement.getClass());
        } catch (ReflectiveOperationException | RuntimeException e) {
            return new Livraison(0, e, false);
        }
        int secondes = reglages.get().delaiEvenement();
        Throwable premiere = null;
        boolean delai = false;
        for (Velocite.Inscription inscription : liste) {
            try {
                EventTask tache = inscription.gestionnaire().executeAsync(evenement);
                if (tache == null) {
                    continue;
                }
                Suite suite = new Suite();
                try {
                    tache.execute(suite);
                } catch (Throwable e) {
                    suite.echec(e);
                }
                if (!suite.fin.await(secondes, TimeUnit.SECONDS)) {
                    delai = true;
                    logger.warn("{} n'a pas fini {} apres {} s", id, nomEvenement, secondes);
                    continue;
                }
                if (suite.erreur != null) {
                    throw suite.erreur;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable e) {
                if (premiere == null) {
                    premiere = e;
                }
                logger.error("Erreur de {} pendant {}", id, nomEvenement, e);
            }
        }
        return new Livraison(liste.size(), premiere, delai);
    }

    /** Continuation d'une écoute différée : reprise une seule fois, comme dans Velocity. */
    private static final class Suite implements Continuation {
        final CountDownLatch fin = new CountDownLatch(1);
        private final AtomicBoolean reprise = new AtomicBoolean();
        volatile Throwable erreur;

        @Override
        public void resume() {
            if (!reprise.compareAndSet(false, true)) {
                throw new IllegalStateException("The continuation can only be resumed once.");
            }
            fin.countDown();
        }

        @Override
        public void resumeWithException(Throwable exception) {
            Objects.requireNonNull(exception, "exception");
            if (!reprise.compareAndSet(false, true)) {
                throw new IllegalStateException("The continuation can only be resumed once.");
            }
            erreur = exception;
            fin.countDown();
        }

        void echec(Throwable e) {
            if (reprise.compareAndSet(false, true)) {
                erreur = e;
                fin.countDown();
            }
        }
    }

    // ------------------------------------------------------------------ déchargement d'un plugin

    /**
     * Retire tout ce que le plugin a inscrit auprès du proxy, dans l'ordre de l'arrêt du proxy : ProxyShutdownEvent à
     * lui seul, écoutes, commandes, tâches, exécuteur, gestionnaire de plugins, chargeur de classes. Chaque étape est
     * faite même si une autre échoue ; ce qui reste est rendu dans {@link Retrait#restes}.
     */
    private Retrait retirer(PluginContainer c, boolean livrerArret) {
        PluginDescription d = c.getDescription();
        String id = d.getId();
        Object instance = c.getInstance().orElse(null);
        ClassLoader chargeur = instance == null ? null : instance.getClass().getClassLoader();
        String paquet = instance == null ? null : instance.getClass().getPackageName();
        List<String> restes = new ArrayList<>();
        Throwable erreurArret = null;
        boolean arretLong = false;
        if (livrerArret) {
            Livraison arret = livrer(c, new ProxyShutdownEvent());
            erreurArret = arret.erreur();
            arretLong = arret.delaiDepasse();
        }

        int ecoutes = 0;
        try {
            ecoutes = velocite.compterEcoutes(c);
            proxy.getEventManager().unregisterListeners(c);
            int restantes = velocite.compterEcoutes(c);
            if (restantes > 0) {
                restes.add(restantes + " écoute(s)");
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            restes.add("écoutes (" + message(e) + ")");
        }

        CommandManager cm = proxy.getCommandManager();
        List<String> commandes = new ArrayList<>();
        List<CommandMeta> siennes = commandesDe(c, instance);
        adoptees.remove(c);
        for (CommandMeta m : siennes) {
            try {
                cm.unregister(m);
                commandes.add("/" + m.getAliases().iterator().next());
            } catch (RuntimeException e) {
                restes.add("/" + m.getAliases().iterator().next() + " (" + message(e) + ")");
            }
        }
        for (CommandMeta m : siennes) {
            for (String alias : m.getAliases()) {
                if (cm.getCommandMeta(alias) == m) {
                    restes.add("/" + alias);
                }
            }
        }

        int taches = 0;
        if (instance != null) {
            try {
                Collection<ScheduledTask> liste = proxy.getScheduler().tasksByPlugin(instance);
                for (ScheduledTask t : liste) {
                    t.cancel();
                }
                taches = liste.size();
                Collection<ScheduledTask> encore = proxy.getScheduler().tasksByPlugin(instance);
                if (!encore.isEmpty()) {
                    encore.forEach(ScheduledTask::cancel);
                    velocite.oublierTaches(instance);
                }
            } catch (RuntimeException e) {
                restes.add("tâches (" + message(e) + ")");
            }
        }

        boolean force = false;
        if (velocite.aUnExecuteur(c)) {
            ExecutorService executeur = c.getExecutorService();
            executeur.shutdown();
            try {
                if (!executeur.awaitTermination(reglages.get().delaiTaches(), TimeUnit.SECONDS)) {
                    executeur.shutdownNow();
                    force = true;
                    if (!executeur.awaitTermination(2, TimeUnit.SECONDS)) {
                        restes.add("exécuteur (tâches qui ne s'arrêtent pas)");
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executeur.shutdownNow();
            }
        }

        try {
            velocite.retirerDuGestionnaire(c, instance);
        } catch (ReflectiveOperationException | RuntimeException e) {
            restes.add("liste des plugins (" + message(e) + ")");
        }
        if (proxy.getPluginManager().getPlugin(id).orElse(null) == c) {
            restes.add("liste des plugins");
        }

        velocite.nettoyerCaches(chargeur);
        if (chargeur != null && velocite.estChargeurDePlugin(chargeur)) {
            try {
                ((URLClassLoader) chargeur).close();
                velocite.oublierChargeur(chargeur);
            } catch (IOException | ReflectiveOperationException | RuntimeException e) {
                restes.add("chargeur de classes (" + message(e) + ")");
            }
            anciens.removeIf(a -> a.chargeur().get() == null);
            anciens.add(new Ancien(id, new WeakReference<>(chargeur)));
        }
        List<String> fils = filsRestants(chargeur, paquet, d);
        aChaud.remove(id);
        fichiers.remove(id);
        return new Retrait(id, ecoutes, commandes, taches, erreurArret, arretLong, force, fils, restes);
    }

    /** Commandes du proxy rattachées à ce plugin : par le plugin de leur CommandMeta, ou adoptées à son chargement. */
    private List<CommandMeta> commandesDe(PluginContainer c, Object instance) {
        Set<CommandMeta> adoptes = adoptees.getOrDefault(c, Set.of());
        Set<CommandMeta> siennes = Collections.newSetFromMap(new IdentityHashMap<>());
        List<CommandMeta> liste = new ArrayList<>();
        for (CommandMeta m : commandesParAlias().values()) {
            Object p = m.getPlugin();
            if ((p == c || (instance != null && p == instance) || adoptes.contains(m)) && siennes.add(m)) {
                liste.add(m);
            }
        }
        liste.sort(Comparator.comparing(m -> m.getAliases().iterator().next()));
        return liste;
    }

    /**
     * Fils encore actifs qui appartiennent au plugin : nommés comme lui, créés avec son chargeur de classes ou en
     * train d'exécuter son code. Laisse une seconde aux fils qu'il vient d'arrêter pour finir.
     */
    private List<String> filsRestants(ClassLoader chargeur, String paquet, PluginDescription d) {
        if (chargeur == null) {
            return List.of();
        }
        String id = d.getId().toLowerCase(Locale.ROOT);
        String nom = d.getName().orElse(id).toLowerCase(Locale.ROOT);
        String prefixe = paquet == null || paquet.isEmpty() ? null : paquet + ".";
        List<String> fils = new ArrayList<>();
        for (int essai = 0; essai < 10; essai++) {
            fils.clear();
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread t = e.getKey();
                if (t == Thread.currentThread() || !t.isAlive()) {
                    continue;
                }
                String n = t.getName().toLowerCase(Locale.ROOT);
                boolean sien = t.getContextClassLoader() == chargeur || t.getClass().getClassLoader() == chargeur
                    || n.contains(id) || n.contains(nom);
                if (!sien && prefixe != null) {
                    for (StackTraceElement f : e.getValue()) {
                        if (f.getClassName().startsWith(prefixe)) {
                            sien = true;
                            break;
                        }
                    }
                }
                if (sien) {
                    fils.add(t.getName());
                }
            }
            if (fils.isEmpty()) {
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fils.sort(null);
        return fils;
    }

    // ------------------------------------------------------------------ vérifications

    private boolean refuseProtege(String id, Rapport r) {
        if (id.equals(SHPlugman.ID)) {
            r.ligne("refus-lui-meme");
            return true;
        }
        if (reglages.get().jamaisAChaud().contains(id)) {
            r.ligne("refus-jamais-a-chaud", "{plugin}", id);
            return true;
        }
        return false;
    }

    /** Refuse SHPlugman, la liste jamais-a-chaud, Velocity lui-même et tout plugin qui ne vient pas d'un jar Java. */
    private boolean refuseAToucher(PluginContainer c, Rapport r) {
        String id = c.getDescription().getId();
        if (refuseProtege(id, r)) {
            return true;
        }
        Object instance = c.getInstance().orElse(null);
        if (!velocite.estConteneurJava(c) || c.getDescription().getSource().isEmpty() || instance == null
            || !velocite.estChargeurDePlugin(instance.getClass().getClassLoader())) {
            r.ligne("refus-pas-un-jar", "{plugin}", id);
            return true;
        }
        return false;
    }

    /** Plugins chargés qui dépendent de celui-ci (dépendance obligatoire ou facultative), directement ou non. */
    private Set<String> utilisateurs(String id) {
        Map<String, Set<String>> charges = new HashMap<>();
        Map<String, Set<String>> fournis = new HashMap<>();
        for (PluginContainer c : proxy.getPluginManager().getPlugins()) {
            charges.put(c.getDescription().getId(), idsDependances(c.getDescription()));
            fournis.put(c.getDescription().getId(), new HashSet<>(Fournis.de(c.getDescription())));
        }
        return Dependances.utilisateurs(id, charges, fournis);
    }

    /** Ids (et ids fournis) des plugins chargés, sans {@code retires}, plus {@code ajoutes}. */
    private Set<String> disponibles(Set<String> retires, Set<String> ajoutes) {
        Set<String> ids = new HashSet<>();
        for (PluginContainer c : proxy.getPluginManager().getPlugins()) {
            for (String nom : idsDe(c.getDescription())) {
                if (!retires.contains(nom)) {
                    ids.add(nom);
                }
            }
        }
        ids.addAll(ajoutes);
        return ids;
    }

    private static List<String> dependancesManquantes(PluginDescription d, Set<String> disponibles) {
        List<String> manquantes = new ArrayList<>();
        for (PluginDependency dep : d.getDependencies()) {
            if (!dep.isOptional() && !disponibles.contains(dep.getId())) {
                manquantes.add(dep.getId());
            }
        }
        return manquantes;
    }

    private static Set<String> idsDependances(PluginDescription d) {
        Set<String> ids = new TreeSet<>();
        d.getDependencies().forEach(dep -> ids.add(dep.getId()));
        return ids;
    }

    private static Set<String> idsDe(PluginDescription d) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(d.getId());
        ids.addAll(Fournis.de(d));
        return ids;
    }

    private PluginContainer plugin(String nom) {
        return proxy.getPluginManager().getPlugin(nom.toLowerCase(Locale.ROOT)).orElse(null);
    }

    // ------------------------------------------------------------------ jars de plugins/

    /**
     * Lit chaque jar de plugins/ avec le chargeur de Velocity (mêmes contrôles qu'au démarrage). Un jar déjà lu et
     * inchangé (même fichier, taille, date) n'est pas relu.
     */
    private List<Jar> scanner() throws Throwable {
        Object chargeur = velocite.nouveauChargeur(dossierPlugins);
        List<Jar> jars = new ArrayList<>();
        Set<Path> vus = new HashSet<>();
        try (DirectoryStream<Path> dossier = Files.newDirectoryStream(dossierPlugins,
            p -> p.toFile().isFile() && p.toString().endsWith(".jar"))) {
            for (Path p : dossier) {
                EtatFichier etat = etat(p);
                if (etat == null) {
                    continue;
                }
                vus.add(p);
                Jar jar = cacheJars.get(p);
                if (jar == null || !Objects.equals(jar.cle(), etat.cle()) || jar.taille() != etat.taille()
                    || jar.modifie() != etat.modifie()) {
                    try {
                        jar = new Jar(p, etat.cle(), etat.taille(), etat.modifie(), velocite.lireCandidat(chargeur, p), null);
                    } catch (Throwable e) {
                        jar = new Jar(p, etat.cle(), etat.taille(), etat.modifie(), null, message(e));
                    }
                    cacheJars.put(p, jar);
                }
                jars.add(jar);
            }
        }
        cacheJars.keySet().retainAll(vus);
        jars.sort(Comparator.comparing(Jar::nom, String.CASE_INSENSITIVE_ORDER));
        List<String> suggestions = new ArrayList<>();
        for (Jar j : jars) {
            if (j.description() != null && !proxy.getPluginManager().isLoaded(j.description().getId())) {
                suggestions.add(j.nom());
                suggestions.add(j.description().getId());
            }
        }
        suggestionsJars = List.copyOf(suggestions);
        return jars;
    }

    /** Jars désignés par un nom de fichier (avec ou sans .jar) ou, à défaut, par un id de plugin. */
    private static List<Jar> designes(List<Jar> jars, String arg) {
        for (Jar j : jars) {
            if (j.nom().equalsIgnoreCase(arg) || j.nom().equalsIgnoreCase(arg + ".jar")) {
                return List.of(j);
            }
        }
        String id = arg.toLowerCase(Locale.ROOT);
        return jars.stream().filter(j -> j.declare(id)).toList();
    }

    private void noterFichier(String id, Path source) {
        EtatFichier etat = etat(source);
        if (etat != null) {
            fichiers.put(id, etat);
        }
    }

    private static EtatFichier etat(Path p) {
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
            return new EtatFichier(a.fileKey(), a.size(), a.lastModifiedTime().toMillis());
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ textes

    private Rapport nonSupporte(Rapport r) {
        return r.ligne("non-supporte", "{version}", proxy.getVersion().getVersion(), "{manquants}",
            String.join(", ", velocite.manquants));
    }

    private static void echec(Rapport r, String id, EchecChargement e) {
        if (e.etape.equals("ProxyInitializeEvent")) {
            r.ligne("load-init-erreur", "{plugin}", id, "{erreur}", message(e.getCause()));
        } else {
            r.ligne("load-echec", "{plugin}", id, "{etape}", e.etape, "{erreur}", message(e.getCause()));
        }
    }

    private void avertissements(Rapport r, Retrait ret) {
        if (ret.erreurArret() != null) {
            r.ligne("unload-arret-erreur", "{plugin}", ret.plugin(), "{erreur}", message(ret.erreurArret()));
        }
        if (ret.arretTropLong()) {
            r.ligne("unload-arret-delai", "{plugin}", ret.plugin(), "{secondes}",
                String.valueOf(reglages.get().delaiEvenement()));
        }
        if (ret.executeurForce()) {
            r.ligne("unload-taches-interrompues", "{plugin}", ret.plugin(), "{secondes}",
                String.valueOf(reglages.get().delaiTaches()));
        }
        if (!ret.fils().isEmpty()) {
            List<String> affiches = ret.fils().size() > FILS_AFFICHES
                ? new ArrayList<>(ret.fils().subList(0, FILS_AFFICHES)) : new ArrayList<>(ret.fils());
            if (ret.fils().size() > FILS_AFFICHES) {
                affiches.add("+" + (ret.fils().size() - FILS_AFFICHES));
            }
            r.ligne("unload-fils-restants", "{plugin}", ret.plugin(), "{fils}", String.join(", ", affiches));
            logger.warn("{} laisse {} fil(s) actif(s) : {}", ret.plugin(), ret.fils().size(), ret.fils());
        }
        if (!ret.restes().isEmpty()) {
            r.ligne("unload-restes", "{plugin}", ret.plugin(), "{restes}", String.join(", ", ret.restes()));
            logger.warn("{} : non retire(s) : {}", ret.plugin(), ret.restes());
        }
    }

    /** Commandes du proxy qui ne disent pas à quel plugin elles appartiennent : laissées en place, signalées. */
    private void nonAttribuees(Rapport r) {
        Set<CommandMeta> adoptes = Collections.newSetFromMap(new IdentityHashMap<>());
        synchronized (adoptees) {
            adoptees.values().forEach(adoptes::addAll);
        }
        Set<String> sans = new TreeSet<>();
        CommandManager cm = proxy.getCommandManager();
        for (String alias : cm.getAliases()) {
            CommandMeta m = cm.getCommandMeta(alias);
            if (m == null || m.getPlugin() == null && !adoptes.contains(m)) {
                sans.add("/" + alias);
            }
        }
        if (!sans.isEmpty()) {
            r.ligne("commandes-non-attribuees", "{nombre}", String.valueOf(sans.size()), "{commandes}",
                String.join(", ", sans));
        }
    }

    private static String version(PluginContainer c) {
        return c.getDescription().getVersion().orElse("?");
    }

    private static String jarDe(PluginContainer c) {
        return c.getDescription().getSource().map(p -> p.getFileName().toString()).orElse("Velocity");
    }

    private static String noms(List<Jar> jars) {
        List<String> noms = new ArrayList<>();
        jars.forEach(j -> noms.add(j.nom()));
        return String.join(", ", noms);
    }

    private static String liste(List<String> elements) {
        return elements.isEmpty() ? "aucune" : String.join(" ", elements);
    }

    private static String ms(long debut) {
        return String.valueOf(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut));
    }

    /** Une ligne lisible pour une erreur : la cause d'origine (Guice, réflexion), son type et son message. */
    static String message(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t && (t instanceof ProvisionException
            || t instanceof CreationException || t instanceof InvocationTargetException
            || t instanceof ExecutionException || t instanceof EchecChargement)) {
            t = t.getCause();
        }
        String texte = t.getMessage();
        if (texte == null || texte.isBlank()) {
            return t.getClass().getSimpleName();
        }
        // Sans point final : le message qui l'entoure a déjà le sien
        String ligne = texte.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse(texte)
            .replaceAll("[.\\s]+$", "");
        if (ligne.length() > 200) {
            ligne = ligne.substring(0, 200) + "…";
        }
        return t.getClass().getSimpleName() + " : " + ligne;
    }
}
