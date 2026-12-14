// ProComic API + SSR-HTML layer, ported from ProComicScraper.kt:
// `apiGet` (with its Turnstile-message trap), `parseApiResults`,
// `parseMangaGridFromHtml` (host doc-level selects zipped by index — the
// manonga guest's pickSrc pattern; per-anchor scoping does not exist in
// the frozen bridge), the chapter-page avif URL scan, and document fetch
// with the builtin's Turnstile-interstitial detection.

use crate::helpers::{
    clean_text, encode_for_url, find_index_str, form_encode, is_interstitial_html,
    message_is_turnstile,
};
use crate::host::{fetch_opt_h, json_headers, parse_doc, select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, first_non_ws, obj_get, obj_str, val_str, Kind};
use crate::{arena_concat, arena_copy, trap};

pub(crate) fn api_headers(base: &str) -> &'static str {
    let referer = arena_concat(&[base, "/"]);
    json_headers(&[("Accept", "application/json"), ("Referer", referer)])
}

pub(crate) fn html_headers(base: &str) -> &'static str {
    let referer = arena_concat(&[base, "/"]);
    json_headers(&[
        (
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        ),
        ("Accept-Language", "ar,en;q=0.9"),
        ("Referer", referer),
    ])
}

/// Outcome of `apiGet`, mirroring its three observable behaviours:
/// a parsed object, a null (blank/non-`{` body), or a thrown generic
/// exception (here: host fetch failure). The Turnstile-message case
/// throws `CloudflareChallengeException` in the builtin — guest-side it
/// either traps (`cf_trap`) or, where the builtin catches *every*
/// exception including CF (chapter pages), degrades to `Fail` so the
/// caller's HTML fallback runs and its own interstitial check decides.
pub(crate) enum ApiOut {
    Body(&'static [u8]),
    Null,
    Fail,
}

pub(crate) fn api_get(url: &str, base: &str, cf_trap: bool) -> ApiOut {
    let body = match fetch_opt_h(url, api_headers(base)) {
        Some(b) => b,
        None => return ApiOut::Fail,
    };
    if first_non_ws(body) != b'{' {
        return ApiOut::Null;
    }
    let message = obj_str(body, 0, "message");
    if message_is_turnstile(message) {
        if cf_trap {
            trap();
        }
        return ApiOut::Fail;
    }
    ApiOut::Body(body)
}

/// Fetches an HTML document body (trapping on fetch failure), applying the
/// procomic Turnstile-interstitial check (the builtin's `throwIfTurnstile`
/// plus its `fetchDocument` CF narrowing, both body-substring checks;
/// status-code/header CF signals have no bridge equivalent).
pub(crate) fn fetch_html_body(url: &str, base: &str) -> &'static [u8] {
    let body = match fetch_opt_h(url, html_headers(base)) {
        Some(b) => b,
        None => trap(),
    };
    if is_interstitial_html(body) {
        trap();
    }
    body
}

/// `fetch_html_body` + host parse with the fetch URL as Jsoup base URI.
pub(crate) fn fetch_html_doc(url: &str, base: &str) -> i32 {
    let body = fetch_html_body(url, base);
    parse_doc(body, Some(url))
}

// ─── parseApiResults ─────────────────────────────────────────────────────────

pub(crate) struct ItemFields {
    pub(crate) id: &'static str,
    pub(crate) slug: &'static str,
    pub(crate) title: &'static str,
    pub(crate) cover: &'static str,
    pub(crate) genres: StrList,
    pub(crate) status: &'static str,
    pub(crate) type_raw: &'static str,
    pub(crate) url: &'static str,
}

/// `{base}/series/{type|"manga"}/{id}/{slug}` — the builtin's item URL
/// construction (`optString("type", "manga")`, coerced `optString("id")`).
pub(crate) fn build_item_url(
    body: &'static [u8],
    obj: usize,
    base: &str,
    slug: &str,
) -> &'static str {
    let t = crate::jsonx::obj_str_def(body, obj, "type", "manga");
    let id = obj_str(body, obj, "id");
    arena_concat(&[base, "/series/", t, "/", id, "/", slug])
}

