#!/usr/bin/env python3
"""
Fast, parallelized packer for HTML5 Servicing Centers and MadCap Flare manuals.
Packs 14 manuals from D:\\02_Machine Technical Toolkits into single .zip files
in D:\\Manuals_Phone\\ with PNG->WebP optimization (preserving exact paths),
ZIP_STORED for media/already-compressed files, ZIP_DEFLATED for text/web assets,
and a root manual_manifest.json.

Source files are strictly read-only and never modified.
"""

from __future__ import annotations

import argparse
from concurrent.futures import ProcessPoolExecutor, wait, FIRST_COMPLETED
from datetime import datetime, timezone
import io
import json
import os
import sys
import time
import zipfile
from typing import Any

from PIL import Image

SOURCE_ROOT = r"D:\02_Machine Technical Toolkits"
DEFAULT_OUT_DIR = r"D:\Manuals_Phone"

MANUALS: list[dict[str, str]] = [
    {
        "zip_name": "Grifols_Panther_Service_Manual_Rev14.zip",
        "vendor": "Grifols",
        "machine": "Panther",
        "title": "Panther Service Manual",
        "version": "Rev. 14",
        "category": "Service Manual",
        "entry": "Default.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\01_Panther\01_Manuals\01_Service_Manual_and_TSG\Current_Panther System Service Manual MAN 06020 Rev. 14 - 742025",
    },
    {
        "zip_name": "Grifols_Panther_TSG_15JAN24.zip",
        "vendor": "Grifols",
        "machine": "Panther",
        "title": "Panther Troubleshooting Guide",
        "version": "15 Jan 2024",
        "category": "TSG",
        "entry": "Default.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\01_Panther\01_Manuals\01_Service_Manual_and_TSG\Panther Troubleshooting Guide_15JAN24\PantherTSG",
    },
    {
        "zip_name": "Grifols_Panther_Parts_Library.zip",
        "vendor": "Grifols",
        "machine": "Panther",
        "title": "Panther Parts Library",
        "version": "15 Dec 2023",
        "category": "Parts Library",
        "entry": "Panther_Parts_Library.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\01_Panther\01_Manuals\02_Parts_Library\Panther Parts Library 15DEC23 742030",
    },
    {
        "zip_name": "Grifols_Eflexis_Servicing_Center_1.14.0.zip",
        "vendor": "Grifols",
        "machine": "Eflexis",
        "title": "Eflexis Servicing Center",
        "version": "v1.14.0",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-EFLEXIS-000165-1.14.0.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\03_Eflexis\01_Manuals & TSG\eflexis-servicing-center-1.14.0",
    },
    {
        "zip_name": "Grifols_Erytra_Servicing_Center_1.2.0.zip",
        "vendor": "Grifols",
        "machine": "Erytra",
        "title": "Erytra Servicing Center",
        "version": "v1.2.0",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-ERYTRA-000166-1.2.0.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\03_Eflexis\01_Manuals & TSG\Erytra-servicing-center-1.2.0",
    },
    {
        "zip_name": "Grifols_DGReaderNet_Servicing_Center_1.4.0.zip",
        "vendor": "Grifols",
        "machine": "DGReaderNet",
        "title": "DGReaderNet Servicing Center",
        "version": "v1.4.0",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-DGREADERNET-000170-01.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\04_DG\01_Manuals & TSG\Service_Centers\dgreadernet-servicing-center-1.4.0",
    },
    {
        "zip_name": "Grifols_DGSpin_Servicing_Center_1.0.1.zip",
        "vendor": "Grifols",
        "machine": "DGSpin",
        "title": "DGSpin Servicing Center",
        "version": "v1.0.1",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-DGSPIN-000172-1.0.1.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\04_DG\01_Manuals & TSG\Service_Centers\dgspin-servicing-center-1.0.1",
    },
    {
        "zip_name": "Grifols_DGTherm_Servicing_Center_1.0.1.zip",
        "vendor": "Grifols",
        "machine": "DGTherm",
        "title": "DGTherm Servicing Center",
        "version": "v1.0.1",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-DGTHERM-000173-1.0.1.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\04_DG\01_Manuals & TSG\Service_Centers\dgtherm-servicing-center-1.0.1",
    },
    {
        "zip_name": "Grifols_BTM_Servicing_Center_1.6.2.zip",
        "vendor": "Grifols",
        "machine": "BTM",
        "title": "BTM Servicing Center",
        "version": "v1.6.2",
        "category": "Servicing Center",
        "entry": "ServicingCenter-html/SC-BTM-000169-1.6.2.htm",
        "src": r"02_Grifols (Panther, Eflexis, DG)\05_BTM\btm-servicing-center-1.6.2",
    },
    {
        "zip_name": "Hologic_Genesis_Service_Manual_Rev006.zip",
        "vendor": "Hologic",
        "machine": "Genesis",
        "title": "Genesis Service Manual",
        "version": "Rev. 006",
        "category": "Service Manual",
        "entry": "Default.htm",
        "src": r"03_Hologic (Genesis, T5, Compass, T2)\01_Genesis\01_Manuals & TSG\Genesis_SM_AW-17760_006_01\AW-17760 Rev. 006_HTML",
    },
    {
        "zip_name": "Hologic_Genesis_TSG_AW29442.zip",
        "vendor": "Hologic",
        "machine": "Genesis",
        "title": "Genesis Troubleshooting Guide",
        "version": "AW-29442",
        "category": "TSG",
        "entry": "Default.htm",
        "src": r"03_Hologic (Genesis, T5, Compass, T2)\01_Genesis\01_Manuals & TSG\Genesis_TG_AW-29442_001_01\AW-29442_001_01",
    },
    {
        "zip_name": "Hologic_T5_Service_Manual_AW21572.zip",
        "vendor": "Hologic",
        "machine": "T5",
        "title": "T5000 Service Manual",
        "version": "AW-21572 Rev. 003",
        "category": "Service Manual",
        "entry": "Default.htm",
        "src": r"03_Hologic (Genesis, T5, Compass, T2)\02_T5\01_Manuals & TSG\Service Manual\AW-21572_003_01_HTML",
    },
    {
        "zip_name": "Hologic_T5_Parts_Library.zip",
        "vendor": "Hologic",
        "machine": "T5",
        "title": "T5000 Parts Library",
        "version": "Rev. 002",
        "category": "Parts Library",
        "entry": "Index.html",
        "src": r"03_Hologic (Genesis, T5, Compass, T2)\02_T5\01_Manuals & TSG\T5000 Parts Library July 9th rev 002",
    },
    {
        "zip_name": "Hologic_T5_TSG.zip",
        "vendor": "Hologic",
        "machine": "T5",
        "title": "T5000 Troubleshooting Guide",
        "version": "HTML",
        "category": "TSG",
        "entry": "Default.htm",
        "src": r"03_Hologic (Genesis, T5, Compass, T2)\02_T5\01_Manuals & TSG\T5000_TSG_HTML Sarah 2",
    },
]

