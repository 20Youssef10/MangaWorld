# procomic WASM guest — build provenance

Rust `no_std` guest porting the Kotlin builtin `ProComicScraper`
(procomic.pro public JSON API + SSR-HTML fallbacks) entry-for-entry
under the frozen WASM guest ABI (`tmp/plan/wasm-contract-freeze.md` §1):
exports `memory` / `mw_alloc` / `mw_invoke`, imports `mw_fetch`,
`mw_parse`, `mw_select_text`, `mw_select_attr`, `mw_log` (no
`mw_resolve_url` — `mw_select_attr` absolutises URL attributes host-side).
Staging manifest: `../v1/plugin.json` (`engine: wasm`, `wasmApi` 1,
`minAppVersion` 9.9.0, placeholder zero `wasmSha256` — unsigned until
the CI build + `sign-plugin.py --wasm`).

## CI build (source authored 2026-12-11; NOT built locally)

```bash
cd dashboard/plugins/_incoming/procomic/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/procomic_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/procomic_wasm_guest.wasm ../v1/source.wasm
# then in CI/orchestrator: copy to app/src/test/resources/wasm/procomic/source.wasm,
# fill wasmSha256, and sign (--wasm) before any promotion.
```

No build script, no network at build time (zero dependencies;
`Cargo.lock` committed). Toolchain pinned in `rust-toolchain.toml`
(1.100.0 + `wasm32-unknown-unknown`, the spike/slice-1 guest version).
`target/` is gitignored (`src/.gitignore`). The binary must also be
copied into test resources (`/wasm/procomic/source.wasm`) for
`ProComicWasmTest`.

## Module map

- `lib.rs` — ABI: `mw_*` imports, bump arena (16 MiB, manonga pattern),
  `mw_alloc`, `mw_invoke` dispatch. Thin by design.
- `json.rs` — copied from the manonga guest: JSON writer, arena string
  lists, string decode/skip primitives.
- `jsonx.rs` — API JSON navigation with org.json `opt*` coercion
  semantics (see meshmanga guest README).
- `ctx.rs` — entry-call ctx JSON (freeze §1.5), extended with
  `sort`/`status`/`type` (browse uses `sort`; the builtin ignores
  status/type filters in browse, and so does the guest).
- `host.rs` — `mw_fetch` wrappers (trapping + non-trapping) and
  `mw_parse`/`mw_select_*` wrappers.
- `api.rs` — `apiGet` outcome tri-state (Body/Null/Fail + Turnstile
  trap), `parseApiResults` row extraction, SSR grid collection
  (doc-level selects zipped by index), chapter-page avif URL scan.
- `helpers.rs` — `cleanText`, `encodeForUrl`, Java-`URLEncoder` form
  encoding, Kotlin `Float.toString` chapter forms, HTML entity
  unescaping (common named + numeric), Turnstile detection markers.
- `entries.rs` — home, search, browse, pages, genres with the builtin's
  API-first/HTML-fallback failure routing per entry.
- `detail.rs` — detail: slug search-lookup, series document, chapters
  (distinct-by-id, stable number-descending).

## Turnstile / Cloudflare disposition (detection ported, solver host-side)

The builtin throws `CloudflareChallengeException`, which the app routes
to a WebView solver that harvests `cf_clearance` cookies. That solver
interaction is **host-side by the freeze** and is NOT invented in the
guest. Guest-side, faithfully ported as *detection that traps*:

- API JSON `message` containing "Turnstile"/"cloudflare" (case-insens.)
  → trap, except in `pages` where the builtin catches every exception
  (CF included) and falls through to HTML — there the guest degrades to
  the HTML path, whose own interstitial check then traps if gated.
- HTML bodies containing `__cf_chl_`, `challenges.cloudflare.com/turnstile`,
  "Just a moment" or "Attention Required" (the builtin's exact
  `throwIfTurnstile` markers) → trap. The builtin's additional
  `fetchDocument` narrowing (status 403/503 + `cf-mitigated` header) has
  no bridge equivalent (status/headers never cross `mw_fetch`), so
  detection is body-only.

Host consequence: a trapped Turnstile surfaces through the shared
`WasmScraper` failure path (no recorded import error for guest-detected
cases → `ScriptResultException`). Routing wasm guests into the WebView
solver is a host feature decision outside this port; until it exists, a
gated procomic fails closed instead of silently returning empty content
— which is the same user-visible posture as the builtin's pre-solver
behaviour. Cookies remain host-attached per hop by the bridge.

