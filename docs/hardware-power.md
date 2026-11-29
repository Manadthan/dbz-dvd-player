# Architecture matérielle & alimentation (simplifiée, sans hub PD)

## 1. Décision d'architecture : suppression du chargement simultané

Le chargement simultané de la tablette en mode USB-C OTG (*Power Delivery pass-through + PR_SWAP*) a été **volontairement retiré** du projet :
- La **Samsung Galaxy Tab S3 (SM-T820)** dispose d'une batterie interne de **6 000 mAh** (~22,8 Wh) largement suffisante pour 4 à 5 heures de lecture vidéo continue en autonome.
- Supprimer le hub USB-C PD élimine : les incompatibilités de protocole PD de la Tab S3 (2017), l'encombrement, le coût du hub, et les 1 à 3 W de consommation parasite d'un hub actif.

---

## 2. Deux modes de branchement à valider à réception du Cocopa A11-SU3

### Cas A — Branchement direct (le plus simple, à tester en premier)

```
┌───────────────────────────┐         USB-C (Data + 5V OTG)        ┌──────────────────────┐
│ Retroid Pocket 6 / Tab S3 │ ───────────────────────────────────▶ │ Lecteur DVD Cocopa   │
│   (sur batterie interne)  │                                      │      A11-SU3         │
└───────────────────────────┘                                      └──────────────────────┘
```

- **À tester sur Retroid Pocket 6 puis Tab S3** avec l'option `:laser-speed` (vitesse limitée à 2× sur DVD dans `LaserMediaPlayer`).
- **Symptômes d'alimentation insuffisante** (courant limité à 500–900 mA par le port OTG de la tablette) : le lecteur ne s'énumère pas, clique au *spin-up*, se déconnecte pendant la lecture ou saccade.

### Cas B — Alimentation dédiée du lecteur DVD via l'INIU P62-E1 (sans hub PD)

Si le port USB-C OTG de la tablette ne fournit pas assez de courant au *spin-up* du Cocopa (pics jusqu'à 5 V / 1,5–2 A) :

```
┌───────────────────────────┐
│ Retroid Pocket 6 / Tab S3 │  (sur sa propre batterie interne)
└─────────────┬─────────────┘
              │ USB-C OTG → USB-A Data UNIQUEMENT
              │ ⚠️ + Bloqueur VBUS 5 V (Data-Only) si câble en Y non isolé !
              ▼
┌───────────────────────────┐         USB-A (5 V / jusqu'à 3 A)    ┌──────────────────────┐
│    Lecteur DVD Cocopa     │ ◀─────────────────────────────────── │     INIU P62-E1      │
│         A11-SU3           │    (Câble alim auxiliaire / DC 5V)   │  (Port USB-A 18 W)   │
└───────────────────────────┘                                      └──────────────────────┘
```

### Sécurité électrique : éviter le *back-feeding* 5 V
- Si le Cocopa possède une **prise DC 5 V séparée** (isolée électriquement du bus USB Data) : la brancher sur le port USB-A de l'INIU ne présente aucun risque.
- Si le Cocopa utilise un **câble en Y USB** dont les rails `+5 V` sont reliés en interne : intercaler un petit **bloqueur de puissance USB (USB Data Blocker inversé / *Power Blocker* — coupe uniquement la broche `+5 V` VBUS tout en laissant GND, D+/D- et SS passer)** entre la tablette et le câble Data.
  - Cela empêche tout courant de retour (*back-feeding*) de l'INIU P62-E1 vers le port USB-C en mode Host de la tablette, et évite que la tablette ne fournisse le moindre milliampère au moteur du lecteur DVD (préservant 100 % de la batterie de la Tab S3 pour l'écran et le décodage !).

---

## 3. Autonomie estimée dans cette configuration

- **Lecteur DVD Cocopa sur INIU P62-E1 (74 Wh, ~62 Wh utiles)** : à ~4 W moyens en lecture 2× → **~14 à 15 heures** d'alimentation du lecteur DVD.
- **Galaxy Tab S3 (6 000 mAh / 22,8 Wh)** sans alimenter le moteur DVD : ~4 à 5 W (écran AMOLED 50 % + MPEG-2 + FLAC + shader GPU léger) → **~4,5 à 5,5 heures** en continu (~12 épisodes sans recharger la tablette).
- Entre deux sessions, le port `USB-C1` de l'INIU P62-E1 recharge naturellement la Tab S3 ou le Retroid Pocket 6.
