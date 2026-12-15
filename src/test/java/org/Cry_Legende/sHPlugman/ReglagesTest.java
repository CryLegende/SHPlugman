package org.Cry_Legende.sHPlugman;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReglagesTest {

    @Test
    void configDuJar() throws Exception {
        Map<String, Object> config;
        try (InputStream in = getClass().getResourceAsStream("/config.yml")) {
            config = new Yaml().load(in);
        }
        SHPlugman.Reglages r = SHPlugman.analyser(config, Map.of());
        assertTrue(r.jamaisAChaud().containsAll(List.of("luckperms", "litebans", "sonar", "viaversion", "shplugman")));
        assertEquals(30, r.delaiEvenement());
        assertEquals(5, r.delaiTaches());
    }

    @Test
    void idsMisEnMinuscules() throws Exception {
        SHPlugman.Reglages r = SHPlugman.analyser(Map.of("jamais-a-chaud", List.of(" LuckPerms ")), Map.of());
        assertEquals(java.util.Set.of("luckperms"), r.jamaisAChaud());
    }

    @Test
    void delaisInvalidesRefuses() {
        assertThrows(SHPlugman.ErreurConfig.class,
            () -> SHPlugman.analyser(Map.of("delais", Map.of("evenement-secondes", 0)), Map.of()));
        assertThrows(SHPlugman.ErreurConfig.class,
            () -> SHPlugman.analyser(Map.of("delais", Map.of("taches-secondes", "x")), Map.of()));
        assertThrows(SHPlugman.ErreurConfig.class,
            () -> SHPlugman.analyser(Map.of("jamais-a-chaud", "luckperms"), Map.of()));
    }

    @Test
    void chaqueCleEnvoyeeExisteDansMessages() throws Exception {
        Map<String, Object> messages;
        try (InputStream in = getClass().getResourceAsStream("/messages.yml")) {
            messages = new Yaml().load(in);
        }
        String sources = new String(java.nio.file.Files.readAllBytes(
            java.nio.file.Path.of("src/main/java/org/Cry_Legende/sHPlugman/Operations.java")))
            + new String(java.nio.file.Files.readAllBytes(
            java.nio.file.Path.of("src/main/java/org/Cry_Legende/sHPlugman/SHPlugman.java")));
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?:ligne\\(|envoyer\\(source,|new Ligne\\()\\s*\"([a-z-]+)\"").matcher(sources);
        int n = 0;
        while (m.find()) {
            assertTrue(messages.containsKey(m.group(1)), "clé absente de messages.yml : " + m.group(1));
            n++;
        }
        assertTrue(n > 40, "trop peu de clés trouvées : " + n);
    }
}