/// `parseApiResults` row extraction; `None` for blank-slug rows (dropped).
/// Genre blanks are filtered (the builtin keeps them, but the shared
/// result validator rejects blank genre strings — see README.md).
pub(crate) fn item_fields(body: &'static [u8], obj: usize, base: &str) -> Option<ItemFields> {
    let slug = obj_str(body, obj, "slug");
    if slug.trim().is_empty() {
        return None;
    }
    let title = clean_text(crate::jsonx::obj_str_def(body, obj, "title", slug));
    let cover = crate::helpers::fix_cover(base, encode_for_url(obj_str(body, obj, "thumbnail")));
    let mut genres = StrList::new(128);
    let metadata = obj_get(body, obj, "metadata");
    let mut type_raw: &'static str = "";
    if metadata.kind == Kind::Obj {
        type_raw = obj_str(body, metadata.start, "type");
        let g = obj_get(body, metadata.start, "genres");
        if g.kind == Kind::Arr {
            let n = arr_len(body, g.start);
            for i in 0..n {
                let el = arr_elem(body, g.start, i);
                let s = val_str(body, el);
                if !s.trim().is_empty() {
                    genres.push(arena_copy(s.as_bytes()));
                }
            }
        }
    }
    Some(ItemFields {
        id: arena_concat(&["procomic_", slug]),
        slug,
        title,
        cover,
        genres,
        status: obj_str(body, obj, "status"),
        type_raw,
        url: build_item_url(body, obj, base, slug),
    })
}

fn write_item_fields(w: &mut Writer, f: &ItemFields, first: &mut bool) {
    if !*first {
        w.push(b',');
    }
    *first = false;
    w.s("{\"id\":");
    w.quoted(f.id);
    w.s(",\"slug\":");
    w.quoted(f.slug);
    w.s(",\"title\":");
    w.quoted(f.title);
    w.s(",\"coverUrl\":");
    w.quoted(f.cover);
    w.s(",\"genres\":[");
    for i in 0..f.genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(f.genres.get_str(i));
    }
    w.s("],\"status\":");
    w.quoted(f.status);
    w.s(",\"type\":");
    w.quoted(f.type_raw);
    w.s(",\"url\":");
    w.quoted(f.url);
    w.push(b'}');
}

/// Number of valid (non-blank-slug) rows — the builtin's
/// `items.isNotEmpty()` fallback gate for search/browse.
pub(crate) fn api_item_count(body: &'static [u8]) -> usize {
    let data = obj_get(body, 0, "data");
    if data.kind != Kind::Arr {
        return 0;
    }
    let mut n = 0usize;
    let len = arr_len(body, data.start);
    for i in 0..len {
        let el = arr_elem(body, data.start, i);
        if el.kind != Kind::Obj {
            continue;
        }
        if !obj_str(body, el.start, "slug").trim().is_empty() {
            n += 1;
        }
    }
    n
}

/// Writes distinct-by-id API items (pass-based: `seen`/`first` belong to
/// the caller so home can emit featured and trending from one body).
/// Returns the number emitted in THIS pass.
pub(crate) fn write_api_results(
    w: &mut Writer,
    body: &'static [u8],
    base: &str,
    seen: &mut StrList,
    first: &mut bool,
    limit: usize,
) -> usize {
    let data = obj_get(body, 0, "data");
    if data.kind != Kind::Arr {
        return 0;
    }
    let mut emitted = 0usize;
    let len = arr_len(body, data.start);
    for i in 0..len {
        if emitted >= limit {
            break;
        }
        let el = arr_elem(body, data.start, i);
        if el.kind != Kind::Obj {
            continue;
        }
        let f = match item_fields(body, el.start, base) {
            Some(f) => f,
            None => continue,
        };
        if find_index_str(seen, f.id).is_some() {
            continue;
        }
        seen.push(arena_copy(f.id.as_bytes()));
        write_item_fields(w, &f, first);
        emitted += 1;
    }
    emitted
}

