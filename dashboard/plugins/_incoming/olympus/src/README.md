# olympus WASM guest — build provenance & port notes

Rust `no_std` guest ported entry-for-entry from the Kotlin builtin
`OlympusScraper` (`app/src/main/kotlin/com/exapps/mangaworld/core/data/
remote/scraper/OlympusScraper.kt`, CUSTOM engine, bespoke HTML — no theme
engine) under the frozen WASM guest ABI (`tmp/plan/wasm-contract-freeze.md`
§1): exports `memory` / `mw_alloc` / `mw_invoke`, imports only `mw.*`
(`mw_fetch`, `mw_parse`, `mw_select_text`, `mw_select_attr`,
`mw_select_html`, `mw_resolve_url`, `mw_log`). The host does all HTML
parsing; the guest orchestrates strings/arrays and hand-writes JSON.
GET-only source (no POST), so `mw_fetch` is used with method `GET`.

Layout (split for the CI 900-line new-file gate; every file < 600 lines
except none — see counts below) — this tree is the canonical provenance;
the binary under test is `app/src/test/resources/wasm/olympus/source.wasm`
(produced by the CI build below and copied there by the orchestrator):

- `lib.rs` (197) — crate ABI: `mw_*` import declarations, the bump arena
  and `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` (457) — JSON writer/reader helpers and arena string lists,
  moved verbatim from the manonga guest.
- `ctx.rs` (203) — entry-call ctx JSON parsing (freeze §1.5), manonga base
  plus `status`/`type`/`sort` fields and an integer page accessor.
- `host.rs` (123) — `mw_*` import wrappers; manonga base plus headered
  GET and the non-trapping `try_fetch_*` probes (freeze §1.3 guest-side
  catch-and-recover) used by detail pagination.
- `helpers.rs` (567) — Kotlin helper ports: `cleanText`, `ScraperText`
  (`firstChapterNumber`, `slugFromHref`, `lastSegmentNumber`,
  `extractViews`), `MangaStatus.from`/`MangaType.from`,
  `preferredImageUrl`, `encodeForUrl`, Java `URLEncoder` form-encoding,
  `encodeForHeader` approximation, Kotlin `Float.toString()` id spelling.
- `grid.rs` (313) — `parseMangaGrid` (search/browse, home fallback):
  `.listupd` branch, then the home-box + series-list fallback merge.
- `entries.rs` (535) — home (latest boxes + popular), search, browse
  (state= param, type filter, `applyBrowseSort`), pages, genres.
- `detail.rs` (502) — detail with the bounded `?page=N` chapter merge.
- `Cargo.toml` — `cdylib`, release profile `panic = "abort"`,
  `opt-level = 2`, LTO, `codegen-units = 1`, `strip = true`,
  `incremental = false` (the spike/slice-1 guest settings).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`
  (identical to manonga). `Cargo.lock` committed (zero dependencies).

## Build (CI — never on the dev machine)

```bash
cd dashboard/plugins/_incoming/olympus/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/olympus_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/olympus_wasm_guest.wasm ../v1/source.wasm
cp target/wasm32-unknown-unknown/release/olympus_wasm_guest.wasm \
   ../../../../app/src/test/resources/wasm/olympus/source.wasm
```

No other inputs: no build script, no network at build time (zero
dependencies). No compilation was run for this port (source-only wave);
the orchestrator's CI build produces the binary and the size gate
(≤ 512 KiB, freeze Q1) is asserted by `OlympusWasmTest` at load.

## Entries ported (all six)

home / detail / pages / search / browse / genres, following the builtin
route-for-route: home latest boxes (skip incomplete, distinct by chapter
URL, `isNew` from ساعة/hour), popular (first 10; featured = first 5),
detail chapter-cards with `data-number/date/views`, `totalFromH5` +
pagination budget `min(max(pagelinks, ceil(total/40)), 100)` merging
until an empty/no-new page, pages via
`.reading-content .page-break img.manga-chapter-img, .reading-content img`
with the data-src→src cascade, search `/?search=<q>&page=<n>`, browse
`/series?page=&genre=&state=` + type filter + sort, genre via the WASM
adapter's browse route, genres from `a.subtitle[href*="genre"]` on
`/series`.

## Fixtures (live, 2026-12-11)

`app/src/test/resources/scrapers/olympus_*_live.html` — full captures
(home, detail `martial-peak`, detail `?page=2`, chapter
`martial-peak/3862`, search `martial`, series list, genre أكشن page).
The domain now redirects olympustaff.com → fareeqx.com (same Team-X
site/markup); covers and chapter pages are served from
`cdn.fareeqx.com`, and one genuine `.reading-content` page image on the
live chapter capture is served from `i.ibb.co` (the builtin cascade
returns it; without the declaration the shared validator rejects the
whole pages result). The staging manifest therefore keeps the descriptor
host verbatim AND adds the audited live hosts — without them the
bridge would refuse the redirect hop and the shared validator would
confine out every cover/page/chapter URL. The base URL stays
`https://olympustaff.com` per the builtin descriptor.

## Host-side dispositions (what deliberately did NOT enter the guest)

