# Filtres vidéo à la volée — Amélioration temps réel des DVD DBZ Pony Canyon (NTSC 480i)

## 1. Diagnostic des sources DVD Pony Canyon / Dragon Box

Les DVD japonais Dragon Ball Z (Pony Canyon) proviennent de scans 16 mm de très bonne qualité pour du DVD 4:3, mais présentent des caractéristiques bien identifiées qui se voient fortement sur un écran **Super AMOLED 4:3 2048×1536** (Galaxy Tab S3) ou OLED moderne (Retroid Pocket 6) :

1. **Signal NTSC 480i entrelacé (720×480 @ 29,97i avec *3:2 pulldown*)** : sans bon désentrelacement, les mouvements rapides créent du *combing* (effets de peigne) ou une perte de finesse sur les traits noirs.
2. **Upscaling ×3,2 sur la Tab S3 (480p → 1536p)** : le filtrage bilinéaire standard d'Android rend les traits d'animation (lineart) mous et flous.
3. **Colorimétrie Dragon Box / Pony Canyon** : légère **dérive verdâtre/jaunâtre** (particulièrement visible dans les ciels et les blancs sur les premiers arcs et la saga Buu) et niveau de noir parfois légèrement relevé (gris foncé au lieu du noir pur sur AMOLED).
4. **Artéfacts MPEG-2** : léger *color banding* dans les dégradés (ciels, auras Ki) et *mosquito noise* autour des contours contrastés.
5. **Bordures d'overscan analogique** : bandes noires irrégulières ou traces de scotch/pellicule sur les 1 à 3 % périphériques (prévus pour être masqués par l'overscan des TV cathodiques d'époque).
6. **Grain argentique 16 mm à PRÉSERVER** : contrairement aux remasters lissés à la cire (type *Orange Bricks*), il faut **éviter tout débruitage agressif (heavy DNR)** qui détruit le trait et les textures.

---

## 2. Stratégie en 2 étages : CPU (libVLC) + GPU (OpenGL ES 3.0)

Pour garantir **60 fps fluides sans surchauffe ni drain batterie excessif** sur les deux GPU cibles — **Adreno 530** (Galaxy Tab S3, Snapdragon 820) et **Adreno 740** (Retroid Pocket 6, Snapdragon 8 Gen 2) — on répartit le traitement au bon endroit :

### Étage 1 — Traitement structurel dans libVLC 4 (avant affichage)

| Filtre | Option libVLC 4 | Pourquoi ici ? | Coût CPU (480i) |
| :--- | :--- | :--- | :--- |
| **Décodage MPEG-2 logiciel** | `:mediacodec-exclude=mpgv` | Contourne les bugs `MediaCodec` MPEG-2 sur vieux SoC et permet les filtres de désentrelacement VLC. | Très faible (~5–8 % CPU sur SD 820) |
| **Désentrelacement qualité** | `:deinterlace=1` + `:deinterlace-mode=yadif` *(ou `ivtc` à tester sur soft/hard telecine)* | **Gain visuel n°1** : élimine le *combing* et reconstruit des lignes nettes avant tout shader GPU. | Faible (~5–10 % CPU en 720×480) |

> **Note sur `ivtc` vs `yadif`** : sur les DVD Dragon Box / Pony Canyon, les génériques et certains raccords peuvent être en *hard telecine* mixte ou cadence variable. `yadif` (ou `yadif2x`) est le choix le plus sûr par défaut, tandis qu'`ivtc` sera proposé en option avancée dans les tests Phase 4.

### Étage 2 — Pipeline de shaders OpenGL ES 3.0 à la volée (GPU Adreno)

LibVLC rend la vidéo décodée dans une `Surface` issue d'une `SurfaceTexture` Android (`GL_TEXTURE_EXTERNAL_OES`), puis notre `GLSurfaceView` applique un **shader fragment GLSL en une seule passe** ([`dbz_enhance.frag`](../app/src/main/assets/shaders/dbz_enhance.frag)) avant l'affichage sur l'écran 4:3 :

