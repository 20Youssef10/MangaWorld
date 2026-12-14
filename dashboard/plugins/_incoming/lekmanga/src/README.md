# Generic Madara WASM guest — build provenance & port notes

One dependency-free Rust `no_std` guest serving all seven Madara
descriptor ids (`asq3`, `lekmanga`, `lekmangaonline`, `likemanga`,
`linkmanga`, `mangaleko`, `mangalionz`) as `engine: wasm` manifests.
The source trees are byte-identical across ids except `Cargo.toml`
(crate/lib name) and `Cargo.lock` (package name); every per-id
deviation arrives through ctx `"config"` (the signed manifest's
`config` map, threaded additively by `WasmScraper` — omitted when
empty, ignored by older guests whose ctx parsers skip unknown keys).

Ported entry-for-entry from `MadaraBaseScraper.kt` (+ `BaseScraperImpl`
helpers and `ScraperText`) under the frozen WASM guest ABI
(`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` /
`mw_alloc` / `mw_invoke`, imports only `mw.*` (`mw_fetch` incl. the
freeze §1.7 POST, `mw_parse`, `mw_select_text`, `mw_select_attr`,
`mw_select_html`, `mw_resolve_url`, `mw_log`). The host does all HTML
parsing; the guest orchestrates strings/arrays and hand-writes JSON.
Scaffolding (`lib.rs` arena/ABI, `json.rs`, `host.rs`) is the manonga/
areascans shape verbatim; card/row parsing re-parses each element's
outerHTML as a fragment document (areascans grid precedent) because
host `mw_select_*` is document-wide with no scoped sub-select.

Layout (every `.rs` under 600 lines for the new-file size gate):

- `lib.rs` — crate ABI, bump arena, `mw_invoke` dispatch.
- `json.rs` / `host.rs` — JSON writer/reader + `mw_*` wrappers (verbatim
  areascans; probing `try_fetch_*` never trap, mandatory wrappers do).
- `ctx.rs` — ctx JSON (freeze §1.5) plus the additive `"config"` object.
- `cfg.rs` — DescriptorScraper config validators restated exactly.
- `helpers.rs` — Kotlin helper ports (`cleanText`, `ScraperText` number
  helpers, `preferredImageUrl`, `encodeForUrl`/`encodeForHeader`,
  `MangaStatus.from`/`MangaType.from` shapes).
- `text.rs` — declared-host upgrade, `extractViews`, Arabic dates,
  chapter-title prefix strip, alternative-title split.
- `grid.rs` — `parseMangaGrid`, `parseMadaraPopularManga`,
  `parseMadaraLatestChapters` (fragment-scoped; >80 cards → parallel).
- `chapters.rs` — `parseChapterLi` + the chapter ladder.
- `detail.rs` — probing detail resolution + metadata.
- `entries.rs` — home / search / browse / pages / genres.
- `ajax.rs` — numeric-action JSON-vs-raw-HTML payload shaping.
- `Cargo.toml` — `cdylib`, `panic = "abort"`, opt-level 2, LTO, strip
  (identical settings to the other guests; zero dependencies).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`
  (identical to the other guests; CI asserts this).

## Build (CI — never on the dev machine)

```bash
cd dashboard/plugins/_incoming/<id>/src
cargo build --release --locked --target wasm32-unknown-unknown
# -> target/wasm32-unknown-unknown/release/<id>_wasm_guest.wasm
```

No other inputs: no build script, no network at build time (zero
dependencies, committed `Cargo.lock`). The CI `wasm-guest-build`
workflow builds every guest and stages binaries as an artifact;
placing them at `app/src/test/resources/wasm/<id>/source.wasm` and
signing is a separate reviewed step. No compilation was run for this
port (source-only wave) — CI is the compiler.

## Entries ported (all six)

- **home (0)** — `{base}/` fetch (probing: empty home on refusal);
  `featured` = popular rail `.take(8)`, `latest` = latest-chapter cards
  `.take(30)` distinct by chapter URL, `trending` = popular distinct.
- **detail (1)** — probes `/manga/<slug>/`, `/comics/<slug/>`,
  `/manhwa/<slug>/`, `/<slug>/` in order (a full-URL slug probes itself
  first — divergence below); a probe wins only when it is not an
  explicit 404 body and passes the base's detail-page test (summary
  image, or entry-title h1 + chapter-list container; CF-interstitial
  titles rejected). No winner traps (mandatory). Sequential cover
  priority (`.summary_image img` → … → `img.img-responsive`) with
  `usableCoverUrl` semantics (preferred image, then srcset; `data:`/
  `dflazy`/`readerarea` rejected) and og:image/twitter:image only when
  no img yields; sequential title priority (`.post-title h1` →
  `h1.entry-title` → `h1`, blank/`Access Denied` skipped), then the
  badge-stripped `.post-title` container, then `og:title`, then slug.
  Metadata from `.post-content_item` rows (case-sensitive label
  `contains`, as the base); `Updating` author/artist placeholders
  suppressed; type from the base's literal ladder; views via the
  `extractViews` regex port. Chapters via the ladder below.
- **pages (2)** — mandatory chapter fetch (Referer = origin root);
  reader images in document order over the base's union selector:
  trimmed `data-src` (non-`data:`) first, else absolutised `src`
  (host-side) unless `data:`/`readerarea.svg`; spaces → `%20`; rows
  containing `logo`/`avatar`/`loading`/`placeholder` dropped; distinct.
  Page `Referer` header follows `imageRefererPolicy`
  (`chapter` = exact chapter URL, `site` = origin root, `none` = omit)
  — the same axis `DescriptorScraper` threads into `buildImageHeaders`.
- **search (3)** — primary `/?s=<enc>&post_type=wp-manga&paged=<page>`
  probed first (throw or empty both fall through); fallback
  `{listPath}?s=<enc>` / `{listPath}page/<n>/?s=<enc>`. Both failing
  traps (host-side CF/HTTP typing applies; see divergences on primary
  vs fallback error precedence).
- **browse (4)** — `browseManga` shape: `{listPath}` +
  (`page/<n>/` path when page > 1) + `?m_orderby=views|rating|alphabet|
  latest`; status/type params unused (base parity). With a genre set,
  the live archive shape supersedes the descriptor-era `&genre=`
  (ignored by every fork probed 2026-12-14): `GET
  /manga-genre/<slug>/` (+ `page/<n>/`, `?m_orderby=`) where slug =
  display name space-hyphenated and percent-encoded. Mangalionz has
  no working archive (all shapes redirect home): when neither the
  canonical/og path nor the title carries the archive signature, the
  guest returns empty rather than unfiltered home cards.
  Mandatory fetch (traps on refusal). `getMangaByGenre` and
  `getPopularManga` reach this guest through the WasmScraper adapter's
  structural mapping (browse-with-LATEST / home-featured) — see
  divergences.
- **genres (5)** — `{listPath}` probed; `ul.genre-scroll-list li a,
  .genres-content a, .madara-dropdown .genre-item a`, cleaned,
  non-blank, distinct. Refusal degrades to `[]` (optional entry).

## Chapter ladder (detail)

1. Inline rows via `chapterListSelector` (manifest override, ≤500
   chars, else the theme default
   `.listing-chapters_wrap li, .wp-manga-chapter, li.wp-manga-chapter`).
   Row parse = base `parseChapterLi`: first `a[href]`, number = first
   number in link text else last-segment float, date text from the
   base's date sub-selector, title = link text minus the
   `الفصل <num>` prefix pattern.
2. Unless `chapterListStrategy == "embedded"` (validated vocabulary;
   any other/absent value runs the full ladder exactly as the base):
   slugAjax `POST {detailUrl.trimEnd('/')}{chapterAjaxPath}` (empty
   form body; UA/Accept/Accept-Language/Referer/X-Requested-With/
   Content-Type as the base's OkHttp call). The payload replaces the
   inline list only when non-empty and at least as long (U-21 rule).
3. Only when still empty: numeric actions against
   `{base}/wp-admin/admin-ajax.php` — configured `chapterAction` first
   (validated), then `manga_get_chapters`, `wp_manga_get_chapters`,
   `wp-manga-get-chapters`, `manga-get-chapters`. `postId` from
   `input.rating-post-id` else the `postid-` body class. JSON
   `{success, data}` envelopes unwrap; raw HTML parses directly
   (mangalik family). First action yielding rows wins.

Final list: distinct by URL (first wins), stable descending by number.

## Config axes (ctx.config → guest), DescriptorScraper-identical

| Key | Validation (Kotlin → guest) | Default |
|---|---|---|
| `listPath` | `/…/`, ≤64, no whitespace | `/manga/` |
| `chapterListStrategy` | `embedded`/`slugAjax`/`numericAction` else absent (= full ladder); only `embedded` changes behaviour | full ladder |
| `chapterAjaxPath` | leading `/`, ≤64, no whitespace | `/ajax/chapters/` |
| `chapterAction` | non-blank, ≤64, no whitespace | absent (default order) |
| `imageRefererPolicy` | `chapter`/`site`/`none` else `chapter` | `chapter` |
| `chapterListSelector` | non-blank, ≤500 | theme default selector |
| `searchAction` | **read by nobody** (verified-dead axis; carried through ctx harmlessly) | — |

## Host-side dispositions (deliberately NOT in the guest)

- **Cloudflare solving / cookies**: host fetcher + bridge own them
  (per-hop validation, solver cookie jar). The bridge records the
  first CF challenge per call and the runner surfaces it typed on
  detail/pages/search (CF_SURFACE_ENTRIES) — including converting a
  probing guest's empty success on those entries. Home/browse empties
  stay empty successes by the entry-aware policy.
- **Host gate**: every fetch hop and every result URL is confined to
  the signed manifest's `effectiveHosts` host-side (bridge preset +
  validator). The guest never sees the allow-list.
- **DTO mapping**: `ScriptResultMapping` (shared validator) owns ids'
  `source`, string caps, https confinement, and array caps (500 items).

## Divergences from the Kotlin base (evidence-backed)

1. **Bare-slug ids.** ctx carries no `sourceId` (freeze §1.5 frozen
   shape; the additive contract here is `config` only), so guest-minted
   `MangaItem.id`, `LatestChapterItem.mangaId` and `MangaDetail.id`
   are bare slugs where the base emits `"<sourceId>_<slug>"`.
   Chapter ids (`"<slug>_<number>"`) and validator-derived
   `Chapter.mangaId` match exactly. The parity test normalises only
   this prefix.
2. **http→https upgrade reach.** The base upgrades http→https for any
   host in the signed allow-list; the guest knows only `baseUrl`, so
   it upgrades when the URL host equals the base host, is its subdomain,
   or is its parent. Declared sibling hosts under a different
   registrable domain (`tempsolo.mangalik.net` under a
   `mangaleknet.com` base, `tempmanhwa.starzmanga.org` under
   `lionzmanga.com`) are NOT upgraded: confined fields (covers,
   chapter/page URLs) blank/drop instead of poisoning the whole
   host-validated result (areascans/procomic `fix_cover` precedent);
   opaque card urls pass through untouched (base parity). All seven
   live sites served https images in the 2026-12-12 audit; http was
   observed only as padding/whitespace artefacts (trimmed here and
   host-side).
3. **Noscript parents.** Title usability rejects `Access Denied` text
   but cannot reject h1s inside `<noscript>` (no parent axis in
   `mw_select_*`); a non-"Access Denied" noscript h1 would be taken
   guest-side where the base skips it.
4. **Title container badge strip.** The fallback container title is
   rebuilt from non-badge direct children; badges nested deeper than
   a direct child survive guest-side (base removes the subtrees).
5. **Latest-chapter times.** The base reads each link's time from its
   `closest()` container; the guest takes the card's li-th time element
   (parallel within the card fragment). Single-chapter cards and
   per-chapter-item layouts agree; shared describers may differ.
6. **Blank-title guards.** Popular-rail and latest items with blank
   titles (base keeps `""`) are dropped guest-side, and latest titles
   fall back to the slug — the shared validator requires non-blank
   titles and would otherwise fail the whole home result.
7. **Search error precedence.** When both shapes fail, the guest traps
   after the fallback attempt, so the recorded import code is the
   fallback's (statically both are HTTP-class codes except CF, which
   the host records first-wins and surfaces typed). The base rethrows
   the primary failure object.
8. **Detail tapped-URL slugs.** A slug that is a full URL probes itself
   first and derives the effective slug from its last segment; the base
   would build garbage paths and fail. Plain slugs (every repository
   call site) are unaffected.
9. **Arabic-date strictness.** Out-of-range dates ("32 يناير") yield
   `date = null` guest-side; `SimpleDateFormat`'s lenient rollover in
   the base fallback would roll them into the next month. Valid dates
   parse identically (UTC-midnight epoch ms).
10. **Oversized lists.** Chapter parsing is document-budget aware
    (host quota 100 parsed documents per call, tracked across probes,
    meta rows and AJAX payloads): fragment-scoped rows first, then a
    tail parsed from each row's outerHTML string with a small tag
    scanner (first anchor + first date element per row, mirroring the
    fragment path row-for-row; no generated selectors — the earlier
    cross-product date union both misaligned dates by cursor and
    exceeded the bridge's 500-char selector cap). The scanner is a
    simplification of Jsoup on well-formed theme markup (entity
    decoding for the common named/numeric forms). Cards keep the
    fragment-then-parallel shape at 80, with subsumed card-selector
    alternatives dropped in the parallel prefixing to stay under the
    500-char selector cap. The validator's 500-item cap also
    truncates guest results the base would return whole
    (adapter-inherent, all guests).
12. **Non-ASCII URL encoding.** The host bridge absolutises URL
    attributes with `URI.resolve(...).toASCIIString()`, percent-encoding
    non-ASCII bytes (Arabic-Indic digits, curly quotes in cover file
    names) where Jsoup `abs:src` keeps them raw. Guest covers/pages
    therefore arrive percent-encoded; the guest cannot distinguish
    host-encoded sequences from source-literal ones, so it forwards
    them as-is (functionally equivalent — encoded URLs load). The
    parity test percent-decodes guest URL fields back for comparison
    (non-ASCII sequences only; ASCII escapes such as `%20` untouched).
13. **Genre archives (live-shape correction, 2026-12-14 addenda).**
    Forks serve `/manga-genre/<arabic-slug>/` archives (verified on
    mangaleknet ×2 ids, lekmangaonline, likemanga, linkmanga; asq3
    stock-Madara archive verified same-day: canonical
    `…/manga-genre/action/`, title `أكشن Archives - …`).
    Mangalionz probed no working shape (redirects home / `?genre=`
    ignored) — signature detection (canonical or og:url path contains
    `manga-genre`, or title carries the genre name) distinguishes a
    real archive from the redirect-home body; absent signature →
    empty success. A fork whose archive lacked both canonical and
    title markers would false-negative to empty (documented residual).
11. **Adapter-structural entries.** `WasmScraper.getPopularManga`
    reuses home `featured` (base fetches `?m_orderby=views`);
    `getMangaByGenre` reuses browse shape (base `?genre=&page=`).
    Both are WasmScraper adapter decisions shared by every guest, not
    guest logic; parity tests assert them structurally.

## Mangalionz note (egress redirect — known upstream issue)

`lionzmanga.com` intermittently redirected/egress-blocked from some
networks during earlier fleet investigation (canonical/og point at the
undeclared `manga-lionz.org`, which parsers must not follow — the base
already ignores it and so does this guest). Per the Phase-8 brief the
guest does NOT special-case any redirect behaviour for mangalionz:
host-gate, upgrade, and probing rules are identical across ids, and
any egress anomaly stays an upstream/host concern, not guest logic.
