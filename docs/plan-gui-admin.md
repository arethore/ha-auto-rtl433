# GUI d’administration de ha-auto-rtl433 — plan et passation

**État au 3 décembre 2026.** La GUI et les correctifs de navigation et d’arrêt ont été vérifiés jusqu’au commit `45e8fe6`. La bascule en production a été effectuée. Le point de recette encore ouvert est la continuité de l’historique HA après le remplacement réel d’un ID radio.

La GUI est en anglais. Son tableau s’adapte aux écrans mobiles. Les horodatages des réceptions et des publications utilisent la locale et le fuseau horaire du navigateur. Les libellés français ci-dessous décrivent les décisions de conception.

## Parcours de référence

1. Démarrer l’application avec ce seul contenu dans `config.yaml` et ouvrir la GUI depuis un autre appareil du réseau local.

   ```yaml
   gui:
     port: 8080
   ```

2. Se connecter avec le mot de passe initial `admin`. L’administrateur peut le changer depuis la GUI, à son initiative. Conserver une empreinte salée produite par une fonction de hachage de mots de passe. L’écran Capteurs est vide. MQTT et la source radio affichent « Non configuré ».
3. Renseigner la commande source et la démarrer. Ouvrir Trafic et attendre une émission. En développement, une commande locale qui écrit des lignes JSON sur sa sortie standard permet de suivre le même parcours qu’avec `rtl_433`.
4. Depuis une ligne du trafic, déclarer un capteur. Vérifier la conversion sur une trame, puis observer une nouvelle valeur dans Capteurs. MQTT peut rester non configuré pendant tout ce parcours.
5. Simuler un changement de pile. Quand le même modèle émet sous un nouvel ID, utiliser l’action **Remplacer l’ID** depuis cette ligne. La mesure suivante doit alimenter la déclaration existante et conserver l’identité Home Assistant (HA).

## Comportements à livrer

### Capteurs déclarés

- **Live updates** est activé à l’ouverture de Sensor overview. Chaque réception déclarée ou résultat de publication réveille la vue. Désactiver le commutateur fige le tableau dans cet onglet. Le réactiver charge immédiatement les dernières données locales.

- Afficher une ligne par déclaration de `rtl433.whitelist`, même avant la première réception (« Jamais reçu »). Indiquer l’heure de dernière réception du capteur.
- Conserver pour chaque entité sa dernière valeur locale et son heure de réception, y compris après redémarrage. Si une trame contient seulement la température, l’humidité garde sa valeur et son propre horodatage.
- Afficher RSSI, SNR et bruit lorsque la trame les fournit. La qualité dépend du SNR et s’affiche avec un libellé et une couleur. Une valeur absente apparaît comme indisponible. Conseiller `rtl_433 -M level` lorsque les niveaux manquent.
- Afficher par entité le résultat du push de la dernière mesure et l’heure du dernier push réussi. Distinguer **OK**, **NOK** (échec de livraison) et **Non envoyé** (MQTT arrêté ou non configuré). Un échec conserve l’heure du succès précédent.

Convention proposée pour lever les chevauchements aux bornes du barème donné. Un SNR de 30 dB appartient à « Très bonne réception ».

| SNR | Libellé |
| --- | --- |
| < 0 dB | Signal noyé dans le bruit |
| 0 à < 5 dB | Réception difficile |
| 5 à < 10 dB | Réception possible, potentiellement instable |
| 10 à < 20 dB | Bonne réception |
| 20 à 30 dB inclus | Très bonne réception |
| > 30 dB | Excellente réception |

### Trafic et déclaration