| Effet dans le shader | Méthode technique | Gain visuel sur DBZ Pony Canyon | Coût Adreno 530 (Tab S3) |
| :--- | :--- | :--- | :---: |
| **1. Recadrage Overscan** | Zoom UV configurable `0 % – 4 %` | Supprime les bords noirs irréguliers et marques de pellicule en plein écran 4:3. | Négligeable |
| **2. Correction Colorimétrique** | Balance des blancs RGB / compensation teinte verte + courbe Gamma & niveau de noir AMOLED | Corrige la teinte verte Dragon Box sans dénaturer la palette d'origine ; noirs profonds sur Super AMOLED. | Négligeable |
| **3. Upscaling Bicubic (Catmull-Rom)** | Échantillonnage bicubique sur la texture 720×480 (au lieu du bilinéaire Android) | Contours nettement plus propres lors de la mise à l'échelle ×3,2 vers 2048×1536. | Très faible (< 1,5 ms) |
| **4. Netteté adaptative (AMD FidelityFX CAS)** | *Contrast Adaptive Sharpening* (1 passe) | Accentue les traits d'animation **sans renforcer le grain 16 mm** ni créer de halos (*ringing*) blancs autour des lignes noires. | Très faible (< 0,8 ms) |
| **5. Debanding léger + Dithering** | Détection de faibles gradients + bruit triangulaire subtil | Atténue les effets d'escalier dans les ciels et auras Ki sans lisser les détails. | Très faible (< 0,5 ms) |
| **6. Mode CRT nostalgie (optionnel)** | Scanlines douces synchronisées sur 480 lignes + léger masque | Rendu TV cathodique années 90 (particulièrement flatteur en 4:3 AMOLED). | Négligeable |

### Étage 3 — Shaders avancés réservés aux GPU récents (Retroid Pocket 6 / Adreno 740)

Sur le Retroid Pocket 6 (Adreno 740, ~10× plus puissant que l'Adreno 530 de la Tab S3), on pourra ajouter en option des pipelines multi-passes GLSL :
- **FSR 1.0 (EASU + RCAS)** : upscaling directionnel des contours (très propre sur l'animation 2D).
- **Anime4K Light (Restore / Clamp Highlights)** : affinage des traits et suppression du flou de transfert — **strictement optionnel** car il modifie le rendu argentique 16 mm d'origine.

---

## 3. Presets proposés à l'utilisateur

Pour garder l'interface simple sur un appareil portable dédié, les filtres seront exposés sous forme de **4 presets sélectionnables en 1 clic** (avec réglage fin optionnel) :

1. **`Puriste (Original)`** : `yadif` + overscan `0 %` + aucune retouche couleur/netteté.
2. **`Dragon Box Balanced` *(Recommandé)*** : `yadif` + overscan `2 %` + légère correction teinte verte (neutre) + Bicubic + **CAS léger (0,35)** + deband léger.
3. **`AMOLED Vivid`** : idem + légère courbe de contraste/noirs AMOLED + saturation +6 % + CAS modéré (0,50).
4. **`CRT 90s`** : `yadif` + correction couleur douce + scanlines 480p subtiles + légère courbure/vignette optionnelle.

---

## 4. Point d'attention critique : Compatibilité avec les menus DVD (`dvdnav`)

Avec libVLC sur Android :
- Le rendu par défaut (`VLCVideoLayout`) utilise deux surfaces distinctes (une pour la vidéo, une pour les sous-titres / surimpressions des boutons de menus DVD SPU).
- Pour que les **boutons surlignés des menus DVD** s'affichent correctement avec un pipeline `SurfaceTexture` → `GLSurfaceView` :
  - **Option la plus simple et fiable** : utiliser la surface unique (`attachViews` ou `IVLCVout.setVideoSurface(surface, null)` sans surface SPU séparée — libVLC compose alors les overlays SPU directement dans l'image vidéo !) et **désactiver automatiquement l'overscan et les effets lourds quand `inMenu == true`** afin que les coordonnées tactiles `tapMenu(x, y)` restent alignées au pixel près sur les boutons du menu DVD.
  - **Validation prévue en Phase 4** : vérifier que le clic tactile dans les menus Pony Canyon reste 100 % précis en mode shader actif.
