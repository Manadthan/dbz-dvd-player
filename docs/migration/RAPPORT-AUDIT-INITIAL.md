# DBZ LaserMedia Lab — Rapport d'audit initial (Étapes A + B)

- Date : 2026-12-01
- Statut : **proposition — en attente de validation**. Aucun code applicatif n'a été modifié.
- Dépôts audités (branche `claude/dbz-lasermedia-migration-audit-jin48t`, identique à la branche par défaut au moment de l'audit) :

| Dépôt | Commit audité | Nature |
|---|---|---|
| `Manadthan/lasermediaplayer` | `18f40b2` (2026-11-30), branche `master` | **fork public de `liblaser/LaserMediaPlayer`** (auteur : Pierre Bogdanovscky) |
| `Manadthan/dbz-dvd-player` | `897337f` = v4.0.2 « FlacSync V2.1 » (2026-11-30) | projet DBZ, public |
| `Manadthan/liblaser` | `0057958` | fork de `liblaser/liblaser` (bibliothèque C, accès SCSI/USB au lecteur) |
| `Manadthan/docker-android` | `1d1c03e` | fork de `HQarroum/docker-android` (émulateur Android en conteneur, **exige KVM**) |

Légende des niveaux de preuve : **[vérifié]** = constaté par une commande dans cette session ; **[déduit]** = lu dans le code/la doc, non exécuté ; **[à vérifier]** = hypothèse.

---

## 1. Audit de LaserMediaPlayer (LMP)

### 1.1 Identité et versions
- Version `0.2.1` (non publiée, `ChangeLog`), versionCode 2. Pas de tag Git dans le fork. [vérifié]
- 50 commits, quasi tous de Pierre Bogdanovscky (amont). Le fork `Manadthan/lasermediaplayer` **ne contient aucune modification DBZ** : c'est un miroir de l'amont. [vérifié]
- L'amont réel à suivre est donc **`liblaser/LaserMediaPlayer`**, pas `Manadthan/lasermediaplayer`. L'écart fork ↔ amont n'a pas pu être mesuré (dépôt hors du périmètre GitHub de cette session). [à vérifier]

### 1.2 Toolchain
| Élément | Valeur |
|---|---|
| Gradle wrapper | 9.9.2 |
| AGP | 9.3.3 (Kotlin intégré à AGP, pas de plugin `kotlin-android`) |
| Kotlin | 2.4.21 (plugin compose) |
| compileSdk / targetSdk / minSdk | 37 / 37 / 23 |
| JVM target | 17 |
| UI | Jetpack Compose (BOM 2026.09.00), Material3 |
| Modules Gradle | **un seul** : `:app` |
| ABI | arm64-v8a, armeabi-v7a, x86_64 |
| libVLC | **AAR local `app/libs/libvlc-release.aar` non versionné**, construit par `external/build-libvlc.sh` à partir de deux sous-modules hébergés sur **code.videolan.org** (`Pierrebog/vlc` et `Pierrebog/libvlcjni`, branche `laser-media-player` ; VLC 4 + module `laser` + liblaser + libdvdcss/libdvdnav/libbluray/libaacs) |
| CI | aucune (`.github/` ne contient que des modèles d'issues) |
| Dépendances Java | AndroidX core/lifecycle/activity/appcompat, Compose, coroutines. **Pas de Media3/ExoPlayer, pas de kotlinx-serialization.** |

### 1.3 Architecture (≈ 11 100 lignes Kotlin)
| Zone | Fichiers | Rôle |
|---|---|---|
| Processus | `LaserApp.kt`, `MainActivity.kt` | objets globaux, navigation par état (accueil / lecteur / options) |
| Lecteurs USB | `drive/UsbDrives.kt`, `DriveRepository.kt` (714 l.), `DriveConnections.kt`, `LaserDrive.kt` | détection sysfs, permission USB, connexion unique par lecteur, polling 1,5 s des événements disque, verrou/éjection du tiroir |
| Identification | `vlc/DiscClassifier.kt`, `disc/Disc.kt`, `vlc/AlbumLookup.kt`, `disc/Film.kt`, `disc/MusicBrainz.kt` | `laser-dir://<fd>`, métadonnées laser.c, TMDB, MusicBrainz, épisodes de série |
| Moteur | `vlc/VlcEngine.kt`, `NativeEnvironment.kt`, `BdjRuntime.kt`, `PlaybackCaches.kt`, `MediaParser.kt` | instance LibVLC, env. libdvdcss/libaacs/BD-J, caches |
| Lecture | `ui/player/PlayerController.kt` (**1 171 l., cœur du cycle de vie**), `VideoPlayer.kt` (614 l.), `AudioPlayer.kt`, `PlayerParts.kt`, `PlayerScreen.kt` | événements `MediaPlayer.Event`, menus (polling `isMenu` toutes les ~0,5 s via `menuWatch`), titres/chapitres, pistes, reprise, éjection |
| Persistance | `resume/ResumeStore.kt`, `settings/AppSettings.kt`, `settings/TrackDefaults.kt`, `storage/AacsKeys.kt` | reprise par disque, langues par défaut, options |
| UI | `ui/home/*`, `ui/options/*`, `ui/theme/*` | écran disque, feuilles de pistes, options, crédits, 7 langues |

Fonctionnalités clés : CD audio, VCD, DVD-Video (avec/sans menus), DVD-Audio, Blu-ray (BD-J dans l'ART, AACS fourni par l'utilisateur), avertissements région/protection, limitation de vitesse du lecteur, désactivation du décodage matériel par codec, reprise de lecture, choix d'épisode de série sans menus, navigation pad/touch dans les menus, éjection, vérification des releases GitHub.

**Point important pour les tests :** LMP **ne sait lire que depuis un lecteur USB** (MRL `laser/dvd://<fd>`). Il n'existe aucun chemin « ouvrir une image ISO locale ». [vérifié par recherche dans le code]

---

## 2. Audit de dbz-dvd-player (DBZ)

### 2.1 Identité et versions
- `VERSION_NAME=4.0.2` ; 33 commits en 3 jours (29–30/11/2026) ; nombreuses releases APK pré-construites. [vérifié]
- Moteur de synchro de référence : **FlacSync V2.1** (commits `d70737a`, `3c877da`, `3801388`…). C'est la version **à préserver à l'identique**. [vérifié]
- CI GitHub Actions opérationnelle : `android-ci.yml` (tests unitaires + APK debug + release versionnée), `build-libvlc-aar.yml` (construit l'AAR libVLC+liblaser **arm64 uniquement** à partir de LMP `master` + `Manadthan/liblaser` ; publié en release `libvlc-aar-arm64`, 18 Mo). [vérifié]

### 2.2 Toolchain
AGP 8.10.1, Kotlin 2.2.10 (+ `kotlin-android`, `serialization`), Gradle 8.11.1, compileSdk 36 / targetSdk 35 / minSdk 23, Media3 **1.5.1**, kotlinx-serialization 1.8.1, documentfile, material-icons-extended, libVLC AAR local ou repli `libvlc-all:4.0.0-eap29`. ABI : arm64-v8a uniquement.

### 2.3 Inventaire (≈ 5 200 lignes, dont 600 de tests)
| Fichier | Lignes | Dépendances | Verdict migration |
|---|---|---|---|
| `audio/SyncPolicy.kt` | 533 | **Kotlin pur** | **Migrer à l'identique** (PLL 3 zones, EMA, hystérésis, outliers, HardSeek confirmé) |
| `audio/FlacSyncEngine.kt` | 609 | Media3 ExoPlayer, Handler, SystemClock | **Migrer à l'identique** (vitesse/Sonic, latence de seek EMA, stall/underrun, `sync.log`) |
| `catalog/CatalogModels.kt` | 146 | kotlinx-serialization | **Migrer** (catalogue, `PonyCanyonLayout`, offsets, `segment_offsets`, `rate_factor`) |
| `catalog/CatalogRepository.kt` | 164 | SAF / DocumentFile | **Migrer** (recherche FLAC, noms HKB/Fuji + Team Mirolo) |
| `storage/UserPrefsStore.kt` | 70 | SharedPreferences | **Migrer** (dossier FLAC, offsets utilisateur par épisode/piste, preset vidéo) |
| `video/VideoFilterConfig.kt` | 116 | aucune | **Migrer** (presets → options libVLC) |
| `video/GlVideoFilterView.kt` + `assets/shaders/dbz_enhance.frag` | 340 + 140 | GLES 3.0 | **Migrer en dernier** (impacte le rendu vidéo de LMP) |
| `vlc/DvdPlayerController.kt` | 658 | libVLC | **Ne pas migrer tel quel** : extraire la logique DBZ (résolution d'épisode, gating menus, mute DVD, offsets, sélection de piste, bascule menu→filtres) ; le reste est un doublon de `PlayerController` LMP |
| `ui/player/PlayerScreen.kt`, `ui/home/HomeScreen.kt` | 308 + 310 | Compose | **Reprendre partiellement** : sélecteur de piste audio, réglage d'offset, preset vidéo, télémétrie ; abandonner l'écran d'accueil (LMP est supérieur) |
| `usb/UsbDriveManager.kt`, `usb/NativeEnvConfig.kt`, `vlc/DiscClassifier.kt`, `vlc/VlcEngine.kt`, `DbzDvdApp.kt`, `MainActivity.kt` | ~720 | — | **Abandonner** (doublons simplifiés de LMP). Récupérer seulement les options `--menu-language=ja --audio-language=ja` (→ réglages de langues LMP) |
| Source « LocalTestMedia » (ISO via SAF) dans `DvdPlayerController` | — | ParcelFileDescriptor | **Migrer** comme source de test (indispensable pour tester sans lecteur USB) |
| `data/*.json`, `assets/default_catalog.json` | — | — | **Migrer** |
| `tools/sync_check/check_sync.py`, `dvd_iso_info.py` | 212 + 190 | Python pur | **Migrer vers le laboratoire** |
| Tests : `SyncPolicyTest` (33 tests), `CatalogModelsTest`, `VideoFilterConfigTest`, `PonyCanyonLayoutTest` | 600 | JUnit 4 | **Migrer** ; servent de garde-fou de non-régression |

### 2.4 Interface du moteur de synchro (contrat à brancher sur LMP)
`FlacSyncEngine` expose déjà une API événementielle propre — c'est ce qui rend la migration réaliste :

```
loadExternalTrack(uri, track, episode)   useDvdOriginal()
onMenuStateChanged(inDvdMenu)            onVideoPlayStateChanged(playing)
onVideoTimeChanged(vlcTimeMs)            onVideoSeeked(targetVideoMs)
setUserOffsetAdjustmentMs(ms)            release()
telemetry: StateFlow<FlacSyncTelemetry>  (+ sync.log dans getExternalFilesDir)
```
Le son DVD est coupé par `mediaPlayer.volume = 0` pendant un épisode avec FLAC actif et rétabli à 100 dans les menus (le flux audio DVD reste décodé : l'horloge de libVLC n'est pas perturbée).

---

## 3. Tableau comparatif des fonctionnalités

| Fonctionnalité | LMP | DBZ | Décision |
|---|---|---|---|
| Détection lecteurs USB, permission, nom du lecteur | ✅ complet (sysfs, filtrage non-optiques, reconnexion) | ✅ simplifié | **LMP** |
| Suivi insertion/retrait disque, verrou et éjection du tiroir | ✅ | ⚠️ partiel | **LMP** |
| Identification disque (`laser-dir`, métadonnées, région, protection) | ✅ | ✅ (même source laser.c) | **LMP**, + identification Pony Canyon DBZ par-dessus |
| Lecture DVD libVLC, menus originaux, navigation pad/touch | ✅ | ✅ | **LMP** |
| Titres / chapitres / épisodes sans menus | ✅ | ✅ (spécifique PC) | **LMP** + mapping Pony Canyon |
| Pistes audio/sous-titres natives, langues par défaut | ✅ | ⚠️ (options globales `ja`) | **LMP** |
| Reprise de lecture | ✅ | ❌ | **LMP** (+ réalignement FLAC à la reprise : nouveau besoin) |
| Blu-ray, CD, VCD, DVD-Audio, MusicBrainz/TMDB | ✅ | ❌ | **LMP** (inchangé) |
| Limitation vitesse lecteur | ✅ option | ✅ option `limitDriveSpeed2x` | **LMP** |
| Décodage matériel désactivable | ✅ par codec | ⚠️ `:mediacodec-exclude` dans les presets | **LMP**, presets DBZ en complément |
| Lecture ISO locale (SAF) | ❌ | ✅ | **à migrer** (source de test) |
| FLAC externe synchronisé (Media3) | ❌ | ✅ V2.1 | **à migrer** |
| Catalogue Pony Canyon, mapping titre→épisode, offsets | ❌ | ✅ | **à migrer** |
| Découverte automatique des FLAC | ❌ | ✅ | **à migrer** |
| Offset utilisateur persistant par épisode/piste | ❌ | ✅ | **à migrer** |
| Presets vidéo libVLC (yadif…) | ❌ | ✅ | **à migrer** |
| Shader GLES 3.0 (couleur, CAS, deband, overscan, CRT) | ❌ | ✅ | **à migrer en dernier** |
| Télémétrie / `sync.log` | ❌ | ✅ | **à migrer** (alimente le labo) |
| UI 4:3 / RP6 | partiel (FormFactor) | ✅ | adapter dans la couche DBZ |
| CI (tests + APK + AAR) | ❌ | ✅ | **à reprendre** dans le fork LMP |

---

## 4. Architecture cible proposée

### 4.1 Principe
LMP reste propriétaire du lecteur, du disque et du cycle de vie libVLC. Le DBZ est un **greffon** qui observe la lecture et pilote un second lecteur audio (ExoPlayer) ; il ne remplace aucune classe LMP.

```
┌──────────────────────── :app (code LMP amont) ─────────────────────────┐
│ DriveRepository → DiscClassifier → PlayerController ── libVLC (vidéo,  │
│                                        │                menus, audio JP)│
│                                        │ (≈ 6 points d'appel)           │
│                          PlaybackExtension (interface, ~40 lignes)      │
└────────────────────────────────────────┼────────────────────────────────┘
                                         ▼
┌──────────────── :dbz (bibliothèque Android) ───────────────────────────┐
│ DbzPlaybackExtension : identification Pony Canyon, résolution épisode, │
│   gating menus, mute DVD, choix de piste, offsets, presets vidéo       │
│ FlacSyncEngine (Media3)  CatalogRepository (SAF)  UserPrefsStore       │
│ UI Compose DBZ (sélecteur piste, offset, télémétrie, dossier FLAC)     │
│ GlVideoFilterView + shaders (phase tardive)   Source ISO locale        │
└────────────────────────────────────────┼────────────────────────────────┘
                                         ▼
┌──────────────── :dbz-sync (bibliothèque Kotlin/JVM pure) ──────────────┐
│ SyncPolicy, CatalogModels, PonyCanyonLayout, (futur) simulateur        │
│ → testable dans le cloud sans SDK Android                              │
└────────────────────────────────────────────────────────────────────────┘
```

### 4.2 Modules
| Module | Type | Contenu | Pourquoi |
|---|---|---|---|
| `:app` | existant (amont) | inchangé sauf points d'extension | minimiser les conflits |
| `:dbz-sync` | `kotlin("jvm")` | `SyncPolicy`, modèles catalogue, `PonyCanyonLayout` | **vérifié** : compile et passe 34 tests sur JVM hôte sans SDK Android |
| `:dbz` | `com.android.library` | tout le reste du DBZ | isole Media3, serialization, shaders |

Les packages `io.github.manadthan.dbzdvd.*` sont **conservés** : fichiers déplacés sans renommage → diff minimal, `git log --follow` lisible, comparaison triviale avec dbz-dvd-player.

Toolchain : les modules DBZ s'alignent sur celle de LMP (AGP 9.3.3, Kotlin 2.4.21, compileSdk 37). **Media3 reste en 1.5.1** au début (le comportement de seek/Sonic d'ExoPlayer conditionne le réglage de V2.1) ; une montée de version sera une étape séparée, mesurée par le labo.

### 4.3 Points d'extension dans le code LMP (modifications du socle)
Une interface unique `PlaybackExtension` dans `:app` (nouveau fichier, ~40 lignes) + appels dans le socle :

| Événement nécessaire | Source dans LMP | Appel moteur DBZ |
|---|---|---|
| Démarrage lecture d'un disque | `PlayerController.start()` | identification Pony Canyon, création du moteur |
| Entrée / sortie menu | `refreshMenuState()` (polling `menuWatch`) | `onMenuStateChanged` + volume DVD 100 / 0 |
| Démarrage / changement de titre | `Event.Vout`/`LengthChanged`/`refreshMenuState` | résolution épisode → `loadExternalTrack` ou `useDvdOriginal` |
| Changement de chapitre | `TimeChanged` (saut) / `nextChapter`/`previousChapter` | `onVideoSeeked` (réancrage) |
| Temps vidéo | `Event.TimeChanged` | `onVideoTimeChanged` |
| Pause / reprise / buffering | `Event.Playing`/`Paused`/`Buffering` | `onVideoPlayStateChanged` (gel de l'horloge, cf. v0.2.7) |
| Seek utilisateur | `seekBy()` / `seekTo()` | `onVideoSeeked` |
| Reprise de lecture (resume) | `applyResume()` | `onVideoSeeked` après positionnement |
| Fin / arrêt / éjection / retrait disque | `EndReached`, `Stopped`, `close()`, `closeAndEject()` | `useDvdOriginal` puis `release` |
| Destruction / recréation | `close()` ; l'activité a `configChanges` donc pas de recréation à la rotation | `release` |
| UI | `VideoPlayer.kt` (overlay) | emplacement pour les contrôles DBZ |

Estimation : **6 à 8 fichiers du socle touchés, ~60 à 120 lignes ajoutées, aucune supprimée** (`settings.gradle.kts`, `app/build.gradle.kts`, `LaserApp.kt`, `PlayerController.kt`, `VideoPlayer.kt`, `OptionsScreen.kt`, + source ISO : `MainActivity.kt`/`HomeScreen.kt`). Le shader GL ajoutera `VideoPlayer.kt` (surface de rendu) : c'est le point le plus invasif, d'où sa position en fin de plan.

**Option recommandée à moyen terme :** proposer l'interface `PlaybackExtension` (générique, sans rien de DBZ) à l'amont `liblaser/LaserMediaPlayer`. Si elle est acceptée, le socle n'a plus aucun patch spécifique.

### 4.4 Gestion audio : pas de double sortie
- FLAC actif uniquement si : disque reconnu Pony Canyon **et** hors menu **et** épisode résolu **et** piste FLAC choisie et trouvée.
- Sinon : `useDvdOriginal()` (ExoPlayer en pause, volume DVD 100).
- Le flux audio DVD n'est pas désélectionné (seulement `volume=0`) pour ne pas changer l'horloge maîtresse de libVLC.
- Blu-ray, CD, autres DVD : extension inactive, comportement LMP strictement identique.

### 4.5 Variantes de build
Proposition : deux *product flavors* dans `:app` — `stock` (sans `:dbz`, extension no-op = LMP d'origine) et `dbz` (applicationId distinct, ex. `io.github.manadthan.dbzlaser`). Le labo peut ainsi tester **LMP d'origine et la version migrée depuis le même arbre**, et les deux apps coexistent sur le RP6. (Décision n° 5.)

---

## 5. Stratégie de synchronisation avec les releases amont

### 5.1 Branches et remotes (dans `Manadthan/lasermediaplayer`)
```
remote upstream = https://github.com/liblaser/LaserMediaPlayer
master          = miroir exact de upstream/master (jamais de commit DBZ)
dbz/main        = branche produit : master + commits DBZ
dbz/upstream-<version>  = branche temporaire d'intégration d'une release
```
- Intégration d'une release : `git merge <tag-ou-commit-amont>` dans une branche `dbz/upstream-<version>`, résolution, tests labo, puis fusion dans `dbz/main`. **Merge plutôt que rebase** : la branche est publiée, l'historique DBZ reste intact, et `git rerere` mémorise les résolutions de conflits répétitives.
- Fichier versionné `UPSTREAM_VERSION` (version, commit, date) + journal `docs/dbz/UPSTREAM-UPDATES.md`.

### 5.2 Ce qu'on peut savoir à tout moment
| Question | Commande |
|---|---|
| Version amont intégrée | `cat UPSTREAM_VERSION` ; `git merge-base dbz/main upstream/master` |
| Modifications DBZ | `git log --oneline $(git merge-base dbz/main upstream/master)..dbz/main` |
| Fichiers du socle modifiés | `git diff --stat <base>..dbz/main -- app/` (doit rester court) |
| Patchs à risque pour la prochaine release | `git diff <base>..upstream/master -- <fichiers du socle modifiés>` |

Ces commandes seront encapsulées dans `lab.sh upstream-status`.

### 5.3 Couplage critique : l'AAR libVLC
L'AAR expose une API libvlcjni **patchée** (`getMetaExtra`, MRL `laser*`). Il doit être reconstruit **depuis les sous-modules du commit amont intégré** à chaque mise à jour. Proposition : workflow GitHub Actions dans le fork LMP (repris de `build-libvlc-aar.yml` de DBZ), arm64 + x86_64, publié en release taguée par le commit des sous-modules, et récupéré par le labo via l'API REST (procédé **vérifié** dans cette session).

### 5.4 Procédure de mise à jour (résumé)
1. `lab.sh upstream-fetch` → liste des nouveaux commits amont, fichiers du socle touchés par les deux côtés.
2. Branche d'intégration, merge, résolution.
3. Si les sous-modules ont changé : reconstruction AAR (CI).
4. `lab.sh test all` : tests JVM, build APK `stock` + `dbz`, scénarios labo, comparaison avec l'historique.
5. Campagne RP6 (checklist).
6. Fusion, mise à jour `UPSTREAM_VERSION`, `UPSTREAM-UPDATES.md`, `PROJECT_STATUS.md`.

---

## 6. Audit des capacités de Claude Code Cloud (constaté le 2026-12-01)

| Capacité | Résultat | Détail |
|---|---|---|
| Système | ✅ [vérifié] | Ubuntu 24.04.5, x86_64, root, 4 vCPU Xeon 2,3 GHz, 15 Gio RAM, pas de swap |
| Disque | ✅ [vérifié] | ~61 Go disponibles (quota par session, `df` trompeur) |
| Persistance du système de fichiers entre sessions | ❌ | conteneur éphémère : dépôts reclonés à chaque session, tout le reste perdu (y compris scratchpad, caches Gradle, images Docker) |
| Durée de vie | ⚠️ | conteneur récupéré après inactivité ou fin de session |
| Retrouver les dépôts | ✅ | via GitHub (branches poussées). Ce qui n'est pas poussé est perdu. |
| Configuration persistante | ✅ | **l'environnement cloud** (hôtes réseau autorisés, variables, *setup script* exécuté à chaque nouveau conteneur) persiste |
| Docker CLI + Compose | ✅ [vérifié] | Docker 29.9.3, Compose v5.7.1 |
| Démon Docker | ⚠️ [vérifié] | non démarré par défaut ; `dockerd` se lance manuellement et exécute des conteneurs (pull Docker Hub OK) |
| Volumes persistants | ❌ | volumes Docker = disque du conteneur, perdus en fin de session |
| KVM / virtualisation matérielle | ❌ [vérifié] | pas de `/dev/kvm`, pas de flags `vmx`/`svm` (on est déjà dans une VM) |
| Android Emulator | ❌ | x86_64 sans KVM : non supporté/inutilisable ; images ARM64 non exécutables sur hôte x86_64. `docker-android` exige KVM. |
| GPU | ❌ [vérifié] | pas de `/dev/dri` ; rendu logiciel seulement (lavapipe/SwiftShader présents) |
| GitHub | ✅ [vérifié] | REST via `gh api` OK ; **GraphQL refusé** (`gh release download` échoue, contournement REST vérifié : AAR 18 Mo téléchargé) ; push limité aux branches `claude/...` |
| Maven Central, Gradle Plugin Portal, services.gradle.org | ✅ [vérifié] | compilation Kotlin JVM + tests réussie |
| **dl.google.com / maven.google.com** | ❌ [vérifié] | **bloqués** → impossible de télécharger AGP, AndroidX, Media3, SDK, NDK, émulateur : **aucun build Android en l'état** |
| code.videolan.org, download/get.videolan.org | ❌ [vérifié] | bloqués → sous-modules libVLC et contribs VLC inaccessibles |
| Paquets apt | ✅ [vérifié] | `vlc-bin` 3.0.20, `libdvdnav4`, `lsdvd` disponibles ; `libdvdcss2` absent |
| Outils présents | ✅ [vérifié] | JDK 21, Gradle 8.14.3, Python 3, Node, ffmpeg/ffprobe, rclone |
| Fichiers volumineux | ⚠️ | possible pendant la session (61 Go) mais rien ne persiste ; à rapatrier à chaque session depuis un stockage externe |
| Accès à l'ordinateur de l'utilisateur | ⚠️ possible | via *Remote Control* (app Claude desktop) : une session cloud peut exécuter des commandes dans un dossier partagé du PC → **piloter `adb` vers le RP6 branché au PC** [à vérifier] |

Conclusion : le cloud convient pour **le code, les builds (après ouverture de `dl.google.com`), les tests JVM du moteur de synchro, l'analyse ISO/FLAC et la production de rapports**. Il ne convient **pas** pour exécuter Android.

---

## 7. Faisabilité Docker + Android Emulator + ISO + FLAC

| Brique | Dans Claude Code Cloud | Alternative réaliste |
|---|---|---|
| Docker Compose pour orchestrer | techniquement possible, **peu utile** (rien ne persiste, pas d'émulateur à orchestrer) | un `Dockerfile` de build Android optionnel, réutilisable sur PC/CI ; le cloud utilise le *setup script* |
| Android Emulator | **impossible** (pas de KVM) | **GitHub Actions** (runners Linux avec KVM) avec image x86_64 + AAR x86_64 ; ou PC de l'utilisateur avec `docker-android` |
| Exposition de l'ISO à Android | n/a | `adb push` de l'ISO dans le stockage de l'appareil + ouverture via SAF par la source « ISO locale » (à migrer). Monter l'ISO dans un conteneur ne la rend **pas** accessible à Android/libVLC. |
| ISO sur l'hôte | ✅ | `lsdvd`, `dvd_iso_info.py` (IFO), VLC 3 + libdvdnav (ISO **déchiffrée** uniquement, pas de libdvdcss) pour vérifier titres/chapitres/durées |
| FLAC sur l'hôte | ✅ | ffprobe/`check_sync.py` : durées, STREAMINFO, cohérence avec le catalogue |
| Moteur de synchro | ✅ **vérifié** | `SyncPolicy` + 34 tests passent sur JVM. Un **simulateur** (horloge VLC avec gigue, lecteur FLAC simulé avec latence de seek, underruns, stalls, sauts de chapitre, pauses) permettra des métriques de drift reproductibles par version |
| Média de test publiable | ✅ | **DVD synthétique** généré (ffmpeg + dvdauthor + genisoimage, paquets apt) reproduisant la structure Pony Canyon (Title 1 Play All, 2 Marathon, 3..8 épisodes à 6 chapitres, label `DRAGON_BALL_Z_99`) + FLAC synthétiques à repères temporels. Aucun contenu protégé → utilisable en CI publique et émulateur |

**Limite importante :** même sur émulateur, la sortie audio (AudioTrack) et le décodage vidéo n'ont pas le comportement temporel d'un vrai appareil : les mesures de drift en émulateur sont indicatives, pas probantes.

---

## 8. Stratégie de persistance du laboratoire

La persistance native n'existe pas : le labo doit être **entièrement reconstructible** à partir de ressources durables.

| Élément | Support durable | Restauration |
|---|---|---|
| Code applicatif (branches, historique) | GitHub (`lasermediaplayer`, `dbz-dvd-player`) | clone automatique à l'ouverture de session |
| Labo : `CLAUDE.md`, `PROJECT_STATUS.md`, docs, `lab.sh`, scripts, scénarios, définitions de rapports | **nouveau dépôt privé `Manadthan/dbz-lasermedia-lab`** (proposé) | attaché à la session → son `CLAUDE.md` est chargé automatiquement |
| Historique des résultats (JSON de métriques, rapports Markdown) | dépôt labo (fichiers légers, commités) | `git pull` |
| Logs volumineux (logcat, `sync.log` longs) | releases du dépôt labo **privé** (assets), ou compressés | `gh api` REST |
| Outils et dépendances | **environnement cloud dédié** « DBZ LaserMedia Lab » : hôtes autorisés + *setup script* (SDK Android, apt `lsdvd vlc-bin dvdauthor genisoimage flac`, démarrage `dockerd` si utile) | automatique à chaque nouveau conteneur |
| Caches Gradle | non persistants | re-téléchargés (~quelques minutes) |
| AAR libVLC | releases GitHub (CI) | `lab.sh fetch-aar` |
| ISO / FLAC personnels | **jamais dans GitHub** ; voir décision n° 4 | selon option choisie |

Organisation du dépôt labo (adaptée de la proposition initiale) :
```
dbz-lasermedia-lab/
├── CLAUDE.md                 point d'entrée de chaque session
├── PROJECT_STATUS.md
├── lab.sh                    init | doctor | build | test <couche> | report | upstream-status | fetch-aar | device-run
├── lab.conf.example          chemins locaux ISO/FLAC, appareil adb (lab.conf non versionné)
├── environment/              setup-cloud.sh, Dockerfile.android-build (optionnel), apt-packages.txt
├── tests/
│   ├── sync-sim/             simulateur + scénarios (dépend de :dbz-sync)
│   ├── media-check/          check_sync.py, dvd_iso_info.py, validation catalogue
│   ├── synthetic-media/      générateur DVD/FLAC synthétiques
│   └── device/               scénarios adb (install, intents, touches, collecte logcat + sync.log)
├── test-results/
│   ├── history/              <date>_<app>_<commit>.json
│   └── reports/              <date>_<app>_<commit>.md
└── documentation/            ARCHITECTURE.md, ENVIRONMENT.md, TESTING.md, UPSTREAM-UPDATES.md
```
Les dépôts applicatifs ne sont **pas** des sous-modules du labo : ils restent indépendants ; `lab.sh` les trouve (`/home/user/<repo>` dans le cloud, `repositories/` ailleurs).

Continuité entre sessions : à **vérifier explicitement en étape C** (ouvrir une seconde session, exécuter `lab.sh doctor`, constater que l'état est retrouvé sans réinstallation manuelle).

---

## 9. Limites de l'émulation par rapport au RP6 réel

| Aspect | Cloud / émulateur | RP6 réel |
|---|---|---|
| Lecteur USB, permission, alimentation, erreurs de lecture, éjection | non testable | **seul lieu de validation** |
| CSS / libdvdcss sur disque physique | non | oui |
| Décodage MediaCodec (Adreno 740) | non (logiciel) | oui |
| Timing AudioTrack / latence de sortie / Sonic | approximatif | réel |
| Drift réel VLC ↔ ExoPlayer | simulé (modèle) | mesuré (`sync.log`) |
| Shaders GLES 3.0 | SwiftShader (fonctionnel, pas les performances) | Adreno 740 (et Adreno 530 pour la Tab S3) |
| Pad / manette | événements clavier simulés | réel |
| Logique de synchro (décisions PLL) | **reproductible et exacte** | dépend du matériel |

Un test cloud réussi ne garantit **pas** le fonctionnement avec le lecteur DVD USB réel. Chaque jalon de migration se termine par une campagne RP6.

---

## 10. Architecture des tests

| Couche | Où | Déclencheur | Contenu |
|---|---|---|---|
| **T0 – JVM** | cloud + CI | chaque commit | tests unitaires `:dbz-sync` (34 existants), simulateur de synchro (métriques : drift moyen/max/p95, nb de corrections de vitesse *normales* vs hard seeks, underruns/stalls simulés, temps de convergence), validation du catalogue |
| **T1 – Build** | cloud + CI | chaque commit | `assembleDebug` flavors `stock` et `dbz`, lint, garde de **non-régression du moteur** : empreinte des fichiers `SyncPolicy.kt`/`FlacSyncEngine.kt` comparée à la référence V2.1 tant qu'aucune modification n'est décidée |
| **T2 – Médias** | cloud (si médias disponibles) | à la demande | structure ISO (titres, chapitres, durées), FLAC (durées, STREAMINFO), cohérence avec le catalogue et les offsets |
| **T3 – Android instrumenté** | GitHub Actions avec KVM (option) | PR / intégration amont | DVD **synthétique** : démarrage app, ouverture ISO, menus, sélection titre/chapitre, chargement FLAC, pause/seek/changement de piste, retour menu, arrêt ; collecte logcat + `sync.log` |
| **T4 – Appareil** | RP6 via adb (PC de l'utilisateur ; piloté depuis le cloud par Remote Control si disponible) | chaque jalon | mêmes scénarios avec ISO et FLAC réels, puis DVD physique ; collecte automatique ; analyse et rapport **dans le cloud** |
| **T5 – Manuel** | RP6 + lecteur Cocopa | chaque jalon | checklist : branchement, permission, éjection, alimentation, endurance |

Rapports : un parseur de `sync.log` + logcat (tags `DbzDvd/FlacSync`, `LaserPlayer`, `VLC`) produit un JSON normalisé puis un rapport Markdown : scénarios OK/KO, erreurs, underruns, stalls, hard seeks, drift moyen/max et courbe dans le temps, corrections de vitesse (distinguant corrections normales et défauts), **comparaison avec l'exécution précédente** de même scénario.

Le labo pilote l'app de l'extérieur (adb, intents, touches, fichiers de log) et ne dépend de l'implémentation interne que via le format de `sync.log` — format à figer et versionner.

---

## 11. Plan de migration détaillé

Chaque étape laisse le projet compilable et se termine par les tests de la couche indiquée.

| Étape | Contenu | Socle LMP touché | Validation |
|---|---|---|---|
| **C0** Environnement | environnement cloud dédié (hôtes `dl.google.com`), setup script, dépôt labo, `CLAUDE.md`, `PROJECT_STATUS.md`, `lab.sh doctor` | non | build LMP `master` d'origine réussi dans le cloud |
| **C1** CI du fork LMP | workflow AAR (arm64 + x86_64) depuis les sous-modules, workflow APK | `.github/` seulement | APK LMP d'origine identique fonctionnel sur RP6 |
| **C2** Labo T0/T2 | simulateur, parseur `sync.log`, rapport, historique ; **référence** = dbz-dvd-player v4.0.2 | non | rapport de référence V2.1 enregistré |
| **M0** Branches | `upstream` remote, `dbz/main`, `UPSTREAM_VERSION` | non | — |
| **M1** `:dbz-sync` | copie à l'identique de `SyncPolicy`, `CatalogModels` (+ `PonyCanyonLayout`) et de leurs tests | `settings.gradle.kts` | T0 : 34 tests verts, empreinte V2.1 identique |
| **M2** `:dbz` (non branché) | `FlacSyncEngine`, `CatalogRepository`, `UserPrefsStore`, catalogue, Media3 1.5.1 | `settings.gradle.kts`, `app/build.gradle.kts` (dépendance, flavors) | T1 : `stock` et `dbz` compilent ; `stock` ≡ LMP |
| **M3** Branchement synchro | `PlaybackExtension` + appels dans `PlayerController` ; `DbzPlaybackExtension` (épisode, gating menus, mute DVD) ; piste par défaut selon catalogue | `PlayerController.kt`, `LaserApp.kt`, nouveau fichier d'interface | T4 : épisode avec VF FLAC sur RP6 ; rapport comparé à la référence DBZ v4.0.2 |
| **M4** Source ISO locale | ouverture ISO via SAF comme source de test | `MainActivity.kt` / `HomeScreen.kt` | T3/T4 avec ISO |
| **M5** UI DBZ | sélecteur DVD JP / VF / JP TV, offset ±, dossier FLAC (options), télémétrie debug | `VideoPlayer.kt`, `OptionsScreen.kt` | T4 + non-régression LMP |
| **M6** Presets vidéo libVLC | yadif, etc. via options du média | `PlayerController.kt` (options) | T4 |
| **M7** Shader GL | `GlVideoFilterView` + `dbz_enhance.frag`, toucher des menus à travers la surface GL | `VideoPlayer.kt` | T4 (Adreno 740), perf |
| **M8** 4:3 / RP6 / branding | adaptation UI, icône, nom | ressources flavor `dbz` | T5 |
| **M9** Clôture | dbz-dvd-player archivé avec renvoi vers le fork | — | — |
| **U1** Première intégration amont | répétition réelle de la procédure §5.4 | — | toute la chaîne |

---

## 12. Fichiers à créer, modifier, conserver

**Dans `Manadthan/lasermediaplayer` (branche `dbz/main`)**

| Action | Fichier |
|---|---|
| Créer | `dbz-sync/build.gradle.kts`, `dbz-sync/src/main/kotlin/io/github/manadthan/dbzdvd/{audio/SyncPolicy.kt, catalog/CatalogModels.kt}`, tests associés |
| Créer | `dbz/build.gradle.kts`, `dbz/src/main/java/io/github/manadthan/dbzdvd/{audio/FlacSyncEngine.kt, catalog/CatalogRepository.kt, storage/UserPrefsStore.kt, video/*, ui/*, DbzPlaybackExtension.kt, source/LocalIsoSource.kt}`, `dbz/src/main/assets/{default_catalog.json, shaders/dbz_enhance.frag}` |
| Créer | `app/src/main/java/io/github/pierrebog/lasermediaplayer/ext/PlaybackExtension.kt` (interface générique) |
| Créer | `UPSTREAM_VERSION`, `docs/dbz/{README.md, UPSTREAM-UPDATES.md, SOCLE-PATCHES.md}`, `.github/workflows/{build-libvlc-aar.yml, android-ci.yml}` |
| Modifier (socle) | `settings.gradle.kts`, `app/build.gradle.kts`, `LaserApp.kt`, `ui/player/PlayerController.kt`, `ui/player/VideoPlayer.kt`, `ui/options/OptionsScreen.kt`, `MainActivity.kt` et/ou `ui/home/HomeScreen.kt`, `.gitignore` |
| Conserver sans modification | tout le reste de `app/` (drive, disc, vlc, resume, settings, storage, theme, update), `external/`, `README.md`, `ChangeLog` |

**Dans `Manadthan/dbz-dvd-player`** : conservé comme référence figée (v4.0.2) jusqu'à M9 ; seul ce rapport y est ajouté.

**Nouveau dépôt `Manadthan/dbz-lasermedia-lab`** : voir §8.

**`Manadthan/liblaser`** : inchangé (utilisé par la CI AAR). **`Manadthan/docker-android`** : non utilisable dans le cloud ; utile seulement sur un PC Linux avec KVM.

---

## 13. Risques

| # | Risque | Gravité | Mesure |
|---|---|---|---|
| R1 | AAR libVLC désynchronisé du code LMP (API libvlcjni patchée) | haute | AAR reconstruit depuis les sous-modules du commit intégré, tagué par ce commit |
| R2 | Régression de FlacSync V2.1 lors du portage | haute | copie à l'identique, empreinte vérifiée en T1, 33 tests, rapport comparé à la référence v4.0.2 |
| R3 | Montée de Media3 (1.5.1 → récent) modifiant seek/Sonic | moyenne | gelé en 1.5.1, montée isolée et mesurée |
| R4 | Détection menu LMP par polling (~0,5 s) vs événements DBZ : son DVD/FLAC qui se chevauchent brièvement | moyenne | gating combiné (événements + polling), mesuré sur RP6 |
| R5 | Reprise de lecture LMP non prévue par le moteur DBZ | moyenne | appel `onVideoSeeked` après `applyResume` ; scénario dédié |
| R6 | Shader GL incompatible avec le rendu LMP (`VLCVideoLayout`, plein écran, toucher des menus) | moyenne | étape isolée en fin de plan, désactivable |
| R7 | Conflits à chaque release amont dans `PlayerController.kt` (fichier très actif) | moyenne | appels d'une ligne, regroupés ; proposition de l'interface à l'amont ; `rerere` |
| R8 | Pas d'Android dans le cloud | structurelle | T0–T2 dans le cloud, T3 en GitHub Actions, T4/T5 sur RP6 |
| R9 | Contenu protégé exposé (dépôts **publics**, logs CI publics) | haute | jamais d'ISO/FLAC ni de noms de fichiers personnels dans les dépôts/CI publics ; médias synthétiques seulement en CI |
| R10 | Kotlin 2.2 → 2.4 / AGP 8 → 9 pour le code DBZ | faible | compilation vérifiée dès M1/M2 |
| R11 | Fork LMP en retard sur `liblaser/LaserMediaPlayer` | à mesurer | `lab.sh upstream-status` en C0 |

---

## 14. Décisions requises avant de commencer

1. **Réseau cloud** : créer un environnement personnel « DBZ LaserMedia Lab » autorisant `dl.google.com` (indispensable pour tout build Android) avec un *setup script* d'installation du SDK. Sans cela, aucun APK ne peut être construit dans le cloud.
2. **Dépôt du labo** : nouveau dépôt **privé** `Manadthan/dbz-lasermedia-lab` (recommandé) ou dossier dans `dbz-dvd-player` (public).
3. **Branches LMP** : `master` = miroir de `liblaser/LaserMediaPlayer` + `dbz/main` pour le produit (recommandé). Nécessite d'ajouter `liblaser/LaserMediaPlayer` en lecture à la session.
4. **Médias ISO/FLAC** : (a) restent sur le PC/RP6 et seuls les logs remontent vers le labo (recommandé pour démarrer, sans aucun stockage tiers) ; (b) stockage objet privé (S3/R2…) avec clé fournie via les secrets de l'environnement ; (c) Google Drive (peu adapté aux fichiers de plusieurs Go).
5. **Flavors `stock` / `dbz`** et applicationId DBZ distinct (recommandé).
6. **Refactoring structurel de `FlacSyncEngine`** : extraire une interface « lecteur FLAC » pour pouvoir simuler le moteur complet (pas seulement `SyncPolicy`) sur JVM. Aucune modification d'algorithme. À faire maintenant, plus tard, ou jamais ?
7. **Proposer `PlaybackExtension` à l'amont** `liblaser/LaserMediaPlayer` (contribution externe : à votre initiative).
8. **Tests T3 en GitHub Actions** avec émulateur et DVD synthétique (consomme des minutes CI ; dépôt public = logs publics).
9. **Remote Control** : accepteriez-vous de partager un dossier de votre PC (où le RP6 est branché en adb) pour que les sessions cloud lancent les campagnes T4 ?
10. **Périmètre UI** : la cible principale est-elle le RP6 (16:9, manette) ou la tablette 4:3 (Tab S3, Android 9) ? Cela conditionne M8 et les tests de performance des shaders (Adreno 530).
