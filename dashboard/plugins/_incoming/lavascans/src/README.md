# Generic MangaReader WASM guest — build provenance & port notes

Rust `no_std` guest ported entry-for-entry from `MangaReaderBaseScraper`
(`app/src/main/kotlin/com/exapps/mangaworld/core/data/remote/scraper/
MangaReaderBaseScraper.kt`) under the frozen WASM guest ABI
(`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` / `mw_alloc` /
`mw_invoke`, imports only `mw.*` (`mw_fetch`, `mw_parse`, `mw_select_text`,
`mw_select_attr`, `mw_select_html`, `mw_resolve_url`, `mw_log`). The host
does all HTML parsing; the guest orchestrates strings/arrays and
hand-writes JSON. Dependency-free (zero crates), GET fetches only.

**Identical source serves three ids** — `hijala`, `lavascans`,
`stellarsaber` — at
`dashboard/plugins/_incoming/<id>/src/` (only `Cargo.toml` package/lib
names and the `Cargo.lock` package name differ). All per-id behaviour
arrives through the ctx `config` object (Phase 8 additive plumbing,
PluginConfigKeys literals):

| id | listPath | chapterOwnershipPrefix | stellarFlavourReader | requiresVerification (manifest) |
|---|---|---|---|---|
| hijala | `/manga/` | `"slug"` (presence enables rule) | absent | true |
| lavascans | `/browse-manga/` | absent | absent | true (published v4) |
| stellarsaber | absent → `/manga/` | absent | `"true"` | true |

`listPath` is validated guest-side exactly as
`DescriptorScraper.listPath()` (strict `/.../`, ≤64 chars, no whitespace,
else `/manga/`). Ownership enables on non-blank presence
(`chapterOwnershipEnabled()`); flavour enables on exact `"true"`
(`stellarFlavourReaderEnabled()`). **No remoteSelector key is consumed**:
`MangaReaderBaseScraper` never calls `remoteSelector` (only the Madara
base and OlympusScraper do — grep-verified), so the DescriptorScraper
MangaReader branch's override is inert for these ids.

Layout (split for the 900-line new-file gate; every `.rs` under it):

- `lib.rs` — crate ABI: `mw_*` imports, bump arena, `mw_invoke` dispatch.
- `json.rs` — JSON writer/reader + arena string lists (areascans base;
  `parse_string_array` allocates lists at exact element count — the
  fixed 1,000-item header per select exhausts the arena under
  fragment-heavy extraction).
- `host.rs` — `mw_*` wrappers: mandatory `fetch_get*` trap typed, `try_*`
  probes degrade (areascans verbatim).
- `ctx.rs` — ctx parsing (areascans base) + Phase 8 `config` object +
  validated `list_path()` / `ownership_enabled()` / `stellar_flavour()` +
  `source_prefix()` (see §Source prefix).
- `helpers.rs` — Kotlin helper ports (areascans verbatim, plus
  `percent_decode_nonascii` — see Divergences):
  `cleanText`, `preferredImageUrl`, `slugFromHref`, `firstChapterNumber`,
  `parseFullNum`, `float_id_str`, `fix_cover`, `encodeForUrl`,
  `encodeForHeader`, `absolute_url_base`, `MangaStatus/Type.from`.
- `mr.rs` — MangaReader-specific: inline `slug_latest` rule,
  `lastSegmentNumber` (detail ordering), `hijala_owns_chapter`,
  `fix_page_url`, `srcset_first`, Arabic-date parser
  (`ScraperText.parseArabicDate` incl. days-from-civil epoch ms).
- `grid.rs` — card parsing (Patterns 1–3, latest, sidebar popular) with
  fragment-scoped extraction + writers.
- `parallel.rs` — doc-wide parallel-list fallbacks for oversized pages.
- `home.rs` — home assembly (latest + popular over one shared fragment
  set, Patterns 1→2→3 popular fallback).
- `detail.rs` — detail entry (probes, sequential cover/title, status,
  genres, type, chapter ladder + ownership + stable sort).
- `entries.rs` — home, browse, search (+ listPath fallback), genres.
- `pages.rs` — pages entry (flavour slots, standard reader, ts_reader).
- `Cargo.toml` — `cdylib`, release `panic = "abort"`, `opt-level = 2`,
  LTO, `codegen-units = 1`, `strip`, `incremental = false`.
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`
  (byte-identical to areascans/manonga). `Cargo.lock` committed.

## Build (CI — never on the dev machine)

```bash
cd dashboard/plugins/_incoming/<id>/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/<id>_wasm_guest.wasm
```

The `wasm-guest-build` workflow builds all guests and stages binaries as
an artifact; placing them at `app/src/test/resources/wasm/<id>/source.wasm`
(parity tests) and `dashboard/plugins/_incoming/<id>/v<next>/source.wasm`
(signer input) plus signing is the orchestrator's reviewed step. No
compilation was run for this port (CI-only rule).

## Entries ported (all six)

- **home (0)** — `{baseUrl}` fetch (probing: refusal → empty home);
  popular = sidebar cards when the sidebar selector yields any, else
  Pattern-1 cards (both take 10); featured = popular.take(8),
  trending = popular, latest = latest-chapter rows take(30) — base
  shapes exactly. One shared fragment set serves latest + cards +
  sidebar (deduplicated by outerHTML) under the document budget.
- **detail (1)** — probes `{base}/manga/<slug>/` then `{base}/<slug>/`
  (each a degrading try-fetch; shape = h1 union AND content union, the
  base predicate), final mandatory `{base}/manga/<slug>/` fetch traps
  typed. Cover: the base's 13 selectors in priority order, per-selector
  `data-src` → absolutised `src` (skipping `data:`/readerarea.svg) →
  srcset, then og:image → twitter:image. Title: sequential h1 priority,
  og:title fallback, then slug. Status/genres/type per base (below).
  Chapters: `data-num` → `data-ch` → chip text → URL tail; ownership
  filter (config-present) with empty-fallback; distinct-by-URL; stable
  descending sort; `date` epoch + `dateText` ported.
- **pages (2)** — mandatory fetch of the chapter URL (Referer
  `{base}/`), traps typed. Flavour branch first when enabled (below);
  standard reader union (`data-src` preferred, placeholders/logo/
  avatar/loading skipped, extension filter incl. blogger host);
  ts_reader.run() fallback. Headers emitted per page:
  `{"Referer": <chapterUrl>}` (encodeForHeader mirror).
- **search (3)** — primary `/?s=` (or `/page/<n>/?s=`), then the base's
  listPath fallback shape on throw **or** empty; both-fail traps (the
  primary import error is recorded host-side and maps typed, keeping CF
  solver routing); primary-succeeded-empty + fallback-empty returns [].
- **browse (4)** — `{base}{listPath}?order=…&page=…[&genre[]=…]`,
  order map POPULARITY→popular, RATING→rating, OLDEST→title,
  LATEST→update (probing). `getMangaByGenre` reaches this entry via the
  WasmScraper adapter (SortBy.LATEST) — see Divergences.
- **genres (5)** — `{base}{listPath}` label scan (probing/optional).

## hijalaOwnsChapter port (evidence)

`mr::hijala_owns_chapter` is a line-for-line port of
`MangaReaderSourceScrapers.kt:28-31`: trim trailing `/`, take the final
segment, accept iff `segment == slug || segment.startsWith(slug + "-")`.
No query stripping (the Kotlin has none). The Kotlin rule is pinned by
`HijalaOwnershipTest` (`StellarDecryptTest.kt:132-151`: lookism-625,
lookism, wind-breaker-556-5 accepted; kokuma-musou-8 rejected for
lookism; top-1-fighting-tutoring-01-2 rejected for
reveries-of-the-moonlight) and by
`DescriptorParityTest.hijalaV4OwnershipFiltersForeignChapterRows`
(foreign row filtered under the v4 manifest, accepted under v3). The
guest parity test re-pins the same synthetic detail document
guest-vs-descriptor. Guest-side the rule enables only when the ctx
config carries a non-blank `chapterOwnershipPrefix` — mirroring
`DescriptorScraper.chapterOwnershipEnabled()`; the empty-fallback
(kept-empty → all rows) is replicated in detail.rs.

## §Flavour key trigger (stellarsaber) — REQUIRED app-side follow-up

Base behaviour (`MangaReaderBaseScraper.flavourChapterPages`,
`fetchCdnKey`): on a flavour chapter page the app parses
`chapterId`/`cdnNonce`/ajax nonce from the inline scripts, POSTs
multipart `action=flavor_cdn_get_key` to
`{base}/wp-admin/admin-ajax.php` **with the solver cookies attached**
(`getCookiesForDomain` — without them CF-gated flavour sources 403 the
key POST and `.bin` pages stay undecryptable), decodes the base64
16-byte key, and stores it in `StellarKeyStore` under the chapter URL
before returning the `.bin` slots. Failures are swallowed
(suspendRunCatching): slots still return, images simply cannot decrypt
(reader error state) — the fail-open surface. Decryption itself is the
Coil `StellarDecryptInterceptor` reading the store by image Referer.

**This guest emits `.bin` URLs unchanged and fetches no key** (no crypto
and no key material in Rust, per brief). Until the app-side hook below
lands, a WASM stellarsaber serves slot URLs whose images will not
decrypt — exactly the descriptor route's unwired-store posture
(`DescriptorScraper.kt:55-60`). **Do not promote the stellarsaber WASM
manifest before the hook.**

Precise hook design (orchestrator follow-up; no product code changed in
this slice):

1. Extract `fetchCdnKey` (MangaReaderBaseScraper.kt:386-422) and the
   nonce regexes (:350-359) into a shared app-side helper in the same
   package, e.g. `StellarFlavourKeyFetcher.fetchKeyIntoStore(client,
   baseUrl, settingsRepo, store, chapterUrl, doc)` — behaviour-identical
   (multipart POST, solver-cookie attach via `resolveCookieForUrl`,
   `StellarCrypto.KEY_BYTES` check, caller swallows failures).
   `DescriptorScraper` keeps calling it through the base class.
2. Wire the store + a client into the WASM route at the existing
   seams: `PluginRunnerFactory.createWasm`
   (PluginRunnerFactory.kt:69-77) already holds `stellarKeyStore`
   (:49) and `client`/`settingsRepo`; pass the store (and a
   host-gated client built as in `DescriptorScraper.kt:73-79`) through
   `WasmPluginLoader.load` (WasmPluginLoader.kt:36, construction at
   :54-59) into new nullable-with-default `WasmScraper` constructor
   params (test constructions keep compiling, mirroring
   `PluginRunnerFactory`'s own nullable params).
3. Trigger in `WasmScraper.getChapterPages` (WasmScraper.kt:73-77):
   when `manifest.config["stellarFlavourReader"] == "true"` (the
   `DescriptorScraper.stellarFlavourReaderEnabled()` predicate,
   DescriptorScraper.kt:207-208), fetch the chapter document app-side,
   run the extracted key fetch into the store (failure-swallowed,
   cancellation-propagating), then invoke entry 2 as today. Storing
   before the pages Result returns guarantees Coil sees the key.
   The double chapter fetch (guest bridge fetch + app-side fetch) is
   stellarsaber-only and accepted; the app-side fetch reuses the
   bridge-validated host allow-list via the gated client.

## areascans-template reuse decisions

Reused verbatim: `json.rs` (except the exact-count allocation above),
`host.rs` (mandatory-trap + try-probe
wrappers), `helpers.rs` (all generic Kotlin helper ports incl.
`fix_cover`'s same-host http upgrade / foreign-http blank, which is the
established Issue-4 cover disposition), `ctx.rs` numerics, `lib.rs`
arena/ABI, `ts_reader_images` scan (pages.rs), fragment-per-card grid
approach (`parse_doc` per card outerHTML, budget-gated), stable-sort
selection (detail), `write_pages` Referer shape.
Adapted: `ctx.rs` (+config), card builders (MangaReader Patterns 1–3 +
latest + sidebar superset extraction — areascans' `div.manga-card`
shape does not transfer), detail (MangaReader selectors + chapter
ladder + ownership; areascans' `.info-row` logic does not transfers),
home (three base parses over one shared fragment set — areascans home
is a single card list), search (base primary/listPath shapes, not
areascans' WP-search + AJAX fallback; note the live lavascans site also
has a `ts_ac_do_search` AJAX contract per audit §15, but the BASE
scraper does not use it, so parity ports the base).
Not taken: areascans `ajax.rs` (secure-chapter POST — no analogue here;
the only POST in the base is the app-side key fetch).

## §Source prefix

DTO ids are `<sourceId>_<slug>`; the frozen ctx carries no sourceId and
this source must be identical for three ids, so `ctx.source_prefix()`
derives the first base-URL host label (`hijala.com`→`hijala`,
`lavascans.com`→`lavascans`, `stellarsaber.pro`→`stellarsaber` — each
equals its manifest id). Follow-up for the ctx owner: add `sourceId` to
the ctx (or `config`) host-side; a future id whose host label differs
(e.g. lekmanga→mangaleknet.com) would mint wrong ids until then.

## Divergences (guest vs DescriptorScraper/MangaReaderBaseScraper)

Hijala upstream (2026-12-14): the whole hijala.com domain now 302s to a
Discord invite from independent egresses (nothing to scrape; guest
probing fetches follow the redirect, the host gate refuses the Discord
hop, and every entry degrades empty/traps typed exactly as a dead
listing would — no guest change applies until the site returns).
Browse forms (2026-12-14 live audit): page ≥ 2 first tries the
lavascans load-more AJAX (`POST /wp-admin/admin-ajax.php`,
`action=ts_homepage_load_more` with page/genre/orderby form keys — the
only live lavascans pagination; a successful batch needs no duplicate
check), then URL candidates are tried in order —
listPath query form, listPath `page/<n>/` path form, root forms
(`/`, `/page/<n>/`) — with duplicate-page detection (a page whose first
card equals the family's page-1 first card means pagination is ignored
live: lavascans `?page=2` renders page 1, so page > 1 returns empty
instead of fabricating duplicates; hijala's listPath is a Discord
redirector, so its browse serves from root `/page/<n>/`). Genres falls
back from listPath to root similarly. FlavoUr (stellarsaber) surfaces
use additive selectors absent on the other themes: `.detail-poster img`
cover, `.detail-info__title`, `#detail-desc`, `.volume-group
a.chapter-item` rows with `chapter-item__number/__title/__date` spans,
`a.card` home/archive cards (Pattern 4), `.detail-genres a`.
Locked chapters (lavascans coin rows `.ch-item.locked` +
`data-coin="yes"`): detail emits `"isPaid":true` per locked chapter and
pages emits a `{"locked":true}` sentinel when `.lock-container` is
present with no reader images (the `.lava-unlock-modal` ships on free
pages too and is never used as a signal). Host mapping follow-ups —
`ScriptResultMapping.mapChapter` reading `isPaid`, and `mapPages`
translating the sentinel to `ChapterLockedException` — are specified in
the iteration report; until they land, locked pages fail typed instead
of returning silent empty pages, and `isPaid` is ignored host-side.
Metadata additions beyond the deleted base: author/artist (label rows,
inner-text value), rating (`[itemprop=ratingValue]` / flavour score),
alternative titles (`.alternative`, `.detail-info__alt-title`).

Host absolutisation percent-encodes non-ASCII URL bytes
(`URI.toASCIIString()`) where the base's Jsoup `abs:` keeps raw UTF-8
(e.g. Korean/Arabic cover/page filenames): `fix_cover`/`fix_page_url`
percent-decode valid all-non-ASCII `%XX` runs back to raw characters to
restore DTO parity (ASCII triples such as `%20` stay encoded).
Host-validator-forced (ScriptResultMapping): blank cover URLs pass;
foreign-http covers are blanked via `fix_cover` (base keeps them in the
DTO; Coil cannot load cleartext, and the validator would fail the whole
entry on a non-https cover). Declared-but-non-base http hosts are NOT
upgraded guest-side (ctx carries no allow-list) — hijala reader images
are http:// on hijala.com itself (base-host upgrade applies ✓, audit
§1); blogger/CDN hosts serve https on the fixtures/audits.
Page chapter *indices*: the host reindexes pages by list position, so
blank-slot gaps (flavour) or filtered ts_reader entries renumber vs the
base's preserved indices (areascans precedent).
`getMangaByGenre`: the WasmScraper adapter routes it through browse
(SortBy.LATEST, order param present); the base Kotlin builds
`?genre[]=…&page=…` with no order — live queries accept both shapes;
DTO parity is asserted on browseManga proper.
Chapter rows (detail, >budget pages): chap/date subsequence lists are
consumed per candidate row (uniform-list assumption); anchorless or
multi-anchor rows can shift later rows' chip/date/title assignment.
Fragment mode (≤98 docs) is exact; hijala's 181-row fixture exercises
the parallel path and aligns (one anchor/chip/date per row).
Status sibling: `nextElementSibling` is approximated by index into the
adjacent-sibling list (uniform assumption); the base quirk (sibling
text wins over the row's own value) is preserved.
Home popular: WasmScraper.getPopularManga = home featured (adapter
design); the descriptor's separate `?order=popular` fetch is asserted
only structurally in the parity test.
Detail cover: a selector whose image resolves only to a foreign-http
URL is skipped guest-side (base would emit the http cover) — see above.
ts_reader scan: first `"images"` array after `ts_reader.run(` vs the
base's strict `sources[0]` JSON parse (areascans precedent).
Referer policy: the guest always emits the chapter Referer (Descriptor
default policy `chapter`; none of the three manifests sets
`imageRefererPolicy`). If a future manifest sets site/none, the WASM
route ignores it guest-side (policy is not in the consumed config keys
for this guest). Cookies on page headers stay host-managed (guest
headers cannot carry Cookie — bridge/validator denied set).
Search both-fail: guest traps via the recorded primary import error
(exception class from the freeze §1.4 mapping) vs the base's original
exception instance — both are typed failures; CF challenge surfacing
for entry 3 is host-side (WasmContract.CF_SURFACE_ENTRIES).
