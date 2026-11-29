#!/usr/bin/env python3
"""
Outil de calibration Phase 2 : compare un titre DVD Pony Canyon (fichier VOB/MKV/MP4 de test)
avec une ou plusieurs pistes audio FLAC externes (ex: VF et JP Broadcast TV).

Fonctions :
  1. Compare les durées exactes (via ffprobe).
  2. Si numpy est installé, estime le décalage (offset_ms) en début, milieu et fin d'épisode
     par corrélation croisée sur l'enveloppe / le spectre audio (utile pour détecter :
       - un offset constant,
       - une coupe au moment de l'eyecatch mi-épisode,
       - une légère dérive de vitesse sur un enregistrement Broadcast TV analogique).

Exemple :
  python3 tools/sync_check/check_sync.py \
      --dvd episode_001_pony_canyon.vob \
      --flac fr_vf:DBZ_001_FR_dragon_box_synced_Team_Mirolo.flac \
      --flac jp_broadcast_tv:DBZ_001_JP_broadcast_tv.flac
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path


def probe_duration_ms(path: Path) -> float:
    cmd = [
        "ffprobe",
        "-v",
        "error",
        "-show_entries",
        "format=duration",
        "-of",
        "default=noprint_wrappers=1:nokey=1",
        str(path),
    ]
    out = subprocess.check_output(cmd, text=True).strip()
    return float(out) * 1000.0


def extract_mono_pcm(path: Path, start_s: float, duration_s: float, sample_rate: int = 8000):
    import numpy as np

    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-ss",
        f"{start_s:.3f}",
        "-t",
        f"{duration_s:.3f}",
        "-i",
        str(path),
        "-ac",
        "1",
        "-ar",
        str(sample_rate),
        "-f",
        "f32le",
        "pipe:1",
    ]
    raw = subprocess.check_output(cmd)
    return np.frombuffer(raw, dtype=np.float32)


def estimate_offset_ms(
    ref_path: Path,
    target_path: Path,
    start_s: float,
    window_s: float = 45.0,
    max_lag_s: float = 5.0,
    sample_rate: int = 8000,
) -> tuple[float, float] | None:
    """
    Estime offset_ms = (position_target - position_ref) en ms via corrélation croisée FFT
    sur l'enveloppe d'énergie (fonctionne bien même entre pistes FR et JP grâce à la musique
    et aux bruitages communs, et encore mieux entre JP DVD et JP Broadcast TV !).
    """
    try:
        import numpy as np
    except ImportError:
        return None

    ref = extract_mono_pcm(ref_path, start_s, window_s, sample_rate)
    tgt = extract_mono_pcm(target_path, start_s, window_s, sample_rate)
    if len(ref) < sample_rate * 5 or len(tgt) < sample_rate * 5:
        return None

    # Enveloppe RMS fenêtrée (pas de 5 ms = 200 Hz) pour robustesse aux différences de voix/EQ
    hop = sample_rate // 200  # 40 samples à 8 kHz -> 5 ms par bin
    env_sr = sample_rate / hop

    def envelope(sig):
        n = (len(sig) // hop) * hop
        blocks = sig[:n].reshape(-1, hop)
        e = np.sqrt(np.mean(blocks * blocks, axis=1) + 1e-12)
        e = e - np.mean(e)
        std = np.std(e)
        return e / std if std > 1e-9 else e

    e_ref = envelope(ref)
    e_tgt = envelope(tgt)

    n_fft = 1 << (len(e_ref) + len(e_tgt) - 1).bit_length()
    corr = np.fft.irfft(np.fft.rfft(e_tgt, n_fft) * np.conj(np.fft.rfft(e_ref, n_fft)), n_fft)
    corr = np.concatenate((corr[-(len(e_ref) - 1) :], corr[: len(e_tgt)]))
    lags = np.arange(-(len(e_ref) - 1), len(e_tgt))

    max_lag_bins = int(max_lag_s * env_sr)
    mask = np.abs(lags) <= max_lag_bins
    masked_corr = corr[mask]
    masked_lags = lags[mask]

    best_idx = int(np.argmax(masked_corr))
    best_lag_bins = int(masked_lags[best_idx])
    confidence = float(masked_corr[best_idx] / max(len(e_ref), 1))
    offset_ms = (best_lag_bins / env_sr) * 1000.0
    return offset_ms, confidence


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Compare un titre DVD Pony Canyon avec des pistes FLAC externes (FR / JP Broadcast TV)."
    )
    parser.add_argument("--dvd", required=True, type=Path, help="Fichier vidéo/audio de référence du DVD Pony Canyon")
    parser.add_argument(
        "--flac",
        action="append",
        required=True,
        help="Piste FLAC au format id:chemin (ex: fr_vf:ep001_fr.flac). Répétable.",
    )
    parser.add_argument("--max-lag", type=float, default=5.0, help="Fenêtre max de recherche d'offset en secondes (défaut: 5.0)")
    parser.add_argument("--json-out", type=Path, help="Optionnel : enregistrer le rapport au format JSON")
    args = parser.parse_args()

    if not shutil.which("ffprobe") or not shutil.which("ffmpeg"):
        print("Erreur : ffmpeg et ffprobe doivent être installés et présents dans le PATH.", file=sys.stderr)
        return 1

    dvd_dur_ms = probe_duration_ms(args.dvd)
    print(f"Référence DVD : {args.dvd.name} — durée = {dvd_dur_ms / 1000:.3f} s")

    # 3 fenêtres : début (après OP), milieu (après eyecatch), fin (avant ED)
    checkpoints = [
        ("debut", 150.0),
        ("milieu", max(dvd_dur_ms / 2000.0 + 30.0, 600.0)),
        ("fin", max(dvd_dur_ms / 1000.0 - 240.0, 900.0)),
    ]

    report = {"dvd": str(args.dvd), "dvd_duration_ms": round(dvd_dur_ms, 1), "tracks": []}

    for item in args.flac:
        if ":" not in item:
            print(f"Format invalide pour --flac '{item}', attendu id:chemin", file=sys.stderr)
            return 2
        track_id, path_str = item.split(":", 1)
        flac_path = Path(path_str)
        flac_dur_ms = probe_duration_ms(flac_path)
        diff_dur_ms = flac_dur_ms - dvd_dur_ms

        print(f"\nPiste [{track_id}] : {flac_path.name}")
        print(f"  Durée FLAC : {flac_dur_ms / 1000:.3f} s (écart durée : {diff_dur_ms:+.1f} ms)")

        track_report = {
            "id": track_id,
            "audio_file": flac_path.name,
            "duration_ms": round(flac_dur_ms, 1),
            "duration_diff_ms": round(diff_dur_ms, 1),
            "checkpoints": {},
        }

        for label, start_s in checkpoints:
            if start_s + 45.0 > min(dvd_dur_ms, flac_dur_ms) / 1000.0:
                continue
            res = estimate_offset_ms(args.dvd, flac_path, start_s=start_s, max_lag_s=args.max_lag)
            if res is None:
                print("  (Installe numpy pour estimer automatiquement les offsets par corrélation croisée.)")
                break
            offset_ms, conf = res
            track_report["checkpoints"][label] = {
                "start_s": round(start_s, 1),
                "offset_ms": round(offset_ms, 1),
                "confidence": round(conf, 3),
            }
            print(f"  [{label:6s} @ {start_s:6.1f}s] offset estimé = {offset_ms:+7.1f} ms (confiance={conf:.3f})")

        # Détection d'une éventuelle dérive entre début et fin
        cp = track_report["checkpoints"]
        if "debut" in cp and "fin" in cp:
            drift = cp["fin"]["offset_ms"] - cp["debut"]["offset_ms"]
            span_ms = (cp["fin"]["start_s"] - cp["debut"]["start_s"]) * 1000.0
            suggested_rate = 1.0 + (drift / span_ms) if span_ms > 0 else 1.0
            track_report["drift_debut_fin_ms"] = round(drift, 1)
            track_report["suggested_rate_factor"] = round(suggested_rate, 6)
            print(f"  Dérive début→fin : {drift:+.1f} ms (rate_factor suggéré = {suggested_rate:.6f})")

        report["tracks"].append(track_report)

    if args.json_out:
        args.json_out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"\nRapport enregistré dans {args.json_out}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
