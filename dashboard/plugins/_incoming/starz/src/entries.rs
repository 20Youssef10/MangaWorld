// List-like entries: home (cards + btn-link latest + popular widget with
// the builtin's featured/trending derivation), pages, search, browse,
// genres. Ported from StarzScraper.kt (see README.md).

use crate::ctx::Ctx;
use crate::grid::{parse_grid, parse_home, seen_push, write_cards, Cards};
use crate::helpers::{
    absolute_url_base, clean_text, encode_for_header, encode_for_url, first_img_raw, fix_cover,
    form_encode, preferred_at, preferred_raw, to_static,
};
use crate::host::{fetch_get, fetch_get_h, parse_doc, select_attr, select_html, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::{arena_concat, arena_copy, str_of};

fn page_text(ctx: &Ctx) -> &'static str {
    let mut w = Writer::new(16);
    w.num_i64(ctx.page_i64());
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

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

// ─── Home ────────────────────────────────────────────────────────────────────

fn parse_popular(doc: i32, base: &str) -> Cards {
    // Builtin per widget item: first .popular-img img (required), first
    // a[href] link, title from .post-title a/.popular-title else the
    // link's title attr. Doc-wide parallel lists (uniform widget
    // markup; see README alignment note).
    let img_ds = select_attr(
        doc,
        ".widget-manga-recent .popular-item-wrap .popular-img img",
        "data-src",
    );
    let img_lz = select_attr(
        doc,
        ".widget-manga-recent .popular-item-wrap .popular-img img",
        "data-lazy-src",
    );
    let img_srcs = select_attr(
        doc,
        ".widget-manga-recent .popular-item-wrap .popular-img img",
        "src",
    );
    let links = select_attr(
        doc,
        ".widget-manga-recent .popular-item-wrap a[href]",
        "href",
    );
    let link_titles = select_attr(
        doc,
        ".widget-manga-recent .popular-item-wrap a[href]",
        "title",
    );
    let titles = select_text(
        doc,
        ".widget-manga-recent .popular-item-wrap .post-title a, .widget-manga-recent .popular-item-wrap .popular-title",
    );
    // Raw container HTML for un-encoded cover extraction (host lists
    // percent-encode non-ASCII paths; Jsoup abs:src stays raw).
    let containers = select_html(doc, ".widget-manga-recent .popular-item-wrap");
    let n = core::cmp::min(img_srcs.len(), links.len());
    let mut cards = Cards {
        slugs: StrList::new(n),
        titles: StrList::new(n),
        covers: StrList::new(n),
        urls: StrList::new(n),
        types: StrList::new(n),
    };
    for i in 0..n {
        let href = links.get_str(i);
        let slug = match crate::helpers::slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        let title: &'static str = if i < titles.len() {
            clean_text(titles.get_str(i))
        } else {
            clean_text(link_titles.get_str(i))
        };
        let cover_host = preferred_at(i, (&img_ds, &img_lz, &img_srcs));
        let cover: &'static str = if i < containers.len() {
            match first_img_raw(containers.get_str(i), None) {
                Some((ds, lz, sr)) => {
                    let r = preferred_raw(ds, lz, sr);
                    if r.is_empty() {
                        cover_host
                    } else {
                        absolute_url_base(base, r)
                    }
                }
                None => cover_host,
            }
        } else {
            cover_host
        };
        cards.slugs.push(arena_copy(slug.as_bytes()));
        cards.titles.push(arena_copy(title.as_bytes()));
        cards.covers.push(arena_copy(fix_cover(base, cover).as_bytes()));
        cards.urls.push(arena_copy(href.as_bytes()));
        cards.types.push(arena_copy(b""));
    }
    cards
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let doc = match try_fetch_get_h(base, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(64);
            w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
            return w.packed();
        }
    };
    let (cards, latest) = parse_home(doc, base);
    let popular = parse_popular(doc, base);

    // Builtin derivation: featured = popular.ifEmpty { mangaCards }.take(8),
    // trending = popular.ifEmpty { mangaCards }.take(20).
    let (feat_src, _use_popular) = if popular.len() > 0 {
        (&popular, true)
    } else {
        (&cards, false)
    };
    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    let featured_n = core::cmp::min(feat_src.len(), 8);
    write_cards(&mut w, feat_src, 0, featured_n);
    w.s("],\"latest\":[");
    let latest_n = core::cmp::min(latest.len(), 30);
    for i in 0..latest_n {
        if i > 0 {
            w.push(b',');
        }
        let manga_id = arena_concat(&["starz_", latest.slugs.get_str(i)]);
        w.s("{\"mangaId\":");
        w.quoted(manga_id);
        w.s(",\"mangaSlug\":");
        w.quoted(latest.slugs.get_str(i));
        w.s(",\"mangaTitle\":");
        w.quoted(latest.titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(latest.covers.get_str(i));
        w.s(",\"chapterNumber\":");
        let frac = latest.fracs.get_str(i);
        w.number_parts(
            false,
            latest.ints.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        w.s(",\"chapterUrl\":");
        w.quoted(latest.urls.get_str(i));
        w.s(",\"timeAgo\":\"\",\"isNew\":false}");
    }
    w.s("],\"trending\":[");
    let trending_n = core::cmp::min(feat_src.len(), 20);
    write_cards(&mut w, feat_src, 0, trending_n);
    w.s("]}");
    w.packed()
}

// ─── Search / browse ─────────────────────────────────────────────────────────

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[
        base,
        "/?s=",
        form_encode(ctx.query.unwrap_or("")),
        "&post_type=wp-manga&paged=",
        page_text(ctx),
    ]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let cards = parse_grid(doc, base);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    write_cards(&mut w, &cards, 0, cards.len());
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let order: &'static str = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "views",
        "RATING" => "rating",
        "OLDEST" => "alphabet",
        _ => "latest",
    };
    let page = ctx.page_i64();
    let mut url: &'static str = if page <= 1 {
        arena_concat(&[base, "/manga/?m_orderby=", order])
    } else {
        arena_concat(&[base, "/manga/page/", &page_text(ctx), "/?m_orderby=", order])
    };
    if let Some(genre) = ctx.genre {
        if !genre.trim().is_empty() {
            url = arena_concat(&[url, "&genre=", form_encode(genre)]);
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
    let cards = parse_grid(doc, base);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    write_cards(&mut w, &cards, 0, cards.len());
    w.push(b']');
    w.packed()
}

// ─── Chapter pages ───────────────────────────────────────────────────────────

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let referer = arena_concat(&[base, "/"]);
    let headers = headers_json(&[("Referer", referer)]);
    let doc = parse_doc(fetch_get_h(chapter_url, headers), Some(chapter_url));

    let sel = ".reading-content img[src], .reading-content img[data-src], .page-break img[src], .page-break img[data-src]";
    let data_srcs = select_attr(doc, sel, "data-src");
    let lazy_srcs = select_attr(doc, sel, "data-lazy-src");
    let srcs = select_attr(doc, sel, "src");

    let mut seen = StrList::new(srcs.len().max(1));
    let mut urls = StrList::new(srcs.len().max(1));
    for i in 0..srcs.len() {
        let mut data: &'static str = data_srcs.get_str(i);
        if data.is_empty() {
            data = lazy_srcs.get_str(i);
        }
        // Builtin: data-src/data-lazy wins outright (even a data:
        // placeholder, dropped below); otherwise abs:src (host src list
        // is already absolutised). Plain-src fallback only fires when
        // abs:src is blank/data:, where it is blank/data: too.
        let chosen: &'static str = if !data.is_empty() {
            to_static(data.trim())
        } else {
            to_static(srcs.get_str(i).trim())
        };
        if chosen.starts_with("data:") {
            continue;
        }
        let u = encode_for_url(chosen);
        if u.is_empty() || u.starts_with("data:") {
            continue;
        }
        if seen_push(&mut seen, u) {
            urls.push(arena_copy(u.as_bytes()));
        }
    }

    let referer_hdr = encode_for_header(chapter_url);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(referer_hdr);
        w.s("}}");
    }
    w.push(b']');
    w.packed()
}

// ─── Genres ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/manga/"]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let texts = select_text(doc, "ul.genre-scroll-list li a, .genres-content a");
    let mut seen = StrList::new(texts.len().max(1));
    let mut out = StrList::new(texts.len().max(1));
    for i in 0..texts.len() {
        let t = clean_text(texts.get_str(i));
        if t.is_empty() {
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
