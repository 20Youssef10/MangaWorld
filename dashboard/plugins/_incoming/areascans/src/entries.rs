// List-like entries: home, browse, search (+ AJAX fallback), pages
// (secure-chapter POST -> HTML -> ts_reader strategies), genres.
// Ported entry-for-entry from AreaScansScraper.kt (see README.md for the
// POST request construction and host-side dispositions).

use crate::ajax::{chapter_id_of, parse_ajax_search, parse_secure, ts_reader_images};
use crate::ctx::Ctx;
use crate::grid::{parse_manga_cards, seen_push, write_card, Cards};
use crate::helpers::{
    char_len, clean_text, encode_for_url, encode_header_url, form_encode, to_static, USER_AGENT,
};
use crate::host::{
    fetch_get, fetch_get_h, parse_doc, select_attr, select_html, select_text, try_fetch_get_h,
    try_fetch_post,
};
use crate::json::{skip_ws, StrList, Writer};
use crate::{arena_concat, arena_copy, str_of, trap};

fn headers_json(pairs: &[(&str, &str)]) -> &'static str {
    let mut w = Writer::new(512);
    w.s("{");
    for (i, (k, v)) in pairs.iter().enumerate() {
        if i > 0 {
            w.s(",");
        }
        w.quoted(k);
        w.s(":");
        w.quoted(v);
    }
    w.s("}");
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

fn write_cards(w: &mut Writer, cards: &Cards, start: usize, end: usize) {
    for i in start..end {
        write_card(
            w,
            i == start,
            cards.slugs.get_str(i),
            cards.titles.get_str(i),
            cards.covers.get_str(i),
            cards.types.get_str(i),
            cards.urls.get_str(i),
        );
    }
}

// ─── Home ────────────────────────────────────────────────────────────────────

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/browse/"]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(64);
            w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
            return w.packed();
        }
    };
    let cards = parse_manga_cards(doc, base);
    let mut w = Writer::new(32 * 1024);
    w.s("{\"featured\":[");
    let featured = core::cmp::min(cards.len(), 8);
    write_cards(&mut w, &cards, 0, featured);
    // Intentional in the builtin: no verified latest-chapter selector yet.
    w.s("],\"latest\":[],\"trending\":[");
    write_cards(&mut w, &cards, 0, cards.len());
    w.s("]}");
    w.packed()
}

// ─── Browse ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let order: &'static str = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "views",
        "RATING" => "rating",
        "OLDEST" => "alphabet",
        _ => "update",
    };
    // Page 1 is the bare /browse/ (the site ignores a `&page=N` query
    // param — page 2 via query returns page 1's listing, live-proven
    // 2026-12-19); deeper pages live at /browse/page/<n>/.
    let page = ctx.page_i64();
    let mut url = if page <= 1 {
        arena_concat(&[base, "/browse/?m_orderby=", order])
    } else {
        let mut pw = Writer::new(16);
        pw.num_u64(page as u64);
        let page_s = str_of(unsafe { core::slice::from_raw_parts(pw.ptr, pw.len) });
        arena_concat(&[base, "/browse/page/", page_s, "/?m_orderby=", order])
    };
    if let Some(genre) = ctx.genre {
        if !genre.is_empty() {
            url = arena_concat(&[url, "&genre[]=", form_encode(genre)]);
        }
    }
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let cards = parse_manga_cards(doc, base);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    write_cards(&mut w, &cards, 0, cards.len());
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("");
    let encoded = form_encode(query);
    let page = ctx.page_i64();
    let url: &'static str = if page <= 1 {
        arena_concat(&[base, "/?s=", encoded])
    } else {
        let mut pw = Writer::new(16);
        pw.num_u64(page as u64);
        let page_s = str_of(unsafe { core::slice::from_raw_parts(pw.ptr, pw.len) });
        arena_concat(&[base, "/page/", page_s, "/?s=", encoded])
    };
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let cards = parse_manga_cards(doc, base);
    if cards.len() > 0 {
        let mut w = Writer::new(16 * 1024);
        w.push(b'[');
        write_cards(&mut w, &cards, 0, cards.len());
        w.push(b']');
        return w.packed();
    }
    // Fallback: AJAX search (GET; the builtin's comment records that a
    // POST body is ignored by this endpoint).
    let ajax_url = arena_concat(&[
        base,
        "/wp-admin/admin-ajax.php?action=ts_ac_do_search&ts_ac_query=",
        encoded,
    ]);
    let headers = headers_json(&[
        ("User-Agent", USER_AGENT),
        ("Accept", "application/json"),
        ("Referer", base),
    ]);
    let mut found: Option<Cards> = None;
    if let Some(body) = try_fetch_get_h(ajax_url, headers) {
        let first = skip_ws(body, 0);
        if first < body.len() && body[first] == b'{' {
            let ajax_cards = parse_ajax_search(body, base);
            if ajax_cards.len() > 0 {
                found = Some(ajax_cards);
            }
        }
    }
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    if let Some(ajax_cards) = found {
        write_cards(&mut w, &ajax_cards, 0, ajax_cards.len());
    }
    w.push(b']');
    w.packed()
}

