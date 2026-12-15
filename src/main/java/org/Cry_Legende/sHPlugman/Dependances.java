package org.Cry_Legende.sHPlugman;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Ordre des plugins d'après leurs dépendances. Ne connaît que des ids : testable sans proxy. */
final class Dependances {

    private Dependances() {
    }

    /**
     * Plugins qui dépendent de {@code cible}, directement ou par d'autres, parmi {@code charges}.
     *
     * @param charges id de chaque plugin chargé → ids dont il dépend (obligatoires et facultatifs)
     * @param fournis id de chaque plugin chargé → ids qu'il fournit en plus du sien
     */
    static Set<String> utilisateurs(String cible, Map<String, Set<String>> charges, Map<String, Set<String>> fournis) {
        Set<String> trouves = new TreeSet<>();
        List<String> aVoir = new ArrayList<>(List.of(cible));
        while (!aVoir.isEmpty()) {
            String courant = aVoir.removeLast();
            Set<String> noms = new LinkedHashSet<>();
            noms.add(courant);
            noms.addAll(fournis.getOrDefault(courant, Set.of()));
            charges.forEach((id, deps) -> {
                if (!id.equals(cible) && !trouves.contains(id) && deps.stream().anyMatch(noms::contains)) {
                    trouves.add(id);
                    aVoir.add(id);
                }
            });
        }
        return trouves;
    }

    /**
     * Ordre de chargement : chaque plugin après ceux dont il dépend dans l'ensemble. Les dépendances hors de
     * l'ensemble sont ignorées. Ordre alphabétique à égalité, comme Velocity au démarrage.
     *
     * @throws IllegalStateException en cas de dépendance circulaire
     */
    static List<String> ordreDeChargement(Map<String, ? extends Collection<String>> deps,
                                          Map<String, ? extends Collection<String>> fournis) {
        Map<String, String> parNom = new HashMap<>();
        Map<String, Collection<String>> tri = new TreeMap<>(deps);
        tri.keySet().forEach(id -> parNom.put(id, id));
        fournis.forEach((id, noms) -> noms.forEach(n -> parNom.putIfAbsent(n, id)));
        List<String> ordre = new ArrayList<>();
        Map<String, Integer> etat = new HashMap<>();
        for (String id : tri.keySet()) {
            visiter(id, tri, parNom, etat, ordre, new ArrayList<>());
        }
        return ordre;
    }

    private static void visiter(String id, Map<String, Collection<String>> deps, Map<String, String> parNom,
                                Map<String, Integer> etat, List<String> ordre, List<String> chemin) {
        int e = etat.getOrDefault(id, 0);
        if (e == 2) {
            return;
        }
        chemin.add(id);
        if (e == 1) {
            throw new IllegalStateException("dépendance circulaire : " + String.join(" -> ", chemin));
        }
        etat.put(id, 1);
        for (String d : new TreeSet<>(deps.get(id))) {
            String cible = parNom.get(d);
            if (cible != null && !cible.equals(id)) {
                visiter(cible, deps, parNom, etat, ordre, chemin);
            }
        }
        etat.put(id, 2);
        chemin.removeLast();
        ordre.add(id);
    }
}