STORED_EXTENSIONS = {
    ".mp4", ".webm", ".mov", ".wmv", ".avi",
    ".jpg", ".jpeg", ".png", ".gif", ".webp",
    ".pdf", ".woff", ".woff2", ".zip", ".7z", ".gz",
}

SKIP_FILENAMES = {
    "open manual.bat",
    "thumbs.db",
    "desktop.ini",
    ".ds_store",
}

SKIP_EXTENSIONS = {
    ".pvz",
    ".mclog",
}

PNG_MIN_BYTES = 8 * 1024  # 8 KB
WEBP_QUALITY = 82
WEBP_METHOD = 4
WEBP_MIN_SAVINGS = 0.15  # >= 15% smaller


def win_long_path(path: str) -> str:
    abs_path = os.path.abspath(path)
    if os.name == "nt" and not abs_path.startswith("\\\\?\\"):
        if abs_path.startswith("\\\\"):
            return "\\\\?\\UNC\\" + abs_path[2:]
        return "\\\\?\\" + abs_path
    return abs_path


def strip_long_prefix(path: str) -> str:
    if path.startswith("\\\\?\\UNC\\"):
        return "\\\\" + path[8:]
    if path.startswith("\\\\?\\"):
        return path[4:]
    return path


def convert_png_to_webp(task: tuple[str, str, int]) -> tuple[str, str, int, bytes | None]:
    """
    Worker function: converts a PNG file to WebP if >= 15% smaller.
    Returns (abs_long_path, rel_posix_path, orig_size, webp_bytes_or_none).
    """
    abs_long_path, rel_posix_path, orig_size = task
    try:
        with open(abs_long_path, "rb") as f:
            orig_bytes = f.read()
        if len(orig_bytes) < PNG_MIN_BYTES:
            return (abs_long_path, rel_posix_path, len(orig_bytes), None)

        with Image.open(io.BytesIO(orig_bytes)) as img:
            if getattr(img, "is_animated", False):
                return (abs_long_path, rel_posix_path, len(orig_bytes), None)

            if img.mode == "P":
                img = img.convert("RGBA" if "transparency" in img.info else "RGB")
            elif img.mode in ("LA", "PA", "RGBa"):
                img = img.convert("RGBA")
            elif img.mode not in ("RGB", "RGBA"):
                if "A" in img.getbands() or "transparency" in img.info:
                    img = img.convert("RGBA")
                else:
                    img = img.convert("RGB")

            out = io.BytesIO()
            img.save(out, format="WEBP", quality=WEBP_QUALITY, method=WEBP_METHOD)
            webp_bytes = out.getvalue()

        if len(webp_bytes) <= len(orig_bytes) * (1.0 - WEBP_MIN_SAVINGS):
            return (abs_long_path, rel_posix_path, len(orig_bytes), webp_bytes)
        return (abs_long_path, rel_posix_path, len(orig_bytes), None)
    except Exception:
        return (abs_long_path, rel_posix_path, orig_size, None)


