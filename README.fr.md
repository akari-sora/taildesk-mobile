# TailDesk

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · Français

TailDesk est une application pour Android, iPhone et iPad qui affiche l'écran de votre propre ordinateur et vous permet de le commander.

L'ordinateur doit exécuter [TailRemote](https://github.com/LewisOrton/tailremote), un autre programme open source pour Mac, Windows et Linux. TailDesk ne se connecte qu'à TailRemote : ni à VNC, ni au Bureau à distance de Windows, ni à TeamViewer. Elle s'adresse à celles et ceux qui utilisent déjà TailRemote, ou souhaitent le faire, et joignent leur ordinateur par [Tailscale](https://tailscale.com) ou sur le même réseau local.

![La liste des ordinateurs sur un téléphone et une tablette, une session en hauteur et en largeur, et la rangée de touches](docs/showcase/android-0.3.0.png)

*Version 0.3.0 sur Android, en mode démo : la liste des ordinateurs sur un téléphone et une tablette, une session et la rangée de touches.*

## Ce qu'elle fait

| | Android | iPhone, iPad |
| --- | --- | --- |
| Le toucher fonctionne comme un trackpad : déplacer, cliquer, clic droit, glisser, défiler, zoomer | oui | oui |
| Le stylet (S Pen, Apple Pencil) pointe directement ; sans pression | oui | oui |
| Texte dans toutes les langues ; Échap, Ctrl, flèches, F1 à F12 ; Ctrl+Alt+Suppr pour Windows | oui | oui |
| Liste de vos ordinateurs avec leur état ; en réveiller un par l'intermédiaire d'un autre | oui | oui |
| Vrai clavier, souris et pavé tactile | oui | non |
| Liste de raccourcis, champ de mot de passe, presse-papiers tapé touche par touche | oui | non |
| Copier et coller du texte dans les deux sens | oui | non |
| Entendre le son de l'ordinateur (désactivé au départ) | oui | non |
| Fichiers dans les deux sens : photos et fichiers vers l'ordinateur, fichiers copiés sur l'ordinateur vers le téléphone | oui | non |
| Vos propres boutons de raccourci, un clavier d'ordinateur complet, des boutons dans le bord noir à côté de l'image | oui | non |
| Toucher direct (le pointeur va là où vous touchez), lecture seule, petite fenêtre par-dessus les autres applications | oui | non |
| Choisir l'écran | oui | écran principal seulement |
| Choisir la fréquence d'images, le débit et la taille de l'image | oui | non : 60 i/s, 25 Mbit/s au plus |

Elle n'affiche qu'un ordinateur à la fois.

**Jusqu'où elle est testée :** la version 0.3.0 a servi sur un vrai téléphone (Galaxy Note9, Android 10) avec un vrai Mac ; le clavier, la souris et le pavé tactile ont été vérifiés dans un émulateur. La version 0.4.0, avec toutes ses nouveautés, a été testée uniquement dans un émulateur. Pas encore essayés : un ordinateur sous Windows ou Linux, une tablette, un vrai clavier ou une vraie souris, un vrai iPhone. Les détails sont dans [docs/TESTED.md](docs/TESTED.md) (en anglais).

## Installer

**Android 9 ou version ultérieure**, 64 bits : téléchargez `TailDesk-0.4.2.apk` dans les publications (Releases) de ce projet et ouvrez-le sur le téléphone. Android vous demande d'autoriser l'installation. L'application n'est dans aucun magasin et ne se met pas à jour seule. Après la 0.3.2, chaque publication contient deux fichiers : `TailDesk-<version>.apk` est celui des téléphones et tablettes, `TailDesk-<version>-x86_64.apk` ne sert qu'aux émulateurs et aux Chromebooks à processeur Intel ou AMD. Pour vérifier que le fichier est authentique :

```sh
apksigner verify --print-certs TailDesk-0.4.2.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` fait partie du SDK Android : `build-tools/<version>/apksigner` dans son dossier.

**iPhone et iPad (iOS 15 ou version ultérieure) :** il n'y a pas d'application prête à l'emploi. Il faut un Mac avec Xcode pour [la compiler](ios/README.md) (en anglais).

## Se connecter

