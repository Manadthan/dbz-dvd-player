#!/usr/bin/env python3
"""
Analyse hors ligne (Python pur, sans ffmpeg) d'un ISO DVD-Video + d'un FLAC externe :

  1. Lit le Volume ID ISO 9660 et la structure VIDEO_TS (VIDEO_TS.IFO / VTS_01_0.IFO).
     Seules les métadonnées IFO sont lues (elles ne sont PAS chiffrées CSS) — le contenu
     des VOB reste chiffré et n'est jamais touché.
  2. Extrait le PGCIT du VTS : pour chaque titre, durée totale (BCD) et chapitres
     (program map + table des cellules) en ms.
  3. Lit le STREAMINFO du FLAC (sample rate, canaux, bits, total samples -> durée ms)
     et ses commentaires Vorbis (title/album/...).
  4. Compare titre par titre avec le catalogue embarqué (default_catalog.json) :
     écart de durée FLAC vs titre DVD -> rate_factor suggéré, offset_ms du catalogue.

Exemple :
  python3 tools/sync_check/dvd_iso_info.py DBZ_Vol18.iso DBZ_103_FR_dragon_box_synced_Team_Mirolo.flac
"""

from __future__ import annotations

import json
import struct
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CATALOG = REPO_ROOT / "app/src/main/assets/default_catalog.json"


def bcd(b: int) -> int:
    return (b >> 4) * 10 + (b & 0x0F)


def bcd_ms(b4: bytes) -> int:
    h, m, s = bcd(b4[0]), bcd(b4[1]), bcd(b4[2])
    fr = bcd(b4[3]) if b4[3] <= 0x29 else (b4[3] & 0x1F)
    return (h * 3600 + m * 60 + s) * 1000 + round(fr * 1000.0 / 29.97)


