# areascans WASM guest — build provenance & port notes

Rust `no_std` guest ported entry-for-entry from the Kotlin builtin
`AreaScansScraper` (`app/src/main/kotlin/com/exapps/mangaworld/core/data/
remote/scraper/AreaScansScraper.kt`, CUSTOM engine) under the frozen WASM
guest ABI (`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` /
`mw_alloc` / `mw_invoke`, imports only `mw.*` (`mw_fetch`, `mw_parse`,
`mw_select_text`, `mw_select_attr`, `mw_select_html`, `mw_resolve_url`,
`mw_log`). The host does all HTML parsing; the guest orchestrates
strings/arrays and hand-writes JSON. This source uses `mw_fetch` POST
(freeze §1.7, `wasmApi` 1) for chapter pages — see §POST below.

Layout (split for the CI 900-line new-file gate — every `.rs` is under
600 lines; this tree is the
canonical provenance; the binary under test is
`app/src/test/resources/wasm/areascans/source.wasm`, produced by the CI
build below and copied there by the orchestrator):

- `lib.rs` (201) — crate ABI: `mw_*` import declarations, the bump arena
  and `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` (456) — JSON writer/reader helpers and arena string lists,
  moved verbatim from the manonga guest.
- `ctx.rs` (203) — entry-call ctx JSON parsing (freeze §1.5), manonga base
  plus `status`/`type`/`sort` fields and an integer page accessor.
- `host.rs` (123) — `mw_*` import wrappers; manonga base plus headered
  GET/POST and the non-trapping `try_fetch_*` probes (freeze §1.3
  guest-side catch-and-recover) used by every fallback site.
- `helpers.rs` (544) — Kotlin helper ports (`cleanText`, `ScraperText`,
  `MangaStatus.from`/`MangaType.from`, `preferredImageUrl`,
  `encodeForUrl`, `encodeForHeader` approximation) plus this
  source's WordPress helpers (chapter-id assignment scan,
  `absoluteUrl` mirror for JSON payloads, builtin `USER_AGENT`).
- `grid.rs` (123) — `parseMangaCards` shared by home/browse/search.
- `ajax.rs` (400) — structural JSON parsing: `ts_ac_do_search` results,
  the `get_secure_chapter_images` response, chapter-id extraction,
  `ts_reader.run()` image scan.
- `entries.rs` (327) — home, browse, search (+ AJAX fallback), pages
  (POST → HTML → ts_reader), genres.
- `detail.rs` (418) — detail: poster cover (+ style-url fallback),
  `.info-row` metadata, genre tags, colliding chapter rows.
- `Cargo.toml` — `cdylib`, release profile `panic = "abort"`,
  `opt-level = 2`, LTO, `codegen-units = 1`, `strip = true`,
  `incremental = false` (the spike/slice-1 guest settings).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`
  (identical to manonga). `Cargo.lock` committed (zero dependencies).

## Build (CI — never on the dev machine)

```bash
cd dashboard/plugins/_incoming/areascans/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/areascans_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/areascans_wasm_guest.wasm ../v1/source.wasm
cp target/wasm32-unknown-unknown/release/areascans_wasm_guest.wasm \
   ../../../../app/src/test/resources/wasm/areascans/source.wasm
