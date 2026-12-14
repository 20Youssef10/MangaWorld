// List-like entries: home, search, browse, pages, genres — ported from
// ProComicScraper.kt entry-for-entry, including the API-first /
// SSR-HTML-fallback structure and which failures fall back vs propagate:
//   - Home: API rows when present; generic API exceptions, a null body
//     and an empty-but-valid body all fall back to HTML; Turnstile traps.
//   - Search/browse fall back to HTML when the API yields no items.
//   - Genres propagates API exceptions but falls back on null/no-genres.
// Home mirrors search/browse on an empty-but-valid API body (zero valid
// rows) and on a null body: both fall through to the DOM grid tier
// instead of returning an empty home while the DOM tier has data
// (2026-12-12 live-audit fix; deliberate divergence from the builtin
// home, which returns empty there — see README.md).
// `getPopularManga`/`getMangaByGenre` have no guest entry of their own:
// the shared `WasmScraper` adapter projects home `featured` for popular
// and routes by-genre through browse (documented in README.md).

use crate::api::{
    api_get, api_item_count, collect_grid, continuation_needed, deferred_params,
    fetch_continuation_images, fetch_html_doc, html_headers, scan_avif_urls, write_api_results,
    write_grid_items, ApiOut,
};
use crate::ctx::Ctx;
use crate::helpers::{
    clean_text, decimal_i64, find_index_str, form_encode, is_interstitial_html, unescape_entities,
};
use crate::host::fetch_opt_h;
use crate::host::{parse_doc, select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, obj_get, obj_i64, obj_str, val_str, Kind};
use crate::{arena_concat, arena_copy, str_of, trap};

fn page_text(ctx: &Ctx) -> &'static str {
    let (neg, int_part, frac_part) = ctx.page_value();
    let mut pw = Writer::new(32);
    pw.number_parts(neg, int_part, frac_part);
    str_of(unsafe { core::slice::from_raw_parts(pw.ptr, pw.len) })
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[
        base,
        "/api/public/series/search?status=approved&limit=20&page=1&sort=latest",
    ]);
    let mut w = Writer::new(32 * 1024);
    w.s("{\"featured\":[");
    let mut first = true;
    let mut first_trending = true;
    let mut done = false;
    if let ApiOut::Body(b) = api_get(url, base, true) {
        // Only a Body with valid rows completes the entry (the search/
        // browse gate): an empty-but-valid API body must not mask the
        // DOM tier when it has data. Deliberate divergence from the
        // builtin home (parseApiResults(null|empty) -> empty home, no
        // fallback) — 2026-12-12 live-audit fix, pinned by
        // ProComicWasmTest.homeEmptyApiBodyFallsBackToHtmlGrid.
        if api_item_count(b) > 0 {
            let mut seen = StrList::new(256);
            write_api_results(&mut w, b, base, &mut seen, &mut first, 8);
            w.s("],\"latest\":[],\"trending\":[");
            let mut seen2 = StrList::new(256);
            write_api_results(&mut w, b, base, &mut seen2, &mut first_trending, usize::MAX);
            done = true;
        }
    }
    if !done {
        // ApiOut::Fail (generic API exception — the builtin's HTML
        // fallback), ApiOut::Null (non-`{` body) and empty Body all land
        // here. fetch_html_doc traps on a Turnstile interstitial,
        // matching the builtin's fetchDocument CF throw.
        let grid_url = arena_concat(&[base, "/series"]);
        let doc = fetch_html_doc(grid_url, base);
        let items = collect_grid(doc, base);
        write_grid_items(&mut w, &items, &mut first, 8);
        w.s("],\"latest\":[],\"trending\":[");
        write_grid_items(&mut w, &items, &mut first_trending, usize::MAX);
    }
    w.s("]}");
    w.packed()
}

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("");
    let encoded = form_encode(query);
    let url = arena_concat(&[
        base,
        "/api/public/series/search?status=approved&limit=18&page=",
        page_text(ctx),
        "&search=",
        encoded,
        "&sort=latest",
    ]);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut done = false;
    if let ApiOut::Body(b) = api_get(url, base, true) {
        if api_item_count(b) > 0 {
            let mut seen = StrList::new(256);
            let mut first = true;
            write_api_results(&mut w, b, base, &mut seen, &mut first, usize::MAX);
            done = true;
        }
    }
    if !done {
        let html_url = arena_concat(&[base, "/series?search=", encoded, "&page=", page_text(ctx)]);
        let doc = fetch_html_doc(html_url, base);
        let items = collect_grid(doc, base);
        let mut first = true;
        write_grid_items(&mut w, &items, &mut first, usize::MAX);
    }
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let sort = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "popular",
        "RATING" => "total_popularity",
        "OLDEST" => "oldest",
        _ => "latest",
    };
    let mut url = arena_concat(&[
        base,
        "/api/public/series/search?status=approved&limit=18&page=",
        page_text(ctx),
        "&sort=",
        sort,
    ]);
    if let Some(genre) = ctx.genre {
        if !genre.trim().is_empty() {
            url = arena_concat(&[url, "&search=", form_encode(genre)]);
        }
    }
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut done = false;
    if let ApiOut::Body(b) = api_get(url, base, true) {
        if api_item_count(b) > 0 {
            let mut seen = StrList::new(256);
            let mut first = true;
            write_api_results(&mut w, b, base, &mut seen, &mut first, usize::MAX);
            done = true;
        }
    }
    if !done {
        let html_url = arena_concat(&[base, "/series?page=", page_text(ctx)]);
        let doc = fetch_html_doc(html_url, base);
        let items = collect_grid(doc, base);
        let mut first = true;
        write_grid_items(&mut w, &items, &mut first, usize::MAX);
    }
    w.push(b']');
    w.packed()
}

