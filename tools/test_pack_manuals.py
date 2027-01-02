#!/usr/bin/env python3
"""Self-contained unit tests for tools/pack_manuals.py generic folder & raw-.zip packing."""

from __future__ import annotations

from concurrent.futures import ProcessPoolExecutor
import io
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
import zipfile

from PIL import Image, ImageDraw

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pack_manuals as pm


def _make_compressible_png_bytes(width: int = 400, height: int = 300) -> bytes:
    """Generates a photographic-like PNG well over 8 KB that compresses strongly as WebP."""
    import random
    rng = random.Random(42)
    raw = bytearray(width * height * 3)
    for y in range(height):
        for x in range(width):
            idx = (y * width + x) * 3
            raw[idx] = (x // 2 + y // 3 + rng.randint(0, 18)) % 256
            raw[idx + 1] = (y // 2 + (x * 2) // 3 + rng.randint(0, 18)) % 256
            raw[idx + 2] = (180 - y // 3 + rng.randint(0, 18)) % 256
    img = Image.frombytes("RGB", (width, height), bytes(raw))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    data = buf.getvalue()
    assert len(data) >= pm.PNG_MIN_BYTES, f"Test PNG too small: {len(data)}"
    return data


class TestGenericPackManuals(unittest.TestCase):
    def test_pack_arbitrary_servicing_center_folder(self) -> None:
        png_bytes = _make_compressible_png_bytes()
        mp4_bytes = b"\x00\x00\x00\x18ftypmp42" + b"\xAB" * 2048

        with tempfile.TemporaryDirectory() as tmp:
            src_dir = os.path.join(tmp, "Grifols_Acme_Servicing_Center_v2.3.1")
            out_dir = os.path.join(tmp, "out")
            os.makedirs(os.path.join(src_dir, "ServicingCenter-html", "gfx"), exist_ok=True)
            os.makedirs(os.path.join(src_dir, "media"), exist_ok=True)

            with open(os.path.join(src_dir, "ServicingCenter-html", "SC-ACME-2.3.1.htm"), "w", encoding="utf-8") as f:
                f.write("<html><body><h1>Acme SC</h1></body></html>")
            with open(os.path.join(src_dir, "ServicingCenter-html", "Search.htm"), "w", encoding="utf-8") as f:
                f.write("<html><body>Search</body></html>")
            with open(os.path.join(src_dir, "ServicingCenter-html", "gfx", "diagram.png"), "wb") as f:
                f.write(png_bytes)
            with open(os.path.join(src_dir, "media", "clip.mp4"), "wb") as f:
                f.write(mp4_bytes)
            with open(os.path.join(src_dir, "model.pvz"), "wb") as f:
                f.write(b"3d-model-should-be-skipped")
            with open(os.path.join(src_dir, "Open Manual.bat"), "w", encoding="utf-8") as f:
                f.write("@echo off")

            out_zip = pm.resolve_output_zip_path(src_dir, out_dir)
            with ProcessPoolExecutor(max_workers=2) as ex:
                res = pm.pack_directory(src_dir, out_zip, ex, max_in_flight=4)

            self.assertEqual(res["entry"], "ServicingCenter-html/SC-ACME-2.3.1.htm")
            self.assertEqual(res["skipped_pvz_count"], 1)
            self.assertGreaterEqual(res["webp_converted_count"], 1)

            v = pm.verify_zip_path(out_zip)
            self.assertTrue(v["ok"], f"Verification failed: {v['issues']}")
            self.assertEqual(v["pvz_count"], 0)
            self.assertTrue(v["mp4_stored_ok"])
            self.assertTrue(v["png_stored_ok"])
            self.assertGreaterEqual(v["webp_sample_magic_ok"], 1)

            with zipfile.ZipFile(out_zip, "r") as zf:
                manifest = json.loads(zf.read("manual_manifest.json").decode("utf-8"))
                self.assertEqual(manifest["vendor"], "Grifols")
                self.assertEqual(manifest["category"], "Servicing Center")
                self.assertEqual(manifest["version"], "v2.3.1")
                self.assertEqual(manifest["entry"], "ServicingCenter-html/SC-ACME-2.3.1.htm")
                names_lower = {n.lower() for n in zf.namelist()}
                self.assertNotIn("model.pvz", names_lower)
                self.assertNotIn("open manual.bat", names_lower)

    def test_repack_raw_zip_unwraps_single_folder_and_detects_mcwebhelp(self) -> None:
        png_bytes = _make_compressible_png_bytes()

        with tempfile.TemporaryDirectory() as tmp:
            src_zip = os.path.join(tmp, "Hologic_Widget_Manual_Rev._5.zip")
            with zipfile.ZipFile(src_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
                zf.writestr("wrapper-dir/MAN-999.mcwebhelp", '<?xml version="1.0"?><WebHelpSystem Title="Widget Service Guide" />')
                zf.writestr("wrapper-dir/MAN-999.html", "<html><body>Widget</body></html>")
                zf.writestr("wrapper-dir/images/photo.png", png_bytes)
                zf.writestr("wrapper-dir/cad/part.pvz", b"skip-me")
                zf.writestr("wrapper-dir/sub/Default.htm", "<html><body>Deep default</body></html>")

            orig_size = os.path.getsize(src_zip)
            orig_mtime = os.path.getmtime(src_zip)

            # Same directory as input -> must append _phone.zip so original is untouched
            out_zip = pm.resolve_output_zip_path(src_zip, tmp)
            self.assertTrue(out_zip.endswith("_phone.zip"), f"Expected _phone.zip suffix, got {out_zip}")

            with ProcessPoolExecutor(max_workers=2) as ex:
                res = pm.pack_zip_archive(src_zip, out_zip, ex, max_in_flight=4)

            # Original zip untouched
            self.assertEqual(os.path.getsize(src_zip), orig_size)
            self.assertEqual(os.path.getmtime(src_zip), orig_mtime)

            self.assertEqual(res["wrapper_stripped"], "wrapper-dir/")
            self.assertEqual(res["entry"], "MAN-999.html")
            self.assertEqual(res["skipped_pvz_count"], 1)
            self.assertGreaterEqual(res["webp_converted_count"], 1)

            v = pm.verify_zip_path(out_zip)
            self.assertTrue(v["ok"], f"Verification failed: {v['issues']}")

            with zipfile.ZipFile(out_zip, "r") as zf:
                names = set(zf.namelist())
                self.assertIn("MAN-999.html", names)
                self.assertIn("images/photo.png", names)
                self.assertNotIn("wrapper-dir/MAN-999.html", names)
                self.assertNotIn("cad/part.pvz", names)
                manifest = json.loads(zf.read("manual_manifest.json").decode("utf-8"))
                self.assertEqual(manifest["title"], "Widget Service Guide")
                self.assertEqual(manifest["vendor"], "Hologic")
                self.assertEqual(manifest["entry"], "MAN-999.html")
                self.assertIn(pm.SEARCH_INDEX_FILENAME, names)

    def _query_zip_index(self, zip_path: str, match_expr: str) -> list[tuple[str, str, str]]:
        with zipfile.ZipFile(zip_path, "r") as zf:
            db_bytes = zf.read(pm.SEARCH_INDEX_FILENAME)
        with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=False) as tf:
            tf.write(db_bytes)
            db_path = tf.name
        try:
            conn = sqlite3.connect(db_path)
            try:
                meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
                self.assertEqual(meta.get("schema_version"), pm.FTS_SCHEMA_VERSION)
                return conn.execute(
                    "SELECT path, title, snippet(pages, 2, '[', ']', '...', 12) "
                    "FROM pages WHERE pages MATCH ? ORDER BY bm25(pages)",
                    (match_expr,),
                ).fetchall()
            finally:
                conn.close()
        finally:
            if os.path.exists(db_path):
                os.remove(db_path)

    def test_fts5_index_strips_boilerplate_and_finds_error_codes_and_parts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src_dir = os.path.join(tmp, "Grifols_Panther_TSG_Test")
            out_dir = os.path.join(tmp, "out")
            os.makedirs(os.path.join(src_dir, "Content"), exist_ok=True)

            with open(os.path.join(src_dir, "Default.htm"), "w", encoding="utf-8") as f:
                f.write("<html><head><title>Panther Home</title></head><body><h1>Home</h1><p>Welcome.</p></body></html>")

            with open(os.path.join(src_dir, "Content", "Error_E402.htm"), "w", encoding="utf-8") as f:
                f.write(
                    "<html><head><title>Fallback Title</title>"
                    "<style>.hidden{color:red;css_secret_token:1;}</style>"
                    "<script>var js_secret_token = 123;</script></head>"
                    "<body><nav>nav_boilerplate_token</nav>"
                    "<h1>Fluidics Pump Fault E-402</h1>"
                    "<p>Check pressure sensor and replace manifold assembly P/N 90123-AB if leaking.</p>"
                    "</body></html>"
                )

            with open(os.path.join(src_dir, "Content", "Search.htm"), "w", encoding="utf-8") as f:
                f.write("<html><body>search_frame_should_be_skipped</body></html>")

            out_zip = pm.resolve_output_zip_path(src_dir, out_dir)
            with ProcessPoolExecutor(max_workers=2) as ex:
                res = pm.pack_directory(src_dir, out_zip, ex, max_in_flight=4)

            self.assertGreaterEqual(res["fts_pages_indexed"], 2)
            self.assertGreater(res["fts_index_bytes"], 0)

            v = pm.verify_zip_path(out_zip)
            self.assertTrue(v["ok"], f"Verification failed: {v['issues']}")
            self.assertTrue(v["fts_index_ok"])
            self.assertEqual(v["fts_pages"], res["fts_pages_indexed"])

            # Error code search (quoted for FTS5 hyphen safety)
            hits_err = self._query_zip_index(out_zip, '"E-402"')
            self.assertEqual(len(hits_err), 1)
            self.assertEqual(hits_err[0][0], "Content/Error_E402.htm")
            self.assertEqual(hits_err[0][1], "Fluidics Pump Fault E-402")
            self.assertIn("E-402", hits_err[0][2])

            # Part number search
            hits_part = self._query_zip_index(out_zip, '"90123-AB"')
            self.assertEqual(len(hits_part), 1)
            self.assertEqual(hits_part[0][0], "Content/Error_E402.htm")

            # Boilerplate stripped
            self.assertEqual(self._query_zip_index(out_zip, "js_secret_token"), [])
            self.assertEqual(self._query_zip_index(out_zip, "css_secret_token"), [])
            self.assertEqual(self._query_zip_index(out_zip, "nav_boilerplate_token"), [])
            self.assertEqual(self._query_zip_index(out_zip, "search_frame_should_be_skipped"), [])

    def test_reindex_zip_cli_upgrades_existing_zip_preserving_media(self) -> None:
        raw_png = _make_compressible_png_bytes(width=120, height=100)
        with tempfile.TemporaryDirectory() as tmp:
            zip_path = os.path.join(tmp, "Legacy_Manual.zip")
            with zipfile.ZipFile(zip_path, "w") as zf:
                zf.writestr(
                    "Default.htm",
                    "<html><head><title>Legacy Troubleshooting</title></head>"
                    "<body><h1>Alarm E-775</h1><p>Inspect optical valve P/N 55001-C.</p></body></html>",
                    compress_type=zipfile.ZIP_DEFLATED,
                )
                zf.writestr("images/valve.png", raw_png, compress_type=zipfile.ZIP_STORED)
                zf.writestr("manual_manifest.json", json.dumps({"title": "Legacy Manual", "entry": "Default.htm"}))

            script_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "pack_manuals.py")
            proc = subprocess.run(
                [sys.executable, script_path, "--reindex-zip", zip_path],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, f"stderr={proc.stderr}\nstdout={proc.stdout}")

            with zipfile.ZipFile(zip_path, "r") as zf:
                self.assertIn(pm.SEARCH_INDEX_FILENAME, zf.namelist())
                png_info = zf.getinfo("images/valve.png")
                self.assertEqual(png_info.compress_type, zipfile.ZIP_STORED)
                self.assertEqual(zf.read("images/valve.png"), raw_png)

            hits = self._query_zip_index(zip_path, '"E-775"')
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0][0], "Default.htm")


if __name__ == "__main__":
    unittest.main()