def should_skip(filename: str) -> tuple[bool, bool]:
    """Returns (skip, is_pvz)."""
    lower = filename.lower()
    if lower in SKIP_FILENAMES:
        return (True, False)
    _, ext = os.path.splitext(lower)
    if ext == ".pvz":
        return (True, True)
    if ext in SKIP_EXTENSIONS:
        return (True, False)
    return (False, False)


def collect_files(src_dir: str) -> tuple[list[tuple[str, str, int]], list[tuple[str, str, int]], int]:
    """
    Walks src_dir read-only.
    Returns (other_files, png_candidates, skipped_pvz_count).
    Each entry is (abs_long_path, rel_posix_path, size_bytes).
    """
    long_root = win_long_path(src_dir)
    if not os.path.isdir(long_root):
        raise FileNotFoundError(f"Source directory not found: {src_dir}")

    other_files: list[tuple[str, str, int]] = []
    png_candidates: list[tuple[str, str, int]] = []
    skipped_pvz_count = 0

    for dirpath, dirnames, filenames in os.walk(long_root):
        dirnames.sort()
        filenames.sort()
        for fname in filenames:
            skip, is_pvz = should_skip(fname)
            if skip:
                if is_pvz:
                    skipped_pvz_count += 1
                continue

            full_path = os.path.join(dirpath, fname)
            rel_path = os.path.relpath(full_path, long_root).replace("\\", "/")
            try:
                size = os.path.getsize(full_path)
            except OSError:
                continue

            _, ext = os.path.splitext(fname.lower())
            if ext == ".png" and size >= PNG_MIN_BYTES:
                png_candidates.append((full_path, rel_path, size))
            else:
                other_files.append((full_path, rel_path, size))

    return other_files, png_candidates, skipped_pvz_count


def compress_type_for(rel_posix_path: str) -> int:
    _, ext = os.path.splitext(rel_posix_path.lower())
    if ext in STORED_EXTENSIONS:
        return zipfile.ZIP_STORED
    return zipfile.ZIP_DEFLATED