```

No other inputs: no build script, no network at build time (zero
dependencies). No compilation was run for this port (source-only wave);
the orchestrator's CI build produces the binary and the size gate
(≤ 512 KiB, freeze Q1) is asserted by `AreaScansWasmTest` at load.

## Entries ported (all six)

home (`/browse/` cards; featured = first 8, trending = all, latest
intentionally empty as in the builtin) / detail (`/manga/<slug>/`) /
pages (3-strategy cascade below) / search (`?s=` WP page, then the
`ts_ac_do_search` GET AJAX fallback) / browse (`/browse/?m_orderby=
views|rating|alphabet|update&page=&genre[]=`) / genres
(`.genre-tag, .quickfilter .genre-item label` on `/browse/`).

## §POST — chapter pages via `get_secure_chapter_images` (freeze §1.7)

The builtin's Strategy 1, ported 1:1. Request construction in the guest
(`entries.rs:entry_pages`, `host.rs:try_fetch_post`):

| Part | Value |
|---|---|
| Method | `POST` (exact; host bridge rejects anything but GET/POST) |
| URL | `{baseUrl}/wp-admin/admin-ajax.php` — https, no userinfo, host must be in the manifest allow-list (bridge-enforced per hop) |
| Body | `action=get_secure_chapter_images&chapter_id=<id>` (form-encoded; OkHttp `FormBody` in the builtin) |
| `chapter_id` source | first `chapterId\s*=\s*(\d+)` in any inline `<script>`, else `ARYA_CHAPTER_ID\s*=\s*(\d+)` in the same script order, else `postid-(\d+)` in the `<body class>` (builtin regex order preserved) |
| Headers (guest) | `User-Agent` = builtin USER_AGENT literal; `Accept: application/json`; `Referer: <chapterUrl>` (non-ASCII percent-encoded, mirroring `encodeForHeader`); `X-Requested-With: XMLHttpRequest`; `Content-Type: application/x-www-form-urlencoded` |
| Headers (host) | `Content-Length` from the actual body (guest-supplied is a bridge error); `Cookie` never guest-settable — the host cookie jar attaches solver cookies per validated hop |

Why the guest sets `Content-Type` explicitly: the builtin's OkHttp
`FormBody` adds it implicitly, but the production WASM fetcher posts raw
bytes (`toRequestBody()` without a media type), so without the guest
header WordPress would see no form content type and no `$_POST` fields.
The body is 44 bytes — far under the freeze §1.7 1 MiB provisional cap,
enforced host-side before any I/O. Redirects follow the frozen rule
per hop with re-validation (307/308 resend method+body; 301/302/303
downgrade POST→GET with no body, which for this endpoint means an empty
result and the Strategy-2 fallthrough).

Response handling (builtin order): non-`{` body or `success != true` →
fall through; `data.status == "locked"` → trap (failure — see
dispositions); `data.content` HTML → `img[src]` list (blank/`data:`
skipped, distinct, order preserved) → pages; empty image list → fall
through to Strategy 2 (reader HTML with the builtin's
readerarea.svg/logo/avatar/loading/placeholder exclusions and
extension filter), then Strategy 3 (`ts_reader.run()` images). Every
probe uses the non-trapping fetch: a refused POST (HTTP error,
transport, quota) falls through exactly like the builtin's catch
sites, never failing the entry by itself.

Live probe evidence (2026-12-11): a hand-built POST with the exact
builtin shape (`action=get_secure_chapter_images&chapter_id=272043`,
Accept/Referer/X-Requested-With set) against the live endpoint returned
the Cloudflare 403 challenge page, as did every GET — see Fixtures.

## Fixtures (dead live site — captured-style samples, 2026-12-11)

The live site was **unreachable from the capture egress**: GET
`/browse/`, GET `/manga/trauma-center-golden-hour/`, and the POST probe
above all returned HTTP 403 `Just a moment...` with `__cf_chl_` present
(curl with the builtin UA, and the webfetch egress likewise 403). This
matches the descriptor's `requiresVerification = true`: the challenge
is meant to be solved host-side (WebView solver + cookies), which a
bare capture cannot do. Per the wave rules the port is therefore built
from the Kotlin logic, with captured-style fixtures modelled
entry-for-entry on the builtin's selectors (labelled as such in-file):

- `areascans_detail_sample.html` (pre-existing audit fixture: info-rows,
  colliding `data-ch` chapters)
- `areascans_browse_sample.html`, `areascans_search_sample.html`,
  `areascans_search_empty_sample.html`, `areascans_chapter_sample.html`
  (chapterId script + postid- body class + reader images),
  `areascans_chapter_ts_sample.html` (ts_reader-only page)
- `areascans_secure_images_sample.json` (POST success, 2 unique images
  + 1 duplicate), `areascans_secure_locked_sample.json`,
  `areascans_secure_failure_sample.json`,
  `areascans_search_ajax_sample.json` (duplicate + relative-link items)

No live page/chapter/CDN hosts beyond the descriptor's
`ar.kenmanga.com` + `i0.wp.com` could be audited; the staging manifest
keeps `allowedHosts` verbatim from the builtin descriptor. If the live
site serves chapter images from another CDN, that host must be added
(rename = new manifest version) before promotion — the validator
confines page URLs to the declared hosts.

## Host-side dispositions (what deliberately did NOT enter the guest)

- **Android `Context`: present but dead.** The builtin constructor takes
  `@ApplicationContext Context`, yet `context` is never referenced
  anywhere in `AreaScansScraper.kt` (sole occurrence is the
  declaration). Nothing Android-specific exists to port; the guest
  needs fetch/parse/select only. No WebView use in the file either.
- **Cloudflare solver (host):** challenge detection is
  `BaseScraperImpl.fetchDocument` (host); descriptor
  `requiresVerification=true` is carried into the staging manifest.
  The guest never attempts a challenge pass and never automates the
  locked-chapter unlock (the builtin's explicit contract).
- **Locked chapters:** the builtin throws `ChapterLockedException`
  (typed failure); the guest traps, which the runner maps to
  `ScriptResultException` (freeze §1.4, no recorded import error). Both
  are failures — the parity test asserts both fail and pins the
  exception-class difference rather than hiding it.
- **Cookies (host):** attached per hop by the host fetcher/jar after
  hop validation; never guest-settable (bridge rule). Page `Referer`
  headers percent-encode non-ASCII like `encodeForHeader`.
- **Remote Config (host):** base-URL override arrives via ctx
  `baseUrl`; there are no remote selector overrides in this builtin.
- **Alignment:** host `mw_select_*` is document-wide (no scoped
  sub-select), so card parsing now re-parses each card's outerHTML as a
  fragment document and selects inside that scope — mirroring the
  builtin's card-scoped reads exactly (doc-wide parallel lists misalign
  whenever a card has two `/manga/` anchors or a missing h3/meta span).
  Fragments count against the per-call 100-document quota, so pages
  with >99 cards fall back to the parallel-list path (alignment limits
  apply there). Chapter rows still consume inner anchors / `.chap-num`
  texts with cursors in row order; `.info-row` values strip the
  first-child label prefix from the row text.
- **Strategy-3 indices:** the builtin keeps original `ts_reader`
  array indices on filtered entries; the shared validator reindexes
  pages by list position on the WASM route (contiguous on the
  fixtures; a filtered middle entry would renumber).
- **Popular (adapter):** `WasmScraper.getPopularManga` reuses home
  `featured`; the builtin separately fetches `?m_orderby=views`.
  Parity is asserted against home featured.
- **Detail `dateText`:** the builtin computes it and never passes it
  to `Chapter` (dead local) — the guest likewise omits it (validator
  null on both sides), and emits no `date` epoch (builtin sets none).
- **Staging manifest unsigned:** `wasmSha256` is the 64-zero placeholder
  and there is no `signature` — signing (`sign-plugin.py --wasm`) and
  the real hash happen at promote time in CI. `minAppVersion 9.9.0` is
  load-bearing (freeze §3.2: pre-WASM apps reject as SCHEMA_VIOLATION
  and keep serving the builtin).
