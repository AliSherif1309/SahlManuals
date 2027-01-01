#!/usr/bin/env python3
"""Self-contained unit tests for tools/pack_manuals.py generic folder & raw-.zip packing."""

from __future__ import annotations

from concurrent.futures import ProcessPoolExecutor
import io
import json
import os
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


if __name__ == "__main__":
    unittest.main()
