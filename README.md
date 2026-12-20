# MangaWorld

An Arabic manga reader for Android, built with Kotlin and Jetpack Compose.
Sources are not compiled into the app: they ship as **signed WASM plugins**
that the app verifies, downloads, and executes in a sandboxed guest runtime
(see *Source plugins* below).

## Features

### Reading
- Multiple reading modes (vertical scroll, horizontal RTL/LTR, webtoon)
- Image filters (grayscale, sepia, high contrast, warm/cool tint, OLED black)
- Customizable tap zones and gesture controls
- Reading timer with Pomodoro mode
- Incognito mode
- Smart prefetching
- Per-source reading-direction suggestion and independently configurable
  reader appearance

### Content
- 18 manga sources delivered as signed plugins (Azora, Olympus, Starz,
  MangaSid, Meshmanga, 3asq, LekManga, Lava Scans, Stellar Saber, ProComic,
  and others — the live list is whatever the signed plugin index serves)
- Smart content recommendations
- Advanced search with filters and history
- Manga collections and custom lists
- Source comparison

### Community
- Comments and discussions
- Reading reactions
- User profiles and lists
- Moderation dashboard

### Offline
- Download chapters for offline reading
- Auto-download next chapters on WiFi
- Reading position sync across devices

### Widgets
- Library widget
- Latest updates widget
- Continue reading widget
- Daily recommendations widget
- Reading stats widget

### Settings
- Reading goals and achievements
- Notification preferences
- Dynamic theme engine: built-in presets (Dark Core, Void Purple, Emerald,
  Paper), custom accent colour, and shape/density preferences — applied at
  runtime, persisted locally and synced across devices

## Architecture

Single-module Android app (`:app`) plus a Next.js admin dashboard in
`dashboard/`.

- **UI**: Jetpack Compose with Material 3, organised as one package per
  feature under `presentation/`
- **Pattern**: MVVM — screens and ViewModels over repository interfaces.
  `domain/` holds models and repository contracts; there is deliberately no
  use-case layer. The UI talks to `core/` (data, source plugins, Firebase)
  through those repositories (a CI ratchet caps direct
  `presentation → core.data` imports).
- **DI**: Hilt
- **Database**: Room (schema exports committed; CI fails on drift)
- **Networking**: OkHttp + Jsoup (guests parse with their own Rust parsers)
- **Image loading**: Coil 3, one shared loader
- **Background work**: WorkManager
- **Backend**: Firebase (Auth/Firestore/Analytics/Crashlytics/Remote Config)
  plus the dashboard API for community, moderation, and plugin distribution.
  Images upload only through the dashboard's Cloudinary proxy.

## Source plugins

There are no built-in scrapers. Each source is a signed manifest
(frozen schema v1, Ed25519-verified, hash-pinned payloads) executed as a
Rust→WASM guest in the in-app WAMR runtime:

- Manifests, trust policy, store, sync engine, kill-switch and health
  monitoring live in `core/source/plugins/`, `core/source/wasm/`,
  `core/source/sync/`.
- Guests are staged under `dashboard/plugins/_incoming/`, signed offline
  with `dashboard/scripts/sign-plugin.py`, and promoted to
  `dashboard/public/plugins/` (served by the dashboard deployment).
- Adding a source = one signed manifest (+ guest where needed), proved with
  a captured-HTML fixture driving the real parser. Never rename a source id.

## Building and testing

This repository builds **only in CI** — local Gradle builds are not used;
GitHub Actions is the compiler and test gate (lint → unit tests → Room
schema drift → dashboard typecheck → Firestore rules → APK builds → device
tests). To verify a change, push a branch and watch the `Build MangaWorld
APK` workflow.

For reference, the tasks CI runs are:

```bash
./gradlew :app:lintDebug
./gradlew :app:testDebugUnitTest
./gradlew assembleDebug
```

## Documentation

- `AGENTS.md` — authoritative architecture notes, source-plugin rules,
  traps, and operational history. Read it before changing anything.
- `DESIGN_SYSTEM.md` — design tokens, the theme engine, component and
  accessibility rules.

## License

Private — All rights reserved.
