// Home / search / browse / pages / genres entries, ported from
// MadaraBaseScraper entry-for-entry (see README.md for the probing vs
// mandatory-fetch dispositions and the adapter-structural notes).

use crate::cfg::{policy_referer, Cfg};
use crate::ctx::Ctx;
use crate::grid::{parse_latest, parse_manga_grid, parse_popular, seen_push, write_card, Cards};
use crate::helpers::{clean_text, encode_for_url, encode_header_url, form_encode};
use crate::host::{fetch_get_h, parse_doc, select_attr, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::text::upgrade_confined;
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

fn page_u64_text(page: i64) -> &'static str {
    let mut w = Writer::new(16);
    if page < 0 {
        w.push(b'-');
        w.num_u64(page.unsigned_abs());
    } else {
        w.num_u64(page as u64);
    }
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
            cards.urls.get_str(i),
        );
    }
}

fn cards_json(cards: &Cards) -> i64 {
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    write_cards(&mut w, cards, 0, cards.len());
    w.push(b']');
    w.packed()
}

// ─── Home ────────────────────────────────────────────────────────────────────

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let root = base.trim_end_matches('/');
    let url = arena_concat(&[root, "/"]);
    // Probing entry (freeze/host posture): a refused fetch degrades to
    // the empty home, never traps. Host CF recording stays host-side.
    let Some(body) = try_fetch_get_h(url, "{}") else {
        let mut w = Writer::new(64);
        w.s("{\"featured\":[],\"latest\":[],\"trending\":[]}");
        return w.packed();
    };
    let doc = parse_doc(body, Some(url));
    let popular = parse_popular(doc, url, base);
    let latest = parse_latest(doc, url, base);
    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    write_cards(&mut w, &popular, 0, core::cmp::min(popular.len(), 8));
    w.s("],\"latest\":[");
    let latest_take = core::cmp::min(latest.len(), 30);
    for i in 0..latest_take {
        if i > 0 {
            w.push(b',');
        }
        let time = latest.times.get_str(i);
        w.s("{\"mangaSlug\":");
        w.quoted(latest.slugs.get_str(i));
        w.s(",\"mangaTitle\":");
        w.quoted(latest.titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(latest.covers.get_str(i));
        w.s(",\"chapterNumber\":");
        w.number_parts(latest.negs.get_str(i) == "1", latest.ints.get_str(i), {
            let f = latest.fracs.get_str(i);
            if f.is_empty() {
                None
            } else {
                Some(f)
            }
        });
        w.s(",\"chapterUrl\":");
        w.quoted(latest.chapter_urls.get_str(i));
        w.s(",\"timeAgo\":");
        w.quoted(time);
        w.s(",\"isNew\":");
        let is_new = time.contains("ساعة")
            || time.contains("hour")
            || time.contains("دقيقة")
            || time.contains("minute")
            || time.contains("ثانية")
            || time.contains("second")
            || time.contains("لحظات")
            || time.contains("moments");
        w.s(if is_new { "true" } else { "false" });
        w.push(b'}');
    }
    w.s("],\"trending\":[");
    // trending = popular.distinctBy { id } (bare slug guest-side).
    let mut seen = StrList::new(popular.len());
    let mut first = true;
    for i in 0..popular.len() {
        let slug = popular.slugs.get_str(i);
        if seen_push(&mut seen, slug) {
            write_card(
                &mut w,
                first,
                slug,
                popular.titles.get_str(i),
                popular.covers.get_str(i),
                popular.urls.get_str(i),
            );
            first = false;
        }
    }
    w.s("]}");
    w.packed()
}

// ─── Search ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let root = base.trim_end_matches('/');
    let cfg = Cfg::from_ctx(ctx);
    let query = ctx.query.unwrap_or("");
    let encoded = form_encode(query);
    let page = ctx.page_i64();
    // Primary shape (base): probe, don't fail fast.
    let url1 = arena_concat(&[
        root,
        "/?s=",
        encoded,
        "&post_type=wp-manga&paged=",
        page_u64_text(page),
    ]);
    let primary_body = try_fetch_get_h(url1, "{}");
    let primary_failed = primary_body.is_none();
    if let Some(body) = primary_body {
        let doc = parse_doc(body, Some(url1));
        let cards = parse_manga_grid(doc, url1, base);
        if cards.len() > 0 {
            return cards_json(&cards);
        }
    }
    // listPath fallback shape (on throw OR empty primary).
    let url2: &'static str = if page <= 1 {
        arena_concat(&[root, cfg.list_path, "?s=", encoded])
    } else {
        arena_concat(&[
            root,
            cfg.list_path,
            "page/",
            page_u64_text(page),
            "/?s=",
            encoded,
        ])
    };
    if let Some(body) = try_fetch_get_h(url2, "{}") {
        let doc = parse_doc(body, Some(url2));
        let cards = parse_manga_grid(doc, url2, base);
        if cards.len() > 0 {
            return cards_json(&cards);
        }
    }
    if primary_failed {
        // Both shapes failed: trap so the LAST recorded import error is
        // the fallback's — hmm, base rethrows the PRIMARY failure. The
        // host records the first CF challenge of the call and the runner
        // converts it for this entry (CF_SURFACE), which is the typing
        // that matters most; for plain HTTP the recorded code is HTTP
        // either way. Trap (typed by the recorded code host-side).
        trap();
    }
    let mut w = Writer::new(16);
    w.s("[]");
    w.packed()
}