fn write_pages_from_list(w: &mut Writer, urls: &StrList, referer: &str) {
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(referer);
        w.s("}}");
    }
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();

    // /series/{type}/{id}/{slug}/{chapterNumber|chapterId}
    let after_series = match chapter_url.find("/series/") {
        Some(p) => &chapter_url[p + "/series/".len()..],
        None => chapter_url,
    };
    let path = after_series.split('?').next().unwrap_or("");
    let trimmed = path.trim_end_matches('/');
    let mut parts = trimmed.split('/');
    let p_type = parts.next();
    let p_id = parts.next();
    let p_slug = parts.next();
    let p_chapter = parts.next();

    let mut cdn_images = StrList::new(1024);
    // Locale chapter route derived from the matched detail chapter,
    // used by the HTML fallback when the API-built URL refuses (below).
    let mut ar_route: Option<&'static str> = None;
    if let (Some(series_type), Some(series_id), Some(series_slug), Some(chapter_num)) =
        (p_type, p_id, p_slug, p_chapter)
    {
        // SAFETY of 'static: chapter_url is a ctx slice.
        let chapter_num: &'static str =
            unsafe { core::mem::transmute::<&str, &'static str>(chapter_num) };
        let detail_url = arena_concat(&[
            base,
            "/api/public/series/",
            series_type,
            "/",
            series_id,
            "/",
            series_slug,
        ]);
        // The builtin catches EVERY exception here (Cloudflare included)
        // and falls through to the HTML scrape — cf_trap=false.
        if let ApiOut::Body(b) = api_get(detail_url, base, false) {
            let cdn_path = crate::jsonx::obj_str_def(b, 0, "cdn_path", "cdn3");
            let chapters = obj_get(b, 0, "chapters");
            if chapters.kind == Kind::Arr {
                let n = arr_len(b, chapters.start);
                let chapter_is_long = chapter_num.parse::<i64>().is_ok();
                for i in 0..n {
                    let el = arr_elem(b, chapters.start, i);
                    if el.kind != Kind::Obj {
                        continue;
                    }
                    let num_match = obj_str(b, el.start, "chapter_number") == chapter_num;
                    let id_match = chapter_is_long
                        && decimal_i64(obj_i64(b, el.start, "id", -1)) == chapter_num;
                    if !(num_match || id_match) {
                        continue;
                    }
                    // /ar/chapter/<slug>-<number>-<id> (live route; the
                    // API-built /series/... URL 404s — see fallback below).
                    let ch_id = obj_i64(b, el.start, "id", -1);
                    if ch_id > 0 {
                        let num_raw = obj_str(b, el.start, "chapter_number");
                        let num_trim = num_raw.trim();
                        let num_part = num_trim.strip_suffix(".0").unwrap_or(num_trim);
                        ar_route = Some(arena_concat(&[
                            base,
                            "/ar/chapter/",
                            series_slug,
                            "-",
                            num_part,
                            "-",
                            decimal_i64(ch_id),
                        ]));
                    }
                    let metadata = obj_get(b, el.start, "metadata");
                    if metadata.kind == Kind::Obj {
                        let images = obj_get(b, metadata.start, "images");
                        if images.kind == Kind::Arr {
                            let m = arr_len(b, images.start);
                            for j in 0..m {
                                let img = arr_elem(b, images.start, j);
                                let s = val_str(b, img);
                                if !s.trim().is_empty() {
                                    let full =
                                        arena_concat(&["https://", cdn_path, ".procomic.pro", s]);
                                    cdn_images.push(arena_copy(full.as_bytes()));
                                }
                            }
                        }
                    }
                    break; // firstOrNull semantics
                }
            }
        }
    }

    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    if cdn_images.len() > 0 {
        write_pages_from_list(&mut w, &cdn_images, chapter_url);
        w.push(b']');
        return w.packed();
    }

    // Fallback: chapter page HTML (Turnstile-checked), avif regex scan,
    // then the img[alt^='page'] last resort. The API-built
    // /series/{type}/{id}/{slug}/{id} URL 404s live (2026-12-12 curl:
    // lands /ar/series/… 404; only /ar/chapter/<slug>-<num>-<id> serves),
    // so a REFUSED primary fetch (transport/HTTP, not interstitial)
    // retries the locale route derived above before trapping. An
    // interstitial at either URL still traps (builtin CF posture).
    let fetch_chapter_html = |url: &str| -> Option<&'static [u8]> {
        let b = fetch_opt_h(url, html_headers(base))?;
        if is_interstitial_html(b) {
            trap();
        }
        Some(b)
    };
    let mut effective_url = chapter_url;
    let mut body_opt = fetch_chapter_html(chapter_url);
    if body_opt.is_none() {
        if let Some(route) = ar_route {
            effective_url = route;
            body_opt = fetch_chapter_html(route);
        }
    }
    let body = match body_opt {
        Some(b) => b,
        None => trap(),
    };
    let html = unescape_entities(str_of(body));
    let mut urls = scan_avif_urls(html);
    if urls.len() > 0 {
        // Lazy continuation (addendum 2026-12-14): long chapters SSR
        // only the first chunk (publicImageCount=3 + deferredMedia
        // params); fetch the signed remainder and append its slice
        // images in returned order. FAIL-SOFT by contract: any
        // continuation refusal (403 Turnstile gate included) keeps the
        // SSR chunk exactly as-is — never traps the entry. Slice pieces
        // are flat-appended (the DTO list is flat image URLs; the
        // canvas/maps watermark layer is not expressible and unneeded
        // for image loading).
        if continuation_needed(html) {
            if let Some((token, np, split)) = deferred_params(html) {
                let cont_cid: Option<&'static str> = ar_route
                    .and_then(|route| route.rsplit('-').next())
                    .filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
                    .or_else(|| {
                        p_chapter.filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
                    });
                if let Some(cid) = cont_cid {
                    let extra =
                        fetch_continuation_images(base, cid, token, np, split, effective_url);
                    for i in 0..extra.len() {
                        let u = extra.get_str(i);
                        if find_index_str(&urls, u).is_none() {
                            urls.push(crate::arena_copy(u.as_bytes()));
                        }
                    }
                }
            }
        }
        write_pages_from_list(&mut w, &urls, chapter_url);
        w.push(b']');
        return w.packed();
    }
    let doc = parse_doc(body, Some(effective_url));
    let srcs = select_attr(doc, "img[alt^='page']", "src");
    let mut imgs = StrList::new(1024);
    for i in 0..srcs.len() {
        let s = srcs.get_str(i);
        if s.trim().is_empty() || s.starts_with("data:") {
            continue;
        }
        if !(s.contains(".jpg") || s.contains(".png") || s.contains(".webp") || s.contains(".avif"))
        {
            continue;
        }
        if find_index_str(&imgs, s).is_none() {
            imgs.push(arena_copy(s.as_bytes()));
        }
    }
    if imgs.len() == 0 && (html.contains("محتوى مميز") || html.contains("يجب تسجيل الدخول"))
    {
        // Premium-gated chapter (live: login-wall text, no page imgs —
        // novel/premium shape, audit §11): emit the locked sentinel
        // instead of trapping or returning an empty page list. The
        // host mapping translates `{"locked":true}` to the typed
        // ChapterLockedException. (The partially written `[` in `w`
        // above is discarded with this fresh writer.)
        let mut lw = Writer::new(32);
        lw.s("{\"locked\":true}");
        return lw.packed();
    }
    write_pages_from_list(&mut w, &imgs, chapter_url);
    w.push(b']');
    w.packed()
}

