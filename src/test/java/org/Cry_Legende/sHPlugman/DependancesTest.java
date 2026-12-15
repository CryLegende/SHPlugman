package org.Cry_Legende.sHPlugman;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DependancesTest {

    @Test
    void utilisateursDirectsEtIndirects() {
        Map<String, Set<String>> charges = Map.of(
            "base", Set.of(),
            "milieu", Set.of("base"),
            "haut", Set.of("milieu"),
            "seul", Set.of(),
            "facultatif", Set.of("base"));
        assertEquals(Set.of("milieu", "haut", "facultatif"), Dependances.utilisateurs("base", charges, Map.of()));
        assertEquals(Set.of("haut"), Dependances.utilisateurs("milieu", charges, Map.of()));
        assertEquals(Set.of(), Dependances.utilisateurs("seul", charges, Map.of()));
    }

    @Test
    void utilisateursParIdFourni() {
        Map<String, Set<String>> charges = Map.of("fournisseur", Set.of(), "client", Set.of("api"));
        assertEquals(Set.of("client"),
            Dependances.utilisateurs("fournisseur", charges, Map.of("fournisseur", Set.of("api"))));
    }

    @Test
    void ordreDeChargementSuitLesDependances() {
        Map<String, Set<String>> deps = Map.of(
            "haut", Set.of("milieu"),
            "milieu", Set.of("base", "luckperms"),
            "base", Set.of());
        assertEquals(List.of("base", "milieu", "haut"), Dependances.ordreDeChargement(deps, Map.of()));
    }

    @Test
    void ordreAlphabetiqueAEgalite() {
        assertEquals(List.of("a", "b", "c"),
            Dependances.ordreDeChargement(Map.of("c", Set.of(), "a", Set.of(), "b", Set.of()), Map.of()));
    }

    @Test
    void dependanceCirculaireRefusee() {
        assertThrows(IllegalStateException.class,
            () -> Dependances.ordreDeChargement(Map.of("a", Set.of("b"), "b", Set.of("a")), Map.of()));
    }
}
