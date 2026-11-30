# Architecture logicielle & synchronisation audio multi-FLAC

## 1. Vue d'ensemble

L'application réutilise la pile optique éprouvée de [`liblaser`](https://github.com/liblaser/liblaser) et [`LaserMediaPlayer`](https://github.com/liblaser/LaserMediaPlayer) (**libVLC 4 + liblaser + libdvdcss + libdvdread + libdvdnav**) afin de ne rien réinventer côté SCSI/USB/DVD, et ajoute au-dessus trois briques métier dédiées :

1. **Catalogue & Mapping (`CatalogRepository`)** : associe le `DISC_ID_META` (et le `volume_id` UDF) du DVD inséré à la liste de ses épisodes et à leurs **N pistes audio FLAC externes** (VF, JP Broadcast TV, etc.).
2. **Moteur audio synchronisé (`FlacSyncEngine`)** : lit la piste FLAC sélectionnée (AndroidX Media3 / ExoPlayer) en asservissement souple (PLL) sur l'horloge vidéo de libVLC 4.
3. **Pipeline filtres vidéo temps réel (`VideoFilterPipeline`)** : combine le désentrelacement logiciel libVLC (`yadif` / `ivtc`) et des shaders OpenGL ES 3.0 exécutés sur le GPU Adreno.

```
┌──────────────────────────────────────────────────────────────────────────┐
│                 UI Android 4:3 (Kotlin + Jetpack Compose)                │
│  Menus DVD tactiles │ Switch VO DVD / VF FLAC / JP Broadcast │ Filtres   │
└──────────────┬───────────────────────────────────────────┬───────────────┘
               │                                           │
  ┌────────────▼────────────┐                 ┌────────────▼────────────┐
  │    CatalogRepository    │                 │     FlacSyncEngine      │
  │  - DISC_ID_META / UDF   │────────────────▶│  - Media3 / ExoPlayer   │
  │  - Titre/Chapitre → Ep  │                 │  - Horloge interpolée   │
  │  - Offsets par piste    │                 │  - PLL 3 zones (±0,5 %) │
  └────────────┬────────────┘                 └────────────┬────────────┘
               │                                           │
  ┌────────────▼───────────────────────────────────────────▼────────────┐
  │                 libVLC 4 (libvlc-release.aar, ARM64)                │
  │    laser-dir://<fd> (identif)  │  laser/dvd://<fd> (menus dvdnav)   │
  │    Options: :laser-speed=2, :mediacodec-exclude=mpgv, :deinterlace  │
  └───────────────────────────┬──────────────────────────┬──────────────┘
                              │ fd dans le MRL           │ Surface / Texture
  ┌───────────────────────────▼──────────┐   ┌───────────▼──────────────┐
  │       liblaser (SCSI/BOT/libusb)     │   │  GLSL Video Pipeline     │
  │   Android UsbManager (sans root)     │   │  (Color + CAS + Deband)  │
  └──────────────────────────────────────┘   └──────────────────────────┘
```

---

## 2. Gestion des 3 pistes audio (extensible à N pistes)

Pour chaque épisode d'un DVD, l'utilisateur peut choisir librement entre :

| Piste | Source | Particularités techniques |
| :--- | :--- | :--- |
| **DVD Original (JP Optical)** | Flux audio natif du DVD (libVLC) | Toujours utilisé automatiquement dans les menus DVD (`inMenu == true`). |
| **Français (VF)** | Fichier FLAC externe #1 | Synchronisé sur master Dragon Box → nécessite validation de `offset_ms` (et éventuels `segment_offsets` aux *eyecatches*) face aux DVD Pony Canyon. |
| **Japonais Broadcast TV** | Fichier FLAC externe #2 | Enregistrements TV Fuji TV (1989–1996) restaurés : qualité dynamique largement supérieure à la piste optique des DVD. Peut avoir un `offset_ms` distinct de la VF, des coupes propres et parfois un très léger facteur de vitesse (`rate_factor`) hérité des bandes analogiques. |

### Pourquoi un moteur audio secondaire asservi plutôt que `MediaPlayer.addSlave()` seul ?

- **`dvdnav` (menus DVD)** démarre dans un domaine menu où aucune piste externe ne doit jouer, puis bascule vers un titre d'épisode.
- Certains DVD japonais proposent un mode ***Play All*** (un seul titre long regroupant les 6 épisodes par chapitres) où l'épisode 2 démarre par exemple à `24:00` dans le titre alors que son fichier FLAC démarre à `00:00`.
- Avec un **moteur audio secondaire Media3 / ExoPlayer** :
  - On laisse la piste audio interne du DVD décodée par libVLC mais **muette (`player.volume = 0`)** pendant la lecture en FLAC afin de ne jamais perturber l'horloge PCR interne de VLC.
  - Dès que `inMenu == true`, le FLAC passe en pause et `player.volume` revient à `100` : les musiques et bruitages des menus DVD japonais restent 100 % intacts.
  - Le changement de piste (**DVD JP ↔ FLAC VF ↔ FLAC JP Broadcast TV**) est **instantané** : il charge/bascule le FLAC à la position `targetFlacMs` exacte sans recharger le DVD ni interrompre la vidéo.

