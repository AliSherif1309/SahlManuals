#!/usr/bin/env python3
"""
Fast, parallelized packer for HTML5 Servicing Centers and MadCap Flare manuals.

Modes:
  1) Preset mode (no positional inputs):
     Packs the 14 preset manuals from D:\\02_Machine Technical Toolkits into
     D:\\Manuals_Phone\\ with PNG->WebP optimization, ZIP_STORED for media,
     ZIP_DEFLATED for text/web assets, and a root manual_manifest.json.
  2) Generic mode (1 or more folder or .zip inputs):
     python pack_manuals.py <folder_or_zip> [<folder_or_zip> ...]
     Auto-detects entry HTML, unwraps single top-level wrapper folders in raw
     .zip files, infers vendor/version/category/title (or uses CLI overrides),
     runs the exact same PNG->WebP + ZIP_STORED/DEFLATED optimization pipeline,
     and verifies the packed ZIP without modifying any source files.

Source files and input .zip archives are strictly read-only and never modified.
"""

from __future__ import annotations

import argparse
from concurrent.futures import ProcessPoolExecutor, wait, FIRST_COMPLETED
from datetime import datetime, timezone
from html.parser import HTMLParser
import io
import json
import os
import re
import sqlite3
import tempfile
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

SEARCH_INDEX_FILENAME = "search_index.sqlite"
FTS_SCHEMA_VERSION = "1"
HTML_EXTENSIONS = {".htm", ".html"}
MAX_INDEX_HTML_BYTES = 5 * 1024 * 1024  # 5 MB safety limit per HTML page
MAX_INDEX_TEXT_CHARS = 200_000  # keep DB compact on very large single HTML dumps

KNOWN_VENDORS = [
    ("grifols", "Grifols"),
    ("hologic", "Hologic"),
    ("diasorin", "DiaSorin"),
    ("biomerieux", "bioMérieux"),
    ("biomérieux", "bioMérieux"),
    ("inpeco", "Inpeco"),
]

PNG_MIN_BYTES = 8 * 1024  # 8 KB
WEBP_QUALITY = 82
WEBP_METHOD = 4
WEBP_MIN_SAVINGS = 0.15  # >= 15% smaller

SC_ENTRY_RE = re.compile(r"(^|.*/)servicingcenter-html/sc-[^/]+\.html?$", re.IGNORECASE)
MCWEBHELP_TITLE_RE = re.compile(r'\bTitle\s*=\s*"([^"]+)"', re.IGNORECASE)
VERSION_PATTERNS = [
    re.compile(r"(?<![A-Za-z0-9])(v\d+(?:\.\d+)+)(?![A-Za-z0-9])", re.IGNORECASE),
    re.compile(r"(?<![A-Za-z0-9])(Rev\.?\s*\d+)(?![A-Za-z0-9])", re.IGNORECASE),
    re.compile(r"(?<![A-Za-z0-9])(AW-\d+(?:_\d+)*)(?![A-Za-z0-9])", re.IGNORECASE),
    re.compile(r"(?<![A-Za-z0-9])(\d+\.\d+(?:\.\d+)?)(?![A-Za-z0-9])"),
]


def win_long_path(path: str) -> str:
    abs_path = os.path.abspath(path)
    if os.name == "nt" and not abs_path.startswith("\\\\?\\"):
        if abs_path.startswith("\\\\"):
            return "\\\\?\\UNC\\" + abs_path[2:]
        return "\\\\?\\" + abs_path
    return abs_path


def _encode_png_bytes_to_webp(orig_bytes: bytes) -> bytes | None:
    if len(orig_bytes) < PNG_MIN_BYTES:
        return None
    try:
        with Image.open(io.BytesIO(orig_bytes)) as img:
            if getattr(img, "is_animated", False):
                return None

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
            return webp_bytes
        return None
    except Exception:
        return None


def convert_png_to_webp(task: tuple[str, str, int]) -> tuple[str, str, int, bytes | None]:
    """Worker: converts a PNG file on disk to WebP if >= 15% smaller."""
    abs_long_path, rel_posix_path, orig_size = task
    try:
        with open(abs_long_path, "rb") as f:
            orig_bytes = f.read()
        return (abs_long_path, rel_posix_path, len(orig_bytes), _encode_png_bytes_to_webp(orig_bytes))
    except Exception:
        return (abs_long_path, rel_posix_path, orig_size, None)


def convert_png_bytes_to_webp(task: tuple[str, str, bytes]) -> tuple[str, str, int, bytes | None]:
    """Worker: converts PNG bytes (from an input ZIP) to WebP if >= 15% smaller."""
    orig_arcname, rel_posix_path, orig_bytes = task
    return (orig_arcname, rel_posix_path, len(orig_bytes), _encode_png_bytes_to_webp(orig_bytes))


def should_skip(filename: str) -> tuple[bool, bool]:
    """Returns (skip, is_pvz)."""
    lower = os.path.basename(filename.replace("\\", "/")).lower()
    if lower in SKIP_FILENAMES:
        return (True, False)
    _, ext = os.path.splitext(lower)
    if ext == ".pvz":
        return (True, True)
    if ext in SKIP_EXTENSIONS:
        return (True, False)
    return (False, False)