// ─── parseMangaGridFromHtml ──────────────────────────────────────────────────

pub(crate) struct GridItems {
    pub(crate) ids: StrList,
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
}

fn zip_str(list: &StrList, i: usize) -> &'static str {
    if i < list.len() {
        list.get_str(i)
    } else {
        ""
    }
}

/// Cap the zip index at the href count (all four lists are selected over
/// the same anchor set; h3/img sub-lists can only shrink or shift when an
/// anchor lacks the child — the documented manonga-class limitation).
pub(crate) fn collect_grid(doc: i32, base: &str) -> GridItems {
    let hrefs = select_attr(doc, "a[href^='/series/']", "href");
    let titles = select_text(doc, "a[href^='/series/'] h3");
    let cover_ds = select_attr(doc, "a[href^='/series/'] img", "data-src");
    let cover_dls = select_attr(doc, "a[href^='/series/'] img", "data-lazy-src");
    let cover_ss = select_attr(doc, "a[href^='/series/'] img", "src");

    let mut items = GridItems {
        ids: StrList::new(256),
        slugs: StrList::new(256),
        titles: StrList::new(256),
        covers: StrList::new(256),
        urls: StrList::new(256),
    };
    for i in 0..hrefs.len() {
        let href = hrefs.get_str(i);
        let after = match href.find("/series/") {
            Some(p) => &href[p + "/series/".len()..],
            None => continue,
        };
        let rest = after.trim_end_matches('/');
        let mut it = rest.split('/');
        let _type = match it.next() {
            Some(t) => t,
            None => continue,
        };
        let _id = match it.next() {
            Some(v) => v,
            None => continue,
        };
        let slug = match it.next() {
            Some(s) => s,
            None => continue,
        };
        if slug.trim().is_empty() {
            continue;
        }
        let id_full = arena_concat(&["procomic_", slug]);
        if find_index_str(&items.ids, id_full).is_some() {
            continue;
        }
        let title_raw = zip_str(&titles, i);
        let title = if i < titles.len() {
            clean_text(title_raw)
        } else {
            // SAFETY of 'static: hrefs are arena/host strings; slug is a
            // subslice of one.
            let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(slug) };
            s
        };
        // preferredImageUrl order (data-src, data-lazy-src, src), skipping
        // data: placeholders. Host select_attr absolutises URL attrs, so
        // covers are absolute here even where the builtin would keep a
        // relative data-src — required by the shared validator (https
        // confinement), identical on live payloads (already absolute).
        let mut cover: &'static str = "";
        for cand in [
            zip_str(&cover_ds, i),
            zip_str(&cover_dls, i),
            zip_str(&cover_ss, i),
        ] {
            let t = cand.trim();
            if !t.is_empty() && !t.starts_with("data:") {
                cover = crate::helpers::fix_cover(base, encode_for_url(t));
                break;
            }
        }
        items.ids.push(arena_copy(id_full.as_bytes()));
        items.slugs.push(arena_copy(slug.as_bytes()));
        items.titles.push(arena_copy(title.as_bytes()));
        items.covers.push(arena_copy(cover.as_bytes()));
        items.urls.push(arena_copy(href.as_bytes()));
        let _ = (_type, _id);
    }
    items
}

