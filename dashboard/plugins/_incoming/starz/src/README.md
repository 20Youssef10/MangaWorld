# starz WASM guest — build provenance & port notes

Rust `no_std` guest ported entry-for-entry from the Kotlin builtin
`StarzScraper` (`app/src/main/kotlin/com/exapps/mangaworld/core/data/
remote/scraper/StarzScraper.kt`, a Madara-theme subclass overriding all
eight entry points; Wave 2 verdict B — not descriptor-convertible, see
`tmp/review/wave2-descriptor-conversions.md`) under the frozen WASM
guest ABI (`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` /
`mw_alloc` / `mw_invoke`, imports only `mw.*` (`mw_fetch`, `mw_parse`,
`mw_select_text`, `mw_select_attr`, `mw_select_html`, `mw_resolve_url`,
`mw_log`). The host does all HTML parsing; the guest orchestrates
strings/arrays and hand-writes JSON. `mw_fetch` POST (freeze §1.7) is
used for the detail chapter-list AJAX probes.

Layout (split for the CI 900-line new-file gate; this tree is the
canonical provenance; the binary under test is
`app/src/test/resources/wasm/starz/source.wasm`, produced by the CI
build below and copied there by the orchestrator):

- `lib.rs` (203) — crate ABI: `mw_*` import declarations, the bump arena
  and `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` (555) — JSON writer/reader helpers and arena string lists
  (mangasid-derived: growing lists, num tokens; plus `StrList::is_empty`).
- `ctx.rs` (203) — entry-call ctx JSON parsing (freeze §1.5) with
  status/type/sort fields and integer page accessors.
- `host.rs` (123) — `mw_*` import wrappers incl. headered/probing fetches.
- `helpers.rs` (692) — Kotlin helper ports: cleanText, ScraperText
  (firstChapterNumber, slugFromHref, lastSegmentNumber, extractViews),
  MangaStatus/MangaType.from, preferredImageUrl, encodeForUrl/ForHeader,
  URLEncoder form-encoding, Float-id spelling, Starz chapter-title
  regex port, alternative-titles splitter.
- `dates.rs` (177) — Instant.parse subset + Arabic-date parser
  (mangasid-derived, verbatim logic).
- `grid.rs` (235) — home cards + btn-link latest (scoped fragments) and
  `parseStarzGrid` (scoped fragments, no dedupe).
- `chapters.rs` (207) — detail chapter collection (distinct-by-URL
  push), date-token builder, related collection, admin-ajax JSON scan.
- `detail.rs` (622) — detail entry: path probe, meta rows, genres
  fallback chain, three-source chapter merge, related, views.
- `entries.rs` (285) — home (popular derivation), pages, search, browse,
  genres.
- `Cargo.toml` — `cdylib`, release profile `panic = "abort"`,
  `opt-level = 2`, LTO, `codegen-units = 1`, `strip = true`,
  `incremental = false` (no wasm-opt). `rust-toolchain.toml` pins
  `1.100.0` + `wasm32-unknown-unknown`; `Cargo.lock` committed (zero deps).

## Build (CI — never on the dev machine)

```bash
cd dashboard/plugins/_incoming/starz/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/starz_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/starz_wasm_guest.wasm ../v1/source.wasm
cp target/wasm32-unknown-unknown/release/starz_wasm_guest.wasm \
   ../../../../app/src/test/resources/wasm/starz/source.wasm
```

No other inputs: no build script, no network at build time. No
compilation was run for this port (source-only wave); the
orchestrator’s CI guest-build produces the binary (≤512 KiB gate
asserted by `StarzWasmTest` at load).

## Derivations matched (the Wave-2 B reasons)

- **Home:** `featured = popular.ifEmpty { mangaCards }.take(8)`,
  `trending = same.take(20)`, `latestChapters.take(30)` from per-card
  `a.btn-link` take(2) with href-tail/first-number chapter parsing,
  `isNew=false`, `timeAgo=""` — all preserved. Popular widget requires
  `.popular-img img`, title falls back to the link’s `title` attr.
- **Detail:** progressive path probe (`/manga/` → `/comics/` →
  `/manhwa/` → bare, looks-like-detail + not-404 acceptance, mandatory
  refetch of the first candidate when nothing qualifies — builtin
  semantics, with blank probe bodies treated as misses since host
  `mw_parse` refuses blank HTML); cover/title/description/status chains;
  meta-row author/artist/alternative-titles (split on `/ | ، ,`,
  distinct) with blank→null; genres primary anchors else the
  التصنيف/Genre/الفئات meta row, non-blank filter, **no** distinct
  (builtin has none here); type from body text in builtin order.
- **Chapter merge:** inline `.listing-chapters_wrap li` (dates via
  `.chapter-release-date` datetime attr → Instant.parse subset, else
  Arabic date) + select options (`data-redirect` else `value`) +
  AJAX primary (empty-form POST to `{detail}/ajax/chapters/`, used only
  when the fragment contains `wp-manga-chapter` and yields rows) else
  admin-ajax (`wp-manga-get-chapters` then `manga-get-chapters`,
  `manga=<postId>` from `input.rating-post-id` else body `postid-`
  class; `{success,data}` structural scan; per-action stop on rows) —
  concatenated in that order, `distinctBy url` (first wins), stable
  descending by number; `totalChapters = merged.size`. Chapter titles
  strip `الفصل <num>` prefixes via the builtin regex port.
- **Related:** section anchors, slug via last `/manga/` segment,
  title-if-blank→slug, cover from the closest container’s first img
  (cursor-aligned, see below), `distinctBy id`.
- **Grid (search/genre/popular/browse):** union containers, first union
  img + first union link required, slug required, title non-empty
  required (title element else link `title` attr), **no dedupe** —
  browse applies **no** status/type filtering (the Starz override
  ignores the base filters; guest mirrors exactly).
- **Pages:** reader selector union, data-src/data-lazy wins outright
  (data: placeholders dropped), else absolutised src, distinct,
  `Referer` page headers (percent-encoded for non-ASCII URLs).

## Fixtures (live, 2026-12-11)

`app/src/test/resources/scrapers/starz_*_live.html` (+ the primary-AJAX
fragment `starz_ajax_chapters_live.htmlfrag`) — full captures via the
starzmanga.com → starzmanga.org redirect: home, /manga/ list, detail
(`the-return-of-the-crazy-demon`, 224 inline chapters), chapter 224,
search. Covers come from `starz.starzmanga.org`, chapter pages from
`tempmanhwa.starzmanga.org`; the staging manifest keeps the descriptor
hosts verbatim (`starzmanga.com`, `starz.starzmanga.com`) and adds the
three fixture-proven live hosts — without them the bridge refuses the
redirect hop and the validator confines out covers/pages. The live
`/manga/` page carries no genre-list markup, so `genresParity` runs
non-empty over the pre-existing captured-style sample. Live POST probes
(primary `/ajax/chapters/` empty-form → 200 fragment with
`wp-manga-chapter`; admin-ajax `wp-manga-get-chapters` → 400 `0`,
i.e. the builtin’s action list falls through empty there too).

## Host-side dispositions & divergences

- **Android APIs: none in the builtin** (OkHttp + SettingsRepository
  only; no Context/WebView). Cloudflare detection/solver, Remote
  Config domain overrides, and cookie attachment stay host-side
  (descriptor `requiresVerification=true` carried into the manifest);
  Starz declares no remote selector overrides. Date access uses the
  guest-side Instant/Arabic ports (`dates.rs`) — no `java.time` on the
  guest path.
- **Popular (adapter shape):** `WasmScraper.getPopularManga` reuses the
  home entry’s featured (popular widget take(8)); the builtin fetches
  `?m_orderby=views` through the grid. Parity is asserted against the
  builtin’s home featured.
- **Alignment:** card/grid/meta-row extraction is card-scoped via
  fragment re-parses (builtin-faithful; fragments count against the
  per-call 100-document quota, capped at 99 with the parallel path as
  fallback for home/grid >99 cards — main-doc + fragments share the
  budget, so home’s popular widget uses parallel lists for
  link/title). Detail chapter lists use an anchor-stream: consecutive
  anchors repeating the chapter-start href are skipped (a li may
  carry extra anchors — the live first li has a duplicate-href second
  anchor, which a naive 1-anchor-per-li cursor would turn into a
  one-chapter shift losing the last chapter and every later date),
  and one date slot is consumed per chapter-start anchor. Covers are
  read RAW from fragment HTML (data-src/data-lazy/src as written,
  absolutised without encoding) because the host bridge’s
  `URI.toASCIIString()` percent-encodes non-ASCII path bytes where
  Jsoup `abs:src` stays raw (Arabic-digit cover filenames); page
  `Referer` headers still use `encode_for_header` (different
  contract). Arabic chapter dates parse strictly (`d MMM yyyy`
  full-string after month replacement), mirroring Kotlin — labels
  with the Arabic comma correctly yield null dates.
- **Chapter-title regex:** guest port removes `الفصل` + number runs
  left-to-right; a non-numeric `الفصل` mention stops the scan (the
  Kotlin regex would continue to a later match) — titles are
  single-chapter labels in practice.
- **Validator caps (host):** chapters emit ≤500 (shared validator
  truncation; guest merges all rows first); blank title elements
  mirror the builtin’s `""` (validator rejects the whole result, as
  with script guests — live titles are non-empty).
- **Staging manifest unsigned:** `wasmSha256` is the 64-zero placeholder
  and there is no `signature` — CI build + signing happen at promote
  time (orchestrator). `minAppVersion 9.9.0` is load-bearing (freeze
  §3.2: pre-WASM apps reject as SCHEMA_VIOLATION and keep serving the
  builtin). Descriptor `config` (CHAPTER_LIST_STRATEGY=EMBEDDED) does
  not carry over: WASM manifests require `config {}` by freeze §3.1 —
  the strategy is baked into this guest.
