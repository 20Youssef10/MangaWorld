# MangaWorld — Design System

Short, enforceable reference for the Compose UI. Created by the design audit
(`design/audit-phase1`). If a screen disagrees with this file, the screen is wrong.

## 1. Colour

**Accents (brand, identical in every theme)** — `MangaColors` plain vals:
`Primary #7C4DFF`, `PrimaryLight #CDBDFF`, `PrimaryDim #4F00D0`, `Cyan #00E5FF`,
`Pink #FF4081`, `Green #4CAF50`, `Yellow #FFD700`, `Orange #FF9800`,
`Error #CF6679`, `GradientPurpleCyan`, `GlowPurple`, `GlowCyan`.

**Theme-dependent roles** — `MangaColors.Background / Surface / SurfaceContainer /
SurfaceHigh / SurfaceHighest / CardBg / OnSurface / OnSurfaceVariant / Muted /
MutedLight / OutlineVariant / DividerColor`.

These are `@Composable @ReadOnlyComposable get()` properties resolving from
`LocalThemeColors`, so they follow Dark / Light / dynamic Material You. Rules:

- Use them only inside composable functions or composable lambdas.
- Never read them from `remember {}`, `LaunchedEffect`, `SideEffect`,
  top-level vals or plain classes — call `mangaColors()` there instead.
- For **accent text on a surface** use `MaterialTheme.colorScheme.primary`
  (`Primary` as text on the dark canvas is 3.96:1 — below AA).
- For **text on an accent fill** use `Color.White` only on `Primary` (4.81:1)
  or on solid dark containers — never on the purple→cyan gradient.

**Contrast floors (WCAG 2.2 AA):**
- Normal text ≥ 4.5:1; large/bold ≥ 18sp text ≥ 3:1.
- Icons, borders, controls ≥ 3:1.
- Current dark tokens: `Muted` 5.99/5.41/4.53 on Background/SurfaceContainer/SurfaceHigh;
  `OutlineVariant` 3.79/3.42. Light tokens: `Muted` 5.87/5.49/5.72;
  `OutlineVariant` 4.06/3.80. Do not lower them.

**Status colour semantics (target — do not add new ad-hoc colours):**
- error → `MangaColors.Error` or `MaterialTheme.colorScheme.error`
- success → `MangaColors.Green`
- warning → `MangaColors.Yellow`
- info / social accent → `MangaColors.Cyan`
- content accent → `MangaColors.PrimaryLight`
- system / neutral → `MangaColors.Muted`

## 2. Typography

- Display/headline/title: `Cairo Bold`. Body/label/UI: `IBM Plex Sans Arabic`.
- Use `MaterialTheme.typography.*` only. No raw `fontSize = …sp` in screens.
- `bodySmall` (12sp) is the smallest body text; `labelSmall` (10sp) is for badges
  and metadata only — never for paragraphs.
- Arabic labels carry no letter-spacing (tracking breaks the joined baseline).

## 3. Shape

Use the `MangaCorner` scale and keep the set small:
- `xs` 4dp — tiny badges
- `sm` 8dp — inputs, small covers
- `md` 12dp — rows, chips, inputs
- `lg` 16dp — cards, panels
- `xl` 24dp — hero panels
- `pill` 100dp — filter chips, pills
- Bottom sheets: 28dp top corners (via `GlassBottomSheet` only).

Do not introduce new radii (there were 17 distinct values before the audit).

## 4. Spacing

`Spacing` tokens: xs 2, sm 4, md 8, lg 12, xl 16, xxl 20, xxxl 24, huge 32, jumbo 40.
Standard page horizontal padding is **16dp**. Card gap 10–12dp. Prefer tokens
over raw dp in new code.

## 5. Components

| Component | Rules |
|---|---|
| `GradientButton` | Primary CTA. Solid `Primary` container (accessible); brand gradient stays as halo/border. |
| `GenreChip` | `onClick = null` renders a non-interactive tag (no ripple). Selected = solid `Primary`. |
| `FilterChip` | Use for filter/sort/source chips. Pill shape. |
| `MangaCard` | Cover + 2-line title + meta; spoken description includes type/rating/chapter. |
| `MangaCover` | ARGB_8888 hardware bitmaps; never re-add `RGB_565`/`allowHardware(false)` for small covers. |
| `GlassBottomSheet` | The only bottom sheet primitive. Content must be scrollable if it can overflow. |
| `EmptyState` | Icon (≥3:1), title, optional subtitle, optional action. No emoji. |
| `DetailGlassAction` | Labelled tile (icon + label); the label is also the spoken name. |
| `SectionHeader` | Only pass `onSeeAll` when a real destination exists. |
| `StatusBadge` / `TypeBadge` / `SourceBadge` | Keep existing semantics; do not add new badge styles. |

**Glass/elevation discipline:** glass glow is for hero surfaces and primary
actions only. List rows and cards use plain surfaces (`Surface`/`SurfaceContainer`)
with a hairline; do not add `glassSurface`/`NeonGlassPanel` to new list items.

## 6. Interaction & accessibility

- Every clickable is a real semantic control: `clickable`/`combinedClickable`/
  `selectable` with `role` and `onClickLabel`. **Never** use `pointerInput` +
  `detectTapGestures` for a tap target.
