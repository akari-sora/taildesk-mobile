# taildesk-mobile

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · [Español](README.es.md) · Français

Un client mobile pour les hôtes TailRemote (protocole vérifié jusqu'à v2.3.1 ; sessions sur hôte réel enregistrées avec v2.1.0). Le cœur est écrit en Rust ; Android (Kotlin) et iOS (Swift) ont chacun une fine couche par-dessus.
La licence est AGPL-3.0 (version 3 uniquement, `AGPL-3.0-only`) ; le texte complet se trouve dans [LICENSE](LICENSE). Pour l'origine du protocole et d'autres remarques, voir [NOTICE.md](NOTICE.md).

## Aperçu

![TailDesk : le bureau distant du Mac dans le simulateur d'iPhone en paysage, le bureau distant de Windows dans l'émulateur Android, et l'écran de l'hôte Mac lui-même](docs/showcase/hero.png)

**Chaque écran de téléphone ci-dessous est une vraie capture d'écran d'un émulateur ou d'un simulateur**, enregistrée sur une machine GitHub Actions par la commande de capture d'écran de l'émulateur ou du simulateur lui-même, sans retouche de son contenu
(les captures en paysage qui avaient été enregistrées en orientation portrait ont été redressées par rotation) ; les cadres, le fond et les légendes des images ont été mis en page avec `tools/showcase/make_gallery.py`.

### Connecté à un hôte réel

![TailDesk dans le simulateur iOS connecté à TailRemote v2.1.0 sur macOS : le bureau distant, du texte saisi depuis le téléphone, la fenêtre côté hôte qui compte les événements tactiles, et à droite l'écran de l'hôte lui-même](docs/showcase/real-session.png)

**iOS.** TailDesk dans le simulateur iOS, connecté en mode Direct à un hôte TailRemote v2.1.0, tous deux exécutés sur la même machine macOS de GitHub Actions (commit `53f491a`, `.github/workflows/real-host.yml`).
Le téléphone affiche le bureau de ce Mac ; le texte envoyé depuis le téléphone apparaît dans le document ouvert sur l'hôte, et l'image de droite a été prise sur l'hôte lui-même.
Un test d'interface a ensuite injecté des touchers dans l'application pendant qu'une petite fenêtre de surveillance sur l'hôte comptait ce qui arrivait : un glissement à un doigt a déplacé le pointeur de l'hôte, un appui a produit un clic gauche, un appui à deux doigts a produit un clic droit,
un appui long suivi d'un glissement a maintenu le bouton gauche enfoncé, un déplacement à deux doigts a fait défiler, et la touche Esc ainsi que le texte du clavier sont arrivés.
Le document, la fenêtre de surveillance et le fond d'écran du bureau ont été ouverts et définis par le script de test.

![TailDesk dans l'émulateur Android connecté à TailRemote v2.1.0 sur Windows : le bureau distant, du texte saisi depuis le téléphone dans le Bloc-notes, le menu Démarrer ouvert par un appui, et à droite l'écran de l'hôte lui-même](docs/showcase/real-session-android.png)

**Android.** TailDesk dans l'émulateur Android (API 34, sur une machine Linux de GitHub Actions), connecté en mode Direct à un hôte TailRemote v2.1.0 sur une seconde machine sous Windows,
à travers un tunnel WireGuard que le workflow établit entre les deux (commit `f577960`).
La connexion s'est établie en cinq secondes environ. Le texte envoyé depuis le téléphone est apparu dans le Bloc-notes sur l'hôte, un balayage a déplacé le pointeur de l'hôte, un appui a ouvert le menu Démarrer, un appui long suivi d'un glissement a déplacé une fenêtre,
et la connexion a tenu pendant une rotation et jusqu'à la fin de l'exécution (environ cinq minutes).

Ce que cela ne couvre pas : les touchers ont été injectés par des outils de test, et non faits avec un doigt ; les gestes à deux doigts sur Android et le glissement avec l'iPhone en paysage n'ont pas été exercés ;
le mode Tailscale Serve et un téléphone physique n'ont pas été essayés (voir « Ce qui a été vérifié et ce qui ne l'a pas été » ci-dessous).

### Android

![Huit écrans Android : la page de connexion, un message d'échec de connexion, Connexion en cours, Reconnexion, Instable, l'écran distant, la rangée de touches spéciales, Réglages](docs/showcase/android-screens.png)

Émulateur Android 14 (API 34, x86_64), l'APK de débogage du commit `97fff0b`.
Ceux qui portent la mention « Écran de démo » dans le coin relèvent du mode démo intégré à l'application : le motif de test est dessiné localement par l'application elle-même, rien ne passe par le réseau et aucune entrée n'est envoyée.
Les états Connexion en cours, Reconnexion et Instable sont eux aussi activés directement par le mode démo pour montrer la mise en page ; il ne s'agit pas d'une vraie connexion en cours.

### iOS

![Huit écrans iOS : la page de connexion, un message d'échec de connexion, Connexion en cours, Reconnexion, Instable, l'écran distant, la rangée de touches spéciales, Réglages](docs/showcase/ios-screens.png)

Simulateur d'iPhone (Xcode 16.4), une compilation non signée du commit `97fff0b`. Cette série est elle aussi en mode démo ; les écrans de la connexion à un hôte réel se trouvent dans la section ci-dessus.

### Paysage

![Le bureau distant du Mac avec l'iPhone en paysage et le bureau distant de Windows avec le téléphone Android en paysage (tous deux capturés pendant une connexion à un hôte réel)](docs/showcase/landscape.png)

Les mêmes connexions que ci-dessus ; chaque téléphone a été tourné en paysage après la connexion.

### Diaporama

![Un diaporama de la même série de captures d'écran](docs/showcase/tour.gif)

Il s'agit d'un diaporama réalisé en enchaînant l'une après l'autre les **captures d'écran fixes** du mode démo. Ce n'est **pas un enregistrement d'écran** ; les animations de transition et de geste n'y sont pas visibles.

### Fluidité (mesures approximatives sur l'émulateur et le simulateur)

| Élément | Émulateur Android | Simulateur iOS |
|---|---|---|
| Démarrage à froid jusqu'au premier écran, trois exécutions | 4014, 2828, 2358 ms (TotalTime de `am start -W`) | 300, 341, 301 ms (du démarrage du processus à la première image) |
| Temps par image en mode démo | 91 images, médiane 109 ms, 90e centile 150 ms (`dumpsys gfxinfo`, avec des balayages de l'écran par commandes entre-temps) | 250 images à chaque fois, moyenne 16.67 ms, 0 image au-delà de 25 ms (intervalle entre les rappels de rafraîchissement de l'affichage) |

Ces chiffres ne donnent **qu'une indication approximative** : l'émulateur Android n'avait pas de GPU et effectuait le rendu par logiciel, de sorte que la lenteur mesurée ne peut être attribuée ni à l'application ni à l'émulateur ; le simulateur iOS tournait sur un Mac dans le cloud et ne représente pas un téléphone.
Ce qui a été mesuré est le mode démo (un motif dessiné localement), **et non le vrai chemin de décodage vidéo**. La latence et les images perdues sur un téléphone physique et avec un hôte réel n'ont pas été mesurées.
Les chiffres proviennent de l'exécution GitHub Actions du commit `0ca23d8`.

### Sortie des tests

La sortie telle quelle de `cargo test --workspace` sur Linux x86_64 se trouve dans [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt) (95 tests réussis, au commit `53f491a`).

## Contenu

| Chemin | Contenu |
|---|---|
| `crates/tr-proto` | Types pour la signalisation HTTP, le format des paquets d'entrée, l'analyse des unités d'accès H.264/HEVC et du SPS, la conversion des coordonnées d'écran, les intervalles de reconnexion |
| `crates/tr-input` | Machines à états pour le pointeur, la molette de défilement, le clavier et la saisie de texte |
| `crates/tr-rtc` | La session WebRTC, écrite avec `str0m` 0.26.0, sur un seul thread d'E/S |
| `crates/tr-ffi` | L'API C pour iOS (`include/taildesk_ffi.h`), ainsi que les points d'entrée JNI et le décodage MediaCodec pour Android |
| `tools/desktop-smoke` | Un outil en ligne de commande qui effectue une connexion à un hôte depuis l'ordinateur de bureau |
| `android/` | Sources de l'application Android et ses fichiers de configuration Gradle (`*.gradle.kts` ; il n'y a pas de wrapper Gradle). Voir [android/README.md](android/README.md) |
| `ios/` | Sources de l'application iOS et la description de projet XcodeGen `project.yml` (il n'y a pas de `.xcodeproj` ; générez-le avec XcodeGen). Voir [ios/README.md](ios/README.md) |

Les applications des deux plateformes ont été compilées sur GitHub Actions (voir « Compilations dans le cloud » ci-dessous) et n'ont pas été exécutées sur un appareil physique. L'émulateur Android, le simulateur iOS et `desktop-smoke` se sont chacun connectés à un hôte réel (voir « Ce qui a été vérifié et ce qui ne l'a pas été » ci-dessous).

`tr-ffi` produit à la fois une bibliothèque dynamique et une bibliothèque statique (`crate-type = ["cdylib", "staticlib"]`) : Android utilise `libtr_ffi.so` ;
dans le répertoire de sortie iOS, `libtr_ffi.dylib` et `libtr_ffi.a` se trouvent côte à côte, c'est pourquoi `ios/project.yml` lie le `.a` par son chemin complet au lieu d'utiliser `-ltr_ffi`.

## Compilation et tests sur l'ordinateur de bureau

Nécessite Rust 1.89 ou ultérieur et un compilateur C (pour la raison, voir « Backend cryptographique » ci-dessous).

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

Codes de sortie de `desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]` :
0 au moins une image clé a été reçue ; 1 une étape antérieure à la connexion a échoué ; 2 erreur du moteur ; 3 aucune image clé ; 4 la connexion a été interrompue.
`kill-held-input` se termine délibérément de façon brutale et renvoie toujours 0. Le code de sortie 0 ne signifie pas que le comportement que chaque mode est censé exercer est correct ; cela doit être vérifié côté hôte.

## Backend cryptographique

Le workspace utilise la fonctionnalité `rust-crypto` de `str0m`. Cette configuration compile tout de même du C et de l'assembleur :

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` active la fonctionnalité `rcgen` de `dimpl`, et la fonctionnalité `rcgen` de `dimpl` entraîne sa fonctionnalité `aws-lc-rs`.
La compilation pour Android nécessite donc la chaîne d'outils du NDK (`aarch64-linux-android-clang`) ; sans elle, la compilation s'arrête au script de build de `aws-lc-sys`.

`cargo tree` montre qu'avec la fonctionnalité `apple-crypto` de `str0m` à la place, `aws-lc-sys` n'est pas dans le graphe de dépendances.
Seul le graphe de dépendances a été examiné ; rien n'a été compilé. Le script de build de `str0m-apple-crypto` utilise la chaîne d'outils Swift. Le workspace n'y est pas passé à ce jour.

## Compilations dans le cloud

`.github/workflows/ci.yml` compile sur GitHub Actions, vous n'avez donc pas besoin de votre propre Mac ni du SDK Android :

| Job | Machine | Ce qu'il fait | Quand il s'exécute |
|---|---|---|---|
| Cœur Rust | Linux | Compilation, tests, `host-typecheck`, et une vérification avec la version minimale déclarée dans `rust-version` | À chaque push |
| Android | Linux | Compile `libtr_ffi.so` avec le NDK (arm64-v8a, x86_64) ; Gradle exécute les tests unitaires et assemble l'APK de débogage | À chaque push |
| Captures d'écran de l'émulateur Android | Linux | Installe l'APK dans l'émulateur, capture chaque écran à l'aide des arguments de démo, et mesure approximativement le temps de démarrage et le temps par image | Déclenché manuellement, ou lorsque le message de commit contient `[ci shot]` |
| iOS | macOS | XcodeGen génère le projet, exécute les tests unitaires, compile la bibliothèque statique Rust, compile l'application pour le simulateur (non signée), capture chaque écran à l'aide des arguments de démo, et mesure approximativement le temps de démarrage et le temps par image | Déclenché manuellement, ou lorsque le message de commit contient `[ci ios]` |
| Connexion à un hôte réel (`real-host.yml`) | Windows, Linux, macOS | Télécharge l'hôte TailRemote v2.1.0 et l'exécute sur une machine Windows ou macOS. `desktop-smoke` et le simulateur iOS se connectent sur cette même machine ; l'émulateur Android tourne sur une seconde machine, sous Linux (parmi les machines hébergées, celles sous Linux disposent de l'accélération matérielle dont l'émulateur a besoin), et atteint l'hôte Windows par un tunnel WireGuard établi entre les deux. Il se connecte en mode Direct, pilote les entrées tactiles et clavier, et prend des captures d'écran | Les push sur les branches autres que main qui touchent ce workflow, `tools/realhost/` ou `tools/desktop-smoke/`, puis selon la présence de `[ci host]`, `[ci host-mac]`, `[ci host-ios]`, `[ci host-android]` dans le message de commit ; il peut aussi être lancé manuellement |

Les push qui ne modifient que la documentation (`*.md`, `docs/`, `tools/showcase/`, `LICENSE`) ne le déclenchent pas ; un message de commit contenant `[skip ci]` non plus.
Les machines macOS sont facturées avec un multiplicateur plus élevé que Linux, le job iOS ne s'exécute donc pas à chaque fois.
Le job Android ne place pas de wrapper Gradle dans le dépôt : il utilise le Gradle de la machine pour générer un wrapper 8.9 dans un répertoire vide, puis utilise celui-ci.

## Ce qui a été vérifié et ce qui ne l'a pas été

Vérifié (ordinateur de bureau Linux x86_64) :

- Les commandes `cargo` de « Compilation et tests sur l'ordinateur de bureau » ci-dessus.
- `include/taildesk_ffi.h` a fait l'objet d'une vérification syntaxique avec un compilateur C11.
- Le format des paquets, les machines à états d'entrée, l'analyse du SPS, la conversion des coordonnées, les intervalles de reconnexion, la logique de décision du décodeur et la sûreté de l'API C vis-à-vis des threads ont chacun des tests unitaires.

L'historique des commits a été réécrit une fois avant que le dépôt ne soit rendu public : seule l'adresse e-mail du premier commit a été remplacée, et le contenu des fichiers n'a pas changé. Les identifiants de commit dans ce document sont ceux d'après la réécriture ; les enregistrements des exécutions GitHub Actions de cette époque ont été supprimés et sont introuvables sur le web.

Vérifié (GitHub Actions, 2026-12-16, deux exécutions, pour les commits `e113796` et `d4666a9`) :

- Android : `cargo ndk` a compilé `libtr_ffi.so` pour arm64-v8a et x86_64 avec le NDK ; 20 symboles JNI sont exportés, soit le même nombre que les déclarations `external fun` dans `NativeBridge.kt` ;
  les 68 tests de `testDebugUnitTest` ont réussi ; `assembleDebug` a produit un APK de débogage qui contient `libtr_ffi.so` pour les deux ABI.
- iOS : XcodeGen 2.49.0 peut lire `project.yml` ; les 27 tests de `TailDeskTests` ont réussi sur Xcode 16.4 ;
  `tr-ffi` a compilé une bibliothèque statique pour `aarch64-apple-ios-sim` ; `TailDesk` a été compilé et lié pour le simulateur (non signé) ;
  l'application a démarré sur un simulateur d'iPhone et son processus était toujours en vie après 15 secondes.
- Émulateur Android (Android 14, API 34, x86_64) : l'APK de débogage s'est installé, `MainActivity` a démarré à froid avec succès et est restée au premier plan, le processus était toujours en vie après 12 secondes, et il n'y avait aucun FATAL dans logcat.

Vérifié à nouveau après la refonte de l'interface (GitHub Actions, 2026-12-16, commit `0ca23d8`, les quatre jobs ont réussi) :

- Android : les 79 tests de `testDebugUnitTest` ont réussi, et `assembleDebug` a produit un APK de débogage.
- iOS : les 33 tests de `TailDeskTests` ont réussi, et `TailDesk` a été compilé et lié pour le simulateur (non signé).
- L'émulateur et le simulateur : à l'aide des arguments de démo, chacun des huit écrans (la page de connexion, un message d'échec de connexion, Connexion en cours, Reconnexion, Instable, l'écran distant, la rangée de touches spéciales, Réglages) a été ouvert une fois ; le processus était toujours en vie à chaque fois, et il n'y avait aucun FATAL dans le logcat d'Android.
  Cela confirme seulement que les écrans s'affichent ; les gestes et les touches ont été exercés plus tard, face à un hôte réel (ci-dessous).

Vérifié à nouveau après la traduction des applications (GitHub Actions, 2026-12-16, commit `97fff0b`, les quatre jobs ont réussi) :

- Cœur Rust, y compris `tools/l10n/check.py`, qui vérifie les catalogues de chaînes des huit langues sur chaque plateforme (mêmes clés et mêmes espaces réservés dans chaque langue).
- Android : les tests unitaires ont réussi et `assembleDebug` a produit un APK de débogage avec les huit langues.
- iOS : `TailDeskTests` a réussi, et `TailDesk` a été compilé et lié pour le simulateur (non signé).
- L'émulateur et le simulateur : les huit écrans ont été capturés à nouveau, cette fois avec l'interface en anglais.

Connecté à un hôte réel (GitHub Actions, 2026-12-16, `.github/workflows/real-host.yml` ; l'hôte est l'exécutable TailRemote v2.1.0 de la page de publication en amont, vérifié après téléchargement par rapport au SHA-256 officiellement publié) :

- `desktop-smoke` face à l'hôte sur une machine Windows (commit `c41fe0f`) : il s'est connecté en mode Direct et a reçu la première image clé H.264 (180145 octets, d'après le journal).
  Une exécution ultérieure (commit `a4fd058`) a aussi envoyé des entrées : du texte saisi, des déplacements du pointeur, un clic sur le bouton Démarrer, Échap, un glissement et un clic droit ont chacun pris effet sur l'hôte.
- Le simulateur iOS face à l'hôte sur la même machine macOS (commits `00b1b8a`, `4298e48` et `53f491a`) : `GET /api/status` sans jeton a renvoyé 401 ; l'application est passée de « Connexion en cours » à « Connecté » en une demi-seconde environ ;
  le bureau de l'hôte est visible dans la capture d'écran ; le texte envoyé par l'application est apparu dans le document de l'hôte (visible dans la capture d'écran de l'hôte lui-même) ; l'état de l'hôte indiquait une session directe, 1024x768, 16 fps (deuxième exécution).
  Pour que l'hôte puisse capturer l'écran et envoyer des entrées sur une machine sans personne devant, le script a modifié directement la base de données de confidentialité de cette machine jetable (Enregistrement de l'écran, Accessibilité) ; sur votre propre Mac, accordez ces autorisations à la main comme le décrivent les instructions de TailRemote.
- Tactile iOS face à cet hôte (commit `53f491a`, le test d'interface `TouchOnRealHostTests`) : le test a injecté des touchers dans l'application, et une fenêtre de surveillance que le test avait ouverte sur l'hôte a enregistré ce qui arrivait.
  Un glissement à un doigt de (30, 20) points a déplacé le pointeur de l'hôte de (+135, +90) ; un appui a donné un clic gauche ; un appui à deux doigts a donné un clic droit, aussi bien comme tout premier geste qu'après un appui ;
  un appui long suivi d'un glissement a maintenu le bouton gauche enfoncé pendant 18 déplacements ; un déplacement à deux doigts a donné 32 événements de défilement ; la touche Esc de la rangée de touches spéciales est arrivée (code de touche 53) ; 33 caractères saisis sur le clavier à l'écran sont arrivés.
  Les touchers à deux doigts ont été synthétisés via l'interface d'événements de XCTest.
- L'émulateur Android face à l'hôte sur une seconde machine (commit `f577960`) : l'émulateur (Android 14, API 34, x86_64) tournait sur une machine Linux avec KVM et l'hôte sur une machine Windows, reliées par un tunnel WireGuard entre les deux.
  L'application s'est connectée en 4.9 secondes et l'hôte a listé la session ; le texte envoyé depuis l'application est apparu dans le Bloc-notes de l'hôte ; un balayage a déplacé le pointeur de l'hôte ; un appui avec le pointeur sur le bouton Démarrer a ouvert le menu Démarrer ;
  un appui long suivi d'un glissement a déplacé la fenêtre du Bloc-notes ; l'application était toujours connectée après une rotation et à la fin de l'exécution, environ cinq minutes plus tard ; après la déconnexion, la session avait disparu de la liste de l'hôte.
  Les touchers ont été injectés avec `adb`.
  (Cinq tentatives antérieures faisaient tourner l'émulateur sur la machine Windows à côté de l'hôte ; les machines Windows hébergées standard n'ont pas d'accélération matérielle pour lui, et il n'a jamais démarré.)

Non vérifié :

- **Aucun doigt n'a touché l'écran.** Chaque toucher ci-dessus a été injecté par un outil de test dans un émulateur ou un simulateur.
- Android face à un hôte réel : le défilement à deux doigts et le clic droit à deux doigts n'ont pas été exercés (la commande d'entrée d'`adb` ne peut pas injecter deux doigts).
- iOS face à un hôte réel : le glissement avec le téléphone en paysage n'a pas été mesuré (la surveillance côté hôte s'était déjà arrêtée à ce moment-là).
- Le mode Tailscale Serve (https) n'a pas été essayé ; il nécessite un vrai tailnet avec les certificats HTTPS activés. Face à un hôte réel, seul le mode Direct a été vérifié.
- La latence et les images perdues n'ont pas été mesurées. L'exécution à deux machines passe par un tunnel entre deux machines dans le cloud, et non par un réseau domestique ou mobile.
- Il n'a pas été exécuté sur un appareil physique. Personne ne l'a réellement utilisé pour voir si les transitions, le retour des gestes et le retour haptique sont fluides.
- iOS : il n'a pas été compilé pour la cible appareil (`aarch64-apple-ios`) et n'a pas été signé. `-lresolv` dans les réglages de l'édition de liens est peut-être inutile (voir `ios/README.md`).
- Android : il n'a pas été vérifié que `libtr_ffi.so` respecte l'exigence d'alignement sur des pages de 16 Ko ; aucune compilation de release ni signature n'a été faite.
- Détection d'une connexion interrompue et reconnexion : seules les fonctions pures qui prennent la décision ont été testées ; cela n'a pas été testé face à une vraie interruption du réseau.
- Envoi de texte sous forme de frappes lorsque l'hôte est sous Linux : la table de correspondance est une disposition de clavier américaine écrite par ce projet lui-même et n'a pas été vérifiée face à un hôte.

## Langues

Les applications sont livrées en anglais (par défaut), chinois traditionnel, chinois simplifié, japonais, coréen, allemand, espagnol et français.
Elles suivent la langue du système (sur Android 13 et versions ultérieures, le réglage de langue par application fonctionne aussi) ; il n'y a pas de sélecteur de langue dans l'application.
Les traductions des applications et de ces pages ont été faites par machine et n'ont pas été relues par des locuteurs natifs ; les corrections sont les bienvenues.