def compress_type_for(rel_posix_path: str) -> int:
    _, ext = os.path.splitext(rel_posix_path.lower())
    if ext in STORED_EXTENSIONS:
        return zipfile.ZIP_STORED
    return zipfile.ZIP_DEFLATED


def detect_common_wrapper_prefix(rel_paths: list[str]) -> str:
    """
    If every non-empty file path shares one single top-level directory
    (e.g. 'eflexis-1.15.0/ServicingCenter-html/...'), return 'eflexis-1.15.0/'.
    Otherwise return ''.
    """
    if not rel_paths:
        return ""
    first_parts: set[str] = set()
    for p in rel_paths:
        norm = p.replace("\\", "/").lstrip("/")
        if "/" not in norm:
            # At least one file sits directly at root -> no single wrapper folder
            return ""
        first_parts.add(norm.split("/", 1)[0])
        if len(first_parts) > 1:
            return ""
    only = next(iter(first_parts))
    return f"{only}/"


def detect_entry_point(
    rel_paths: list[str],
    existing_manifest: dict[str, Any] | None = None,
) -> str:
    """
    Auto-detects the HTML entry point matching ManualCatalogScanner.kt:
      1) Existing manual_manifest.json 'entry' (if present in archive)
      2) Shallowest (^|.*/)servicingcenter-html/sc-[^/]+\\.html?$ (excluding Search.htm)
      3) Matching .htm/.html next to any *.mcwebhelp file (shallowest first)
      4) Shallowest Default.htm / Default.html / Index.html / index.htm / *_Parts_Library.htm
      5) Shallowest .htm / .html
    """
    by_lower: dict[str, str] = {p.replace("\\", "/").lstrip("/").lower(): p.replace("\\", "/").lstrip("/") for p in rel_paths}

    # 1) Existing manifest entry
    if existing_manifest:
        m_entry = str(existing_manifest.get("entry") or "").replace("\\", "/").lstrip("/").strip()
        if m_entry and m_entry.lower() in by_lower:
            return by_lower[m_entry.lower()]

    # 2) ServicingCenter-html/SC-*.htm(l) (excluding Search.htm)
    sc_matches = [
        orig for lower, orig in by_lower.items()
        if SC_ENTRY_RE.match(lower) and not lower.endswith("/search.htm") and not lower.endswith("/search.html")
    ]
    if sc_matches:
        return min(sc_matches, key=lambda p: (p.count("/"), len(p)))

    # 3) Matching .htm/.html next to *.mcwebhelp
    mc_matches: list[str] = []
    for lower in by_lower:
        if lower.endswith(".mcwebhelp"):
            stem = lower[: -len(".mcwebhelp")]
            if f"{stem}.html" in by_lower:
                mc_matches.append(by_lower[f"{stem}.html"])
            elif f"{stem}.htm" in by_lower:
                mc_matches.append(by_lower[f"{stem}.htm"])
    if mc_matches:
        return min(mc_matches, key=lambda p: (p.count("/"), len(p)))

    # 4) Default.htm / Index.html / *_Parts_Library.htm
    fallback_names = {"default.htm", "default.html", "index.html", "index.htm"}
    fallbacks: list[str] = []
    for lower, orig in by_lower.items():
        fname = lower.rsplit("/", 1)[-1]
        if fname in fallback_names or fname.endswith("_parts_library.htm") or fname.endswith("_parts_library.html"):
            fallbacks.append(orig)
    if fallbacks:
        def _rank(p: str) -> tuple[int, int, int]:
            fname = p.lower().rsplit("/", 1)[-1]
            pri = 0 if fname in ("default.htm", "default.html") else (1 if fname in ("index.html", "index.htm") else 2)
            return (p.count("/"), pri, len(p))
        return min(fallbacks, key=_rank)

    # 5) Any shallowest .htm / .html
    any_html = [orig for lower, orig in by_lower.items() if lower.endswith(".htm") or lower.endswith(".html")]
    if any_html:
        return min(any_html, key=lambda p: (p.count("/"), len(p)))

    raise ValueError("No HTML entry point found inside the manual folder or ZIP archive.")


def extract_mcwebhelp_title(read_bytes_fn, rel_paths: list[str]) -> str:
    mc_files = [p for p in rel_paths if p.lower().endswith(".mcwebhelp")]
    mc_files.sort(key=lambda p: (p.count("/"), len(p)))
    for p in mc_files[:3]:
        try:
            text = read_bytes_fn(p)[:8192].decode("utf-8", errors="ignore")
            m = MCWEBHELP_TITLE_RE.search(text)
            if m and m.group(1).strip():
                return m.group(1).strip()
        except Exception:
            continue
    return ""


def clean_basename(raw_path: str) -> str:
    base = os.path.basename(os.path.abspath(raw_path))
    if base.lower().endswith(".zip"):
        base = base[:-4]
    return base.strip()


