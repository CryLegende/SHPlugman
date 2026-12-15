package org.Cry_Legende.sHPlugman;

import com.velocitypowered.api.plugin.PluginDescription;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;

/**
 * Ids qu'un plugin fournit en plus du sien (« provides » de velocity-plugin.json). L'API compilée ne les connaît
 * pas encore : lus par réflexion, une liste vide sur un Velocity qui ne les gère pas.
 */
final class Fournis {

    private static final Method METHODE = chercher();

    private Fournis() {
    }

    private static Method chercher() {
        try {
            return PluginDescription.class.getMethod("getProvidedIds");
        } catch (NoSuchMethodException | RuntimeException e) {
            return null;
        }
    }

    static Collection<String> de(PluginDescription description) {
        if (METHODE == null || description == null) {
            return List.of();
        }
        try {
            Object ids = METHODE.invoke(description);
            if (ids instanceof Collection<?> liste) {
                return liste.stream().map(String::valueOf).toList();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Description sans ids fournis
        }
        return List.of();
    }
}