fn write_pages(w: &mut Writer, urls: &StrList, chapter_url: &str) {
    w.push(b'[');
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(encode_header_url(chapter_url));
        w.s("}}");
    }
    w.push(b']');
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let referer = arena_concat(&[base, "/"]);
    let doc_headers = headers_json(&[("Referer", referer)]);
    let doc = parse_doc(fetch_get_h(chapter_url, doc_headers), Some(chapter_url));

    // Strategy 1: secure-chapter AJAX POST (primary; the page is
    // JS-rendered, so HTML parsing alone usually finds nothing).
    if let Some(chapter_id) = chapter_id_of(doc) {
        let form_body = arena_concat(&["action=get_secure_chapter_images&chapter_id=", chapter_id]);
        // Request construction (builtin-parity, see README.md §POST):
        // form body, UA/Accept/Referer/X-Requested-With as the builtin
        // sets them, plus the form Content-Type the host needs (OkHttp
        // FormBody sets it in the builtin; the Wasm fetcher sends guest
        // headers verbatim and owns Content-Length). Cookie is never
        // guest-settable — the host jar attaches solver cookies per hop.
        let headers = headers_json(&[
            ("User-Agent", USER_AGENT),
            ("Accept", "application/json"),
            ("Referer", encode_header_url(chapter_url)),
            ("X-Requested-With", "XMLHttpRequest"),
            ("Content-Type", "application/x-www-form-urlencoded"),
        ]);
        let ajax_url = arena_concat(&[base, "/wp-admin/admin-ajax.php"]);
        if let Some(resp) = try_fetch_post(ajax_url, form_body, headers) {
            let secure = parse_secure(resp);
            if secure.success {
                if secure.status == "locked" {
                    // Builtin throws ChapterLockedException here (a typed
                    // failure Result). The guest traps; with no recorded
                    // import error the runner maps it to a
                    // ScriptResultException failure — same failure
                    // outcome, different exception class (README).
                    trap();
                }
                if !secure.content.is_empty() {
                    let img_doc = parse_doc(secure.content.as_bytes(), Some(base));
                    let srcs = select_attr(img_doc, "img[src]", "src");
                    let mut seen = StrList::new(srcs.len());
                    let mut urls = StrList::new(srcs.len());
                    for i in 0..srcs.len() {
                        let src = srcs.get_str(i);
                        if src.is_empty() || src.starts_with("data:") {
                            continue;
                        }
                        if seen_push(&mut seen, src) {
                            urls.push(arena_copy(src.as_bytes()));
                        }
                    }
                    if urls.len() > 0 {
                        let mut w = Writer::new(16 * 1024);
                        write_pages(&mut w, &urls, chapter_url);
                        return w.packed();
                    }
                }
            }
        }
        // AJAX answered but yielded no images: fall through (builtin).
    }

    // Strategy 2: reader images in the fetched HTML.
    let sel = "#reader-canvas img, .reader-container img, .reading-content img, .page-break img";
    let data_srcs = select_attr(doc, sel, "data-src");
    let srcs = select_attr(doc, sel, "src");
    let mut seen = StrList::new(srcs.len());
    let mut urls = StrList::new(srcs.len());
    for i in 0..srcs.len() {
        let data_raw = data_srcs.get_str(i);
        let src_raw = srcs.get_str(i);
        // Builtin chain: data-src (unfiltered), else absolutised src
        // unless it is a data: URI or the readerarea.svg placeholder.
        let actual: &'static str = if !data_raw.is_empty() {
            to_static(data_raw)
        } else if !src_raw.is_empty()
            && !src_raw.starts_with("data:")
            && !src_raw.contains("readerarea.svg")
        {
            src_raw
        } else {
            continue;
        };
        let encoded = encode_for_url(actual);
        if encoded.is_empty()
            || encoded.contains("logo")
            || encoded.contains("avatar")
            || encoded.contains("loading")
            || encoded.contains("placeholder")
        {
            continue;
        }
        if !(encoded.contains(".jpg")
            || encoded.contains(".png")
            || encoded.contains(".webp")
            || encoded.contains(".gif")
            || encoded.contains("wp-content"))
        {
            continue;
        }
        if seen_push(&mut seen, encoded) {
            urls.push(arena_copy(encoded.as_bytes()));
        }
    }
    if urls.len() > 0 {
        let mut w = Writer::new(16 * 1024);
        write_pages(&mut w, &urls, chapter_url);
        return w.packed();
    }

    // Strategy 3: ts_reader.run() JSON config in the raw HTML.
    let htmls = select_html(doc, "body");
    let html: &'static str = if htmls.is_empty() {
        ""
    } else {
        htmls.get_str(0)
    };
    let ts = ts_reader_images(html);
    let mut ts_urls = StrList::new(ts.len());
    for i in 0..ts.len() {
        let u = ts.get_str(i);
        if u.is_empty() {
            continue;
        }
        if u.contains(".jpg") || u.contains(".png") || u.contains(".webp") {
            ts_urls.push(arena_copy(encode_for_url(u).as_bytes()));
        }
    }
    let mut w = Writer::new(16 * 1024);
    write_pages(&mut w, &ts_urls, chapter_url);
    w.packed()
}

// ─── Genres ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/browse/"]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let texts = select_text(doc, ".genre-tag, .quickfilter .genre-item label");
    let mut seen = StrList::new(texts.len());
    let mut out = StrList::new(texts.len());
    for i in 0..texts.len() {
        let t = clean_text(texts.get_str(i));
        let n = char_len(t);
        if n < 2 || n > 20 {
            continue;
        }
        if seen_push(&mut seen, t) {
            out.push(arena_copy(t.as_bytes()));
        }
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