pub(crate) fn write_grid_items(
    w: &mut Writer,
    items: &GridItems,
    first: &mut bool,
    limit: usize,
) -> usize {
    let mut emitted = 0usize;
    for i in 0..items.ids.len() {
        if emitted >= limit {
            break;
        }
        if !*first {
            w.push(b',');
        }
        *first = false;
        w.s("{\"id\":");
        w.quoted(items.ids.get_str(i));
        w.s(",\"slug\":");
        w.quoted(items.slugs.get_str(i));
        w.s(",\"title\":");
        w.quoted(items.titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(items.covers.get_str(i));
        w.s(",\"url\":");
        w.quoted(items.urls.get_str(i));
        w.push(b'}');
        emitted += 1;
    }
    emitted
}

// ─── chapter-page avif scan (the builtin's regex) ────────────────────────────

fn find_subslice(hay: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if needle.is_empty() || from > hay.len() {
        return None;
    }
    let mut i = from;
    while i + needle.len() <= hay.len() {
        if &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn is_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

/// Hand-scan equivalent of the builtin regex
/// `(?:https?://)?(?:app\.)?procomic\.(?:pro|net|im)/chapters/[^\s\"<>]+?-\w+\.avif`
/// (case-sensitive): finds each match end at the first `.avif` whose
/// preceding `-word` run is valid, extends the start over an optional
/// `app.` / scheme prefix, prepends `https://` when schemeless (the
/// builtin checks `startsWith("http")`), and de-duplicates in order.
/// The `.im` needle is the live-audit fix (2026-12-12, audit section 11):
/// reader pages now serve from the `.im` app host, which the old
/// two-needle scan missed entirely, leaving only the img-tag last resort.
/// Apex chapter hosts do not serve images (live-verified 2026-12-12:
/// `procomic.pro/chapters/…` and `procomic.net/chapters/…` → 404,
/// `app.<apex>/chapters/…` → 200 image/avif on both; bare
/// `procomic.im` does not resolve at all). The SSR payload embeds
/// schemeless APEX URLs and the site's own client rewrites them to the
/// app host when rendering (audit §11 DOM shows `app.procomic.im`
/// srcs) — mirror that rewrite here so scan results load in Coil.
fn appify_chapters_url(url: &'static str) -> &'static str {
    for (apex, app) in [
        ("https://procomic.pro/", "https://app.procomic.pro/"),
        ("https://procomic.net/", "https://app.procomic.net/"),
        ("https://procomic.im/", "https://app.procomic.im/"),
    ] {
        if let Some(rest) = url.strip_prefix(apex) {
            return arena_concat(&[app, rest]);
        }
    }
    url
}

// ─── Lazy continuation (deferred media) ──────────────────────────────────────
//
// Live contract (browser-analysis procomic.md addendum 2026-12-14,
// wire-verified): long chapters SSR only the first chunk (publicImageCount
// = 3) plus a `protectionV2`/`deferredMedia` block; scrolling fires
//   GET /chapter-deferred-media/{chapterId}?token=…&np=…&split=…
//   Accept: application/json
// Param sourcing (pinned live 2026-12-14 by direct probe): all three run
// from the SSR payload's `deferredMedia` object — token = its `token`
// (signed JWT, never hardcoded), split = its `splitIndex`, np = the last
// path segment of `networkProbe.probe` (the only candidate that returned
// 200; chapterId/timing-tail/omitted all drew the 403 turnstile shape).
// Success body: `data = body.data ?? body`, `data.images` = slice URLs
// (img1–img4.procomic.im/i/…), `data.maps`/`pass`/`readerNetwork` are the
// canvas-watermark layer (not flat-list content). Observed failure mode:
// 403 `{error, turnstileMode}` (intermittent Turnstile gate). Continuation
// NEVER traps the entry: any refusal/malformed/error body fails soft to
// the SSR chunk exactly as before this feature.

/// Reads a JSON string value after `needle` (first `"`…`"` span, escape-aware
/// enough for the token/URL alphabets in the deferred block).
fn json_string_after(haystack: &str, needle: &str) -> Option<&'static str> {
    let start = haystack.find(needle)? + needle.len();
    let rest = &haystack[start..];
    let end = rest.find('"')?;
    if end == 0 {
        return None;
    }
    // SAFETY of 'static: html is an arena string (scan pattern).
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(&rest[..end]) };
    Some(s)
}

fn json_u64_after(haystack: &str, needle: &str) -> Option<&'static str> {
    let start = haystack.find(needle)? + needle.len();
    let rest = haystack[start..].trim_start();
    let bytes = rest.as_bytes();
    let mut n = 0usize;
    while n < bytes.len() && bytes[n].is_ascii_digit() {
        n += 1;
    }
    if n == 0 {
        return None;
    }
    // SAFETY of 'static: html is an arena string (scan pattern).
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(&rest[..n]) };
    Some(s)
}