/// Extracts a genres array from a search body: top-level
/// `metadata.genres`, else the first data row's `metadata.genres`
/// (presence = array kind, even when empty — the builtin's null check).
fn extract_genres_array(body: &'static [u8]) -> Option<StrList> {
    fn strings(body: &'static [u8], arr_start: usize) -> StrList {
        let mut out = StrList::new(128);
        let n = arr_len(body, arr_start);
        for i in 0..n {
            let el = arr_elem(body, arr_start, i);
            let s = val_str(body, el);
            if !s.trim().is_empty() && find_index_str(&out, s).is_none() {
                out.push(arena_copy(s.as_bytes()));
            }
        }
        out
    }
    let metadata = obj_get(body, 0, "metadata");
    if metadata.kind == Kind::Obj {
        let g = obj_get(body, metadata.start, "genres");
        if g.kind == Kind::Arr {
            return Some(strings(body, g.start));
        }
    }
    let data = obj_get(body, 0, "data");
    if data.kind == Kind::Arr && arr_len(body, data.start) > 0 {
        let el = arr_elem(body, data.start, 0);
        if el.kind == Kind::Obj {
            let md = obj_get(body, el.start, "metadata");
            if md.kind == Kind::Obj {
                let g = obj_get(body, md.start, "genres");
                if g.kind == Kind::Arr {
                    return Some(strings(body, g.start));
                }
            }
        }
    }
    None
}

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[
        base,
        "/api/public/series/search?status=approved&limit=1&page=1&sort=latest",
    ]);
    let mut w = Writer::new(8 * 1024);
    w.push(b'[');
    match api_get(url, base, true) {
        ApiOut::Body(b) => {
            if let Some(list) = extract_genres_array(b) {
                for i in 0..list.len() {
                    if i > 0 {
                        w.push(b',');
                    }
                    w.quoted(list.get_str(i));
                }
                w.push(b']');
                return w.packed();
            }
            write_genre_labels(&mut w, base);
        }
        ApiOut::Null => write_genre_labels(&mut w, base),
        ApiOut::Fail => trap(), // builtin propagates the API exception
    }
    w.push(b']');
    w.packed()
}

fn write_genre_labels(w: &mut Writer, base: &str) {
    let url = arena_concat(&[base, "/series"]);
    let doc = fetch_html_doc(url, base);
    let texts = select_text(doc, "label, .text-sm span");
    let mut seen = StrList::new(256);
    let mut first = true;
    for i in 0..texts.len() {
        let t = clean_text(texts.get_str(i));
        let chars = t.chars().count();
        if !(2..=20).contains(&chars) {
            continue;
        }
        if find_index_str(&seen, t).is_some() {
            continue;
        }
        seen.push(arena_copy(t.as_bytes()));
        if !first {
            w.push(b',');
        }
        first = false;
        w.quoted(t);
    }
}
