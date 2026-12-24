# azora WASM guest — build provenance

Rust `no_std` guest port of the `AzoraScraper` builtin
(`app/src/main/kotlin/com/exapps/mangaworld/core/data/remote/scraper/AzoraScraper.kt`)
under the frozen WASM guest ABI (`tmp/plan/wasm-contract-freeze.md` §1):
exports `memory` / `mw_alloc` / `mw_invoke`, imports only `mw.*`
(`mw_fetch`, `mw_parse`, `mw_select_text`, `mw_select_attr`,
`mw_select_html`, `mw_resolve_url`, `mw_log`).

The builtin is an Astro-island scraper. Island props extraction and the
`[type, value]` wire decode run guest-side on the raw fetched bytes
(`wire.rs`), exactly as the builtin does — never through the host DOM,
whose 64 KiB select-item cap would truncate a full chapter-list props
payload. Ordinary HTML (static detail fallback, chapter pages, series
listing, genres) stays host-side via `mw_parse`/`mw_select_*`.

## Build

```bash
cd dashboard/plugins/_incoming/azora/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/azora_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/azora_wasm_guest.wasm ../v1/source.wasm
# parity-test resource (CI step, by the orchestrator):
cp target/wasm32-unknown-unknown/release/azora_wasm_guest.wasm \
    ../../../../app/src/test/resources/wasm/azora/source.wasm
```

No other inputs: zero dependencies, `--locked` + `--offline` also works
once the toolchain target is installed. `target/` is gitignored.
The staging manifest `../v1/plugin.json` carries a placeholder
`wasmSha256` (64 zeros) and placeholder signature by design — the signer
injects the real pin at the CI signing step. Nothing here is signed yet.

## Module map

- `lib.rs` (190) — crate ABI: `mw_*` imports, bump arena (16 MiB),
  `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` (532) — manonga-proven JSON writer/reader + arena `StrList`
  (plus number-token/i64/f64 writers and `StrList::set` for sorting).
- `ctx.rs` (208) — ctx JSON (freeze §1.5) incl. browse status/type/sort.
- `host.rs` (101) — `mw_*` wrappers (+ headers variant, `mw_select_html`).
- `helpers.rs` (570) — `cleanText`, Java `URLEncoder` form encoding,
  `encodeForUrl`/`encodeForHeader`, absolute-URL and slug helpers,
  `MangaStatus/MangaType.from` ports, number parsing, Java hash.
- `frag.rs` (295) — entity decoding, tag stripping, quote-aware tag/attr
  scanning over host-returned outerHTML fragments.
- `dates.rs` (178) — `Instant.parse` subset + Arabic `d MMM yyyy` to epoch ms.
- `wire.rs` (297) — Astro `[type, value]` decoder over JSON ranges and the
  `<astro-island>` props extractor (opts-matched, as the builtin).
- `items.rs` (87) — `MangaItem` result writer for the frozen validators.
- `chapters.rs` (107) — parallel chapter lists + stable descending sort.
- `entries.rs` (684) — home (REST API first, 3-island fallback), pages,
  search (REST API), browse/series listing, genres.

## Home via the catalogue API (v4 guest, 2026-12-19)

Live-probed against `api.azorafly.com/api/query` (browser UA, same shapes
as the search fixture): `orderBy=totalViews&orderDirection=desc` is the
bundle-proven popular ordering (trending; featured mirrors it — no
curated-slider API exists) and `orderBy=latest&orderDirection=desc`
yields newest-chapter-first ordering for the latest shelf (the server's
fallback for unrecognised `orderBy` values, verified across several
garbage values; recognised values are `totalViews`/`updatedAt`/
`createdAt`/`postTitle`). `featuredImage` values are always
`storage.azorafly.com` — `i0.wp.com` appears only in SSR `<link>` preloads,
never in API covers, so no host was added. When an API shelf returns no
usable post the guest falls back to the island parse for that shelf;
when both sources are empty it emits the empty home DTO.
- `detail.rs` (710) — detail: island path, then static-HTML path (DOM
  fields + RSC flight chapter pairs + `totalChapterCount`), including the
  builtin's `dlVal` dd-sibling quirk ported faithfully.
- `Cargo.toml` — cdylib, `panic = "abort"`, LTO, strip (manonga shape).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`.

Fixtures: live captures dated 2026-12-11 in
`app/src/test/resources/scrapers/azora_{home,detail,chapter,series}_live_2026-12-11.html`
and `azora_search_api_live_2026-12-11.json`, plus synthetic island
fixtures (`azora_home_island_synthetic.html`,
`azora_detail_island_synthetic.html`) because the live site migrated from
Astro to Next.js (the 2026-12-11 home/detail captures contain zero
`<astro-island>` tags — the builtin's island home therefore returns empty
live, and so does this guest; the static detail path is live-verified).

## Deliberately not ported / known divergences

- **getPopularManga**: no WASM entry exists; `WasmScraper` projects
  home.featured (frozen-ABI shape). The builtin's API/series fallback for
  popular is not reproduced.
- **Home `isNew`**: the builtin computes a 24h freshness flag from the
  wall clock; the guest has no clock, so it stays `false` (validator
  default).
- **Chapter `isPaid`** (island locked/price): the frozen result schema has
  no such field (`ScriptResultMapping.mapChapter` drops it); paid state is
  unexpressible through WASM today.
- **Page `Cookie` header**: denied by the frozen page-header rules and
  never guest-settable; images rely on the host fetcher's cookie handling.
- **Reader-index gaps**: the validator renumbers pages by array position;
  `data-reader-index` ordering is preserved, gaps are not.
- **Static detail chapter titles**: the builtin prefers an inner
  `div[title]` attribute; host selects cannot scope into the anchor, so
  the guest uses the anchor text (identical on the live markup, which has
  no `div[title]`).
- **Series-card status**: read from the card-parent-scoped
  `p.font-normal` list in document order (§README in entries.rs) —
  alignment assumes one status slot per kept card.
- **Series title fallback**: blank title attribute falls back to the slug
  (the builtin reads the next sibling's text, unreachable host-side).
- **API host**: hardcoded `api.azorafly.com` (the manifest pins hosts;
  the former Remote-Config `source_azora_api_host` override was
  removed in the 10.0.0 cutover and has no WASM ctx field).
- **decodeStr on composite values** returns `""` (Kotlin renders a Map);
  no builtin call site reads a composite this way.
- **Live RSC home payload** is intentionally not parsed (home reads the
  catalogue API instead; see above).
