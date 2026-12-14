// Chapter-pages entry (MangaReaderBaseScraper.getChapterPages +
// flavourChapterPages): flavour `.bin` slots when the manifest's
// `stellarFlavourReader` config enables them (stellarsaber only; the CDN
// key fetch stays app-side — see README.md §Flavour key trigger), else
// the standard reader-image extraction (data-src preferred, placeholders
// skipped, logo/avatar/loading exclusions, extension filter), else the
// ts_reader.run() JSON fallback. Mandatory fetch: a refusal traps typed.

use crate::ctx::Ctx;
use crate::entries::headers_json;
use crate::grid::seen_push;
use crate::helpers::{absolute_url_base, encode_for_url, encode_header_url, find_sub, to_static};
use crate::host::{fetch_get_h, parse_doc, resolve_url, select_attr, select_html};
use crate::json::{decode_string, skip_ws, StrList, Writer};
use crate::mr::fix_page_url;
use crate::{arena_concat, arena_copy};

const READER_SEL: &str = "div#readerarea img, div#content img, .reader-area img, \
    .readercontent img, .reading-content img, img.ts-main-image, .chapter-pages img";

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

/// `ts_reader.run({...})` image strings (areascans ajax.rs port, verbatim
/// approach): locate `ts_reader.run(`, then the first `"images"` array and
/// decode its string entries. The base parses sources[0].images |via JSON;
/// this scan is the established guest approximation (README.md).
pub(crate) fn ts_reader_images(html: &str) -> StrList {
    let mut out = StrList::new(128);
    let start = match find_sub(html, "ts_reader.run(") {
        Some(v) => v,
        None => return out,
    };
    let hay = &html[start..];
    let img_idx_rel = match find_sub(hay, "\"images\"") {
        Some(v) => v,
        None => return out,
    };
    let after = &hay[img_idx_rel..];
    let bracket_rel = match find_sub(after, "[") {
        Some(v) => v,
        None => return out,
    };
    let body = html.as_bytes();
    let mut pos = start + img_idx_rel + bracket_rel + 1;
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() {
            return out;
        }
        if body[pos] == b']' {
            return out;
        }
        if body[pos] == b'"' {
            match decode_string(body, pos) {
                Some((vb, vn)) => {
                    out.push(vb);
                    pos = vn;
                }
                None => return out,
            }
        } else {
            pos = crate::json::skip_value(body, pos);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < body.len() && body[pos] == b']' {
            return out;
        }
        if pos >= body.len() {
            return out;
        }
    }
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let referer = arena_concat(&[base, "/"]);
    let doc_headers = headers_json(&[("Referer", referer)]);
    let doc = parse_doc(fetch_get_h(chapter_url, doc_headers), Some(chapter_url));

    // Flavour fast path (config-gated): encrypted `.bin` slots from
    // data-cdn-url (NOT the placeholder src). No key material crosses the
    // bridge; keys are fetched and stored app-side (README.md).
    if ctx.stellar_flavour() {
        let slots = select_attr(doc, "img.reader__page[data-cdn-url]", "data-cdn-url");
        if !slots.is_empty() {
            let mut urls = StrList::new(slots.len());
            for i in 0..slots.len() {
                let raw = slots.get_str(i).trim();
                if raw.is_empty() {
                    continue;
                }
                let resolved = resolve_url(doc, to_static(raw));
                let fixed = fix_page_url(base, resolved);
                if fixed.is_empty() {
                    continue;
                }
                urls.push(arena_copy(fixed.as_bytes()));
            }
            if urls.len() > 0 {
                let mut w = Writer::new(16 * 1024);
                write_pages(&mut w, &urls, chapter_url);
                return w.packed();
            }
            // No slot resolved: the base falls through to standard parsing.
        }
    }

    // Standard reader extraction.
    let data_srcs = select_attr(doc, READER_SEL, "data-src");
    let srcs = select_attr(doc, READER_SEL, "src");
    let mut seen = StrList::new(srcs.len());
    let mut urls = StrList::new(srcs.len());
    for i in 0..srcs.len() {
        let data_raw = data_srcs.get_str(i).trim();
        let src_raw = srcs.get_str(i).trim();
        let actual: &'static str = if !data_raw.is_empty() && !data_raw.starts_with("data:") {
            to_static(data_raw)
        } else if !src_raw.is_empty()
            && !src_raw.starts_with("data:")
            && !src_raw.contains("readerarea.svg")
        {
            to_static(src_raw)
        } else {
            continue;
        };
        let fixed = fix_page_url(base, actual);
        if fixed.is_empty() {
            continue;
        }
        let encoded = encode_for_url(fixed);
        if encoded.is_empty()
            || encoded.contains("logo")
            || encoded.contains("avatar")
            || encoded.contains("loading")
        {
            continue;
        }
        if !(encoded.contains(".jpg")
            || encoded.contains(".png")
            || encoded.contains(".webp")
            || encoded.contains(".gif")
            || encoded.contains("wp-content")
            || encoded.contains("blogger.googleusercontent"))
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

    // Coin-locked chapter (lavascans live 2026-12-14: 0 reader images and
    // a `.lock-container` block — "This chapter is locked. Please purchase
    // it to read… Buy now for 30 …coins"; the `.lava-unlock-modal` ships
    // on free pages too, so it is NOT a signal). Emit the locked sentinel
    // instead of empty pages: host mapping to ChapterLockedException is
    // the documented follow-up (README.md §Locked chapters); until it
    // lands ScriptResultMapping rejects the object shape as a typed
    // failure, which is strictly better than a silently blank chapter.
    let lock_boxes = select_html(doc, ".lock-container");
    if !lock_boxes.is_empty() {
        let mut w = Writer::new(64);
        w.s("{\"locked\":true}");
        return w.packed();
    }

    // ts_reader.run() JSON fallback (base: sources[0].images).
    let htmls = select_html(doc, "html");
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
            let abs = absolute_url_base(base, u);
            let fixed = fix_page_url(base, abs);
            if fixed.is_empty() {
                continue;
            }
            ts_urls.push(arena_copy(encode_for_url(fixed).as_bytes()));
        }
    }
    let mut w = Writer::new(16 * 1024);
    write_pages(&mut w, &ts_urls, chapter_url);
    w.packed()
}