def iso_files(iso) -> dict:
    iso.seek(16 * 2048)
    pvd = iso.read(2048)
    assert pvd[1:6] == b"CD001", "pas un ISO 9660"
    vol_id = pvd[40:72].decode("ascii", "replace").strip()
    root = pvd[156:156 + 34]
    root_lba = struct.unpack("<I", root[2:6])[0]
    root_size = struct.unpack("<I", root[10:14])[0]

    def walk(lba, size, prefix=""):
        iso.seek(lba * 2048)
        data = iso.read(size)
        i = 0
        while i < len(data):
            ln = data[i]
            if ln == 0:
                i = ((i // 2048) + 1) * 2048
                continue
            rec = data[i:i + ln]
            elba = struct.unpack("<I", rec[2:6])[0]
            esize = struct.unpack("<I", rec[10:14])[0]
            flags = rec[25]
            nlen = rec[32]
            name = rec[33:33 + nlen].decode("ascii", "replace").split(";")[0]
            i += ln
            if name in ("\x00", "\x01"):
                continue
            if flags & 0x02:
                yield from walk(elba, esize, prefix + name + "/")
            else:
                yield prefix + name, elba, esize

    return vol_id, dict((n, (l, s)) for n, l, s in walk(root_lba, root_size))


def parse_titles(vts: bytes) -> list[dict]:
    """PGCIT au secteur 2 (entrées 8 octets: nr|flags, pad, u32 offset)."""
    pgcit = vts[2 * 2048:]
    n = struct.unpack(">H", pgcit[0:2])[0]
    titles = []
    for i in range(n):
        e = pgcit[8 + i * 8: 8 + (i + 1) * 8]
        off = struct.unpack(">I", e[4:8])[0]
        pgc = pgcit[off:]
        n_prog, n_cells = pgc[0x02], pgc[0x03]
        dur = bcd_ms(pgc[0x04:0x08])
        prog_map_off = struct.unpack(">H", pgc[0xE6:0xE8])[0]
        cell_pb_off = struct.unpack(">H", pgc[0xE8:0xEA])[0]
        prog_map = pgc[prog_map_off:prog_map_off + n_prog]
        cell_times = [bcd_ms(pgc[cell_pb_off + c * 24 + 4: cell_pb_off + c * 24 + 8]) for c in range(n_cells)]
        cum = [0]
        for t in cell_times:
            cum.append(cum[-1] + t)
        chapters = [cum[prog_map[p] - 1] for p in range(n_prog)]
        titles.append({"title": i + 1, "n_prog": n_prog, "n_cells": n_cells,
                       "duration_ms": dur, "chapters_ms": chapters})
    return titles


def flac_info(path: Path) -> dict:
    with open(path, "rb") as g:
        head = g.read(4 + 4 + 34 + 65536)
    if head[:4] != b"fLaC":
        raise ValueError("pas un FLAC")
    blen = int.from_bytes(head[5:8], "big")
    si = head[8:8 + blen]
    packed = int.from_bytes(si[10:18], "big")
    info = {
        "sample_rate": (packed >> 44) & 0xFFFFF,
        "channels": ((packed >> 41) & 0x7) + 1,
        "bits": ((packed >> 36) & 0x1F) + 1,
        "total_samples": packed & 0xFFFFFFFFF,
    }
    info["duration_ms"] = info["total_samples"] / info["sample_rate"] * 1000.0
    # commentaires Vorbis (bloc type 4)
    i = 8 + blen
    comments = {}
    while i + 4 <= len(head):
        b0 = head[i]
        bt = b0 & 0x7F
        bl = int.from_bytes(head[i + 1:i + 4], "big")
        body = head[i + 4:i + 4 + bl]
        if bt == 4 and len(body) >= 8:
            vlen = struct.unpack("<I", body[0:4])[0]
            p = 4 + vlen
            n = struct.unpack("<I", body[p:p + 4])[0]
            p += 4
            for _ in range(n):
                cl = struct.unpack("<I", body[p:p + 4])[0]
                c = body[p + 4:p + 4 + cl].decode("utf-8", "replace")
                if "=" in c:
                    k, v = c.split("=", 1)
                    comments[k] = v
                p += 4 + cl
        i += 4 + bl
        if b0 & 0x80:
            break
    info["comments"] = comments
    return info


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    iso_path = Path(sys.argv[1])
    flac_path = Path(sys.argv[2]) if len(sys.argv) > 2 else None

    with open(iso_path, "rb") as iso:
        vol_id, files = iso_files(iso)
        print(f"Volume ID: {vol_id}")
        vts_lba, vts_size = files["VIDEO_TS/VTS_01_0.IFO"]
        iso.seek(vts_lba * 2048)
        titles = parse_titles(iso.read(vts_size))

    for t in titles:
        print(f"Title {t['title']}: {t['n_prog']} chapitres, duree={t['duration_ms']} ms "
              f"({t['duration_ms'] / 60000:.2f} min)")
        print(f"  chapitres (ms): {t['chapters_ms']}")

    flac = flac_info(flac_path) if flac_path else None
    if flac:
        print(f"\nFLAC {flac_path.name}: {flac['sample_rate']} Hz, {flac['channels']} ch, "
              f"{flac['bits']} bits, duree={flac['duration_ms']:.1f} ms ({flac['duration_ms'] / 60000:.2f} min)")
        if flac["comments"]:
            print(f"  comments: {flac['comments']}")

    # comparaison avec le catalogue embarqué (volume extrait du label ISO)
    m = __import__("re").search(r"(?<!\d)(\d{1,2})(?!.*\d)", vol_id)
    vol_num = int(m.group(1)) if m else None
    if CATALOG.is_file() and vol_num:
        cat = json.loads(CATALOG.read_text(encoding="utf-8"))
        disc = next((d for d in cat.get("discs", []) if d.get("volume_number") == vol_num), None)
        if disc:
            print(f"\nCatalogue Vol {vol_num} (volume_id={disc.get('volume_id')}):")
            for ep in disc.get("episodes", []):
                t = next((t for t in titles if t["title"] == ep.get("dvd_title")), None)
                if t is None:
                    continue
                line = f"  ep {ep['episode']} (title {ep['dvd_title']}, duree DVD={t['duration_ms']} ms)"
                if flac:
                    diff = flac["duration_ms"] - t["duration_ms"]
                    line += f" | FLAC ecart={diff:+.1f} ms -> rate_factor sugg={flac['duration_ms'] / t['duration_ms']:.6f}"
                for tr in ep.get("external_audio_tracks", []):
                    line += f"\n    track {tr['id']}: offset_ms={tr.get('offset_ms')} rate_factor={tr.get('rate_factor')} segments={tr.get('segment_offsets')}"
                print(line)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
