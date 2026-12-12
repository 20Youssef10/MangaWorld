# meshmanga WASM guest — build provenance

Rust `no_std` guest porting the Kotlin builtin `MeshmangaScraper`
(appswat.com v2 JSON API) entry-for-entry under the frozen WASM guest ABI
(`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` / `mw_alloc` /
`mw_invoke`, imports only `mw_fetch` and `mw_log` (JSON-only source — no
HTML imports are declared). The guest decodes API JSON hand-rolled and
builds result JSON by hand. Staging manifest: `../v1/plugin.json`
(`engine: wasm`, `wasmApi` 1, `minAppVersion` 9.9.0, placeholder zero
`wasmSha256` — unsigned until the CI build + `sign-plugin.py --wasm`).

## CI build (source authored 2026-12-11; NOT built locally)

```bash
cd dashboard/plugins/_incoming/meshmanga/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/meshmanga_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/meshmanga_wasm_guest.wasm ../v1/source.wasm
# then in CI/orchestrator: copy to app/src/test/resources/wasm/meshmanga/source.wasm,
# fill wasmSha256, and sign (--wasm) before any promotion.
```

No build script, no network at build time (zero dependencies; `Cargo.lock`
committed). Toolchain pinned in `rust-toolchain.toml` (1.100.0 +
`wasm32-unknown-unknown`, the spike/slice-1 guest version). `target/` is
gitignored (`src/.gitignore`). The binary must also be copied into test
resources (`/wasm/meshmanga/source.wasm`) for `MeshmangaWasmTest`.

## Module map

- `lib.rs` — ABI: `mw_*` imports, bump arena (16 MiB, manonga pattern),
  `mw_alloc`, `mw_invoke` dispatch. Thin by design.
- `json.rs` — copied from the manonga guest: JSON writer, arena string
  lists, string decode/skip primitives.
- `jsonx.rs` — API JSON navigation with org.json `opt*` coercion
  semantics (JSON null coerces to the string `"null"` for `optString`,
  matching the builtin's explicit `"null"` checks; numeric strings coerce
  for `optInt`/`optLong`).
- `ctx.rs` — entry-call ctx JSON (freeze §1.5), extended with
  `sort`/`status`/`type`.
- `host.rs` — `mw_fetch` wrappers: trapping and non-trapping GET with the
  builtin's `Accept: application/json` + `Referer` headers.
- `api.rs` — appswat endpoints + mappers: `seriesItemFrom`,
  `latestChapterItemFrom`, `chapterFrom`, poster/genres/person/alternative
  extraction, genre-id resolution and the genres list.
- `helpers.rs` — `cleanText`, `encodeForUrl`, Java-`URLEncoder` form
  encoding, first-number chapter rule, chapter-number display forms,
  `MangaStatus`/`MangaType.from` vocabularies, and date parsing
  (`Instant.parse` shapes, then Arabic `d MMM yyyy`).
- `entries.rs` — home, search, browse (client-side status/type filter),
  pages (order sort + pre-filter enumeration index), genres.
- `detail.rs` — detail + the bounded paged chapter crawl (visited set,
  50-page guard, distinct-by-url, stable number-descending).

## Entry map (builtin → guest)

- home (0): hot series `page_size=20` → featured `take(8)`, trending the
  full mapped list; latest chapters from `chapters/?order_by=-created_at`
  (failure → empty latest, as builtin `.getOrNull()`).
- detail (1): `series/{id}/` where id = slug before first `-`/`_`;
  chapters via the paged crawl; `tags` mirrors `genres` (builtin quirk).
- pages (2): `cid-(\d+)` from the chapter URL → `chapters/{cid}/` images
  sorted by `order` (missing = MAX), index = `order-1` if >0 else the
  pre-filter enumeration position; final sort by index.
- search (3): `URLEncoder(query.trim())`, `page_size=30`.
- browse (4): genre resolved by fetching the genres array in-call
  (cold-cache builtin path; guest is stateless per call), ordering per
  sort, then the builtin's client-side status/type filter (UNKNOWN
  passes).
- genres (5): top-level array names cleaned + sorted; any fetch/shape
  failure degrades to `[]` (builtin `apiGetArray` null → empty).

## Host-side / not-ported dispositions

- **API host pin**: the builtin pins `appswat.com` (the former RC
  `source_meshmanga_api_host` override was removed in the 10.0.0
  cutover). Guests have no RC access, so `appswat.com` is
  pinned in `api.rs` and the manifest `baseUrl` still drives site URLs
  and Referer. A moved API host requires a new signed guest version.
  (Live 2026-12-11: the same API path on `meshmanga.com` is CF-403.)
- **Cookies**: never guest-settable (freeze §1.3). The host bridge
  attaches solver cookies per hop; page-image `Cookie` headers the
  builtin adds via `buildImageHeaders` likewise stay host-side (the
  frozen result validator also denies guest `Cookie` page headers).
  Page headers emitted by the guest are `Referer` only, matching the
  no-cookie test configuration.
- **Popular**: `WasmScraper.getPopularManga` projects home `featured`
  (shared adapter behaviour, frozen). The builtin instead fetches
  `is_hot` with `page_size=30`. The parity test asserts the wasm popular
  equals the first 8 of the builtin popular list under one shared
  fixture, and documents the divergence rather than hiding it.
- **Poster null-medium guard**: a JSON-null `poster.medium` falls
  through to `thumbnail` here; the builtin's `optString` would produce
  the literal `"null"`. Unreachable on live payloads.
- **Date parsing**: ISO-8601 `Instant` shapes plus Arabic/English
  `d MMM yyyy`; other `Instant.parse` exotica (10-digit years, bare
  local times) return no date where the builtin might. Sub-millisecond
  digits truncate exactly like `toEpochMilli`.
- **Genre sort order**: Rust `&str` byte order vs Kotlin UTF-16
  code-unit `sorted()` — identical for BMP text (all live genre names).

## Fixtures

`app/src/test/resources/scrapers/meshmanga-*.json` — captured live
2026-12-11 from appswat.com, trimmed to parser-used fields (see each
file's `_fixture` key where present; the chapters list keeps the real
`next` URL and a second-page fixture exercises the crawl).
