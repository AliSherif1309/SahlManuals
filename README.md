<div align="center">

<img src="docs/banner.svg" alt="Sahl Manuals · سهل للأدلة" width="100%" />

<br />

[![Download APK](https://img.shields.io/badge/Download-APK-0B5D4B?style=for-the-badge&logo=android&logoColor=white)](https://github.com/AliSherif1309/SahlManuals/releases/latest/download/SahlManuals.apk)
[![Build Status](https://img.shields.io/github/actions/workflow/status/AliSherif1309/SahlManuals/build.yml?branch=main&style=for-the-badge&color=D4AF37)](https://github.com/AliSherif1309/SahlManuals/actions)
[![Language](https://img.shields.io/badge/Language-Arabic%20%26%20English-1E8A70?style=for-the-badge)](https://github.com/AliSherif1309/SahlManuals)
[![Offline](https://img.shields.io/badge/100%25-Offline-07382C?style=for-the-badge)](https://github.com/AliSherif1309/SahlManuals)

</div>

---

## Highlights

| Feature | Description |
| :--- | :--- |
| **Direct ZIP Streaming** | Reads standard ZIP & Zip64 service manual archives directly via random-access `FileChannel` — zero unpacking on your phone. |
| **100% Offline & Private** | No cloud, no tracking, no storage permissions. Uses Android Storage Access Framework (SAF) and a loopback-only (`127.0.0.1`) server. |
| **Smart Media & Range Support** | Serves WebP-encoded `.png` images automatically via magic-byte sniffing and streams large `.mp4` videos with HTTP `206 Partial Content`. |
| **Instant PDF Viewing** | Intercepts `.pdf` links (including `target="_blank"` and download triggers), extracts only that file to cache, and opens it in your PDF viewer. |
| **Bilingual EN / AR RTL** | Clean Material 3 interface in the signature Sahl Emerald & Gold palette with full Light/Dark mode and Arabic RTL support. |
| **Built for Field Engineers** | Live search, dynamic vendor filter chips, Find-in-Page with match counter, Desktop/Wide view toggle, Fullscreen reading, and resume-last-page. |

---

## Install & Usage

1. Download the latest signed APK from [Releases](https://github.com/AliSherif1309/SahlManuals/releases/latest) (`SahlManuals.apk`) and install it on your Android device (Android 8.0 / API 26+).
2. Copy or sync your manual `.zip` archives into any folder on your phone (e.g., `Download/Manuals` or a Syncthing folder).
3. Open **Sahl Manuals** and tap **Select Manuals Folder** (or use **Add ZIP** to add individual archives).
4. **Auto-Detection**: Drop raw zipped manuals directly — the app automatically detects `ServicingCenter-html/SC-*.htm`, `.mcwebhelp` stems, `Default.htm`, `Index.html`, and `*_Parts_Library.htm`.
5. **Optional Packing**: For rich metadata (title, version, vendor, machine, category) and faster/smaller archives with WebP images and stored MP4s, pack manuals with `tools/pack_manuals.py` or drag-and-drop `tools/Pack_Manual.bat`.

---

## Packing Any New Service Center

- **Drag & Drop (Windows)**: Drag any Service Center folder or raw manufacturer `.zip` file directly onto `tools/Pack_Manual.bat` (or double-click it and paste the path). It automatically unwraps single-folder ZIP wrappers, detects the entry HTML, converts large PNGs to WebP (preserving exact paths), stores MP4s/PDFs for instant streaming, skips `.pvz` / `.mclog` clutter, writes `manual_manifest.json`, and verifies the output ZIP without modifying your source files.
- **Command Line**:
  ```bash
  python tools/pack_manuals.py "path/to/new-servicing-center-folder"
  python tools/pack_manuals.py "path/to/raw-manual.zip" --out-dir "D:\Manuals_Phone"
  python tools/pack_manuals.py "path/to/manual" --title "Custom Title" --vendor Grifols --version v1.15.0
  ```

---

## Privacy & Security

- Only requests `android.permission.INTERNET` strictly for connecting the in-app `WebView` to the local `127.0.0.1` server.
- Zero external storage permissions, zero ads, zero analytics.
- Cleartext HTTP traffic is blocked globally and permitted exclusively for `127.0.0.1` / `localhost`.

---

<div align="center">

Part of the **Sahl Apps Family** · عائلة تطبيقات سهل

[SahlManuals](https://github.com/AliSherif1309/SahlManuals) · Built with Kotlin & Material 3

</div>
