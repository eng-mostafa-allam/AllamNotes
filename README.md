<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/allamnotes-banner-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="docs/allamnotes-banner-light.png" />
    <img src="docs/allamnotes-banner-dark.png" width="100%" alt="AllamNotes: a handwriting-first notebook for Android" />
  </picture>
</p>

<h1 align="center">AllamNotes</h1>

<p align="center">
  A clean, fast, local-first Android handwriting notebook, PDF annotator, Infinite Canvas workspace, and BYOK AI study companion — built for tablets and stylus pens, with optional Google Drive 3-way mirror sync and full Arabic &amp; English support.
</p>

<p align="center">
  <a href="https://github.com/eng-mostafa-allam/AllamNotes/releases/latest"><img src="https://img.shields.io/github/v/release/eng-mostafa-allam/AllamNotes?style=flat-square&label=release&color=blue" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-orange?style=flat-square" alt="License" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin & Jetpack Compose" />
</p>

---

## ✨ Key Highlights & Features

AllamNotes builds on top of the open-source `xnotes-android` engine with a focus on calm ergonomics, low-RAM (`2 GB`) tablet performance, and everyday study productivity. For the complete feature catalog, see **[FEATURES.md](FEATURES.md)**.

### ✍️ Workspace, Toolbars & Everyday Productivity
- **Unified Two-Row NoteWise-Style Toolbar**: Shared across both Paged Notebooks/PDFs and Infinite Canvas (`.xcanvas`), with an expandable sub-row for pen styles, 5 quick stroke weights, calm ink palettes, Touch Writing Lock (`🔓`/`🔒`), pinned left pages sidebar toggle, and an always-visible Day/Night toggle.
- **Open Side-by-Side (Split View)**: Annotate two documents side by side, or open the **same file** in two panes with **Live Sync** (shared in-memory document, PDFium handle, and unified Undo/Redo stack with independent viewports).
- **Quick File Switcher & Smart Page Scrollbar**: Jump between folders, recent notes, and open tabs directly from the editor toolbar, and fast-scrub multi-page PDFs/notes with stylus pass-through and tap-to-jump page navigation.
- **Full Arabic & English Localization**: Complete UI localization, RTL/LTR layout handling, and automatic per-paragraph Bidi alignment for mixed Arabic and English study notes.

### 📌 Sticky Notes & Built-in Study Stickers
- **Foldable & Fixed Sticky Notes (9 Pure-Vector Styles)**: Insert collapsible (pin-minimizable) or always-expanded Sticky Notes across paged notes/PDFs and `.xcanvas` boards in 9 styles (*Classic, Tape, Lined, Grid, Dotted, Index Card, Torn, Spiral, Minimal*), each with a 6-shade curated pastel palette, raw Markdown + typeset LaTeX (`$...$` / `$$...$$`), automatic Arabic RTL / English LTR alignment, always-active left-header drag handle, and vector PDF export.
- **18 Built-in Study Stickers**: Lightweight procedurally rendered study stickers (star, check, cross, warning, idea bulb, exam, formula, question, arrows, highlight ribbons, frame, and numbered badges `1`–`4`) alongside custom user stickers.

### 📄 Document Formats, Readers & Export
- **Direct Markdown (`.md` / `.markdown`) Reader + LaTeX Engine**: Open Markdown files directly in a fast formatted reader with real typeset LaTeX equations, Arabic RTL & Dark/Light support, in-document search, font zoom, and 1-tap conversion to `.xnote`, `.pdf`, or AI study outputs.
- **DOCX-to-PDF Conversion**: Import `.docx` Word documents and convert them locally into crisp PDFs (supporting Arabic RTL, English, tables, and embedded images) while keeping the original `.docx` untouched.
- **Infinite Canvas (`.xcanvas`) PDF Export & Waypoints**: Navigate large boards with named 1-tap **Waypoints** and export full vector `.pdf` files directly from Canvas Settings, `Ctrl+E`, or the Explorer.
- **Export / Share PDF With or Without Annotations**: Choose to include your handwriting and annotations (**With annotations**) or export the clean original PDF (**Without annotations**).

---

## ☁️ Google Drive 3-Way Mirror Sync

AllamNotes includes an optional, zero-Play-Services **3-Way Mirror Sync** engine (`Scan -> Preview -> Execute`) that mirrors your local workspace folder 1-to-1 with an `AllamNotes` folder in your own Google Drive:

- **What Syncs vs. What Stays 100% Local**:
  - **Synced Two-Way**: `.pdf` files (plain PDFs, PDF-backed `XnotesPdf` clean `assets/source.pdf`, and note-backed `XnotesPdf` base PDFs) and `.md` / `.markdown` files (original UTF-8 bytes).
  - **Synced One-Way (Tablet → Drive)**: `.xcanvas` boards are automatically exported as `.pdf` files on Drive (tagged with `allamnotes_origin = "xcanvas"`), leaving your local `.xcanvas` untouched by remote edits.
  - **100% Local-Only (Never Uploaded)**: `.xnote` notebooks (can be batch-converted to editable `.pdf` in Settings), `.docx` files, and all local SQLite databases (`drive_sync.db`, `md_cache.db`, `mcq_bank.db`, `margin_jobs.db`).
- **Interactive Preview & Delete Protection**: Every sync presents an interactive checkbox preview (`DriveSyncPreviewDialog`) with **Select all**, **Deselect all**, and **Exclude deletes** controls, deletion-first filtering, atomic cache-first downloads, Trash-only deletions, and `(conflict).pdf` preservation on two-sided edits.