- Minimum touch target **48dp** (`Modifier.size(48.dp)` or
  `Modifier.minimumInteractiveComponentSize()` before a smaller visual size).
- Every `IconButton` needs a `contentDescription` (string resource) unless the
  icon is purely decorative inside an already-labelled control.
- Directional icons must be auto-mirrored:
  `Icons.AutoMirrored.Filled.ArrowBack`, `ArrowForward`, `KeyboardArrowRight`,
  `KeyboardArrowLeft`, `Send`, `Reply`, `ExitToApp`, `List`.
  **Never** `Icons.Filled.ArrowBack` / `ChevronRight` / `ArrowForward`.
  (There is no `AutoMirrored.Filled.ChevronRight` in the bundled icons version —
  CI compile error; use `KeyboardArrowRight`.)
- Tabs use `selectableGroup()` + `selectable(role = Role.Tab)` (or a shared tab
  wrapper) and announce selection.
- Forms: label + supporting/error text, validate on blur, announce errors.
- Text scaling: prefer `heightIn(min = …)` over fixed `height(…)` on anything
  containing text.

## 7. States

Every data surface renders: loading (skeleton or labelled spinner) → empty
(headline + explanation + action) → error (cause + retry) → populated → edge.
Errors are never collapsed into an empty state.

## 8. Motion

`Anim` tokens (fast 120, medium 220, slow 400, shimmer 1200). Screen transitions
220/180. Respect the system animator-duration scale (no infinite animations that
ignore it).

## 9. Android platform

- System bar icon polarity follows the app theme (`MainActivity` SideEffect via
  `WindowCompat.getInsetsController`). Do not rely on `enableEdgeToEdge()`
  auto-detection alone.
- Full-screen routes (`Reader`, `ReaderDeepLink`) opt out of the global status-bar
  inset; the reader hides system bars while controls are hidden.
- Use `GridCells.Adaptive(minSize = …)` for grids instead of `GridCells.Fixed`.

## 10. Strings

- Every user-facing string is a string resource (including units and labels).
- New keys use descriptive names (`cd_*` for content descriptions); avoid
  `str_###`.

## 11. Theme Engine (`feat/theme-engine`)

User-customisable runtime theming, layered on the tokens above. The full
audit (counts, hardcoded-site classification, migration risks) lives in
`tmp/review/theme-engine-audit-2026-12-18.md` (local artefact; `tmp/` is
untracked by convention).

- **Presets** (`presentation/theme/presets/`): `dark_core` (default;
  byte-identical to the pre-engine Dark/Light frames), `void_purple`,
  `emerald`, `paper`. Each `AppThemeConfig` independently carries its M3
  `ColorScheme`, `ThemeColors`, `AccentColors`, `isDark`. Adding a preset =
  one config file + one `ThemeRegistry` entry; no screen changes.
- **Accents are theme-driven now:** `MangaColors.Primary/Cyan/Pink/…` are
  `@Composable` getters over `LocalAccentColors` (same pattern as the
  surface roles). Never read them outside composition — capture in-body,
  and `BrandPalette` (plain vals, exact
  baseline hexes) from non-composable contexts (schemes, tests, widgets).
  `Spacing`/`MangaCorner` likewise scale via `LocalThemeScaling`
  (`themeDensity`/`themeShape` preferences; `pill` unscaled).
- **Resolution:** `ThemeRegistry.resolve(presetId, mode, systemDark,
  customAccentArgb, shape, density)` is pure/JVM-testable. `dark_core`
  follows the legacy Dark/Light/System mode; explicit presets fix their own
  dark/light and fully override Material You dynamic colours (dynamic
  applies only to an untouched DarkCore). Custom accent overrides primary
  and derives an AA `primaryLight`/`onPrimary` pair automatically.
- **Persistence:** DataStore keys in `AppPreferences`
  (`theme_preset`, `theme_custom_accent`, `theme_shape`, `theme_density`),
  exposed via `ThemeRepository`/`ThemeViewModel`
  (`presentation/theme/customisation/`). Roams via Firestore sync (push
  map + fingerprint + `validUserSyncDoc` clauses; ruleset `d0cdde0b…`,
  rollback `75fc16d9…`) with deferred propagation (next snapshot push);
  backup-additive in `LocalBackupManager` schema v4 (old backups parse to
  DarkCore defaults).
- **Settings UI:** preset cards with live swatches (tap = apply), mode
  dropdown (DarkCore only), dynamic-colours switch (DarkCore only), custom
  accent swatches, shape/density chips. Widgets (`WidgetTheme.kt`) stay
  DarkCore-branded — Glance cannot read composition locals.
- **Contrast floors per preset** are asserted in `PresetContrastTest`
  (Muted ≥4.5 on all surfaces, `primaryLight`/`secondary` on background
  ≥4.5, white on `primary` ≥4.5; LegacyLight asserts scheme-primary floors
  because the brand `primaryLight`/cyan cannot reach AA on the light frame
  without breaking byte-identity). Do not darken preset `Muted` tokens
  below their tested ratios.
- Reader appearance (`ReaderSettings`) remains fully independent of the
  app theme — theme changes never touch reading preferences.