def pack_manual(
    spec: dict[str, str],
    out_dir: str,
    executor: ProcessPoolExecutor,
    max_in_flight: int,
) -> dict[str, Any]:
    t0 = time.perf_counter()
    src_dir = os.path.join(SOURCE_ROOT, spec["src"])
    out_zip = os.path.join(out_dir, spec["zip_name"])
    tmp_zip = out_zip + ".tmp"
    manual_id = os.path.splitext(spec["zip_name"])[0]

    other_files, png_candidates, skipped_pvz_count = collect_files(src_dir)

    source_bytes = 0
    packed_files = 0
    webp_converted_count = 0

    os.makedirs(out_dir, exist_ok=True)
    if os.path.exists(tmp_zip):
        os.remove(tmp_zip)

    try:
        with zipfile.ZipFile(tmp_zip, mode="w", allowZip64=True) as zf:
            # 1) Write non-PNG (and small PNG) files directly
            for abs_long_path, rel_posix_path, size in other_files:
                ctype = compress_type_for(rel_posix_path)
                if ctype == zipfile.ZIP_DEFLATED:
                    zf.write(abs_long_path, arcname=rel_posix_path, compress_type=ctype, compresslevel=6)
                else:
                    zf.write(abs_long_path, arcname=rel_posix_path, compress_type=ctype)
                source_bytes += size
                packed_files += 1

            # 2) Convert PNG candidates in parallel with bounded in-flight window
            pending = set()
            it = iter(png_candidates)
            exhausted = False

            while True:
                while not exhausted and len(pending) < max_in_flight:
                    try:
                        task = next(it)
                    except StopIteration:
                        exhausted = True
                        break
                    pending.add(executor.submit(convert_png_to_webp, task))

                if not pending:
                    break

                done, pending = wait(pending, return_when=FIRST_COMPLETED)
                for fut in done:
                    abs_long_path, rel_posix_path, orig_size, webp_bytes = fut.result()
                    if webp_bytes is not None:
                        zf.writestr(rel_posix_path, webp_bytes, compress_type=zipfile.ZIP_STORED)
                        webp_converted_count += 1
                    else:
                        zf.write(abs_long_path, arcname=rel_posix_path, compress_type=zipfile.ZIP_STORED)
                    source_bytes += orig_size
                    packed_files += 1

            # 3) Write root manifest
            manifest = {
                "id": manual_id,
                "title": spec["title"],
                "version": spec["version"],
                "vendor": spec["vendor"],
                "machine": spec["machine"],
                "category": spec["category"],
                "entry": spec["entry"],
                "packed_at": datetime.now(timezone.utc).isoformat(),
                "source_bytes": source_bytes,
                "packed_files": packed_files,
                "webp_converted_count": webp_converted_count,
                "skipped_pvz_count": skipped_pvz_count,
            }
            manifest_bytes = json.dumps(manifest, indent=2, ensure_ascii=False).encode("utf-8")
            zf.writestr("manual_manifest.json", manifest_bytes, compress_type=zipfile.ZIP_STORED)

        os.replace(tmp_zip, out_zip)
    except Exception:
        if os.path.exists(tmp_zip):
            try:
                os.remove(tmp_zip)
            except OSError:
                pass
        raise

    packed_bytes = os.path.getsize(out_zip)
    elapsed = time.perf_counter() - t0
    savings_pct = ((source_bytes - packed_bytes) / source_bytes * 100.0) if source_bytes > 0 else 0.0

    return {
        "zip_name": spec["zip_name"],
        "out_zip": out_zip,
        "source_bytes": source_bytes,
        "packed_bytes": packed_bytes,
        "savings_pct": savings_pct,
        "packed_files": packed_files,
        "webp_converted_count": webp_converted_count,
        "skipped_pvz_count": skipped_pvz_count,
        "elapsed_s": elapsed,
    }