### Setting Up Google Drive Sync (OAuth 2.0 Loopback PKCE)
AllamNotes ships with **no embedded OAuth secrets**. Any user or developer can connect their own Google Drive in minutes:
1. Open the [Google Cloud Console](https://console.cloud.google.com/) and create (or select) a project.
2. Enable the **Google Drive API** under *APIs & Services → Library*.
3. Configure the *OAuth consent screen* (External or Internal) and add your Google account as a Test User if the app is in Testing mode.
4. Go to *APIs & Services → Credentials → Create Credentials → OAuth client ID* and choose **Desktop app**.
5. Copy the generated **Client ID** and **Client Secret**, then either:
   - Enter them directly inside AllamNotes under **Settings → Google Drive Sync**, and tap **Sign in with Google** (uses loopback PKCE on `127.0.0.1`), **or**
   - *(Developers building locally)* Copy [`drive.properties.example`](drive.properties.example) to `drive.properties` (gitignored) to pre-fill them in your personal local build.

---

## 🤖 BYOK AI Study Suite (100% Bring-Your-Own-Key)

AllamNotes includes a comprehensive **Bring-Your-Own-Key (BYOK)** AI study suite designed for zero lock-in and full privacy:
- **Zero Embedded Keys**: The app contains **no hardcoded API keys**. All API keys are stored strictly locally on your device and are automatically excluded from `SettingsBackup` exports.
- **OpenAI-Compatible Providers**: Configure **Google Gemini**, **Groq**, **OpenRouter** (including `:free` models), **DeepSeek**, or any **Custom** OpenAI-compatible endpoint — with per-provider **Test**, batch **Test All**, one-tap **Apply Recommended List**, **Multi-API Auto-Fallback**, and weak-network retry resilience.

### Included AI Study Capabilities
1. **Study Summaries & 2-Model Review (Gap-Checker)**: Generate structured summaries (Brief / Balanced / Exam) with an optional 2-model Checklist Audit Gap-Checker that verifies formulas, definitions, and examples against the source, plus context-budget-aware **Map-Reduce** with SQLite checkpointing for large documents.
2. **Native Editable Visual Diagrams**: Generate native, editable **Mind Maps**, **Flowcharts**, **Timelines**, and **Comparison Boards** with built-in offline `<svg>` rendering (`InlineSvgRenderer`), automatic **Built-in Study Stickers**, and **PDF Figure Cropping** (`PdfFigureCropper`).
3. **Quick Ask AI**: Launch a multi-turn vision/text chat directly from the **Region Screenshot** or **Lasso** menus without leaving your page, and insert any response back onto the page as a formatted Markdown + LaTeX Sticky Note.
4. **Outline-Guided MCQ Exam Simulator & Mistakes Bank**: Generate semantic-block MCQ exams or quick quizzes with SQLite checkpointing/resume, **Practice Mode** (instant feedback) and timed **Exam Mode**, an offline **Mistakes Bank**, and 1-tap **A4 PDF Export / Share** placing each question's answer and explanation directly beneath the question.
5. **Batch AI Visual Margin**: Automatically widen left or right page margins and generate page-by-page visual study aids (diagrams, Sticky Notes, and stickers) in the background with crash-safe Resume.
6. **AI Folder Auto-Organize**: Manually group messy folders by topic/numbering with a full preview dialog before moving any files (plus offline filename-grouping fallback).

---

## 🔒 Local-First & Private

AllamNotes is **Local-First & Private**: your notes live as standard files in folders you control, and the entire core app works **100% offline** with no account, no ads, and no analytics or tracking.

The `INTERNET` permission is used **only** when you explicitly choose to connect **Google Drive Sync** or invoke your own **BYOK AI** providers (requests go directly from your device to Google or your chosen AI provider). See **[PRIVACY.md](PRIVACY.md)** for full details.

---

## 📥 Download & Install

Grab the latest signed APK from [**GitHub Releases**](https://github.com/eng-mostafa-allam/AllamNotes/releases/latest).

1. Download the latest `AllamNotes-*-release.apk` on your Android tablet or phone (`Android 8.0+`).
2. Open the APK file and allow installation from your browser/file manager if prompted.

---

## 🛠️ Build from Source

Requires **JDK 17** and **Android SDK** (prebuilt native libraries for `arm64-v8a` and `armeabi-v7a` are bundled in `jniLibs`; NDK 27 & CMake are only needed if rebuilding PDFium/tree-sitter from source).

```bash
git clone https://github.com/eng-mostafa-allam/AllamNotes.git
cd AllamNotes
JAVA_HOME=/path/to/jdk-17 ./gradlew assembleRelease
```

### Optional Local Configuration Files (Gitignored)
- **Release Signing**: Copy [`keystore.properties.example`](keystore.properties.example) to `keystore.properties` and point it to your local keystore. Without it, `assembleRelease` produces an unsigned APK.
- **Google Drive OAuth Defaults**: Copy [`drive.properties.example`](drive.properties.example) to `drive.properties` only for personal local builds. **Never** commit `drive.properties` or distribute a public APK containing personal OAuth credentials — public builds should omit `drive.properties` so users enter their own credentials in-app.

---

## 🙏 Credits & License

AllamNotes is based on [**xnotes-android**](https://github.com/shardulvs/xnotes-android) by [shardulvs](https://github.com/shardulvs), licensed under the [MIT License](LICENSE).