---

## 3. Algorithme de synchronisation (Horloge interpolée + PLL 3 zones)

`MediaPlayer.Event.TimeChanged` de libVLC n'étant émis que toutes les ~250–300 ms, la synchronisation repose sur une horloge interpolée :

1. **Ancre temporelle** : à chaque `TimeChanged(videoTimeMs)` en lecture active, on met à jour `(anchorVideoMs, anchorWallMs = SystemClock.elapsedRealtime())` avec un léger filtrage du jitter.
2. **Position vidéo estimée** à l'instant `nowMs` :
   ```text
   estVideoMs = anchorVideoMs + (nowMs - anchorWallMs)
   ```
3. **Position cible sur la piste FLAC active** :
   ```text
   episodeLocalMs = estVideoMs - episode.titleStartMs
   activeOffsetMs = resolveSegmentOffset(track, episodeLocalMs)
   targetFlacMs   = round(episodeLocalMs * track.rateFactor) + activeOffsetMs
   ```
4. **Boucle d'asservissement (toutes les 200 ms)** sur l'écart `driftMs = targetFlacMs - flacPlayer.currentPosition`, **lissé par EMA (α = 0,3 / tick)** avant toute décision : le drift brut est bruité (±100-300 ms/s : jitter des `TimeChanged` livrés en rafale, à-coups de `currentPosition`, vidage Sonic à chaque changement de vitesse), et décider sur le brut avec un seuil dur à 250 ms provoquait un recalage (seek/wait) toutes les 1-2 s. On ne recalage que sur une dérive soutenue :
   - **`|driftMs| < 45 ms`** (zone morte) : vitesse nominale `track.rateFactor` (`1.000f`). Imperceptible à l'oreille, évite d'activer Sonic.
   - **`45 ms ≤ |driftMs| < 800 ms`** (rattrapage doux) : ajustement de vitesse proportionnel `track.rateFactor * (1.0 ± r)`, `r = |drift| / 8 s` borné à 0,5..5 % et quantifié par pas de 0,5 % (`pitch = 1.0f`). **Sans clic ni coupure** (Sonic conserve le pitch). Un changement de vitesse n'est appliqué que s'il diffère d'au moins 0,5 % et au plus toutes les 800 ms (sauf dérive > 400 ms) : chaque changement re-vide le pipeline Sonic → micro-coupure.
   - **`|driftMs| ≥ 800 ms`** (sur le drift **lissé** uniquement) : FLAC en avance → courte pause ; FLAC en retard → seek FLAC **en lecture** (pas en pause), compensé de la latence mesurée, puis démarrage immédiat : le reliquat est absorbé en vitesse par la PLL (NudgeSpeed), aucune pause après le seek. La latence est mesurée au retour `BUFFERING → READY` (vrai délai SAF+FLAC) ; un seek dans la zone déjà bufferisée est instantané (état resté `READY`) et fait tendre l'estimation vers 0, pour ne pas sur-compenser (sinon chaque seek atterrirait ~400 ms en avance → wait audible juste après).

> Le lissage de l'ancre ne réancre brutalement qu'au-delà de 1 s d'écart : un `TimeChanged` livré en retard (thread principal occupé) ne fait plus reculer l'horloge vidéo, et le delta de lissage est clampé à ±100 ms par événement (l'ancre ne bouge que de ±35 ms max) pour absorber les événements livrés en rafale après un seek SAF. Pendant une pause ou un buffering DVD, **l'horloge vidéo est figée** (`setVideoRunning(false)`) : l'interpolation wall-clock ne doit pas avancer tant que la vidéo est arrêtée, sinon la cible dérive de toute la durée du blocage et la PLL déclenche un seek inutile au réveil. Aucune I/O (SAF) ne doit être faite dans le chemin `TimeChanged`.

### Gestion des transitions DVD

| Événement libVLC | Action `FlacSyncEngine` |
| :--- | :--- |
| `inMenu == true` | Pause FLAC, `vlc.volume = 100` (son des menus DVD) |
| Entrée dans un titre/épisode mappé (mode FLAC) | `vlc.volume = 0`, charge le FLAC sélectionné, seek à `targetFlacMs`, démarre la boucle PLL |
| `MediaPlayer.Event.Paused` | Pause FLAC immédiate |
| `Buffering < 100%` | Pause FLAC seulement si le blocage dure > 600 ms sans `TimeChanged` (les micro-buffering DVD sont ignorés) |
| `MediaPlayer.Event.Playing` | Reprend le FLAC et réancre l'horloge |
| Changement de `player.title` ou de plage de chapitres (*Play All*) | Résout le nouvel épisode, recharge le FLAC correspondant |
| Ajustement utilisateur `±50 ms` | Met à jour `offset_ms` de la piste active en direct et persiste dans DataStore |
