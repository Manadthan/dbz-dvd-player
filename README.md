# DBZ Portable DVD Player (Android)

Lecteur DVD portable autonome sous Android dédié à la lecture directe des **DVD japonais Dragon Ball Z (Pony Canyon)** depuis un lecteur DVD USB externe, **sans extraction préalable**, tout en conservant les **menus DVD originaux japonais** et en permettant de sélectionner à la volée des **pistes audio externes FLAC synchronisées** ainsi que des **filtres vidéo temps réel**.

---

## Fonctionnalités prévues

- **Lecture directe de DVD physiques commerciaux (CSS)** sur Android non rooté via [`liblaser`](https://github.com/liblaser/liblaser) + **libVLC 4** (`libdvdcss`, `libdvdread`, `libdvdnav`).
- **Menus DVD japonais originaux conservés** : navigation tactile directe sur l'image et par pad directionnel (compatible manette sur Retroid Pocket 6).
- **Audio multi-pistes synchronisé par épisode (bascule instantanée sans coupure)** :
  1. **DVD Original (JP Optical)** — piste audio native du DVD (toujours active dans les menus DVD).
  2. **Français (VF — FLAC externe)** — piste audio française synchronisée.
  3. **Japonais Broadcast TV (VO TV — FLAC externe)** — piste audio issue des diffusions TV japonaises originales (nettement supérieure à la piste optique compressée des DVD).
  4. Architecture générique supportant **N pistes FLAC externes** par épisode, chacune avec ses propres paramètres de synchronisation (`offset_ms`, `segment_offsets`, `rate_factor`).
- **Filtres vidéo à la volée (temps réel)** : désentrelacement/IVTC NTSC 480i, correction de la dérive verte des masters Dragon Box/Pony Canyon, upscaling net (Bicubic/CAS), debanding léger, recadrage overscan et preset CRT optionnel. Voir [docs/video-filters.md](docs/video-filters.md).
- **Identification automatique du disque** via `DISC_ID_META` + `volume_id` UDF et association automatique des titres/chapitres DVD aux fichiers FLAC locaux (stockage interne ou microSD).

---

## Configuration matérielle (simplifiée, sans hub PD)

Le rechargement simultané de la tablette et du lecteur DVD a été **abandonné** pour éliminer les problèmes de négociation USB-C Power Delivery (`PR_SWAP`) sur Android (en particulier sur la Galaxy Tab S3). **Aucun hub USB-C PD n'est nécessaire.**

| Élément | Modèle | Rôle |
| :--- | :--- | :--- |
| **Tablette cible** | **Samsung Galaxy Tab S3 9.7 Wi-Fi (SM-T820)** | Écran Super AMOLED **4:3** (2048×1536), Snapdragon 820, Adreno 530, microSD jusqu'à 256 Go, Android 9. Fonctionne sur sa batterie interne (6 000 mAh). |
| **Plateforme de test / dev** | **Retroid Pocket 6** | Snapdragon 8 Gen 2 (Adreno 740), Android ARM64. |
| **Lecteur DVD USB** | **Cocopa A11-SU3** (USB 3.0 / Type-C) | Lecture directe des DVD japonais Pony Canyon (Région 2). |
| **Batterie externe** | **INIU P62-E1** (20 000 mAh) | Alimentation dédiée du lecteur DVD (5 V / 2 A max via port USB-A 18 W) si le port USB-C de la tablette ne suffit pas au *spin-up*. |

> Voir [docs/hardware-power.md](docs/hardware-power.md) pour les détails de câblage sécurisé (isolation VBUS si alimentation auxiliaire).

---

## Structure du dépôt

```text
dbz-dvd-player/
├── .github/workflows/
│   └── build-libvlc-aar.yml            # Build CI (ARM64) de libvlc-release.aar avec liblaser
├── docs/
│   ├── architecture.md                 # Architecture logicielle complète & synchro audio PLL
│   ├── video-filters.md                # Étude technique des filtres vidéo temps réel (480i → 4:3 AMOLED)
│   └── hardware-power.md               # Câblage simplifié sans hub PD & alimentation du lecteur DVD
├── data/
│   ├── catalog.schema.json             # Schéma JSON du catalogue DVD / pistes FLAC multi-tracks
│   └── pony_canyon_catalog.example.json # Exemple complet (Vol. 1 : VF + JP Broadcast TV)
├── app/
│   └── src/main/
│       ├── assets/shaders/
│       │   └── dbz_enhance.frag        # Prototype shader OpenGL ES 3.0 (Color + CAS + Deband + Overscan + CRT)
│       └── java/io/github/manadthan/dbzdvd/
│           ├── catalog/CatalogModels.kt # Modèles Kotlin du catalogue multi-FLAC & offsets
│           ├── audio/SyncPolicy.kt      # Logique d'horloge interpolée & PLL 3 zones
│           └── video/VideoFilterConfig.kt # Presets & configuration des filtres vidéo temps réel
└── tools/
    └── sync_check/
        └── check_sync.py               # Script PC de comparaison durées/offsets DVD vs FLAC (FR & JP TV)
```

---

## Feuille de route (validation progressive)

1. **Phase 1 — Validation matérielle & menus DVD (sans compilation)**
   - Installer l'APK debug officiel de [`LaserMediaPlayer`](https://github.com/liblaser/LaserMediaPlayer/releases) sur le Retroid Pocket 6.
   - Brancher le Cocopa A11-SU3 avec un DVD DBZ Pony Canyon (Vol. 1) et vérifier : détection USB, menus japonais interactifs, fluidité 480i, option `:laser-speed` (2×) et logs `DISC_ID_META` / `EPISODES_META`.
2. **Phase 2 — Calibration Dragon Box / Pony Canyon (FR & JP Broadcast TV)**
   - Comparer les durées et points de montage (intro, *eyecatch*, ending/preview) entre les titres du DVD Pony Canyon, les FLAC VF et les FLAC JP Broadcast TV à l'aide de `tools/sync_check/check_sync.py`.
   - Générer les premières entrées du catalogue JSON.
3. **Phase 3 — PoC applicatif minimal (1 disque, 3 pistes audio)**
   - Compiler `libvlc-release.aar` (ARM64) via `.github/workflows/build-libvlc-aar.yml` (ou en local via `LaserMediaPlayer/external/build-libvlc.sh -a arm64`).
   - Valider la lecture synchronisée des pistes **DVD JP / FLAC VF / FLAC JP Broadcast TV** avec switch instantané, pause, seek, chapitres et retour aux menus.
4. **Phase 4 — Filtres vidéo à la volée**
   - Intégrer les options libVLC (`yadif`, `:mediacodec-exclude=mpgv`) puis le pipeline GLSL `dbz_enhance.frag` (testé sur Adreno 740 puis optimisé pour Adreno 530 / Tab S3).
5. **Phase 5 — Interface dédiée 4:3 & déploiement sur Samsung Galaxy Tab S3**
   - Finaliser l'UI portable 4:3, le catalogue des 49 volumes Pony Canyon et les tests d'endurance sur batterie.

---

## Remarque légale & licence

Ce projet est destiné exclusivement à la lecture de **DVD physiques originaux et de pistes audio légalement possédés par l'utilisateur**. Aucune clé de chiffrement ni aucun média protégé par le droit d'auteur n'est inclus dans ce dépôt.

Licence : **GNU GPL v2 ou ultérieure** (compatible avec `libVLC`, `LaserMediaPlayer` et `liblaser`).