def sanitize_filename(name: str) -> str:
    cleaned = re.sub(r'[<>:"/\\|?*]+', "_", name.strip())
    cleaned = re.sub(r"\s+", "_", cleaned)
    cleaned = re.sub(r"_+", "_", cleaned).strip("._")
    return cleaned or "Manual"


def infer_metadata(
    input_path: str,
    rel_paths: list[str],
    existing_manifest: dict[str, Any] | None,
    mcwebhelp_title: str,
    overrides: dict[str, str | None],
) -> dict[str, str]:
    base = clean_basename(input_path)
    full_lower = os.path.abspath(input_path).lower()
    base_lower = base.lower()
    entry_lower = " ".join(p.lower() for p in rel_paths[:50])

    def _pick(key: str, default: str = "") -> str:
        ov = overrides.get(key)
        if ov is not None and ov.strip():
            return ov.strip()
        if existing_manifest and str(existing_manifest.get(key) or "").strip():
            return str(existing_manifest[key]).strip()
        return default

    # Title
    pretty_base = re.sub(r"[_-]+", " ", base).strip()
    title = _pick("title", mcwebhelp_title or pretty_base or "Untitled Manual")

    # Vendor
    inferred_vendor = ""
    for needle, label in KNOWN_VENDORS:
        if needle in full_lower or needle in entry_lower:
            inferred_vendor = label
            break
    vendor = _pick("vendor", inferred_vendor)

    # Version
    inferred_version = ""
    for pat in VERSION_PATTERNS:
        m = pat.search(base)
        if m:
            inferred_version = m.group(1).strip()
            break
    version = _pick("version", inferred_version)

    # Category
    if "servicing center" in base_lower or "servicing-center" in base_lower or any(
        "servicingcenter-html/" in p.lower() for p in rel_paths
    ):
        inferred_cat = "Servicing Center"
    elif "tsg" in base_lower or "troubleshooting" in base_lower:
        inferred_cat = "TSG"
    elif "parts library" in base_lower or "parts_library" in base_lower:
        inferred_cat = "Parts Library"
    elif "service manual" in base_lower or "service_manual" in base_lower or "_sm_" in base_lower:
        inferred_cat = "Service Manual"
    else:
        inferred_cat = "Manual"
    category = _pick("category", inferred_cat)

    # Machine (best-effort from SC-MACHINE-... or basename prefix)
    inferred_machine = ""
    for p in rel_paths:
        m = re.search(r"servicingcenter-html/sc-([a-z0-9]+)-", p, re.IGNORECASE)
        if m:
            inferred_machine = m.group(1).title()
            break
    machine = _pick("machine", inferred_machine)

    return {
        "title": title,
        "vendor": vendor,
        "machine": machine,
        "version": version,
        "category": category,
    }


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


def resolve_output_zip_path(input_path: str, out_dir: str, explicit_zip_name: str | None = None) -> str:
    os.makedirs(out_dir, exist_ok=True)
    if explicit_zip_name:
        return os.path.join(out_dir, explicit_zip_name)

    stem = sanitize_filename(clean_basename(input_path))
    candidate = os.path.join(out_dir, f"{stem}.zip")
    if os.path.isfile(input_path) and os.path.normcase(os.path.abspath(input_path)) == os.path.normcase(os.path.abspath(candidate)):
        candidate = os.path.join(out_dir, f"{stem}_phone.zip")
    return candidate


def _decode_html_bytes(raw: bytes) -> str:
    for enc in ("utf-8", "cp1252", "latin-1"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="ignore")


