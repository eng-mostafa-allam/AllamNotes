<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/allamnotes-banner-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="docs/allamnotes-banner-light.png" />
    <img src="docs/allamnotes-banner-dark.png" width="100%" alt="AllamNotes: a handwriting-first notebook for Android" />
  </picture>
</p>

<h1 align="center">AllamNotes</h1>

<p align="center">
  A clean, fast, handwriting-first Android notebook and PDF annotator — built for tablets and stylus pens, with distraction-free two-row toolbars, instant file switching, DOCX-to-PDF conversion, and smart PDF export.
</p>

<p align="center">
  <a href="https://github.com/eng-mostafa-allam/AllamNotes/releases/latest"><img src="https://img.shields.io/github/v/release/eng-mostafa-allam/AllamNotes?style=flat-square&label=release&color=blue" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-orange?style=flat-square" alt="License" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin & Jetpack Compose" />
</p>

---

## ✨ What's New in AllamNotes

AllamNotes builds on top of the open-source `xnotes-android` engine with a focus on calm ergonomics, low-RAM tablet performance, and everyday study/work productivity:

- **Two-Row Expandable Toolbar**: A clean, minimal top bar (*Back, Files, Pen, Highlighter, Eraser, Undo/Redo, Touch-Lock, Day/Night toggle, and Expand*) that expands smoothly downward into a second row for extra tools without cluttering the screen.
- **Quick Pen & Highlighter Sub-Row**: Tap Pen or Highlighter to open a compact sub-row right below the toolbar with pen types, 5 quick stroke weights, 8 curated calm colors, and detailed settings — auto-hiding as soon as your pen touches the page.
- **Touch Writing Lock (`🔓` / `🔒`)**: One-tap toggle to lock handwriting and switch to finger-only pan/zoom reading mode, then restore your last active writing tool when unlocked.
- **Quick File Switcher**: Jump between folders, recent notes, and open documents directly from the editor toolbar.
- **DOCX-to-PDF Import**: Import `.docx` Word documents and convert them automatically into real, crisp PDFs (supporting Arabic RTL, English, tables, and embedded images) while keeping your original `.docx` untouched.
- **Export / Share PDF With or Without Annotations**: Whenever you export or share as PDF, AllamNotes asks whether to include your handwriting and annotations (**With annotations**) or export the clean original PDF (**Without annotations** — fast, lossless stream copy when pages are unmodified).
- **Calm Ink Palette & Scribble-to-Erase**: Curated high-readability ink colors (including deep crimson red, calm blue/green, and `42%` translucent highlighter) with scribble-to-erase enabled by default.
- **Always-Visible Day / Night Toggle & Clear Back Navigation**: Instant theme switching from both the file explorer and editor toolbar, plus clear folder back navigation and hardware back button support.

---

## 📝 Core Capabilities

- **Low-Latency Stylus Ink**: Pressure-sensitive vector ink, neon glow, disappearing ink, shape snapping, and scribble-to-erase.
- **PDF Annotation & Markup**: Import any PDF, highlight/underline/strikethrough text, widen margins for side notes, insert blank space mid-page, and apply non-destructive color filters (invert, sepia, contrast, brightness, multiply, screen) while keeping embedded photos untouched.
- **Notebooks & Infinite Canvas**: Structured pages when you want them, endless canvas space when you don't.
- **Typed Notes & Markdown**: Live Markdown formatting, tables, LaTeX math equations, and code syntax highlighting.
- **Audio Sync**: Record lectures while writing and replay your ink synchronized with the audio.
- **Local-First & Private**: Notes are stored as standard files in folders you control — no account, no ads, no tracking, no internet permission required.

---

## 📥 Download & Install

Grab the latest signed APK from [**GitHub Releases**](https://github.com/eng-mostafa-allam/AllamNotes/releases/latest).

1. Download `AllamNotes-v0.9.13-release.apk` (or the latest release APK) on your Android tablet or phone (`Android 8.0+`).
2. Open the APK file and allow installation from your browser/file manager if prompted.

---

## 🛠️ Build from Source

Requires **JDK 17**, **Android SDK**, **NDK 27.0.12077973**, and **CMake 3.22.1**.

```bash
git clone https://github.com/eng-mostafa-allam/AllamNotes.git
cd AllamNotes
JAVA_HOME=/path/to/jdk-17 ./gradlew assembleRelease
```

---

## 🙏 Credits & License

AllamNotes is based on [**xnotes-android**](https://github.com/shardulvs/xnotes-android) by [shardulvs](https://github.com/shardulvs), licensed under the [MIT License](LICENSE).