/// (token, np, split) from the SSR payload's `deferredMedia` object, or
/// None when the block/params are absent (short chapters, older payloads).
pub(crate) fn deferred_params(html: &str) -> Option<(&'static str, &'static str, &'static str)> {
    let start = html.find("deferredMedia")?;
    let seg = &html[start..];
    let token = json_string_after(seg, "\"token\":\"")?;
    let split = json_u64_after(seg, "\"splitIndex\":")?;
    let probe = json_string_after(seg, "\"probe\":\"")?;
    let np = probe.rsplit('/').next()?;
    if token.is_empty() || np.is_empty() {
        return None;
    }
    Some((token, np, split))
}

/// Continuation is needed when the SSR chunk is partial: the sentinel
/// text is client-injected (absent in raw SSR), so detection keys on
/// `protectionV2.publicImageCount == 3` in the payload, with the sentinel
/// string as a belt-and-braces alternative when present.
pub(crate) fn continuation_needed(html: &str) -> bool {
    if html.contains("سيتم تحميل بقية الصفحات") {
        return true;
    }
    match json_u64_after(html, "\"publicImageCount\":") {
        Some(n) => n == "3",
        None => false,
    }
}

/// One continuation GET → slice image URLs in returned order. FAIL-SOFT:
/// every refusal (403 Turnstile gate, transport, malformed body, error
/// shape `body.error ?? body.data.error`) yields an empty list so the
/// caller keeps the SSR chunk. Entry shapes handled defensively per the
/// addendum's client-parser description: strings, or `{url}`/`{src}`
/// objects. URLs pass the same https fix_cover pipeline as covers
/// (img1–img4 slice hosts are manifest-declared from the next version —
/// the signing wave must land the host addition with this guest).
pub(crate) fn fetch_continuation_images(
    base: &str,
    chapter_id: &str,
    token: &str,
    np: &str,
    split: &str,
    referer: &str,
) -> StrList {
    let mut out = StrList::new(1024);
    let url = arena_concat(&[
        base,
        "/chapter-deferred-media/",
        chapter_id,
        "?token=",
        form_encode(token),
        "&np=",
        form_encode(np),
        "&split=",
        form_encode(split),
    ]);
    let headers = json_headers(&[("Accept", "application/json"), ("Referer", referer)]);
    let body = match fetch_opt_h(&url, headers) {
        Some(b) => b,
        None => return out,
    };
    if first_non_ws(body) != b'{' {
        return out;
    }
    if obj_get(body, 0, "error").kind != Kind::Missing {
        return out;
    }
    let data = obj_get(body, 0, "data");
    let root = if data.kind == Kind::Obj {
        if obj_get(body, data.start, "error").kind != Kind::Missing {
            return out;
        }
        data.start
    } else {
        0
    };
    let images = obj_get(body, root, "images");
    if images.kind != Kind::Arr {
        return out;
    }
    let n = arr_len(body, images.start);
    for i in 0..n {
        let el = arr_elem(body, images.start, i);
        let raw: &'static str = if el.kind == Kind::Str {
            val_str(body, el)
        } else if el.kind == Kind::Obj {
            let u = obj_str(body, el.start, "url");
            if u.trim().is_empty() {
                obj_str(body, el.start, "src")
            } else {
                u
            }
        } else {
            continue;
        };
        let t = raw.trim();
        if t.is_empty() || t.starts_with("data:") {
            continue;
        }
        let fixed = appify_chapters_url(crate::helpers::fix_cover(base, encode_for_url(t)));
        if !fixed.is_empty() {
            out.push(arena_copy(fixed.as_bytes()));
        }
    }
    out
}

