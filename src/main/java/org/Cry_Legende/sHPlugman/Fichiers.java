package org.Cry_Legende.sHPlugman;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;

/** Fichiers écrits par le plugin. */
final class Fichiers {

    private Fichiers() {
    }

    /**
     * Donne au fichier le propriétaire et le groupe de son dossier : le proxy peut tourner en root, ses fichiers
     * doivent rester à l'utilisateur des serveurs. Sans effet hors POSIX ou sans le droit de changer de propriétaire.
     */
    static void commeLeDossier(Path fichier) {
        try {
            Path dossier = fichier.toAbsolutePath().getParent();
            PosixFileAttributeView vue = Files.getFileAttributeView(fichier, PosixFileAttributeView.class);
            if (dossier == null || vue == null) {
                return;
            }
            PosixFileAttributes attendu = Files.readAttributes(dossier, PosixFileAttributes.class);
            PosixFileAttributes actuel = vue.readAttributes();
            if (!actuel.owner().equals(attendu.owner())) {
                vue.setOwner(attendu.owner());
            }
            if (!actuel.group().equals(attendu.group())) {
                vue.setGroup(attendu.group());
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            // Le fichier garde le propriétaire du processus
        }
    }
}
