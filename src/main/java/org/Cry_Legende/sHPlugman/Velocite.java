package org.Cry_Legende.sHPlugman;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multimap;
import com.google.inject.Module;
import com.velocitypowered.api.event.EventHandler;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginDescription;
import com.velocitypowered.api.proxy.ProxyServer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReadWriteLock;

/**
 * Accès à l'intérieur de Velocity, là où l'API ne suffit pas : le chargeur Java des plugins, les listes du gestionnaire
 * de plugins, les écoutes du gestionnaire d'événements. Tout est cherché une seule fois, au démarrage. S'il manque un
 * seul élément requis, {@link #manquants} le nomme et aucune opération ne touche un plugin.
 * <p>
 * Les éléments de nettoyage (caches qui gardent en mémoire les classes d'un plugin déchargé) sont facultatifs : sans
 * eux, un plugin déchargé reste en mémoire un peu plus longtemps, rien de plus.
 */
final class Velocite {

    private static final String PROXY = "com.velocitypowered.proxy.";

    /** Une écoute d'un plugin, dans l'ordre où Velocity l'appelle. */
    record Inscription(short ordre, EventHandler<Object> gestionnaire) {
    }

    /** Éléments requis introuvables dans ce Velocity : vide quand tout est là. */
    final List<String> manquants = new ArrayList<>();
    /** Éléments de nettoyage introuvables (facultatifs). */
    final List<String> nettoyagesAbsents = new ArrayList<>();

    private final ProxyServer proxy;
    private final ClassLoader chargeurProxy;

    // Chargeur Java des plugins
    private Constructor<?> nouveauChargeur;
    private Method lireCandidat;
    private Method creerDescription;
    private Method creerModule;
    private Method creerPlugin;
    // Conteneur
    private Class<?> classeConteneur;
    private Constructor<?> nouveauConteneur;
    private Method aUnExecuteur;
    // Gestionnaire de plugins
    private Method inscrirePlugin;
    private Field plugins;
    private Field pluginsParId;
    private Field pluginsParInstance;
    // Chargeurs de classes des plugins
    private Class<?> classeChargeurPlugin;
    private Field chargeursPlugins;
    // Gestionnaire d'événements
    private Method inscrireEcoutes;
    private Field ecoutesParType;
    private Field verrouEcoutes;
    private Field inscriptionPlugin;
    private Field inscriptionOrdre;
    private Field inscriptionType;
    private Field inscriptionGestionnaire;
    // Nettoyage (facultatif)
    private Method vueCache;
    private Field cacheEcoutes;
    private Field cacheMethodes;
    private Field suiviTypes;
    private Field typesAmis;
    private Field tachesParPlugin;

    private Velocite(ProxyServer proxy) {
        this.proxy = proxy;
        this.chargeurProxy = proxy.getClass().getClassLoader();
    }

    /** Cherche tout ce dont SHPlugman a besoin dans le Velocity en marche. */
    static Velocite resoudre(ProxyServer proxy) {
        Velocite v = new Velocite(proxy);
        v.chercher();
        return v;
    }

    boolean pret() {
        return manquants.isEmpty();
    }