pub(crate) fn scan_avif_urls(html: &str) -> StrList {
    let b = html.as_bytes();
    let mut out = StrList::new(1024);
    let mut pos = 0usize;
    loop {
        let h1 = find_subslice(b, b"procomic.pro/chapters/", pos);
        let h2 = find_subslice(b, b"procomic.net/chapters/", pos);
        let h3 = find_subslice(b, b"procomic.im/chapters/", pos);
        let p = match (h1, h2, h3) {
            (Some(a), Some(c), Some(d)) => core::cmp::min(a, core::cmp::min(c, d)),
            (Some(a), Some(c), None) => core::cmp::min(a, c),
            (Some(a), None, Some(d)) => core::cmp::min(a, d),
            (None, Some(c), Some(d)) => core::cmp::min(c, d),
            (Some(a), None, None) => a,
            (None, Some(c), None) => c,
            (None, None, Some(d)) => d,
            (None, None, None) => break,
        };
        // First ".avif" at/after p whose char run before it is `-\w+`, with
        // at least one non-delimiter char before that '-' after /chapters/,
        // and no delimiter anywhere in [p, avif_end].
        let mut search = p;
        let mut matched: Option<(usize, usize)> = None; // (start, end)
        while let Some(av) = find_subslice(b, b".avif", search) {
            // walk back over word chars
            let mut k = av;
            while k > p && is_word_byte(b[k - 1]) {
                k -= 1;
            }
            let word_ok = k < av && k > p && b[k - 1] == b'-';
            if word_ok {
                // at least one char between "/chapters/" and the '-'
                let slash = find_subslice(b, b"/chapters/", p).unwrap_or(p);
                let path_start = slash + "/chapters/".len();
                if k - 1 > path_start {
                    // no delimiters inside the match span
                    let mut clean = true;
                    let mut t = p;
                    while t < av + 5 {
                        let c = b[t];
                        if c == b' '
                            || c == b'\t'
                            || c == b'\n'
                            || c == b'\r'
                            || c == b'"'
                            || c == b'<'
                            || c == b'>'
                        {
                            clean = false;
                            break;
                        }
                        t += 1;
                    }
                    if clean {
                        matched = Some((p, av + 5));
                        break;
                    }
                }
            }
            search = av + 5;
            if search >= b.len() {
                break;
            }
        }
        let (start0, end) = match matched {
            Some(v) => v,
            None => {
                // No valid match at this occurrence: resume the scan just
                // past it, mirroring the regex engine's next findAll try.
                pos = p + 8; // len("procomic")
                continue;
            }
        };
        // Extend the start over optional "app." and scheme prefixes.
        let mut start = start0;
        if start >= 4 && &b[start - 4..start] == b"app." {
            start -= 4;
        }
        if start >= 8 && &b[start - 8..start] == b"https://" {
            start -= 8;
        } else if start >= 7 && &b[start - 7..start] == b"http://" {
            start -= 7;
        }
        let raw = &html[start..end];
        // http:// matches upgrade to https:// (every scan host is a
        // serving-family host by construction; the host validator
        // rejects http page URLs fail-loud, fleet class 2026-12-12).
        let upgraded: &'static str = if let Some(rest) = raw.strip_prefix("http://") {
            arena_concat(&["https://", rest])
        } else if raw.starts_with("http") {
            // SAFETY of 'static: html is an arena string.
            unsafe { core::mem::transmute::<&str, &'static str>(raw) }
        } else {
            arena_concat(&["https://", raw])
        };
        let url = appify_chapters_url(upgraded);
        if find_index_str(&out, url).is_none() {
            out.push(arena_copy(url.as_bytes()));
        }
        pos = end;
    }
    out
}