- À l’ouverture de l’écran, commencer avec une liste vide. Regrouper les émissions reçues à partir de cet instant par couple `model` et `rtl433Id`. Fusionner les trames dans un seul document par couple. Chaque nouveau champ remplace sa valeur précédente, les champs absents gardent la leur. Afficher ce document, un compteur et le nom du capteur s’il figure dans la whitelist.
- **Pause** arrête la collecte de cette vue. **Reprendre** compte uniquement les émissions à venir. **Clear** vide la liste et ses compteurs, même en pause. La réception des capteurs déclarés et les publications MQTT continuent pendant la pause.
- **Ajouter à la whitelist** préremplit modèle et ID radio. Proposer le `rtl433Id` comme `haId` initial, modifiable avant validation. Signaler un conflit d’identité. Permettre de choisir les champs à exposer, y compris `rssi`, `snr` et `noise`, et de saisir un attribut absent de la trame.
- Reprendre les champs d’entité du YAML existant, dont `attribute`, `name`, `type`, `rename`, `class`, `unit`, `conversion`, `value_template`, `on_value` et `off_value`. L’aperçu de la conversion locale utilise la même évaluation que le traitement des trames, sur la valeur reçue ou une valeur d’essai. Montrer le résultat ou l’erreur. Une simulation ne modifie aucune mesure et ne publie rien.
- Les menus **HA type** et **Device class** utilisent les listes administrables sous **Administration → Entities**. Les classes dépendent du type et restent facultatives. Les choix proviennent initialement des valeurs par défaut et de la whitelist. Les personnalisations sont enregistrées dans `gui.entityTypes` et `gui.entityClasses`. Le champ **Output key (rename)** permet de modifier le topic d’état MQTT. Lors de la première modification de cette clé, la GUI conserve la clé d’identité d’origine dans `haKey` pour préserver l’entité HA et sa dernière mesure locale.
- **Edit sensor** est accessible depuis Sensors et depuis chaque ligne connue dans Traffic. La fiche préremplie permet de modifier les entités, de tester une conversion sur la dernière valeur brute de chaque attribut et d’ajouter des attributs reçus ou manuels. Changer l’attribut source conserve la clé de sortie HA.
- **Remplacer l’ID** ouvre un menu avec `Suggested models/ids` (même modèle) et `All models/ids` (whitelist complète). L’utilisateur identifie le bon capteur à partir du trafic. Signaler et bloquer un modèle incompatible. Pour une cible compatible, mettre à jour uniquement son `rtl433Id` dans le YAML et appliquer le lien dès la prochaine trame. Préserver le `haId`, les entités, leurs identifiants HA et la continuité de leur historique.

### Administration et persistance

- Rendre la GUI accessible sur le réseau local, avec port configurable dans le YAML (`8080` proposé par défaut). Protéger les vues et actions d’administration par authentification.
- Configurer la commande source et la connexion MQTT depuis la GUI. Piloter chacune indépendamment (arrêter, démarrer, relancer). Mémoriser l’état souhaité de chacune dans le YAML. Un arrêt manuel persiste au redémarrage. Une panne du processus ou une déconnexion du broker relève de l’état observé.
- Démarrer avec les deux sections absentes. Tant que MQTT est non configuré, ne tenter aucune connexion ni publication. En cas de panne, continuer les mises à jour locales et abandonner les publications de mesures manquées, sans rejeu ultérieur.
- Piloter `mqtt.reconfigExisting` à chaud et persister sa valeur. L’activation actualise la découverte HA des entités déjà connues. Lorsque le mode est actif, enregistrer de nouvelles métadonnées (par exemple un nom) republie la découverte des entités concernées. Si MQTT est indisponible, appliquer la configuration à la prochaine connexion. La désactivation arrête les futures mises à jour automatiques.
- Écrire les réglages validés dans le fichier YAML fourni au lancement, en préservant commentaires et identifiants textuels comme `'001'`. Valider avant l’écriture et remplacer le fichier atomiquement. Persister les mesures et leurs horodatages séparément du YAML. Faire fonctionner les configurations existantes qui précèdent les réglages de la GUI.

## Lots et vérifications

Cocher un lot après avoir vérifié son parcours. Lors de la passation, consigner le dernier commit vérifié, les commandes ou observations utiles et la prochaine action.

