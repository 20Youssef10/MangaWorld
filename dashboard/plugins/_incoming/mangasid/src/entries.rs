// List-like entries: home, search, browse, pages, genres.
// Ported from MangaSidScraper.kt (parseCards lives in cards.rs).

use crate::cards::{parse_cards, write_card_item, Cards};
use crate::ctx::Ctx;
use crate::helpers::{
    clean_text, encode_for_header, encode_for_url, fix_cover, form_encode, from_status,
    parse_i64_full, push_distinct, starts_with_data_ci, trim,
};
use crate::host::{
    fetch_get, fetch_get_headers, fetch_opt, fetch_post_opt, parse_doc, select_attr, select_text,
};
use crate::json::{StrList, Writer};
use crate::wire::{
    arr_count, arr_elem, dec_field, dec_i64, dec_str, decode, extract_island_props, obj_get,
    plain_str, range_of,
};
use crate::{arena_concat, arena_copy, str_of};

fn int_token(v: i64) -> &'static str {
    let mut w = Writer::new(24);
    w.num_i64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

fn write_items(w: &mut Writer, cards: &Cards, base: &str, limit: usize) {
    let mut first = true;
    let n = core::cmp::min(cards.len(), limit);
    for i in 0..n {
        write_card_item(w, &mut first, cards, i, base);
    }
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/manga-list"]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(64);
            w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
            return w.packed();
        }
    };
    let cards = parse_cards(doc, base);

    let mut w = Writer::new(32 * 1024);
    w.s("{\"featured\":[");
    write_items(&mut w, &cards, base, 8);
    w.s("],\"latest\":[");
    let mut first = true;
    let mut taken = 0usize;
    for i in 0..cards.len() {
        if taken >= 24 {
            break;
        }
        if !cards.has_latest(i) {
            continue;
        }
        taken += 1;
        if !first {
            w.push(b',');
        }
        first = false;
        let slug = cards.slugs.get_str(i);
        w.s("{\"mangaId\":");
        w.quoted(arena_concat(&["mangasid_", slug]));
        w.s(",\"mangaSlug\":");
        w.quoted(slug);
        w.s(",\"mangaTitle\":");
        w.quoted(cards.titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(fix_cover(base, cards.covers.get_str(i)));
        w.s(",\"chapterNumber\":");
        w.num_token(cards.latest_num_toks.get_str(i));
        let lt = cards.latest_texts.get_str(i);
        if !lt.is_empty() {
            w.s(",\"chapterTitle\":");
            w.quoted(lt);
        }
        w.s(",\"chapterUrl\":");
        w.quoted(cards.latest_urls.get_str(i));
        w.s(",\"timeAgo\":\"\"}");
    }
    w.s("],\"trending\":[");
    write_items(&mut w, &cards, base, 20);
    w.s("]}");
    w.packed()
}

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let enc = form_encode(trim(ctx.query()));
    let page = int_token(ctx.page_int());
    let url = arena_concat(&[base, "/manga-list?search=", enc, "&page=", page]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let cards = parse_cards(doc, base);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    write_items(&mut w, &cards, base, usize::MAX);
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let page = int_token(ctx.page_int());
    let sort_param: &str = match ctx.sort {
        Some("POPULARITY") => "views",
        // No rating sort on the site API — views, explicitly (L-review).
        Some("RATING") => "views",
        Some("OLDEST") => "title&sortOrder=ASC",
        _ => "latest",
    };
    let mut url = arena_concat(&[base, "/manga-list?page=", page, "&sort=", sort_param]);
    if let Some(g) = ctx.genre {
        if !trim(g).is_empty() {
            url = arena_concat(&[url, "&genres=", form_encode(g)]);
        }
    }
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let cards = parse_cards(doc, base);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    for i in 0..cards.len() {
        // Builtin items carry type UNKNOWN always (never set), so the type
        // filter passes everything; status filters on the card status.
        let st = from_status(cards.statuses.get_str(i));
        if let Some(want) = ctx.status {
            if !want.is_empty() && st != want && st != "UNKNOWN" {
                continue;
            }
        }
        write_card_item(&mut w, &mut first, &cards, i, base);
    }
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let headers = arena_concat(&[
        "{\"Referer\":\"",
        base,
        "/\",\"Accept\":\"text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8\",\"Sec-Fetch-Dest\":\"document\",\"Sec-Fetch-Mode\":\"navigate\",\"Sec-Fetch-Site\":\"same-origin\"}",
    ]);
    let body = fetch_get_headers(chapter_url, headers);
    let doc = parse_doc(body, Some(chapter_url));
    let sel =
        ".manga-page img[src], .manga-page img[data-src], img.block.relative.z-20.w-full.h-auto";
    let data_urls = select_attr(doc, sel, "data-url");
    let datas = select_attr(doc, sel, "data-src");
    let lazys = select_attr(doc, sel, "data-lazy-src");
    let srcs = select_attr(doc, sel, "src");

    let mut seen = StrList::new(srcs.len().max(1));
    let mut urls = StrList::new(srcs.len().max(1));
    for i in 0..srcs.len() {
        // reader data-url first (hashed path), else preferredImageUrl slots.
        let mut raw: &'static str = trim(data_urls.get_str(i));
        if raw.is_empty() || starts_with_data_ci(raw) {
            let mut cand = trim(datas.get_str(i));
            if cand.is_empty() || starts_with_data_ci(cand) {
                cand = trim(lazys.get_str(i));
            }
            if cand.is_empty() || starts_with_data_ci(cand) {
                cand = trim(srcs.get_str(i));
            }
            raw = cand;
        }
        // Builtin cascade end: preferredImageUrl's abs:src leg resolves an
        // empty/absent src against the document base (the chapter URL) in
        // Jsoup, so all-empty reader slots yield the chapter URL itself
        // (distinct() below collapses repeats). The host bridge returns ""
        // for blank attrs, so mirror that effective value here instead of
        // dropping the slot.
        let raw: &'static str = if raw.is_empty() || starts_with_data_ci(raw) {
            chapter_url
        } else {
            raw
        };
        let src: &'static str = if raw.starts_with("http") {
            raw
        } else if let Some(rest) = raw.strip_prefix("//") {
            arena_concat(&["https://", rest])
        } else {
            let api = "https://api.mangasid.com";
            if raw.starts_with('/') {
                arena_concat(&[api, raw])
            } else {
                arena_concat(&[api, "/", raw])
            }
        };
        let src = encode_for_url(src);
        if src.is_empty() || crate::helpers::list_contains(&seen, src) {
            continue;
        }
        seen.push(arena_copy(src.as_bytes()));
        urls.push(arena_copy(src.as_bytes()));
    }

    // Reader unlock: gated chapters ship only the first slots as
    // data-url images; the rest are pending island slots (live fixture
    // 2026-12-11: 13 slots, 2 urls). The viewer unlocks them via
    // POST /api/reader/pages (see unlock_urls); on success the returned
    // ordered list replaces the HTML-derived one, on ANY failure the
    // HTML list above stands unchanged.
    if let Some(unlocked) = unlock_urls(body, base, chapter_url) {
        if unlocked.len() > 0 {
            urls = unlocked;
        }
    }

    let referer = encode_for_header(chapter_url);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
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
    w.push(b']');
    w.packed()
}