class _HtmlTextExtractor(HTMLParser):
    """Lightweight stdlib HTML-to-text extractor stripping script/style/nav chrome."""

    SKIP_TAGS = {"script", "style", "noscript", "svg", "nav", "template", "head"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._skip_depth = 0
        self._in_title = False
        self._in_h1 = False
        self._in_h2 = False
        self._title_parts: list[str] = []
        self._h1_parts: list[str] = []
        self._h2_parts: list[str] = []
        self._body_parts: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t == "title":
            self._in_title = True
            return
        if t in self.SKIP_TAGS:
            self._skip_depth += 1
            return
        if self._skip_depth > 0:
            return
        if t == "h1" and not self._h1_parts:
            self._in_h1 = True
        elif t == "h2" and not self._h2_parts:
            self._in_h2 = True
        if t in ("p", "div", "br", "li", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6", "section", "article"):
            self._body_parts.append(" ")

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t == "title":
            self._in_title = False
            return
        if t in self.SKIP_TAGS and self._skip_depth > 0:
            self._skip_depth -= 1
            return
        if t == "h1":
            self._in_h1 = False
        elif t == "h2":
            self._in_h2 = False
        if self._skip_depth == 0 and t in ("p", "div", "li", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6"):
            self._body_parts.append(" ")

    def handle_data(self, data: str) -> None:
        if not data:
            return
        if self._in_title:
            self._title_parts.append(data)
            return
        if self._skip_depth > 0:
            return
        if self._in_h1:
            self._h1_parts.append(data)
        if self._in_h2:
            self._h2_parts.append(data)
        self._body_parts.append(data)

    def result(self, fallback_path: str) -> tuple[str, str]:
        def _clean(parts: list[str]) -> str:
            return re.sub(r"\s+", " ", "".join(parts)).strip()

        title = _clean(self._h1_parts) or _clean(self._title_parts) or _clean(self._h2_parts)
        if not title:
            base = os.path.basename(fallback_path.replace("\\", "/"))
            title = re.sub(r"[_-]+", " ", os.path.splitext(base)[0]).strip()
        content = _clean(self._body_parts)
        if len(content) > MAX_INDEX_TEXT_CHARS:
            content = content[:MAX_INDEX_TEXT_CHARS]
        return title, content


def extract_html_title_and_text(raw_bytes: bytes, rel_posix_path: str) -> tuple[str, str]:
    """Extracts (title, clean_text) from HTML bytes, stripping scripts/styles/nav."""
    if not raw_bytes or len(raw_bytes) > MAX_INDEX_HTML_BYTES:
        return "", ""
    parser = _HtmlTextExtractor()
    try:
        parser.feed(_decode_html_bytes(raw_bytes))
        parser.close()
    except Exception:
        pass
    return parser.result(rel_posix_path)


def is_indexable_html(rel_posix_path: str) -> bool:
    norm = rel_posix_path.replace("\\", "/").lower()
    _, ext = os.path.splitext(norm)
    if ext not in HTML_EXTENSIONS:
        return False
    fname = norm.rsplit("/", 1)[-1]
    # Skip generated search/index redirect frames that add noise
    if fname in ("search.htm", "search.html", "blank.htm", "blank.html"):
        return False
    return True


def build_fts_index_bytes(html_rows: list[tuple[str, str, str]]) -> tuple[bytes, int]:
    """
    Builds a compact self-contained SQLite FTS5 database in a temp file and returns (db_bytes, indexed_count).
    Schema:
      CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
      CREATE VIRTUAL TABLE pages USING fts5(path UNINDEXED, title, content, tokenize='unicode61 remove_diacritics 2');
    """
    fd, tmp_db_path = tempfile.mkstemp(suffix=".sqlite")
    os.close(fd)
    indexed_count = 0
    try:
        conn = sqlite3.connect(tmp_db_path)
        try:
            conn.execute("PRAGMA page_size = 4096;")
            conn.execute("PRAGMA journal_mode = DELETE;")
            conn.execute("PRAGMA synchronous = OFF;")
            conn.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);")
            conn.execute(
                "CREATE VIRTUAL TABLE pages USING fts5("
                "path UNINDEXED, title, content, "
                "tokenize='unicode61 remove_diacritics 2'"
                ");"
            )
            filtered = [
                (p, t, c) for (p, t, c) in html_rows
                if c or t
            ]
            if filtered:
                conn.executemany(
                    "INSERT INTO pages (path, title, content) VALUES (?, ?, ?);",
                    filtered,
                )
            indexed_count = len(filtered)
            meta_rows = [
                ("schema_version", FTS_SCHEMA_VERSION),
                ("page_count", str(indexed_count)),
                ("built_at", datetime.now(timezone.utc).isoformat()),
            ]
            conn.executemany("INSERT INTO meta (key, value) VALUES (?, ?);", meta_rows)
            conn.commit()
            conn.execute("VACUUM;")
        finally:
            conn.close()

        with open(tmp_db_path, "rb") as f:
            db_bytes = f.read()
        return db_bytes, indexed_count
    finally:
        if os.path.exists(tmp_db_path):
            try:
                os.remove(tmp_db_path)
            except OSError:
                pass


def reindex_zip(zip_path: str) -> dict[str, Any]:
    """
    Safely adds or refreshes `search_index.sqlite` inside an existing packed ZIP archive
    without re-encoding images or modifying other entries' bytes/compression types.
    """
    t0 = time.perf_counter()
    if not os.path.isfile(zip_path):
        raise FileNotFoundError(f"ZIP file not found: {zip_path}")

    tmp_zip = zip_path + ".reindex.tmp"
    if os.path.exists(tmp_zip):
        os.remove(tmp_zip)

    html_rows: list[tuple[str, str, str]] = []
    try:
        with zipfile.ZipFile(zip_path, mode="r") as in_zf:
            with zipfile.ZipFile(tmp_zip, mode="w", allowZip64=True) as out_zf:
                for info in in_zf.infolist():
                    norm_name = info.filename.replace("\\", "/").lstrip("/")
                    if norm_name.lower() == SEARCH_INDEX_FILENAME:
                        continue
                    data = in_zf.read(info)
                    if not info.is_dir() and is_indexable_html(norm_name):
                        title, text = extract_html_title_and_text(data, norm_name)
                        if text:
                            html_rows.append((info.filename.replace("\\", "/"), title, text))

                    new_info = zipfile.ZipInfo(filename=info.filename, date_time=info.date_time)
                    new_info.compress_type = info.compress_type
                    new_info.external_attr = info.external_attr
                    new_info.internal_attr = info.internal_attr
                    new_info.create_system = info.create_system
                    if info.compress_type == zipfile.ZIP_DEFLATED:
                        out_zf.writestr(new_info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
                    else:
                        out_zf.writestr(new_info, data, compress_type=info.compress_type)

                db_bytes, indexed_count = build_fts_index_bytes(html_rows)
                out_zf.writestr(SEARCH_INDEX_FILENAME, db_bytes, compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)

        os.replace(tmp_zip, zip_path)
    except Exception:
        if os.path.exists(tmp_zip):
            try:
                os.remove(tmp_zip)
            except OSError:
                pass
        raise

    return {
        "zip_name": os.path.basename(zip_path),
        "zip_path": zip_path,
        "pages_indexed": indexed_count,
        "index_bytes": len(db_bytes),
        "elapsed_s": time.perf_counter() - t0,
    }


def _write_manifest(
    zf: zipfile.ZipFile,
    manual_id: str,
    meta: dict[str, str],
    entry: str,
    source_bytes: int,
    packed_files: int,
    webp_converted_count: int,
    skipped_pvz_count: int,
) -> None:
    manifest = {
        "id": manual_id,
        "title": meta["title"],
        "version": meta["version"],
        "vendor": meta["vendor"],
        "machine": meta["machine"],
        "category": meta["category"],
        "entry": entry,
        "packed_at": datetime.now(timezone.utc).isoformat(),
        "source_bytes": source_bytes,
        "packed_files": packed_files,
        "webp_converted_count": webp_converted_count,
        "skipped_pvz_count": skipped_pvz_count,
    }
    manifest_bytes = json.dumps(manifest, indent=2, ensure_ascii=False).encode("utf-8")
    zf.writestr("manual_manifest.json", manifest_bytes, compress_type=zipfile.ZIP_STORED)


def pack_directory(
    src_dir: str,
    out_zip: str,
    executor: ProcessPoolExecutor,
    max_in_flight: int,
    overrides: dict[str, str | None] | None = None,
) -> dict[str, Any]:
    t0 = time.perf_counter()
    overrides = overrides or {}
    tmp_zip = out_zip + ".tmp"
    zip_name = os.path.basename(out_zip)
    manual_id = os.path.splitext(zip_name)[0]

    other_files, png_candidates, skipped_pvz_count = collect_files(src_dir)
    all_rel = [r for _, r, _ in other_files] + [r for _, r, _ in png_candidates]
    disk_by_rel = {r: p for p, r, _ in other_files}

    # Read existing manifest if present
    existing_manifest: dict[str, Any] | None = None
    for r in list(disk_by_rel.keys()):
        if r.lower() == "manual_manifest.json":
            try:
                with open(disk_by_rel[r], "rb") as f:
                    existing_manifest = json.loads(f.read().decode("utf-8"))
            except Exception:
                existing_manifest = None
            other_files = [item for item in other_files if item[1].lower() != "manual_manifest.json"]
            all_rel = [r for _, r, _ in other_files] + [r for _, r, _ in png_candidates]
            break

    entry_override = (overrides.get("entry") or "").replace("\\", "/").lstrip("/").strip()
    entry = entry_override if entry_override else detect_entry_point(all_rel, existing_manifest)

    def _read_disk(rel: str) -> bytes:
        with open(disk_by_rel[rel], "rb") as f:
            return f.read()

    mc_title = extract_mcwebhelp_title(_read_disk, [r for r in disk_by_rel if r.lower().endswith(".mcwebhelp")])
    meta = infer_metadata(src_dir, all_rel, existing_manifest, mc_title, overrides)

    source_bytes = 0
    packed_files = 0
    webp_converted_count = 0
    html_rows: list[tuple[str, str, str]] = []

    os.makedirs(os.path.dirname(os.path.abspath(out_zip)), exist_ok=True)
    if os.path.exists(tmp_zip):
        os.remove(tmp_zip)

    try:
        with zipfile.ZipFile(tmp_zip, mode="w", allowZip64=True) as zf:
            for abs_long_path, rel_posix_path, size in other_files:
                if rel_posix_path.lower() == SEARCH_INDEX_FILENAME:
                    continue
                ctype = compress_type_for(rel_posix_path)
                if is_indexable_html(rel_posix_path):
                    with open(abs_long_path, "rb") as f:
                        raw_html = f.read()
                    title, text = extract_html_title_and_text(raw_html, rel_posix_path)
                    if text:
                        html_rows.append((rel_posix_path, title, text))
                    zf.writestr(rel_posix_path, raw_html, compress_type=ctype, compresslevel=6)
                elif ctype == zipfile.ZIP_DEFLATED:
                    zf.write(abs_long_path, arcname=rel_posix_path, compress_type=ctype, compresslevel=6)
                else:
                    zf.write(abs_long_path, arcname=rel_posix_path, compress_type=ctype)
                source_bytes += size
                packed_files += 1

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

            db_bytes, indexed_count = build_fts_index_bytes(html_rows)
            zf.writestr(SEARCH_INDEX_FILENAME, db_bytes, compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
            _write_manifest(zf, manual_id, meta, entry, source_bytes, packed_files, webp_converted_count, skipped_pvz_count)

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
        "zip_name": zip_name,
        "out_zip": out_zip,
        "entry": entry,
        "title": meta["title"],
        "source_bytes": source_bytes,
        "packed_bytes": packed_bytes,
        "savings_pct": savings_pct,
        "packed_files": packed_files,
        "webp_converted_count": webp_converted_count,
        "skipped_pvz_count": skipped_pvz_count,
        "fts_pages_indexed": indexed_count,
        "fts_index_bytes": len(db_bytes),
        "elapsed_s": elapsed,
    }


def pack_zip_archive(
    src_zip: str,
    out_zip: str,
    executor: ProcessPoolExecutor,
    max_in_flight: int,
    overrides: dict[str, str | None] | None = None,
) -> dict[str, Any]:
    """Repacks an existing raw .zip archive cleanly without modifying the source."""
    t0 = time.perf_counter()
    overrides = overrides or {}
    tmp_zip = out_zip + ".tmp"
    zip_name = os.path.basename(out_zip)
    manual_id = os.path.splitext(zip_name)[0]

    os.makedirs(os.path.dirname(os.path.abspath(out_zip)), exist_ok=True)
    if os.path.exists(tmp_zip):
        os.remove(tmp_zip)

    skipped_pvz_count = 0
    source_bytes = 0
    packed_files = 0
    webp_converted_count = 0

    with zipfile.ZipFile(src_zip, mode="r") as in_zf:
        raw_file_infos = [info for info in in_zf.infolist() if not info.is_dir()]
        raw_paths = [info.filename.replace("\\", "/").lstrip("/") for info in raw_file_infos]
        wrapper_prefix = detect_common_wrapper_prefix(raw_paths)

        other_infos: list[tuple[zipfile.ZipInfo, str]] = []
        png_infos: list[tuple[zipfile.ZipInfo, str]] = []
        manifest_info: zipfile.ZipInfo | None = None

        for info in raw_file_infos:
            rel = info.filename.replace("\\", "/").lstrip("/")
            if wrapper_prefix and rel.startswith(wrapper_prefix):
                rel = rel[len(wrapper_prefix):]
            if not rel:
                continue

            skip, is_pvz = should_skip(rel)
            if skip:
                if is_pvz:
                    skipped_pvz_count += 1
                continue

            if rel.lower() == "manual_manifest.json":
                manifest_info = info
                continue
            if rel.lower() == SEARCH_INDEX_FILENAME:
                continue

            _, ext = os.path.splitext(rel.lower())
            if ext == ".png" and info.file_size >= PNG_MIN_BYTES:
                png_infos.append((info, rel))
            else:
                other_infos.append((info, rel))

        existing_manifest: dict[str, Any] | None = None
        if manifest_info is not None:
            try:
                existing_manifest = json.loads(in_zf.read(manifest_info).decode("utf-8"))
            except Exception:
                existing_manifest = None

        all_rel = [r for _, r in other_infos] + [r for _, r in png_infos]
        info_by_rel = {r: info for info, r in other_infos}

        entry_override = (overrides.get("entry") or "").replace("\\", "/").lstrip("/").strip()
        entry = entry_override if entry_override else detect_entry_point(all_rel, existing_manifest)

        mc_title = extract_mcwebhelp_title(
            lambda rel: in_zf.read(info_by_rel[rel]),
            [r for r in info_by_rel if r.lower().endswith(".mcwebhelp")],
        )
        meta = infer_metadata(src_zip, all_rel, existing_manifest, mc_title, overrides)

        html_rows: list[tuple[str, str, str]] = []
        try:
            with zipfile.ZipFile(tmp_zip, mode="w", allowZip64=True) as out_zf:
                for info, rel in other_infos:
                    ctype = compress_type_for(rel)
                    data = in_zf.read(info)
                    if is_indexable_html(rel):
                        title, text = extract_html_title_and_text(data, rel)
                        if text:
                            html_rows.append((rel, title, text))
                    if ctype == zipfile.ZIP_DEFLATED:
                        out_zf.writestr(rel, data, compress_type=ctype, compresslevel=6)
                    else:
                        out_zf.writestr(rel, data, compress_type=ctype)
                    source_bytes += len(data)
                    packed_files += 1

                pending = set()
                it = iter(png_infos)
                exhausted = False
                while True:
                    while not exhausted and len(pending) < max_in_flight:
                        try:
                            info, rel = next(it)
                        except StopIteration:
                            exhausted = True
                            break
                        raw_png = in_zf.read(info)
                        pending.add(executor.submit(convert_png_bytes_to_webp, (info.filename, rel, raw_png)))
                    if not pending:
                        break
                    done, pending = wait(pending, return_when=FIRST_COMPLETED)
                    for fut in done:
                        orig_name, rel, orig_size, webp_bytes = fut.result()
                        if webp_bytes is not None:
                            out_zf.writestr(rel, webp_bytes, compress_type=zipfile.ZIP_STORED)
                            webp_converted_count += 1
                        else:
                            out_zf.writestr(rel, in_zf.read(orig_name), compress_type=zipfile.ZIP_STORED)
                        source_bytes += orig_size
                        packed_files += 1

                db_bytes, indexed_count = build_fts_index_bytes(html_rows)
                out_zf.writestr(SEARCH_INDEX_FILENAME, db_bytes, compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
                _write_manifest(out_zf, manual_id, meta, entry, source_bytes, packed_files, webp_converted_count, skipped_pvz_count)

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
        "zip_name": zip_name,
        "out_zip": out_zip,
        "entry": entry,
        "title": meta["title"],
        "wrapper_stripped": wrapper_prefix,
        "source_bytes": source_bytes,
        "packed_bytes": packed_bytes,
        "savings_pct": savings_pct,
        "packed_files": packed_files,
        "webp_converted_count": webp_converted_count,
        "skipped_pvz_count": skipped_pvz_count,
        "fts_pages_indexed": indexed_count,
        "fts_index_bytes": len(db_bytes),
        "elapsed_s": elapsed,
    }


def pack_manual(
    spec: dict[str, str],
    out_dir: str,
    executor: ProcessPoolExecutor,
    max_in_flight: int,
) -> dict[str, Any]:
    src_dir = os.path.join(SOURCE_ROOT, spec["src"])
    out_zip = os.path.join(out_dir, spec["zip_name"])
    overrides = {
        "title": spec["title"],
        "version": spec["version"],
        "vendor": spec["vendor"],
        "machine": spec["machine"],
        "category": spec["category"],
        "entry": spec["entry"],
    }
    return pack_directory(src_dir, out_zip, executor, max_in_flight, overrides=overrides)


def verify_zip_path(out_zip: str, expected_entry: str | None = None) -> dict[str, Any]:
    zip_name = os.path.basename(out_zip)
    issues: list[str] = []
    webp_checked = 0
    webp_magic_ok = 0
    png_stored_ok = True
    mp4_count = 0
    mp4_stored_ok = True
    pvz_count = 0
    manifest_ok = False
    entry_ok = False
    fts_index_ok = False
    fts_pages = 0
    manifest_data: dict[str, Any] = {}

    if not os.path.isfile(out_zip):
        return {
            "zip_name": zip_name,
            "ok": False,
            "issues": ["ZIP file missing"],
        }

    try:
        with zipfile.ZipFile(out_zip, "r") as zf:
            infos = zf.infolist()
            lower_map = {info.filename.lower(): info for info in infos}

            if "manual_manifest.json" in lower_map:
                try:
                    manifest_data = json.loads(zf.read(lower_map["manual_manifest.json"]).decode("utf-8"))
                    manifest_ok = True
                except Exception as exc:
                    issues.append(f"Invalid manifest JSON: {exc}")
            else:
                issues.append("Missing manual_manifest.json")

            if SEARCH_INDEX_FILENAME in lower_map:
                try:
                    idx_bytes = zf.read(lower_map[SEARCH_INDEX_FILENAME])
                    fd, tmp_db = tempfile.mkstemp(suffix=".sqlite")
                    os.close(fd)
                    try:
                        with open(tmp_db, "wb") as f:
                            f.write(idx_bytes)
                        conn = sqlite3.connect(tmp_db)
                        try:
                            row = conn.execute("SELECT COUNT(*) FROM pages").fetchone()
                            fts_pages = int(row[0]) if row else 0
                            fts_index_ok = True
                        finally:
                            conn.close()
                    finally:
                        if os.path.exists(tmp_db):
                            os.remove(tmp_db)
                except Exception as exc:
                    issues.append(f"Invalid {SEARCH_INDEX_FILENAME}: {exc}")

            entry_to_check = expected_entry or str(manifest_data.get("entry") or "")
            entry_lower = entry_to_check.replace("\\", "/").lower()
            if entry_lower and entry_lower in lower_map:
                entry_ok = True
            else:
                issues.append(f"Missing entry HTML: {entry_to_check}")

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

            for info in png_samples:
                with zf.open(info, "r") as f:
                    header = f.read(12)
                if len(header) >= 12 and header[:4] == b"RIFF" and header[8:12] == b"WEBP":
                    webp_magic_ok += 1
                webp_checked += 1

    except Exception as exc:
        issues.append(f"ZipFile error: {exc}")

    return {
        "zip_name": zip_name,
        "ok": len(issues) == 0,
        "manifest_ok": manifest_ok,
        "entry_ok": entry_ok,
        "fts_index_ok": fts_index_ok,
        "fts_pages": fts_pages,
        "entry": manifest_data.get("entry", expected_entry or ""),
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


def verify_zip(spec: dict[str, str], out_dir: str) -> dict[str, Any]:
    return verify_zip_path(os.path.join(out_dir, spec["zip_name"]), expected_entry=spec["entry"])


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Pack HTML5 Service Centers & MadCap Flare manuals into optimized ZIPs for Sahl Manuals."
    )
    parser.add_argument(
        "inputs",
        nargs="*",
        help="Optional folder(s) or raw .zip file(s) to pack. If omitted, packs the 14 preset manuals.",
    )
    parser.add_argument(
        "--out-dir",
        default=None,
        help="Output directory for packed ZIP files (default: D:\\Manuals_Phone if it exists, else input parent dir).",
    )
    parser.add_argument("--title", default=None, help="Override manual title in manifest.")
    parser.add_argument("--vendor", default=None, help="Override vendor name in manifest.")
    parser.add_argument("--machine", default=None, help="Override machine name in manifest.")
    parser.add_argument("--version", default=None, help="Override version string in manifest.")
    parser.add_argument("--category", default=None, help="Override category in manifest.")
    parser.add_argument("--entry", default=None, help="Override HTML entry point path inside ZIP.")
    parser.add_argument("--workers", type=int, default=min(os.cpu_count() or 4, 8), help="PNG->WebP worker count.")
    parser.add_argument("--verify-only", action="store_true", help="Only verify existing preset ZIP files.")
    parser.add_argument(
        "--reindex-zip",
        nargs="+",
        metavar="ZIP",
        help="Add/refresh search_index.sqlite inside existing packed ZIP(s) without re-converting images.",
    )
    parser.add_argument(
        "--add-index-only",
        action="store_true",
        help="Add/refresh search_index.sqlite on positional ZIP input(s) without re-converting images.",
    )
    args = parser.parse_args()

    workers = max(1, args.workers)
    max_in_flight = workers * 8

    # Reindex-only mode: rapidly add/refresh search_index.sqlite in already-packed ZIPs
    reindex_targets = args.reindex_zip or (args.inputs if args.add_index_only else None)
    if reindex_targets:
        all_ok = True
        for idx, raw_path in enumerate(reindex_targets, start=1):
            clean_path = raw_path.strip().strip('"').strip("'")
            if not os.path.isfile(clean_path) or not clean_path.lower().endswith(".zip"):
                print(f"[{idx}/{len(reindex_targets)}] ERROR: Not a ZIP file: {clean_path}", flush=True)
                all_ok = False
                continue
            try:
                res = reindex_zip(clean_path)
                idx_kb = res["index_bytes"] / 1024.0
                print(
                    f"[{idx}/{len(reindex_targets)}] Indexed {res['zip_name']} in {res['elapsed_s']:.1f}s "
                    f"(pages={res['pages_indexed']}, index={idx_kb:.1f} KB)",
                    flush=True,
                )
            except Exception as exc:
                print(f"[{idx}/{len(reindex_targets)}] ERROR: Failed to reindex {clean_path}: {exc}", flush=True)
                all_ok = False
        return 0 if all_ok else 1

    # Generic mode: 1 or more folder / .zip inputs
    if args.inputs:
        overrides = {
            "title": args.title,
            "vendor": args.vendor,
            "machine": args.machine,
            "version": args.version,
            "category": args.category,
            "entry": args.entry,
        }
        all_ok = True
        with ProcessPoolExecutor(max_workers=workers) as executor:
            for idx, raw_input in enumerate(args.inputs, start=1):
                clean_input = raw_input.strip().strip('"').strip("'")
                if not os.path.exists(clean_input):
                    print(f"[{idx}/{len(args.inputs)}] ERROR: Path not found: {clean_input}", flush=True)
                    all_ok = False
                    continue

                if args.out_dir:
                    target_out_dir = args.out_dir
                elif os.path.isdir(DEFAULT_OUT_DIR):
                    target_out_dir = DEFAULT_OUT_DIR
                else:
                    target_out_dir = os.path.dirname(os.path.abspath(clean_input))

                out_zip = resolve_output_zip_path(clean_input, target_out_dir)
                print(f"[{idx}/{len(args.inputs)}] Packing {clean_input} -> {out_zip} ...", flush=True)

                try:
                    if os.path.isdir(clean_input):
                        res = pack_directory(clean_input, out_zip, executor, max_in_flight, overrides=overrides)
                    elif os.path.isfile(clean_input) and clean_input.lower().endswith(".zip"):
                        res = pack_zip_archive(clean_input, out_zip, executor, max_in_flight, overrides=overrides)
                    else:
                        print(f"    ERROR: Unsupported input (must be a folder or .zip file): {clean_input}", flush=True)
                        all_ok = False
                        continue
                except Exception as exc:
                    print(f"    ERROR: Failed to pack {clean_input}: {exc}", flush=True)
                    all_ok = False
                    continue

                v = verify_zip_path(out_zip, expected_entry=res["entry"])
                status = "PASS" if v["ok"] else f"FAIL ({'; '.join(v['issues'])})"
                if not v["ok"]:
                    all_ok = False

                src_mb = res["source_bytes"] / (1024 * 1024)
                pak_mb = res["packed_bytes"] / (1024 * 1024)
                print(
                    f"    [{status}] {res['zip_name']} in {res['elapsed_s']:.1f}s\n"
                    f"      Title:   {res['title']}\n"
                    f"      Entry:   {res['entry']}\n"
                    f"      Size:    {src_mb:.2f} MB -> {pak_mb:.2f} MB ({res['savings_pct']:.1f}% saved)\n"
                    f"      Details: files={res['packed_files']} webp={res['webp_converted_count']} "
                    f"pvz_skipped={res['skipped_pvz_count']}",
                    flush=True,
                )
        return 0 if all_ok else 1

    # Preset mode: pack all 14 configured manuals
    out_dir = args.out_dir or DEFAULT_OUT_DIR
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