// ─── Browse ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let root = base.trim_end_matches('/');
    let cfg = Cfg::from_ctx(ctx);
    // browseManga sort mapping (base): status/type params are unused by
    // the Madara base and deliberately not threaded.
    let order: &'static str = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "views",
        "RATING" => "rating",
        "OLDEST" => "alphabet",
        _ => "latest",
    };
    let page = ctx.page_i64();
    let page_part: &'static str = if page <= 1 {
        arena_concat(&[root, cfg.list_path])
    } else {
        arena_concat(&[root, cfg.list_path, "page/", page_u64_text(page), "/"])
    };
    let mut url = arena_concat(&[page_part, "?m_orderby=", order]);
    if let Some(genre) = ctx.genre {
        if !genre.is_empty() {
            url = arena_concat(&[url, "&genre=", form_encode(genre)]);
        }
    }
    // Mandatory fetch in the base (throws) → trap on refusal. Browse is
    // not a CF-surface entry host-side, so a CF 403 here fails as the
    // recorded HTTP error rather than the typed challenge (README).
    let doc = parse_doc(fetch_get_h(url, "{}"), Some(url));
    let cards = parse_manga_grid(doc, url, base);
    cards_json(&cards)
}

// ─── Pages ───────────────────────────────────────────────────────────────────

const PAGES_IMG_SEL: &str =
    ".reading-content .page-break img, .reading-content img, .page-break img, img.wp-manga-chapter-img";

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let cfg = Cfg::from_ctx(ctx);
    // Document fetch carries Referer = origin root (base fetchDocument),
    // as the areascans guest does; mandatory — refusal traps typed.
    let referer = arena_concat(&[base.trim_end_matches('/'), "/"]);
    let doc_headers = headers_json(&[("Referer", referer)]);
    let doc = parse_doc(fetch_get_h(chapter_url, doc_headers), Some(chapter_url));
    let page_referer = encode_header_url(policy_referer(cfg.referer_policy, base, chapter_url));
    let data_srcs = select_attr(doc, PAGES_IMG_SEL, "data-src");
    let srcs = select_attr(doc, PAGES_IMG_SEL, "src");
    let mut seen = StrList::new(srcs.len());
    let mut out = StrList::new(srcs.len());
    for i in 0..srcs.len() {
        let data_raw = data_srcs.get_str(i).trim();
        let src_raw = srcs.get_str(i).trim();
        // Base chain: trimmed data-src (non-data:) first, else the
        // absolutised src (host-side) unless data:/readerarea.svg.
        let actual: &'static str = if !data_raw.is_empty() && !data_raw.starts_with("data:") {
            crate::helpers::to_static(data_raw)
        } else if !src_raw.is_empty()
            && !src_raw.starts_with("data:")
            && !src_raw.contains("readerarea.svg")
        {
            crate::helpers::to_static(src_raw)
        } else {
            continue;
        };
        let full = if actual.starts_with("http") {
            actual
        } else {
            // Host absolutisation already ran (parse base = chapter URL);
            // a still-relative value joins the base (absoluteUrl mirror).
            crate::helpers::absolute_url_base(chapter_url, actual)
        };
        let upgraded = upgrade_confined(base, full);
        if upgraded.is_empty() {
            continue;
        }
        let encoded = encode_for_url(upgraded);
        if encoded.is_empty()
            || encoded.contains("logo")
            || encoded.contains("avatar")
            || encoded.contains("loading")
            || encoded.contains("placeholder")
        {
            continue;
        }
        if seen_push(&mut seen, encoded) {
            out.push(arena_copy(encoded.as_bytes()));
        }
    }
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    for i in 0..out.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(out.get_str(i));
        if cfg.referer_policy != "none" {
            w.s(",\"headers\":{\"Referer\":");
            w.quoted(page_referer);
            w.s("}");
        }
        w.push(b'}');
    }
    w.push(b']');
    w.packed()
}

// ─── Genres ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let root = base.trim_end_matches('/');
    let cfg = Cfg::from_ctx(ctx);
    let url = arena_concat(&[root, cfg.list_path]);
    // Optional entry (freeze §1.4): probing degrade to empty success.
    let Some(body) = try_fetch_get_h(url, "{}") else {
        let mut w = Writer::new(16);
        w.s("[]");
        return w.packed();
    };
    let doc = parse_doc(body, Some(url));
    let texts = select_text(
        doc,
        "ul.genre-scroll-list li a, .genres-content a, .madara-dropdown .genre-item a",
    );
    let mut seen = StrList::new(texts.len());
    let mut out = StrList::new(texts.len());
    for i in 0..texts.len() {
        let t = clean_text(texts.get_str(i));
        if !t.is_empty() && seen_push(&mut seen, t) {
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
