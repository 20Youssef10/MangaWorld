// List-like entries: home, browse, search, pages, genres.
// Moved verbatim from the former single-file guest; see README.md.

use crate::ctx::Ctx;
use crate::helpers::{
    encode_component, find_index, first_num, fix_cover, genre_cat, last_segment, pick_src,
    second_last_segment, starts_with_data_ci,
};
use crate::host::{
    fetch_get, fetch_opt, log_line, parse_doc, resolve_url, select_attr, select_text,
};
use crate::json::{decode_string, skip_value, skip_ws, StrList, Writer};
use crate::{arena_concat, arena_copy, str_of, trap};

// ─── Entries ─────────────────────────────────────────────────────────────────

fn write_manga_item(w: &mut Writer, slug: &str, title: &str, cover: &str, first: bool, base: &str) {
    if !first {
        w.push(b',');
    }
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(fix_cover(base, cover));
    w.push(b'}');
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    // JS: log("info", "manonga-canary", "payload v3 home") — the Rhino LogFn
    // reads args[1] as the message, so "manonga-canary" is the observable
    // line; the third argument never reaches a log. Ported observably.
    log_line("info", "manonga-canary");
    let base = ctx.base();
    let url = arena_concat(&[base, "/"]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(64);
            w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
            return w.packed();
        }
    };

    let titles = select_text(doc, ".manga-item .manga-heading a");
    let hrefs = select_attr(doc, ".manga-item .manga-heading a", "href");
    let ch_texts = select_text(doc, ".manga-item .manga-chapter a");
    let ch_hrefs = select_attr(doc, ".manga-item .manga-chapter a", "href");
    let cover_ds = select_attr(doc, ".manga-item .right-image img", "data-src");
    let cover_ss = select_attr(doc, ".manga-item .right-image img", "src");

    let mut f_slugs = StrList::new(titles.len());
    let mut f_titles = StrList::new(titles.len());
    let mut f_covers = StrList::new(titles.len());
    for i in 0..titles.len() {
        let resolved = resolve_url(doc, hrefs.get_str(i));
        let slug = last_segment(resolved);
        let title: &'static str = titles.get_str(i).trim();
        if slug.is_empty() || title.is_empty() {
            continue;
        }
        let cover = pick_src(doc, &cover_ds, &cover_ss, i);
        f_slugs.push(slug.as_bytes());
        f_titles.push(title.as_bytes());
        f_covers.push(cover.as_bytes());
    }

    // Latest chapter cards. (JS rebuilt its slug->cover map afterwards from
    // `hrefs[featuredIndex]`, misaligning covers whenever a heading was
    // skipped; the maps above are built during the featured pass instead —
    // same result on well-formed pages, correct on skipped cards.)
    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    for i in 0..f_slugs.len() {
        write_manga_item(
            &mut w,
            f_slugs.get_str(i),
            f_titles.get_str(i),
            f_covers.get_str(i),
            i == 0,
            base,
        );
    }
    w.s("],\"latest\":[");
    let mut first = true;
    for j in 0..ch_texts.len() {
        let (int_part, frac_part, value) = match first_num(ch_texts.get_str(j)) {
            Some(v) => v,
            None => continue,
        };
        if !value.is_finite() {
            continue;
        }
        let curl = resolve_url(doc, ch_hrefs.get_str(j));
        let mslug = second_last_segment(curl);
        if mslug.is_empty() || curl.is_empty() {
            continue;
        }
        let (m_title, m_cover) = match find_index(&f_slugs, mslug) {
            Some(idx) => (f_titles.get_str(idx), f_covers.get_str(idx)),
            None => (mslug, ""),
        };
        if !first {
            w.push(b',');
        }
        first = false;
        w.s("{\"mangaSlug\":");
        w.quoted(mslug);
        w.s(",\"mangaTitle\":");
        w.quoted(m_title);
        w.s(",\"coverUrl\":");
        w.quoted(m_cover);
        w.s(",\"chapterNumber\":");
        w.number_parts(false, int_part, frac_part);
        w.s(",\"chapterUrl\":");
        w.quoted(curl);
        w.push(b'}');
    }
    w.s("],\"trending\":[");
    let trending = if f_slugs.len() < 8 { f_slugs.len() } else { 8 };
    for i in 0..trending {
        write_manga_item(
            &mut w,
            f_slugs.get_str(i),
            f_titles.get_str(i),
            f_covers.get_str(i),
            i == 0,
            base,
        );
    }
    w.s("]}");
    w.packed()
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let (neg, page_int, page_frac) = ctx.page_value();
    let mut page_w = Writer::new(32);
    page_w.number_parts(neg, page_int, page_frac);
    let page_text = str_of(unsafe { core::slice::from_raw_parts(page_w.ptr, page_w.len) });
    let mut url = arena_concat(&[base, "/manga-list?page=", page_text]);
    if let Some(genre) = ctx.genre {
        if !genre.is_empty() {
            match genre_cat(genre) {
                Some(cat) => {
                    url = arena_concat(&[url, "&cat=", cat]);
                }
                None => {
                    let msg = arena_concat(&["unknown genre, unfiltered: ", genre]);
                    log_line("info", msg);
                }
            }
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
    let titles = select_text(doc, ".col-sm-4 .media-heading a");
    let hrefs = select_attr(doc, ".col-sm-4 .media-heading a", "href");
    let cover_ds = select_attr(doc, ".col-sm-4 .chapter-image img", "data-src");
    let cover_ss = select_attr(doc, ".col-sm-4 .chapter-image img", "src");

    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut first = true;
    for i in 0..titles.len() {
        let resolved = resolve_url(doc, hrefs.get_str(i));
        let slug = last_segment(resolved);
        let title: &'static str = titles.get_str(i).trim();
        if slug.is_empty() || title.is_empty() {
            continue;
        }
        let cover = pick_src(doc, &cover_ds, &cover_ss, i);
        write_manga_item(&mut w, slug, title, cover, first, base);
        first = false;
    }
    w.push(b']');
    w.packed()
}

/// Parses the search endpoint body: `{"suggestions":[{"value","data"}]}`.
/// Mirrors JS: missing/null `suggestions` (or a non-object body) -> empty;
/// a present non-array, non-null `suggestions` throws ("bad search shape").
fn parse_suggestions(body: &'static [u8]) -> (StrList, StrList) {
    let mut titles = StrList::new(1024);
    let mut slugs = StrList::new(1024);
    let mut pos = skip_ws(body, 0);
    if pos >= body.len() || body[pos] != b'{' {
        return (titles, slugs);
    }
    pos += 1;
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() || body[pos] == b'}' {
            break;
        }
        let (key_bytes, next) = match decode_string(body, pos) {
            Some(v) => v,
            None => break,
        };
        let key = str_of(key_bytes);
        pos = skip_ws(body, next);
        if pos < body.len() && body[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(body, pos);
        if key == "suggestions" {
            if pos < body.len() && body[pos] == b'n' {
                // null -> (res && res.suggestions) || [] -> empty.
                titles = StrList::new(1024);
                slugs = StrList::new(1024);
                pos = skip_value(body, pos);
            } else if pos < body.len() && body[pos] == b'[' {
                titles = StrList::new(1024);
                slugs = StrList::new(1024);
                pos += 1;
                pos = skip_ws(body, pos);
                if pos < body.len() && body[pos] == b']' {
                    pos += 1;
                } else {
                    loop {
                        pos = skip_ws(body, pos);
                        let (mut title, mut slug): (&'static [u8], &'static [u8]) = (&[], &[]);
                        if pos < body.len() && body[pos] == b'{' {
                            pos += 1;
                            loop {
                                pos = skip_ws(body, pos);
                                if pos >= body.len() || body[pos] == b'}' {
                                    pos += 1;
                                    break;
                                }
                                let (k_bytes, k_next) = match decode_string(body, pos) {
                                    Some(v) => v,
                                    None => break,
                                };
                                let k = str_of(k_bytes);
                                pos = skip_ws(body, k_next);
                                if pos < body.len() && body[pos] == b':' {
                                    pos += 1;
                                }
                                pos = skip_ws(body, pos);
                                if pos < body.len() && body[pos] == b'"' {
                                    match decode_string(body, pos) {
                                        Some((vb, vn)) => {
                                            if k == "value" {
                                                title = vb;
                                            } else if k == "data" {
                                                slug = vb;
                                            }
                                            pos = vn;
                                        }
                                        None => break,
                                    }
                                } else {
                                    pos = skip_value(body, pos);
                                }
                                pos = skip_ws(body, pos);
                                if pos < body.len() && body[pos] == b',' {
                                    pos += 1;
                                    continue;
                                }
                                if pos < body.len() && body[pos] == b'}' {
                                    pos += 1;
                                    break;
                                }
                                if pos >= body.len() {
                                    break;
                                }
                            }
                        } else {
                            pos = skip_value(body, pos);
                        }
                        titles.push(title);
                        slugs.push(slug);
                        pos = skip_ws(body, pos);
                        if pos < body.len() && body[pos] == b',' {
                            pos += 1;
                            continue;
                        }
                        if pos < body.len() && body[pos] == b']' {
                            pos += 1;
                            break;
                        }
                        if pos >= body.len() {
                            break;
                        }
                    }
                }
            } else {
                trap(); // JS: throw new Error("bad search shape")
            }
        } else {
            pos = skip_value(body, pos);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < body.len() && body[pos] == b'}' {
            break;
        }
        if pos >= body.len() {
            break;
        }
    }
    (titles, slugs)
}

/// Cover for one search suggestion, resolved through the SAME extraction
/// the detail entry uses (`img.img-responsive` src containing
/// `/uploads/manga/`, then `fix_cover`): the autocomplete payload carries
/// no cover field (live-verified 2026-12-12: suggestions are `{value,
/// data}` only), so search items previously emitted no coverUrl and
/// rendered blank while browse/detail covers worked. Any failure
/// (refusal, blank body, no cover img) yields "" — the item still emits
/// with a placeholder cover. Never traps.
fn detail_cover(base: &str, slug: &str) -> &'static str {
    let url = arena_concat(&[base, "/manga/", slug, "/"]);
    let body = match fetch_opt(url) {
        Some(b) => b,
        None => return "",
    };
    if body
        .iter()
        .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
    {
        return "";
    }
    let doc = parse_doc(body, Some(url));
    let cover_imgs = select_attr(doc, "img.img-responsive", "src");
    for i in 0..cover_imgs.len() {
        let u = resolve_url(doc, cover_imgs.get_str(i));
        if u.contains("/uploads/manga/") {
            return fix_cover(base, u);
        }
    }
    ""
}

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("");
    let url = arena_concat(&[base, "/search?query=", encode_component(query)]);
    let body = match fetch_opt(url) {
        Some(b) => b,
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let (titles, slugs) = parse_suggestions(body);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    // Cover enrichment budget: one detail fetch per emitted item, capped
    // so a long suggestion list stays well inside the per-call fetch
    // quota (items past the cap emit with a blank cover, as before).
    let mut emitted = 0usize;
    for i in 0..titles.len() {
        let title: &'static str = titles.get_str(i).trim();
        let slug: &'static str = slugs.get_str(i).trim();
        if title.is_empty() || slug.is_empty() {
            continue;
        }
        let cover: &'static str = if emitted < 10 {
            detail_cover(base, slug)
        } else {
            ""
        };
        emitted += 1;
        if !first {
            w.push(b',');
        }
        first = false;
        w.s("{\"id\":");
        w.quoted(slug);
        w.s(",\"slug\":");
        w.quoted(slug);
        w.s(",\"title\":");
        w.quoted(title);
        w.s(",\"coverUrl\":");
        w.quoted(cover);
        w.push(b'}');
    }
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let chapter_url = ctx.chapter_url();
    let doc = parse_doc(fetch_get(chapter_url), Some(chapter_url));
    let data_srcs = select_attr(doc, "img", "data-src");
    let srcs = select_attr(doc, "img", "src");
    let n = core::cmp::max(data_srcs.len(), srcs.len());

    let mut seen = StrList::new(n);
    let mut urls = StrList::new(n);
    for i in 0..n {
        let mut raw: &'static str = data_srcs.get_str(i).trim();
        if raw.is_empty() {
            raw = srcs.get_str(i).trim();
        }
        if raw.is_empty() || starts_with_data_ci(raw) {
            continue;
        }
        let u = resolve_url(doc, raw);
        if !u.contains("/uploads/manga/") {
            continue;
        }
        if find_index(&seen, u).is_some() {
            continue;
        }
        seen.push(arena_copy(u.as_bytes()));
        urls.push(arena_copy(u.as_bytes()));
    }

    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(chapter_url);
        w.s("}}");
    }
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/manga-list"]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let names = select_text(doc, "a[href*=\"cat=\"]");
    let mut seen = StrList::new(names.len());
    let mut out = StrList::new(names.len());
    for i in 0..names.len() {
        let t: &'static str = names.get_str(i).trim();
        if t.is_empty() || find_index(&seen, t).is_some() {
            continue;
        }
        seen.push(arena_copy(t.as_bytes()));
        out.push(arena_copy(t.as_bytes()));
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