1. Installez TailRemote sur l'ordinateur. Sur un Mac, autorisez-lui *Enregistrement de l'écran* et *Accessibilité*.
2. Saisissez dans TailDesk l'adresse affichée par TailRemote :
   - `https://…` passe par Tailscale. Tailscale doit être activé ; il n'y a pas de jeton.
   - `http://192.168.…:port` est la connexion directe (mode Direct). Saisissez aussi le jeton affiché par TailRemote.
3. Touchez *Se connecter*. L'ordinateur figure ensuite dans *Mes appareils*. Un appui long le supprime.

Le *Mode démo* permet de regarder l'application sans ordinateur.

## Autorisations et vie privée

- **Personne ne regarde.** Pas de compte, pas de publicité, pas de statistiques, pas de rapports de plantage. Nous ne recevons rien.
- **Autorisations Android :** Internet ; lecture de l'état du réseau, pour trouver l'adresse de Tailscale et du Wi-Fi ; notifications, service au premier plan et processeur maintenu éveillé, pour qu'un transfert se termine quand vous quittez l'application ; stockage, sur Android 9 seulement, pour enregistrer les fichiers reçus ; et à partir d'Android 16.1, réception de la touche Win ou ⌘ d'un vrai clavier. **iOS** demande l'accès au réseau local lors d'une connexion directe.
- **Sur votre appareil,** l'application conserve les noms et adresses de vos ordinateurs, les adresses de leurs cartes réseau pour les réveiller, et vos réglages. Les jetons, l'identifiant Tailscale et un numéro d'appareil aléatoire sont chiffrés avec une clé de l'Android Keystore ou se trouvent dans le trousseau iOS. Android n'en met rien dans les sauvegardes.
- **À l'ouverture,** l'application demande à chaque ordinateur de la liste s'il est en ligne, sans envoyer le jeton. Si Tailscale est désactivé et qu'un ordinateur de la liste en a besoin, l'application Android demande à celle de Tailscale de se connecter.
- **`http` n'est pas chiffré.** Le jeton circule en clair, tout comme les fichiers et l'échange qui prépare l'image chiffrée. Ne l'utilisez que sur un réseau de confiance ou avec une adresse Tailscale. L'application Android refuse `http` sauf pour les adresses privées et Tailscale.
- **« Importer depuis Tailscale » est facultatif.** Cette fonction demande vos appareils à `api.tailscale.com` avec un identifiant que vous créez, et seulement quand vous la touchez.
- **Le presse-papiers** du téléphone n'est lu que lorsque vous touchez *Coller* ou *Taper le presse-papiers touche par touche*. Le texte copié sur l'ordinateur n'arrive sur le téléphone que si vous touchez *Copier sur le téléphone*.
- **Les fichiers** ne partent vers un ordinateur que si vous les choisissez dans l'application ou les partagez vers TailDesk. Ceux que vous copiez sur l'ordinateur sont proposés, et n'arrivent sur le téléphone que si vous touchez *Enregistrer sur le téléphone*. Ils vont dans *Download/TailDesk*.
- **Autres ordinateurs :** après une connexion en `https`, l'application Android demande à cet ordinateur les autres ordinateurs TailRemote de votre réseau Tailscale. Elle indique leur nombre ; vous choisissez lesquels ajouter.

## Signaler un défaut

Ouvrez un ticket (issue) ici et remplissez le formulaire. Ne publiez jamais un jeton, et retirez les adresses et les noms des captures d'écran. Problèmes de sécurité : [SECURITY.md](SECURITY.md) (en anglais). Pour aider : [CONTRIBUTING.md](CONTRIBUTING.md) (en anglais).

## Compiler

`scripts/test.sh` lance les tests, `scripts/build-android.sh` crée un APK. [docs/BUILDING.md](docs/BUILDING.md) (en anglais) part d'un ordinateur vide. Ce qui a changé : [CHANGELOG.md](CHANGELOG.md) (en anglais).

## Licence

[AGPL-3.0-only](LICENSE). L'origine du protocole et les licences des composants : [NOTICE.md](NOTICE.md) (en anglais).

Les traductions de l'application et de cette page sont automatiques. Les corrections sont les bienvenues.
