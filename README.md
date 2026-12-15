<div align="center">

<img src="assets/logo.png" alt="SkyHand" width="140">

# SHPlugman

*Charge, décharge et recharge les plugins du proxy sans le redémarrer.*

<img src="https://img.shields.io/badge/Velocity-3.5.1-f2a900?style=for-the-badge" alt="Velocity 3.5.1"> <img src="https://img.shields.io/badge/Java-25-e76f00?style=for-the-badge" alt="Java 25"> <img src="https://img.shields.io/badge/SkyHand-Proxy-3aa655?style=for-the-badge" alt="SkyHand Proxy">

</div>

---

## Présentation

Un jar de plugin Velocity posé dans `plugins/` se teste tout de suite : `/shplugman reload <plugin>` remplace l'ancien sans redémarrer le proxy ni déconnecter personne.

- **Tout est vérifié avant de toucher un plugin** : jar lisible (mêmes contrôles que Velocity au démarrage), pas déjà chargé, un seul jar de `plugins/` pour cet id, dépendances obligatoires chargées, aucun plugin chargé qui dépend de lui. Un refus dit pourquoi et précise que rien n'a été touché.
- **Chargement comme au démarrage** : même chargeur de Velocity, même injection Guice (`Logger`, `ProxyServer`, `@DataDirectory`, `PluginContainer`, `@Named("id")` des autres plugins…), mêmes écoutes inscrites. Seul ce plugin reçoit `ProxyInitializeEvent`, sous les trois formes que Velocity connaît (méthode simple, `Continuation`, `EventTask`). S'il lève une erreur pendant ce `ProxyInitializeEvent`, il est déchargé aussitôt.
- **Déchargement complet** : seul ce plugin reçoit `ProxyShutdownEvent`, puis ses écoutes, ses commandes, ses tâches planifiées et son exécuteur sont retirés, il quitte la liste des plugins, son chargeur de classes est fermé et sort du registre que les plugins partagent. La réponse compte ce qui a été retiré et nomme ce qui est resté.
- **Rechargement** : déchargement puis chargement depuis le jar présent dans `plugins/`, trouvé par l'id du plugin même si le fichier a changé de nom (`SHRelay-1.1.jar` → `SHRelay-1.2.jar`). La réponse donne les deux versions et le temps total. `-d` recharge aussi les plugins qui en dépendent : déchargés d'abord, rechargés après lui, dans l'ordre de leurs dépendances.
- **Jamais à chaud** : les plugins de `jamais-a-chaud` (permissions, sanctions, protection, versions) ne bougent qu'au redémarrage du proxy. SHPlugman ne se touche jamais lui-même.
- **Une opération à la fois**, sur le fil de SHPlugman, hors des fils du réseau. La complétion de la commande ne lit que la mémoire.
- **Version de Velocity** : SHPlugman atteint l'intérieur de Velocity là où l'API ne suffit pas, et cherche tout ce qu'il lui faut une seule fois, au démarrage. Si un Velocity mis à jour a changé l'un de ces éléments, la console le nomme et chaque opération est refusée sans toucher aucun plugin.

Prévu pour : **Proxy** (pas encore installé).

## Limites

- Un plugin qui lance ses propres fils sans les arrêter à `ProxyShutdownEvent` reste en mémoire tant qu'ils tournent : la réponse les nomme. Il en va de même pour ce qu'il a inscrit chez un autre plugin (API de LuckPerms, d'un autre plugin) ou dans Velocity hors des écoutes, commandes et tâches (canaux de messages, traductions).
- Une commande inscrite sans indiquer son plugin n'est retirée que si elle est apparue pendant le chargement de ce plugin par SHPlugman. Les autres sont listées dans la réponse et restent en place.
- Les joueurs déjà connectés voient une commande ajoutée ou retirée dans leur complétion au prochain changement de serveur.
- Un plugin qui dépend d'un autre ne le voit à jour qu'en étant rechargé avec lui : `-d`.

## Commandes

| Commande | Alias | Description | Permission |
|---|---|---|---|
| `/shplugman load <jar\|plugin>` | — | Charge un plugin de `plugins/`, désigné par le nom de son fichier ou par son id. | `shplugman.admin.load` |
| `/shplugman unload <plugin>` | — | Décharge un plugin ; refusé tant qu'un plugin chargé en dépend. | `shplugman.admin.unload` |
| `/shplugman reload <plugin> [-d]` | — | Recharge un plugin depuis son jar ; `-d` recharge aussi ceux qui en dépendent. | `shplugman.admin.reload` |
| `/shplugman info <plugin>` | — | Version, jar (changé sur le disque ou non), chargé au démarrage ou à chaud, dépendances, plugins qui en dépendent, écoutes, tâches et commandes. | `shplugman.admin.info` |
| `/shplugman list` | — | Plugins chargés, jars de `plugins/` pas chargés ou illisibles, plugins déchargés encore en mémoire. | `shplugman.admin.list` |
| `/shplugman reload` | — | Relit `config.yml` et `messages.yml`. En cas d'erreur, l'ancienne configuration reste en place et le message le dit. | `shplugman.admin.reload` |

`/shplugman` marche aussi depuis la console, qui n'a besoin d'aucune permission.

## Permissions

| Permission | Description | Par défaut |
|---|---|---|
| `shplugman.admin` | Toute l'administration (donne les cinq permissions suivantes). | `false` |
| `shplugman.admin.load` | `/shplugman load`. | `false` |
| `shplugman.admin.unload` | `/shplugman unload`. | `false` |
| `shplugman.admin.reload` | `/shplugman reload`, d'un plugin comme de la configuration. | `false` |
| `shplugman.admin.info` | `/shplugman info`. | `false` |
| `shplugman.admin.list` | `/shplugman list`. | `false` |

Sous Velocity, il n'y a pas de valeur par défaut : seuls les joueurs à qui le LuckPerms du proxy (il a sa propre base) accorde le nœud y ont droit.

## Configuration

Fichiers par défaut, avec des valeurs d'exemple. Cliquez sur un fichier pour l'ouvrir :

<pre>
plugins/shplugman/
├── <a href="src/main/resources/config.yml">config.yml</a>
└── <a href="src/main/resources/messages.yml">messages.yml</a>
</pre>

## Compilation

Java 25 et Maven :

```bash
mvn clean package
```

Le jar est généré dans `target/`.

---

<div align="center">

<sub>Développé par <b>Cry_Legende</b> pour le serveur <b>SkyHand</b> · Tous droits réservés</sub>

</div>
