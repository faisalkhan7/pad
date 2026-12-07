# PadView 🎮📈

Utilise ta manette PlayStation (DualSense / DS4) avec l'app **TradingView** sur Android (testé pour Xiaomi Pad 7 / HyperOS).

- **Aucune permission Internet**, aucune dépendance externe : pas de pub, pas d'analytics.
- Ne lit **pas** le contenu de l'écran : l'app sait seulement quelle appli est au premier plan.
- Tout le code tient en 3 fichiers Kotlin dans `app/src/main/java/fr/padview/`.

## Installer

1. Va dans l'onglet **Releases** du dépôt (ou **Actions** → dernier build → *PadView*) et télécharge `PadView.apk` depuis ta tablette.
2. Installe-le (autorise l'installation depuis ton navigateur si demandé).
3. Ouvre PadView → **Ouvrir les réglages d'accessibilité** → *Applications téléchargées* → **PadView** → activer.
   - Si l'interrupteur est grisé : Paramètres → Applications → PadView → **⋮** → *Autoriser les paramètres restreints*.
4. HyperOS : Paramètres → Applications → PadView → *Économiseur de batterie* → **Pas de restrictions** (sinon le service peut être coupé).
5. Connecte la manette en Bluetooth, ouvre TradingView : un curseur rond apparaît.

## Commandes

| Manette | Action |
|---|---|
| Joystick gauche | Déplacer le graphique |
| Joystick droit | Déplacer le curseur |
| R2 / L2 | Zoom avant / arrière |
| ✕ Croix | Toucher sous le curseur |
| ▢ Carré (maintenu) | Doigt posé : réticule (appui long), dessiner, glisser un objet |
| △ Triangle | Double-toucher |
| ○ Rond | Retour |
| L3 | Curseur précis / rapide |
| R3 | Recentrer le curseur |
| Options | Pause (à utiliser pour taper au clavier, ex. recherche d'actif) |
| L1, R1, croix directionnelle | 6 raccourcis personnalisables |

### Raccourcis

Place le curseur sur n'importe quel bouton de TradingView (unité de temps, liste de suivi, actif suivant, outil de dessin…), **maintiens Create** et appuie sur L1, R1 ou une direction de la croix. Ce bouton touchera ensuite directement cet endroit. Les positions sont mémorisées en proportion de l'écran.

Idées : L1/R1 = unité de temps précédente/suivante, ↑ = liste de suivi, ↓ = outils de dessin, ← / → = actif précédent / suivant dans la liste.

## Limites connues

- Si les joysticks ne répondent pas mais que les boutons marchent, c'est que la fenêtre de PadView n'a pas reçu le focus manette : appuie deux fois sur Options (pause / reprise).
- Le clavier ne tape pas dans TradingView tant que PadView est actif → **Options** pour mettre en pause.
- Si Carré et Triangle sont inversés sur ta manette, échange `KEYCODE_BUTTON_X` et `KEYCODE_BUTTON_Y` dans `PadService.kt`.
- Le zoom se fait par pincement horizontal au centre de l'écran.

## Compiler soi-même

Chaque `push` sur `main` compile l'APK via GitHub Actions (`.github/workflows/build.yml`). En local : `gradle assembleRelease` avec le SDK Android (compileSdk 34) et Gradle 8.9.

La clé de signature `app/padview.keystore` est volontairement incluse pour que chaque nouvelle version s'installe par-dessus l'ancienne. Elle ne protège rien d'autre ; garde le dépôt privé si tu préfères.
