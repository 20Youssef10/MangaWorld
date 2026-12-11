# mangasid WASM guest — build provenance

Rust `no_std` guest port of the `MangaSidScraper` builtin
(`app/src/main/kotlin/com/exapps/mangaworld/core/data/remote/scraper/MangaSidScraper.kt`)
under the frozen WASM guest ABI (`tmp/plan/wasm-contract-freeze.md` §1):
exports `memory` / `mw_alloc` / `mw_invoke`, imports only `mw.*`
(`mw_fetch`, `mw_parse`, `mw_select_text`, `mw_select_attr`,
`mw_select_html`, `mw_resolve_url`, `mw_log`).

The builtin is an Astro-island scraper: the detail page embeds the whole
manga (all chapters) in one `<astro-island>` (MangaChaptersLoader). That
extraction and the `[type, value]` wire decode run guest-side on the raw
fetched bytes (`wire.rs`), exactly as the builtin does via the document's
outerHtml — never through host selects, whose 64 KiB item cap would
truncate the live ~99 KB props payload (measured 2026-12-11). Ordinary
HTML (list cards, meta rows, chapter pages, genres) stays host-side via
`mw_parse`/`mw_select_*`; per-card and per-row fields are read from the
host-returned outerHTML fragments of each element (`cards.rs`), because
the select surface has no per-element scoping.

## Build

```bash
cd dashboard/plugins/_incoming/mangasid/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/mangasid_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/mangasid_wasm_guest.wasm ../v1/source.wasm
# parity-test resource (CI step, by the orchestrator):
cp target/wasm32-unknown-unknown/release/mangasid_wasm_guest.wasm \
    ../../../../app/src/test/resources/wasm/mangasid/source.wasm
```

No other inputs: zero dependencies, `--locked` + `--offline` also works
once the toolchain target is installed. `target/` is gitignored.
The staging manifest `../v1/plugin.json` carries a placeholder
`wasmSha256` (64 zeros) and placeholder signature by design — the signer
injects the real pin at the CI signing step. Nothing here is signed yet.

## Module map

- `lib.rs` (191) — crate ABI: `mw_*` imports, bump arena (16 MiB),
  `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` (532) — manonga-proven JSON writer/reader + arena `StrList`
  (plus number-token/i64/f64 writers and `StrList::set` for sorting).
- `ctx.rs` (208) — ctx JSON (freeze §1.5) incl. browse status/type/sort.
- `host.rs` (101) — `mw_*` wrappers (+ headers variant, `mw_select_html`).
- `helpers.rs` (570) — `cleanText`, Java `URLEncoder` form encoding,
  `encodeForUrl`, absolute-URL/slug helpers, `MangaStatus/MangaType.from`
  ports, number parsing, Java `String.hashCode` (visible-chapter ids).
- `frag.rs` (295) — entity decoding, tag stripping, quote-aware tag/attr
  scanning over host-returned outerHTML fragments.
- `dates.rs` (178) — `Instant.parse` subset + Arabic `d MMM yyyy` to epoch ms.
- `wire.rs` (297) — Astro `[type, value]` decoder over JSON ranges and the
  `<astro-island>` props extractor (component-url matched, as the builtin).
- `items.rs` (87) — `MangaItem` result writer for the frozen validators.
- `chapters.rs` (107) — parallel chapter lists + stable descending sort.
- `cards.rs` (381) — `.manga-card` fragment parser (title link, cover,
  status, star rating, genre chips, latest-chapter link).
- `entries.rs` (241) — home (featured/latest/trending from cards),
  search, browse (site sort params), pages (data-url contract), genres.
- `detail.rs` (511) — detail: island manga (title/cover/description/
  alt-titles/tags/chapters/similar), meta-row fallbacks, visible-chapter
  fallback with Java-hash ids, `meta[name='manga:chapters']` total.
- `Cargo.toml` — cdylib, `panic = "abort"`, LTO, strip (manonga shape).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`.

Fixtures: live captures dated 2026-12-11 in
`app/src/test/resources/scrapers/mangasid_{list,browse,detail,chapter,search,genres}_live_2026-12-11.html`
(detail slug `murim-login`, chapter `/reader/murim-login/257`).

## Deliberately not ported / known divergences

- **getPopularManga**: no WASM entry exists; `WasmScraper` projects
  home.featured (8 cards) where the builtin returns the full first page.
- **Chapter `isPaid`** (island price): the frozen result schema has no
  such field; paid state is unexpressible through WASM today (the live
  fixture's chapters are all price 0).
- **Relative page `data-src`**: the bridge absolutises URL attributes
  against the reader URL, where the builtin's fallback prefixes relative
  paths with `api.mangasid.com`. The live `data-url` contract (absolute
  `img.` URLs) is unaffected. **`api.mangasid.com` is hardcoded** for the
  relative branch (Remote-Config api-host overrides have no WASM field).
- **Card text extraction** approximates Jsoup `.text()` over fragments
  (tag stripping + entity decoding); rating reads the first span after
  the `fa-star` icon (the builtin's parent-span rule — identical on the
  live card shape).
- **Description fallback candidates** use CSS sibling/`:has` selectors in
  place of the builtin's next-sibling/parent walks (header text match
  `h3:contains(نبذة عن العمل)`); the meta-description candidate is last,
  as in the builtin. Only reached when the island description is blank.
- **Type filter in browse** is a no-op, exactly as the builtin (its items
  never set a type, so everything passes as UNKNOWN).
- **decodeStr on composite values** returns `""` (Kotlin renders a Map);
  no builtin call site reads a composite this way.
- **Genre sort** is UTF-8 byte order vs Kotlin UTF-16 order — identical
  for BMP text (all Arabic genre names).