    private void chercher() {
        Class<?> chargeurJava = classe("plugin.loader.java.JavaPluginLoader", true);
        nouveauChargeur = constructeur(chargeurJava, ProxyServer.class, Path.class);
        lireCandidat = methode(chargeurJava, "loadCandidate", true, Path.class);
        creerDescription = methode(chargeurJava, "createPluginFromCandidate", true, PluginDescription.class);
        creerModule = methode(chargeurJava, "createModule", true, PluginContainer.class);
        creerPlugin = methode(chargeurJava, "createPlugin", true, PluginContainer.class, Module[].class);

        classeConteneur = classe("plugin.loader.VelocityPluginContainer", true);
        nouveauConteneur = constructeur(classeConteneur, PluginDescription.class);
        aUnExecuteur = methode(classeConteneur, "hasExecutorService", true);

        Class<?> gestionnaire = classe("plugin.VelocityPluginManager", true);
        verifierInstance(gestionnaire, proxy.getPluginManager(), "gestionnaire de plugins");
        inscrirePlugin = methode(gestionnaire, "registerPlugin", true, PluginContainer.class);
        plugins = champ(gestionnaire, "plugins", Set.class, false, true);
        pluginsParId = champ(gestionnaire, "pluginsById", Map.class, false, true);
        pluginsParInstance = champ(gestionnaire, "pluginInstances", Map.class, false, true);

        classeChargeurPlugin = classe("plugin.PluginClassLoader", true);
        chargeursPlugins = champ(classeChargeurPlugin, "loaders", Set.class, true, true);

        Class<?> evenements = classe("event.VelocityEventManager", true);
        verifierInstance(evenements, proxy.getEventManager(), "gestionnaire d'événements");
        inscrireEcoutes = methode(evenements, "registerInternally", true, PluginContainer.class, Object.class);
        ecoutesParType = champ(evenements, "handlersByType", Multimap.class, false, true);
        verrouEcoutes = champ(evenements, "lock", ReadWriteLock.class, false, true);
        Class<?> inscription = classe("event.VelocityEventManager$HandlerRegistration", true);
        inscriptionPlugin = champ(inscription, "plugin", PluginContainer.class, false, true);
        inscriptionOrdre = champ(inscription, "order", short.class, false, true);
        inscriptionType = champ(inscription, "eventType", Class.class, false, true);
        inscriptionGestionnaire = champ(inscription, "handler", EventHandler.class, false, true);

        // Nettoyage : caches qui retiennent les classes d'un plugin déchargé jusqu'à leur prochain tri
        Class<?> cache = classeExterne("com.github.benmanes.caffeine.cache.Cache");
        if (cache != null) {
            vueCache = methode(cache, "asMap", false);
        }
        cacheEcoutes = champ(evenements, "handlersCache", Object.class, false, false);
        cacheMethodes = champ(evenements, "untargetedMethodHandlers", Object.class, false, false);
        suiviTypes = champ(evenements, "eventTypeTracker", Object.class, false, false);
        typesAmis = champ(classe("event.EventTypeTracker", false), "friends", ConcurrentMap.class, false, false);
        Class<?> planificateur = classe("scheduler.VelocityScheduler", false);
        if (planificateur != null && planificateur.isInstance(proxy.getScheduler())) {
            tachesParPlugin = champ(planificateur, "tasksByPlugin", Multimap.class, false, false);
        } else if (planificateur != null) {
            nettoyagesAbsents.add("planificateur de Velocity");
        }
    }

    // ------------------------------------------------------------------ chargement