def verify_zip(spec: dict[str, str], out_dir: str) -> dict[str, Any]:
    out_zip = os.path.join(out_dir, spec["zip_name"])
    issues: list[str] = []
    webp_checked = 0
    webp_magic_ok = 0
    png_stored_ok = True
    mp4_count = 0
    mp4_stored_ok = True
    pvz_count = 0
    manifest_ok = False
    entry_ok = False
    manifest_data: dict[str, Any] = {}

    if not os.path.isfile(out_zip):
        return {
            "zip_name": spec["zip_name"],
            "ok": False,
            "issues": ["ZIP file missing"],
        }

    try:
        with zipfile.ZipFile(out_zip, "r") as zf:
            infos = zf.infolist()
            lower_map = {info.filename.lower(): info for info in infos}

            # Manifest check
            if "manual_manifest.json" in lower_map:
                try:
                    manifest_data = json.loads(zf.read(lower_map["manual_manifest.json"]).decode("utf-8"))
                    manifest_ok = True
                except Exception as exc:
                    issues.append(f"Invalid manifest JSON: {exc}")
            else:
                issues.append("Missing manual_manifest.json")

            # Entry check (case-insensitive)
            entry_lower = spec["entry"].replace("\\", "/").lower()
            if entry_lower in lower_map:
                entry_ok = True
            else:
                issues.append(f"Missing entry HTML: {spec['entry']}")

            png_samples: list[zipfile.ZipInfo] = []
            for info in infos:
                lower = info.filename.lower()
                if lower.endswith(".pvz"):
                    pvz_count += 1
                if lower.endswith(".mp4"):
                    mp4_count += 1
                    if info.compress_type != zipfile.ZIP_STORED:
                        mp4_stored_ok = False
                if lower.endswith(".png"):
                    if info.compress_type != zipfile.ZIP_STORED:
                        png_stored_ok = False
                    if len(png_samples) < 25 and info.file_size >= 12:
                        png_samples.append(info)

            if pvz_count > 0:
                issues.append(f"Found {pvz_count} .pvz files")
            if not png_stored_ok:
                issues.append("Some .png entries are not ZIP_STORED")
            if not mp4_stored_ok:
                issues.append("Some .mp4 entries are not ZIP_STORED")

            # Check sample of PNG entries for RIFF....WEBP magic bytes
            for info in png_samples:
                with zf.open(info, "r") as f:
                    header = f.read(12)
                if len(header) >= 12 and header[:4] == b"RIFF" and header[8:12] == b"WEBP":
                    webp_magic_ok += 1
                webp_checked += 1

    except Exception as exc:
        issues.append(f"ZipFile error: {exc}")

    return {
        "zip_name": spec["zip_name"],
        "ok": len(issues) == 0,
        "manifest_ok": manifest_ok,
        "entry_ok": entry_ok,
        "pvz_count": pvz_count,
        "mp4_count": mp4_count,
        "mp4_stored_ok": mp4_stored_ok,
        "png_stored_ok": png_stored_ok,
        "webp_sample_checked": webp_checked,
        "webp_sample_magic_ok": webp_magic_ok,
        "packed_files": manifest_data.get("packed_files", 0),
        "webp_converted_count": manifest_data.get("webp_converted_count", 0),
        "source_bytes": manifest_data.get("source_bytes", 0),
        "packed_bytes": os.path.getsize(out_zip),
        "issues": issues,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Pack 14 HTML5 manuals into optimized ZIPs.")
    parser.add_argument("--out-dir", default=DEFAULT_OUT_DIR, help="Output directory for ZIP files.")
    parser.add_argument("--workers", type=int, default=min(os.cpu_count() or 4, 8), help="PNG->WebP worker count.")
    parser.add_argument("--verify-only", action="store_true", help="Only verify existing ZIP files.")
    args = parser.parse_args()

    out_dir = args.out_dir
    workers = max(1, args.workers)
    max_in_flight = workers * 8

    results: list[dict[str, Any]] = []
    if not args.verify_only:
        total_t0 = time.perf_counter()
        print(f"Packing {len(MANUALS)} manuals to {out_dir} using {workers} workers...", flush=True)
        with ProcessPoolExecutor(max_workers=workers) as executor:
            for idx, spec in enumerate(MANUALS, start=1):
                print(f"[{idx:02d}/{len(MANUALS)}] Packing {spec['zip_name']} ...", flush=True)
                res = pack_manual(spec, out_dir, executor, max_in_flight)
                results.append(res)
                src_mb = res["source_bytes"] / (1024 * 1024)
                pak_mb = res["packed_bytes"] / (1024 * 1024)
                print(
                    f"    done in {res['elapsed_s']:.1f}s | "
                    f"{src_mb:.1f} MB -> {pak_mb:.1f} MB ({res['savings_pct']:.1f}% saved) | "
                    f"files={res['packed_files']} webp={res['webp_converted_count']} "
                    f"pvz_skipped={res['skipped_pvz_count']}",
                    flush=True,
                )
        total_elapsed = time.perf_counter() - total_t0
        print(f"\nAll {len(MANUALS)} manuals packed in {total_elapsed:.1f}s.", flush=True)

    print("\nVerifying all 14 ZIP files...", flush=True)
    all_ok = True
    verify_results: list[dict[str, Any]] = []
    for spec in MANUALS:
        v = verify_zip(spec, out_dir)
        verify_results.append(v)
        status = "PASS" if v["ok"] else f"FAIL ({'; '.join(v['issues'])})"
        if not v["ok"]:
            all_ok = False
        src_mb = v.get("source_bytes", 0) / (1024 * 1024)
        pak_mb = v.get("packed_bytes", 0) / (1024 * 1024)
        sav = ((src_mb - pak_mb) / src_mb * 100.0) if src_mb > 0 else 0.0
        print(
            f"  [{status}] {v['zip_name']} | "
            f"{src_mb:.1f} -> {pak_mb:.1f} MB ({sav:.1f}%) | "
            f"files={v.get('packed_files', 0)} webp={v.get('webp_converted_count', 0)} "
            f"mp4={v.get('mp4_count', 0)} (stored={v.get('mp4_stored_ok')}) | "
            f"png_sample_webp={v.get('webp_sample_magic_ok', 0)}/{v.get('webp_sample_checked', 0)}",
            flush=True,
        )

    tot_src = sum(v.get("source_bytes", 0) for v in verify_results) / (1024 * 1024)
    tot_pak = sum(v.get("packed_bytes", 0) for v in verify_results) / (1024 * 1024)
    tot_sav = ((tot_src - tot_pak) / tot_src * 100.0) if tot_src > 0 else 0.0
    print(f"\nTOTAL: {tot_src:.1f} MB -> {tot_pak:.1f} MB ({tot_sav:.1f}% saved)", flush=True)
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