/// Reader unlock (live-verified 2026-12-12 against
/// api.mangasid.com/api/reader/pages): the ChapterImageViewer island
/// props carry unlockToken/chapterId/mangaSlug/chapterNumber; proof is
/// hex SHA-256 over "<bundle prefix>|<token>|<chapterId>" (sha256.rs —
/// the viewer's embedded WASM returns the identical digest, and the API
/// accepts it with no cookies/fingerprint headers; a wrong proof is
/// 403). The success response is the FULL ordered page-url list
/// ({success:true, data:[urls]}), superseding the pending slots.
/// Every failure path returns None so the caller keeps the HTML list.
fn unlock_urls(body: &'static [u8], base: &str, chapter_url: &str) -> Option<StrList> {
    let props = extract_island_props(body, "ChapterImageViewer", false)?;
    let top = decode(props, range_of(props));
    let token = dec_str(props, &dec_field(props, &top, "unlockToken"));
    if token.is_empty() {
        return None;
    }
    let cid_dec = dec_field(props, &top, "chapterId");
    let cid_value = match dec_i64(props, &cid_dec) {
        Some(v) => v,
        None => parse_i64_full(trim(dec_str(props, &cid_dec)))?,
    };
    let cid_text: &'static str = int_token(cid_value);
    let mut slug: &str = dec_str(props, &dec_field(props, &top, "mangaSlug"));
    let mut number: &str = dec_str(props, &dec_field(props, &top, "chapterNumber"));
    if slug.is_empty() || number.is_empty() {
        // Fallback: /reader/<slug>/<number> in the chapter URL itself.
        if let Some(rest) = chapter_url.split("/reader/").nth(1) {
            let mut parts = rest.split('/');
            let url_slug = parts.next().unwrap_or("");
            let url_number = parts.next().unwrap_or("");
            if slug.is_empty() {
                slug = url_slug;
            }
            if number.is_empty() {
                number = url_number;
            }
        }
    }
    if slug.is_empty() || number.is_empty() {
        return None;
    }
    let proof = crate::sha256::proof_hex(token, cid_text);
    let mut bw = Writer::new(512);
    bw.s("{\"chapterId\":");
    bw.s(cid_text);
    bw.s(",\"mangaSlug\":");
    bw.quoted(slug);
    bw.s(",\"chapterNumber\":");
    bw.quoted(number);
    bw.s(",\"token\":");
    bw.quoted(token);
    bw.s(",\"proof\":");
    bw.quoted(proof);
    bw.s("}");
    let req_body: &'static str = str_of(unsafe { core::slice::from_raw_parts(bw.ptr, bw.len) });
    let headers = arena_concat(&[
        "{\"Content-Type\":\"application/json\",\"Origin\":\"",
        base,
        "\",\"Referer\":\"",
        base,
        "/\"}",
    ]);
    let resp = fetch_post_opt(
        "https://api.mangasid.com/api/reader/pages",
        req_body,
        headers,
    )?;
    let root = range_of(resp);
    let success = obj_get(resp, root, "success")?;
    if plain_str(resp, success) != "true" {
        return None;
    }
    let data = obj_get(resp, root, "data")?;
    let n = arr_count(resp, data);
    if n == 0 {
        return None;
    }
    let mut out = StrList::new(n.max(1));
    for i in 0..n {
        let elem = arr_elem(resp, data, i)?;
        let url = trim(plain_str(resp, elem));
        if url.is_empty() || !url.starts_with("http") {
            continue;
        }
        push_distinct(&mut out, encode_for_url(url));
    }
    if out.len() == 0 {
        None
    } else {
        Some(out)
    }
}

fn remove_suffix<'a>(s: &'a str, suffix: &str) -> &'a str {
    match s.strip_suffix(suffix) {
        Some(p) => p,
        None => s,
    }
}

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/genres"]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let names = select_text(doc, "a[href*='genres=']");
    let mut out = StrList::new(names.len().max(1));
    for i in 0..names.len() {
        let t = clean_text(remove_suffix(names.get_str(i), " مانجا تصفح"));
        if !t.is_empty() {
            push_distinct(&mut out, t);
        }
    }
    // Kotlin .sorted(): lexicographic (UTF-16 code-unit order; byte order
    // agrees on BMP text such as Arabic genre names).
    for i in 1..out.len() {
        let key = arena_copy(out.get_str(i).as_bytes());
        let mut j = i;
        while j > 0 && out.get_str(j - 1).as_bytes() > key {
            let moved = arena_copy(out.get_str(j - 1).as_bytes());
            out.set(j, moved);
            j -= 1;
        }
        out.set(j, key);
    }
    let mut w = Writer::new(8 * 1024);
    w.push(b'[');
    for i in 0..out.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(out.get_str(i));
    }
    w.push(b']');
    w.packed()
}