- [x] **1 — Démarrage minimal et cycle de vie.** Découpler le lancement de la GUI, de la commande source et des deux clients MQTT (mesures et disponibilité). Vérifier que le processus Java reste actif avec le YAML minimal et après l’arrêt de la source. Vérifier la lecture de l’exemple YAML existant.
- [x] **2 — Configuration et accès admin.** Ajouter authentification, changement de mot de passe, édition et sauvegarde des réglages, commandes de démarrage et d’arrêt. Redémarrer avec le même fichier et vérifier le port, le mot de passe modifié et les états souhaités.
- [x] **3 — Réception locale et écran Capteurs.** Injecter des trames JSON avec attributs partiels, avec et sans niveaux radio. Vérifier valeurs converties, timestamps par entité, bornes du barème et restauration des dernières mesures après redémarrage, sans broker.
- [x] **4 — Trafic et édition de la whitelist.** Ouvrir, mettre en pause, émettre, reprendre, effacer et rouvrir le scan. Vérifier les compteurs et la continuité des valeurs dans Capteurs. Déclarer une entité à partir d’une trame, tester une formule valide et une invalide, puis simuler le changement de pile décrit plus haut. Vérifier le refus d’un modèle incompatible et relire le YAML après redémarrage.
- [ ] **5 — Intégration MQTT et HA.** Avec un broker disponible, vérifier la découverte, les états de push par entité, une panne suivie d’une reconnexion et l’absence de rejeu des mesures perdues. Basculer `reconfigExisting`, renommer une entité à chaud et vérifier les messages de découverte. Vérifier côté HA que le changement d’ID radio conserve l’entité existante.

## Vérifications et passation

| Vérification | Résultat |
| --- | --- |
| Compilation Java 21 et `mvn package` | JAR autonome construit. 13 tests Maven réussis, dont la conservation des dernières valeurs, des commentaires YAML et des IDs avec zéros initiaux. |
| Chromium sur bureau et émulation mobile (390 px) | Connexion, vues Sensors, Traffic et Administration, scan depuis zéro, Pause/Resume/Clear, aperçu de conversion, ajout manuel d’attribut, exposition du SNR et remplacement d’ID vérifiés avec des trames synthétiques. |
| Types et classes | Dans Chromium, ajout d’un type et d’une classe en administration, présélection à partir de trames, sélection facultative de la classe et relecture après redémarrage du JAR. |
| Langue et horodatages | Libellés anglais. Date de réception comparée au format natif du navigateur configuré en `de-DE` avec le fuseau `Europe/Berlin`. Le même formateur affiche les dates des mesures et des pushes. |
| Niveaux radio | Vérification des libellés à −1, 0, 5, 10, 20, 30 et 31 dB, ainsi que des champs absents. |
| Redémarrage du JAR | Dernières mesures, mot de passe changé et arrêts manuels persistés. Démarrage avec la source et MQTT indépendamment facultatifs. |
| Mosquitto local | Création des messages discovery et state, disponibilité, bascule de `reconfigExisting`, renommage à chaud, NOK pendant une coupure, conservation du dernier succès, application des métadonnées à la reconnexion et absence de rejeu des mesures vérifiés. |

**Recette restante côté HA.** Sur une installation raccordée, relever l’entité et son historique, changer le `rtl433Id` depuis **Traffic → Replace ID**, puis recevoir une nouvelle mesure. Vérifier dans HA que l’historique de la même entité contient les deux mesures. La stabilité du `unique_id` et du sujet MQTT se vérifie déjà avec le broker isolé.

**Pour reprendre sans matériel**, suivre le parcours de démarrage et l’exemple avec un fichier de trames dans le [README](../README.md). Utiliser une copie du [YAML minimal](../example_config/minimal.yaml). Les paramètres se trouvent dans ce YAML et les dernières mesures dans le fichier voisin portant le suffixe `.state.json`.

| Point d’entrée | Responsabilité |
| --- | --- |
| [App.java](../src/main/java/io/github/arethore/ha_auto_rtl433/App.java) et [Bridge.java](../src/main/java/io/github/arethore/ha_auto_rtl433/Bridge.java) | Démarrage, source radio, réception locale, flux de trafic et persistance des mesures. |
| [AdminServer.java](../src/main/java/io/github/arethore/ha_auto_rtl433/AdminServer.java) et [interface embarquée](../src/main/resources/admin/index.html) | Serveur HTTP, authentification, sessions, API et interface navigateur. |
| [Settings.java](../src/main/java/io/github/arethore/ha_auto_rtl433/Settings.java) et [ConfigFile.java](../src/main/java/io/github/arethore/ha_auto_rtl433/conf/ConfigFile.java) | Validation des mutations, sauvegarde YAML atomique et application à chaud. |
| [Broker.java](../src/main/java/io/github/arethore/ha_auto_rtl433/Broker.java) | Cycle de vie des deux connexions MQTT, reconnexion et suivi des publications. |
| [AdminFlowTest.java](../src/test/java/io/github/arethore/ha_auto_rtl433/AdminFlowTest.java) | Tests de régression du parcours local, des conflits d’identité et des modifications concurrentes. |