- **Android APIs: none found.** `OlympusScraper` imports no `android.*`;
  its constructor takes only `OkHttpClient` + `SettingsRepository`. No
  Context, no WebView, no solver code in the file. (Unused imports
  `CookieCache`/`Request`/`JSONObject` in the builtin are likewise
  dropped.)
- **Cloudflare/solver (host):** challenge detection lives in
  `BaseScraperImpl.fetchDocument` (host code); the guest relies on the
  host fetcher. Descriptor `requiresVerification=false` is carried into
  the staging manifest unchanged.
- **Remote Config (host):** there is no RC override left to port —
  base URLs arrive via the manifest `baseUrl` in ctx (the former
  `SourceDomainOverrides` surface was removed in the 10.0.0 cutover),
  and the guest bakes the builtin's default selectors rather than the
  host's manifest-resolved `remoteSelector(...)` values. Treat
  selector changes as a guest version bump.
- **Cookies (host):** fetch cookies attach per hop in the host fetcher;
  the builtin's `buildImageHeaders` Cookie (from settings) cannot be
  emitted by a guest at all — the shared page-header validator denies
  `Cookie`. Guest page headers carry `Referer` only (percent-encoded
  like `encodeForHeader` for non-ASCII URLs).
- **Alignment:** the host `mw_select_*` surface is document-wide (no
  scoped sub-select), so per-card fields come from parallel lists
  aligned by index (manonga's `pickSrc` trade-off), with cursor scans
  for the per-box chapter anchor. Uniform live/synthetic markup holds
  the alignment; a card missing an intermediate element (e.g. one
  `.chapter-image` among many) can shift subsequent fields — the
  builtin's scoped reads do not have this failure mode. Documented,
  accepted for this wave.
- **`isPaid` not ported:** locked chapter cards (`.fa-lock`) have no
  field in the frozen result validator (`ScriptResultMapping.mapChapter`
  never sets it), so the lock badge cannot cross on either sandboxed
  engine. The 2026-12-11 live detail fixtures contain no locked cards;
  the 2026-12-19 fareeqx.com capture does (chapter 36: `href="#"` +
  buy-modal trigger) — `collect_chapters` now skips fragment-only
  hrefs instead of emitting the absolutised series URL as a chapter
  (pinned by `OlympusWasmTest.detailSkipsLockedHashChapter`).
- **Search results markup (2026-12-19):** `/search` now renders
  `.tx-grid` cards (`a.tx-card` — poster img, `.tx-card-title`,
  `.tx-type`, `.tx-badge` chapter count), which neither the
  `.listupd .bsx` branch nor the home-box branch matches, so search
  silently returned `[]` while browse (`/series`, still bsx) worked.
  `parse_grid` Branch C reads tx-cards when A/B yield nothing
  (pinned by `OlympusWasmTest.searchTxGridParity`); the badge count
  is not mapped (Branch A leaves `latestChapter` empty too).
- **Home tx-card fallback (2026-12-21):** `entry_home` keeps its direct
  BOX/popular selectors primary (portal-verified live markup: `.box`×40,
  popular×10). Only when popular yields zero — featured and trending
  both empty — does it fall back to `parse_grid` (Branch C tx-card when
  A/B yield nothing) for featured (first 5) / trending, reusing
  `write_item`; latest keeps the box-derived list (tx-cards carry no
  chapter href, so latest stays empty on a pure tx home). Unreachable
  while current home markup lives (pinned by
  `OlympusWasmTest.homeTxCardFallback`; `homeParity` unchanged).
- **Chapter-count truncation (host):** the shared validator
  (`ScriptResultMapping.MAX_ITEMS = 4096`, applied via `take(MAX_ITEMS)`)
  emits at most 4,096 chapters; the guest arena is also 4,096
  (`Chapters::new(4096)`), and its ≤100-page budget at the live
  40-cards/page contract (p1/p2 fixtures: 40 cards each) pushes at most
  4,000 distinct rows — inside the arena, so no trap below the host
  ceiling under the contract (`collect_chapters` also stops at the cap
  rather than trapping if a server ever returns more per page). The host
  keeps the first 4,096 of the sorted list; delivering >4,096 chapters
  would need a host `MAX_ITEMS` raise (separate decision — it affects
  every guest). The builtin returns every chapter.
- **Popular (adapter):** `WasmScraper.getPopularManga` reuses home
  `featured` (freeze/ScriptScraper shape); the builtin re-fetches home
  and re-selects without the take(5)/take(10) caps. Parity is asserted
  against home featured.
- **Relative URLs:** the host absolutises URL attributes against the
  parsed document base; the builtin's raw-`src` fallback absolutises
  against the source base. Identical for absolute/root-relative URLs
  (all live markup); exotic relative paths can differ.
- **Views extraction** is a faithful simplification of the
  `ScraperText.extractViews` regex (no regex backtracking at run
  boundaries); blank cleaned genres are dropped (the validator throws
  on blank list items where the builtin would emit `""`).
- **Staging manifest unsigned:** `wasmSha256` is the 64-zero placeholder
  and there is no `signature` — signing (`sign-plugin.py --wasm`) and
  the real hash happen at promote time in CI. `minAppVersion 9.9.0` is
  load-bearing (freeze §3.2: pre-WASM apps reject as SCHEMA_VIOLATION
  and keep serving the builtin).