    /** Chargeur Java de Velocity, comme celui du démarrage, sur le dossier des plugins. */
    Object nouveauChargeur(Path dossierPlugins) throws Throwable {
        try {
            return nouveauChargeur.newInstance(proxy, dossierPlugins);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** Lit velocity-plugin.json et vérifie l'id, la classe principale et les dépendances, comme au démarrage. */
    PluginDescription lireCandidat(Object chargeur, Path jar) throws Throwable {
        return (PluginDescription) appeler(lireCandidat, chargeur, jar);
    }

    /** Crée le chargeur de classes du plugin et charge sa classe principale. */
    PluginDescription creerDescription(Object chargeur, PluginDescription candidat) throws Throwable {
        return (PluginDescription) appeler(creerDescription, chargeur, candidat);
    }

    PluginContainer nouveauConteneur(PluginDescription description) throws Throwable {
        try {
            return (PluginContainer) nouveauConteneur.newInstance(description);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** Module Guice propre au plugin : Logger, ComponentLogger, @DataDirectory, PluginDescription, PluginContainer. */
    Module creerModule(Object chargeur, PluginContainer conteneur) throws Throwable {
        return (Module) appeler(creerModule, chargeur, conteneur);
    }

    /** Crée l'injecteur Guice et l'instance du plugin, puis la pose dans le conteneur. */
    void creerPlugin(Object chargeur, PluginContainer conteneur, Module... modules) throws Throwable {
        appeler(creerPlugin, chargeur, conteneur, modules);
    }

    void inscrirePlugin(PluginContainer conteneur) throws Throwable {
        appeler(inscrirePlugin, proxy.getPluginManager(), conteneur);
    }

    /** Inscrit les méthodes @Subscribe de l'instance, comme Velocity le fait au démarrage. */
    void inscrireEcoutes(PluginContainer conteneur, Object instance) throws Throwable {
        appeler(inscrireEcoutes, proxy.getEventManager(), conteneur, instance);
    }

    /** Vrai pour un conteneur de plugin Java (le seul genre que SHPlugman décharge). */
    boolean estConteneurJava(PluginContainer conteneur) {
        return classeConteneur != null && classeConteneur.isInstance(conteneur);
    }

    boolean estChargeurDePlugin(ClassLoader chargeur) {
        return classeChargeurPlugin != null && classeChargeurPlugin.isInstance(chargeur);
    }

    boolean aUnExecuteur(PluginContainer conteneur) {
        try {
            return estConteneurJava(conteneur) && (boolean) appeler(aUnExecuteur, conteneur);
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ écoutes

    /** Écoutes de ce plugin pour ce type d'événement, dans l'ordre d'appel de Velocity (priorité décroissante). */
    @SuppressWarnings("unchecked")
    List<Inscription> inscriptions(PluginContainer conteneur, Class<?> evenement) throws ReflectiveOperationException {
        List<Inscription> liste = new ArrayList<>();
        ReadWriteLock verrou = (ReadWriteLock) verrouEcoutes.get(proxy.getEventManager());
        Multimap<Class<?>, Object> parType = (Multimap<Class<?>, Object>) ecoutesParType.get(proxy.getEventManager());
        verrou.readLock().lock();
        try {
            for (Object inscription : parType.values()) {
                if (inscriptionPlugin.get(inscription) == conteneur
                    && ((Class<?>) inscriptionType.get(inscription)).isAssignableFrom(evenement)) {
                    liste.add(new Inscription(inscriptionOrdre.getShort(inscription),
                        (EventHandler<Object>) inscriptionGestionnaire.get(inscription)));
                }
            }
        } finally {
            verrou.readLock().unlock();
        }
        // Tri stable, comme Velocity : la priorité la plus haute d'abord
        liste.sort(Comparator.comparingInt((Inscription i) -> i.ordre()).reversed());
        return liste;
    }

    /** Nombre d'écoutes inscrites au nom de ce plugin, tous événements confondus. */
    @SuppressWarnings("unchecked")
    int compterEcoutes(PluginContainer conteneur) throws ReflectiveOperationException {
        ReadWriteLock verrou = (ReadWriteLock) verrouEcoutes.get(proxy.getEventManager());
        Multimap<Class<?>, Object> parType = (Multimap<Class<?>, Object>) ecoutesParType.get(proxy.getEventManager());
        int n = 0;
        verrou.readLock().lock();
        try {
            for (Object inscription : parType.values()) {
                if (inscriptionPlugin.get(inscription) == conteneur) {
                    n++;
                }
            }
        } finally {
            verrou.readLock().unlock();
        }
        return n;
    }

    // ------------------------------------------------------------------ retrait

    /** Retire le plugin des trois listes du gestionnaire de plugins (par id et ids fournis, par instance, liste). */
    void retirerDuGestionnaire(PluginContainer conteneur, Object instance) throws ReflectiveOperationException {
        Object gestionnaire = proxy.getPluginManager();
        ((Map<?, ?>) pluginsParId.get(gestionnaire)).values().removeIf(c -> c == conteneur);
        if (instance != null) {
            ((Map<?, ?>) pluginsParInstance.get(gestionnaire)).remove(instance);
        }
        ((Set<?>) plugins.get(gestionnaire)).remove(conteneur);
    }

    /** Chargeurs de classes de plugins connus de Velocity (registre statique où chacun cherche les classes des autres). */
    List<ClassLoader> chargeursDePlugins() throws ReflectiveOperationException {
        List<ClassLoader> liste = new ArrayList<>();
        for (Object o : (Set<?>) chargeursPlugins.get(null)) {
            liste.add((ClassLoader) o);
        }
        return liste;
    }

    /** Retire un chargeur du registre statique s'il y est encore après sa fermeture. */
    boolean oublierChargeur(ClassLoader chargeur) throws ReflectiveOperationException {
        return ((Set<?>) chargeursPlugins.get(null)).remove(chargeur);
    }

    /** Retire les tâches restées au nom de l'instance dans le planificateur (déjà annulées). */
    int oublierTaches(Object instance) {
        if (tachesParPlugin == null) {
            return 0;
        }
        try {
            Multimap<?, ?> taches = (Multimap<?, ?>) tachesParPlugin.get(proxy.getScheduler());
            synchronized (taches) {
                return taches.removeAll(instance).size();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0;
        }
    }

    /**
     * Vide des caches du gestionnaire d'événements ce qui vient de ce chargeur de classes : méthodes d'écoute, types
     * d'événements propres au plugin. Velocity les trierait de lui-même plus tard ; les retirer tout de suite laisse
     * le ramasse-miettes libérer le plugin dès son prochain passage. Rend le nombre d'entrées retirées.
     */
    @SuppressWarnings("unchecked")
    int nettoyerCaches(ClassLoader chargeur) {
        if (chargeur == null) {
            return 0;
        }
        int retires = 0;
        Object evenements = proxy.getEventManager();
        try {
            if (vueCache != null && cacheMethodes != null) {
                Map<Object, Object> methodes = (Map<Object, Object>) vueCache.invoke(cacheMethodes.get(evenements));
                int avant = methodes.size();
                methodes.keySet().removeIf(m -> m instanceof Method methode
                    && methode.getDeclaringClass().getClassLoader() == chargeur);
                retires += avant - methodes.size();
            }
            if (vueCache != null && cacheEcoutes != null) {
                Map<Object, Object> parType = (Map<Object, Object>) vueCache.invoke(cacheEcoutes.get(evenements));
                int avant = parType.size();
                parType.keySet().removeIf(t -> t instanceof Class<?> c && c.getClassLoader() == chargeur);
                retires += avant - parType.size();
            }
            if (suiviTypes != null && typesAmis != null) {
                ConcurrentMap<Class<?>, Set<Class<?>>> amis =
                    (ConcurrentMap<Class<?>, Set<Class<?>>>) typesAmis.get(suiviTypes.get(evenements));
                int avant = amis.size();
                amis.keySet().removeIf(c -> c.getClassLoader() == chargeur);
                retires += avant - amis.size();
                for (Map.Entry<Class<?>, Set<Class<?>>> e : amis.entrySet()) {
                    if (e.getValue().stream().anyMatch(c -> c.getClassLoader() == chargeur)) {
                        amis.computeIfPresent(e.getKey(), (k, v) -> ImmutableSet.copyOf(
                            v.stream().filter(c -> c.getClassLoader() != chargeur).toList()));
                        retires++;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Nettoyage facultatif : Velocity triera ces caches lui-même
        }
        return retires;
    }

    // ------------------------------------------------------------------ recherche

    private Class<?> classe(String nom, boolean requis) {
        try {
            return Class.forName(PROXY + nom, false, chargeurProxy);
        } catch (ClassNotFoundException | LinkageError e) {
            (requis ? manquants : nettoyagesAbsents).add(nom.substring(nom.lastIndexOf('.') + 1));
            return null;
        }
    }

    private Class<?> classeExterne(String nom) {
        try {
            return Class.forName(nom, false, chargeurProxy);
        } catch (ClassNotFoundException | LinkageError e) {
            nettoyagesAbsents.add(nom.substring(nom.lastIndexOf('.') + 1));
            return null;
        }
    }

    private Constructor<?> constructeur(Class<?> c, Class<?>... types) {
        if (c == null) {
            return null;
        }
        try {
            Constructor<?> k = c.getDeclaredConstructor(types);
            k.setAccessible(true);
            return k;
        } catch (NoSuchMethodException | RuntimeException e) {
            manquants.add(c.getSimpleName() + "(" + noms(types) + ")");
            return null;
        }
    }

    private Method methode(Class<?> c, String nom, boolean requis, Class<?>... types) {
        if (c == null) {
            return null;
        }
        try {
            Method m = c.getDeclaredMethod(nom, types);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException | RuntimeException e) {
            (requis ? manquants : nettoyagesAbsents).add(c.getSimpleName() + "#" + nom + "(" + noms(types) + ")");
            return null;
        }
    }

    private Field champ(Class<?> c, String nom, Class<?> type, boolean statique, boolean requis) {
        if (c == null) {
            return null;
        }
        List<String> absents = requis ? manquants : nettoyagesAbsents;
        try {
            Field f = c.getDeclaredField(nom);
            if (!type.isAssignableFrom(f.getType()) && !(type == Object.class)
                || Modifier.isStatic(f.getModifiers()) != statique) {
                absents.add(c.getSimpleName() + "." + nom + " (type " + f.getType().getSimpleName() + ")");
                return null;
            }
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException | RuntimeException e) {
            absents.add(c.getSimpleName() + "." + nom);
            return null;
        }
    }

    private void verifierInstance(Class<?> c, Object instance, String nom) {
        if (c != null && !c.isInstance(instance)) {
            manquants.add(nom + " (" + instance.getClass().getName() + ")");
        }
    }

    private static String noms(Class<?>... types) {
        List<String> noms = new ArrayList<>();
        for (Class<?> t : types) {
            noms.add(t.getSimpleName());
        }
        return String.join(", ", noms);
    }

    private static Object appeler(Method m, Object cible, Object... arguments) throws Throwable {
        try {
            return m.invoke(cible, arguments);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