**Update (2026-12-12, 10.0.0 cutover train):** the host now records a
Cloudflare challenge per `mw_fetch` in `WasmBridgeSession` and
`WasmRunner` surfaces it as the typed `CloudflareChallengeException`
(both trapping entries and empty-primary recoveries), so gated guests
route to the WebView solver like theme-path scrapers. A guest trap with
a recorded challenge therefore reaches the solver instead of failing
closed with a generic script exception.

## Host-side / not-ported dispositions

- **Popular**: `WasmScraper.getPopularManga` projects home `featured`
  (shared adapter). The builtin separately fetches `sort=popular`
  (with HTML fallback). The parity test pins popular against the
  builtin's *home* featured under shared fixtures and documents the
  divergence.
- **By-genre**: `WasmScraper.getMangaByGenre` routes through browse
  (`sort=latest`, genre as `search=`), while the builtin's direct
  `getMangaByGenre` uses a dedicated `genre=` API parameter and no
  distinct/filter pass. Under one shared fixture the DTO lists match;
  the request shapes differ (see parity test).
- **Chapter `totalPages`**: the builtin stores per-chapter image counts
  in `Chapter.totalPages`; the frozen shared validator (`mapChapter`)
  has no such field, so wasm detail chapters always report 0. Live
  detail payloads (2026-12-11) carry no `metadata.images`, so both are
  0 in practice today.
- **Grid zip alignment**: the frozen bridge offers doc-level selects
  only, so per-anchor `h3`/`img` lookups are zipped lists (manonga
  `pickSrc` pattern). Anchors lacking an `h3`/`img` child shift later
  titles/covers — the builtin's per-card scoping has no bridge
  equivalent. Covers are host-absolutised (validator requires https);
  the builtin keeps a relative `data-src` raw.
- **Genre blanks in API items**: filtered guest-side; the builtin keeps
  them but the shared validator rejects blank genre strings.
- **Entity unescape subset**: common named entities + numeric refs;
  Jsoup resolves the full HTML5 table. Signed URLs only carry `&amp;`.
- **Chapter-number exponent spellings** are rejected (dropped row);
  live `chapter_number` values are plain decimals.

## Live-drift evidence (2026-12-11 captures)

- Detail API chapters carry **no** `metadata.images` live
  (`protectionV2` etc. instead), so builtin pages via API yield nothing
  and the chapter-HTML path (regex/img) is the live route — but the
  builtin chapter URL (by numeric id) returned **404** live. Both paths
  are ported verbatim from Kotlin logic; fixtures exercise the API
  images path with a captured-style variant
  (`procomic-series-detail-images.json`) and the HTML paths with
  captured-style pages (`procomic-chapter-*.html`).
- The `/series` SSR page captured live contains **no**
  `a[href^='/series/']` card anchors (client-rendered; `/series/`
  occurs only in RSC payloads), so the HTML grid fallback returns empty
  live today. `procomic-series-grid.html` is captured-style from live
  card URLs/thumbnails in the exact anchor shape the selector consumes.
- **2026-12-12 cover-scheme fix (device logcat, 9.9.2):** smoke died
  with `coverUrl must be https` — a serving-family cover arriving as
  http://, protocol-relative or schemeless passed through the old
  `fix_cover` else-branch untouched and the shared validator rejected
  the whole home list. `fix_cover` now trims, upgrades serving-family
  hosts (base ∪ procomic/prochan families) to https:// in all three
  forms, and blanks foreign/relative forms; the avif scan likewise
  upgrades http:// matches (pinned guest-side in
  `ProComicWasmTest.homeNonHttpsCoverThumbnailsUpgradedToHttps`). The
  validator itself is unchanged (strict https stays fail-loud for
  foreign hosts; `WasmScraperTest` pins it).
- **2026-12-12 scan/home fixes (live audit §11):** the chapter-page avif
  scan gains the `.im` needle (`procomic.im/chapters/`, min-of-three) —
  reader pages serve from the `.im` app host, which the two-needle scan
  missed (fixture `procomic-chapter-avif-im.html`). Home now mirrors
  search/browse: a null or empty-but-valid API body falls through to
  the DOM grid tier instead of returning an empty home (deliberate
  divergence from the builtin home; pinned guest-side only). The
  dormant API-images `cdn_path` construction (default `cdn3`) is
  **unchanged**: live detail APIs carry no `metadata.images`
  (2026-12-11), and the sampled `cdn4.procomic.pro` cover in §11 is a
  cover host, not evidence about the API `cdn_path` value — changing
  the default without API evidence could break the captured-style
  images path for no evidenced gain.

## Fixtures

`app/src/test/resources/scrapers/procomic-*` — JSON captured live
2026-12-11 from `procomic.pro/api/public/series/...`, trimmed to
parser-used fields; HTML fixtures are captured-style per the notes
above (each file's header comment records provenance).
