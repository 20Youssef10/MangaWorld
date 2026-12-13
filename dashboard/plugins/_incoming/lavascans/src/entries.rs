// List-like entries: home, browse, search (with the base's listPath
// probe-fallback), genres. Probing entries degrade to empty successes on
// fetch refusal (wave-3 rule; the host's CF-surfacing for search still
// applies via the recorded import error). Search is the exception that
// mirrors the base exactly: a primary-shape failure falls through to the
// listPath shape, and when BOTH fail the primary failure traps typed
// (the base rethrows the primary exception, keeping CF solver-routed).

use crate::ctx::Ctx;
use crate::grid::{parse_manga_cards, seen_push, write_cards_range, Budget};
use crate::helpers::{clean_text, form_encode};
use crate::home::parse_home;
use crate::host::{log_line, parse_doc, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::{arena_concat, str_of, trap};

fn page_text(ctx: &Ctx) -> &'static str {
    let (neg, int_part, frac_part) = ctx.page_value();
    let mut w = Writer::new(16);
    w.number_parts(neg, int_part, frac_part);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

fn page_decimal(ctx: &Ctx) -> &'static str {
    let mut pw = Writer::new(16);
    pw.num_u64(ctx.page_i64().max(1) as u64);
    str_of(unsafe { core::slice::from_raw_parts(pw.ptr, pw.len) })
}

pub(crate) fn headers_json(pairs: &[(&str, &str)]) -> &'static str {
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

fn write_latest(
    w: &mut Writer,
    first: bool,
    prefix: &str,
    slug: &str,
    title: &str,
    cover: &str,
    chapter_url: &str,
    neg: bool,
    int_part: &str,
    frac_part: Option<&str>,
) {
    if !first {
        w.push(b',');
    }
    let manga_id = arena_concat(&[prefix, "_", slug]);
    w.s("{\"mangaId\":");
    w.quoted(manga_id);
    w.s(",\"mangaSlug\":");
    w.quoted(slug);
    w.s(",\"mangaTitle\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.s(",\"chapterNumber\":");
    w.number_parts(neg, int_part, frac_part);
    w.s(",\"chapterUrl\":");
    w.quoted(chapter_url);
    w.s(",\"timeAgo\":\"\"}");
}

// ─── Home ────────────────────────────────────────────────────────────────────

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let prefix = ctx.source_prefix();
    let doc = match try_fetch_get_h(base, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(64);
            w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
            return w.packed();
        }
    };
    log_line("info", "home: doc parsed");
    let mut budget = Budget { used: 1 };
    let rows = parse_home(doc, base, base, &mut budget);
    log_line("info", "home: rows parsed");
    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    let featured = core::cmp::min(rows.popular.len(), 8);
    write_cards_range(&mut w, &rows.popular, prefix, 0, featured);
    w.s("],\"latest\":[");
    let latest_n = core::cmp::min(rows.latest.len(), 30);
    for i in 0..latest_n {
        let frac = rows.latest.fracs.get_str(i);
        write_latest(
            &mut w,
            i == 0,
            prefix,
            rows.latest.slugs.get_str(i),
            rows.latest.titles.get_str(i),
            rows.latest.covers.get_str(i),
            rows.latest.chapter_urls.get_str(i),
            rows.latest.negs.get_str(i) == "1",
            rows.latest.ints.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
    }
    w.s("],\"trending\":[");
    write_cards_range(&mut w, &rows.popular, prefix, 0, rows.popular.len());
    w.s("]}");
    w.packed()
}

// ─── Browse ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let prefix = ctx.source_prefix();
    let order: &'static str = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "popular",
        "RATING" => "rating",
        "OLDEST" => "title",
        _ => "update",
    };
    let list_path = ctx.list_path();
    let mut url = arena_concat(&[base, list_path, "?order=", order, "&page=", page_text(ctx)]);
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
    let mut budget = Budget { used: 1 };
    let cards = parse_manga_cards(doc, base, base, &mut budget);
    log_line("info", "browse: cards parsed");
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    write_cards_range(&mut w, &cards, prefix, 0, cards.len());
    w.push(b']');
    w.packed()
}

// ─── Search ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let prefix = ctx.source_prefix();
    let query = ctx.query.unwrap_or("");
    let encoded = form_encode(query);
    let page = ctx.page_i64();
    let list_path = ctx.list_path();

    let primary_url: &'static str = if page <= 1 {
        arena_concat(&[base, "/?s=", encoded])
    } else {
        arena_concat(&[base, "/page/", page_decimal(ctx), "/?s=", encoded])
    };
    let fallback_url: &'static str = if page <= 1 {
        arena_concat(&[base, list_path, "?s=", encoded])
    } else {
        arena_concat(&[base, list_path, "page/", page_decimal(ctx), "/?s=", encoded])
    };

    let mut budget = Budget { used: 1 };
    let mut primary_failed = false;
    match try_fetch_get_h(primary_url, "{}") {
        Some(body) => {
            let doc = parse_doc(body, Some(primary_url));
            let cards = parse_manga_cards(doc, base, primary_url, &mut budget);
            if cards.len() > 0 {
                let mut w = Writer::new(32 * 1024);
                w.push(b'[');
                write_cards_range(&mut w, &cards, prefix, 0, cards.len());
                w.push(b']');
                return w.packed();
            }
        }
        None => {
            primary_failed = true;
        }
    }

    // listPath fallback (base: tried on primary throw OR empty results).
    budget.spend(1);
    if let Some(body) = try_fetch_get_h(fallback_url, "{}") {
        let doc = parse_doc(body, Some(fallback_url));
        let cards = parse_manga_cards(doc, base, fallback_url, &mut budget);
        if cards.len() > 0 {
            let mut w = Writer::new(32 * 1024);
            w.push(b'[');
            write_cards_range(&mut w, &cards, prefix, 0, cards.len());
            w.push(b']');
            return w.packed();
        }
    }

    if primary_failed {
        // Both shapes failed: the base rethrows the primary failure (CF
        // stays typed for solver routing). The guest traps; the runner
        // maps the recorded primary import error onto the exception.
        trap();
    }
    let mut w = Writer::new(16);
    w.s("[]");
    w.packed()
}

// ─── Genres ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, ctx.list_path()]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let texts = select_text(
        doc,
        ".quickfilter .genrez label, .advanced-search .genres label, ul.genrez li label",
    );
    let mut seen = StrList::new(texts.len());
    let mut out = StrList::new(texts.len());
    for i in 0..texts.len() {
        let t = clean_text(texts.get_str(i));
        if t.is_empty() {
            continue;
        }
        if seen_push(&mut seen, t) {
            out.push(crate::arena_copy(t.as_bytes()));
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
