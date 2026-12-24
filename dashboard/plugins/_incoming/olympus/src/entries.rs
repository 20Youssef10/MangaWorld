// List-like entries: home, browse, search, pages, genres.
// Ported entry-for-entry from OlympusScraper.kt (see README.md).

use crate::ctx::Ctx;
use crate::grid::{parse_grid, seen_push, write_item, GridItems, BOX_SEL};
use crate::helpers::{
    clean_text, encode_for_url, encode_header_url, first_num, fix_cover, form_encode,
    parse_full_num, parse_i64_full, preferred_at, slug_after_series, slug_from_href, to_static,
    type_from,
};
use crate::host::{fetch_get, fetch_get_h, parse_doc, select_attr, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

fn page_text(ctx: &Ctx) -> &'static str {
    let (neg, int_part, frac_part) = ctx.page_value();
    let mut w = Writer::new(16);
    w.number_parts(neg, int_part, frac_part);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

// ─── Home ────────────────────────────────────────────────────────────────────

/// Writes up to `limit` grid items as MangaItem JSON objects (home
/// featured/trending fallback shells; DTO shape is `write_item`'s).
fn write_grid_shell(w: &mut Writer, items: &GridItems, limit: usize, base: &str) {
    let take = core::cmp::min(limit, items.len());
    for i in 0..take {
        write_item(
            w,
            i == 0,
            items.slugs.get_str(i),
            items.titles.get_str(i),
            items.covers.get_str(i),
            base,
            items.statuses.get_str(i),
            items.types.get_str(i),
            items.latest_ints.get_str(i),
            items.urls.get_str(i),
        );
    }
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

    // Latest updates (builtin: first 40 boxes, skip incomplete cards,
    // distinctBy chapterUrl).
    let box_count = select_attr(doc, BOX_SEL, "class").len();
    let titles = select_text(doc, arena_concat(&[BOX_SEL, " .info h3"]));
    let links = select_attr(
        doc,
        arena_concat(&[BOX_SEL, " .imgu a[href*='/series/']"]),
        "href",
    );
    let img_ds = select_attr(doc, arena_concat(&[BOX_SEL, " .imgu img"]), "data-src");
    let img_lz = select_attr(doc, arena_concat(&[BOX_SEL, " .imgu img"]), "data-lazy-src");
    let img_srcs = select_attr(doc, arena_concat(&[BOX_SEL, " .imgu img"]), "src");
    let ch_hrefs = select_attr(
        doc,
        arena_concat(&[BOX_SEL, " .info a[href*='/series/']"]),
        "href",
    );
    let ch_texts = select_text(doc, arena_concat(&[BOX_SEL, " .info a[href*='/series/']"]));
    let post_on = select_text(
        doc,
        arena_concat(&[
            BOX_SEL,
            " .info ul li .post-on, ",
            BOX_SEL,
            " .info .post-on",
        ]),
    );
    let post_aligned = post_on.len() == box_count && box_count > 0;

    let take_boxes = core::cmp::min(box_count, 40);
    let mut l_slugs = StrList::new(take_boxes);
    let mut l_titles = StrList::new(take_boxes);
    let mut l_covers = StrList::new(take_boxes);
    let mut l_urls = StrList::new(take_boxes);
    let mut l_ints = StrList::new(take_boxes);
    let mut l_fracs = StrList::new(take_boxes);
    let mut l_times = StrList::new(take_boxes);
    let mut l_new = StrList::new(take_boxes);
    let mut seen_ch = StrList::new(take_boxes);
    let mut cursor = 0usize;
    for i in 0..take_boxes {
        // Builtin requires img, link and title elements per box.
        if i >= img_srcs.len() || i >= links.len() || i >= titles.len() {
            continue;
        }
        let href = links.get_str(i);
        let slug = slug_after_series(href);
        if slug.is_empty() {
            continue;
        }
        // Chapter anchor: first `.info a` at/after the cursor whose href is
        // /series/<slug>/<numeric> (builtin per-box scan).
        let needle = arena_concat(&["/series/", slug, "/"]);
        let mut found: Option<usize> = None;
        let mut j = cursor;
        while j < ch_hrefs.len() {
            let cand = ch_hrefs.get_str(j);
            if cand.contains(needle) {
                let seg = match cand.rfind('/') {
                    Some(idx) => &cand[idx + 1..],
                    None => cand,
                };
                if parse_full_num(seg).is_some() {
                    found = Some(j);
                    break;
                }
            }
            j += 1;
        }
        let fj = match found {
            Some(v) => v,
            None => continue,
        };
        cursor = fj + 1;
        let chapter_href = ch_hrefs.get_str(fj);
        // Number: href tail, else first number in the anchor text.
        let tail = chapter_href.trim_end_matches('/');
        let tail_seg = match tail.rfind('/') {
            Some(idx) => &tail[idx + 1..],
            None => tail,
        };
        let (n_int, n_frac) = match parse_full_num(tail_seg) {
            Some((neg, ip, fp, _)) => {
                let _ = neg;
                (ip, fp)
            }
            None => match first_num(ch_texts.get_str(fj)) {
                Some((ip, fp, _)) => (ip, fp),
                None => continue,
            },
        };
        if !seen_push(&mut seen_ch, chapter_href) {
            continue;
        }
        let time_text: &'static str = if post_aligned {
            clean_text(post_on.get_str(i))
        } else {
            ""
        };
        let is_new = time_text.contains("ساعة") || time_text.contains("hour");
        l_slugs.push(arena_copy(slug.as_bytes()));
        l_titles.push(arena_copy(clean_text(titles.get_str(i)).as_bytes()));
        l_covers.push(arena_copy(
            encode_for_url(preferred_at(i, (&img_ds, &img_lz, &img_srcs))).as_bytes(),
        ));
        l_urls.push(arena_copy(chapter_href.as_bytes()));
        l_ints.push(arena_copy(n_int.as_bytes()));
        l_fracs.push(arena_copy(n_frac.unwrap_or("").as_bytes()));
        l_times.push(arena_copy(time_text.as_bytes()));
        l_new.push(arena_copy(if is_new { b"1" } else { b"0" }));
    }

    // Popular manga (builtin: first 10 cards, distinctBy url).
    let pop_count = select_attr(
        doc,
        ".popular-manga .entry-box, .entry-box.entry-box-1",
        "class",
    )
    .len();
    let p_img_ds = select_attr(
        doc,
        ".popular-manga .entry-box img.best-img, .entry-box.entry-box-1 img.best-img",
        "data-src",
    );
    let p_img_lz = select_attr(
        doc,
        ".popular-manga .entry-box img.best-img, .entry-box.entry-box-1 img.best-img",
        "data-lazy-src",
    );
    let p_img_srcs = select_attr(
        doc,
        ".popular-manga .entry-box img.best-img, .entry-box.entry-box-1 img.best-img",
        "src",
    );
    let p_titles_a = select_text(
        doc,
        ".popular-manga .entry-box .entry-title a, .entry-box.entry-box-1 .entry-title a",
    );
    let p_titles_b = select_text(
        doc,
        ".popular-manga .entry-box h3 a, .entry-box.entry-box-1 h3 a",
    );
    let p_links_a = select_attr(
        doc,
        ".popular-manga .entry-box a.box, .entry-box.entry-box-1 a.box",
        "href",
    );
    let p_links_b = select_attr(
        doc,
        ".popular-manga .entry-box .entry-image a, .entry-box.entry-box-1 .entry-image a",
        "href",
    );
    let take_pop = core::cmp::min(pop_count, 10);
    let mut p_slugs = StrList::new(take_pop);
    let mut p_titles = StrList::new(take_pop);
    let mut p_covers = StrList::new(take_pop);
    let mut p_urls = StrList::new(take_pop);
    let mut seen_pop = StrList::new(take_pop);
    for i in 0..take_pop {
        if i >= p_img_srcs.len() {
            continue;
        }
        let title_raw = if i < p_titles_a.len() {
            p_titles_a.get_str(i)
        } else if i < p_titles_b.len() {
            p_titles_b.get_str(i)
        } else {
            continue;
        };
        let mut href: &'static str = "";
        if i < p_links_a.len() {
            href = p_links_a.get_str(i);
        }
        if href.is_empty() && i < p_links_b.len() {
            href = p_links_b.get_str(i);
        }
        if href.is_empty() {
            continue;
        }
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        if !seen_push(&mut seen_pop, href) {
            continue;
        }
        p_slugs.push(arena_copy(slug.as_bytes()));
        p_titles.push(arena_copy(clean_text(title_raw).as_bytes()));
        p_covers.push(arena_copy(
            encode_for_url(preferred_at(i, (&p_img_ds, &p_img_lz, &p_img_srcs))).as_bytes(),
        ));
        p_urls.push(arena_copy(href.as_bytes()));
    }

    // Home-markup hardening: the direct BOX/popular selectors above stay
    // primary (portal-verified live markup: .box x40 / popular x10). Only
    // when popular yields nothing — featured AND trending both empty —
    // fall back to parse_grid for those two shells (its Branch C reads
    // tx-cards if the home page ever migrates the way /search already
    // did). Latest keeps the box-derived list above untouched (tx-cards
    // carry no chapter href, so latest stays empty on a pure tx home).
    // Unreachable while current home markup lives.
    let grid_fallback = if p_slugs.len() == 0 {
        let items = parse_grid(doc);
        if items.len() > 0 {
            Some(items)
        } else {
            None
        }
    } else {
        None
    };

    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    match &grid_fallback {
        Some(items) => write_grid_shell(&mut w, items, 5, base),
        None => {
            let featured = core::cmp::min(p_slugs.len(), 5);
            for i in 0..featured {
                write_item(
                    &mut w,
                    i == 0,
                    p_slugs.get_str(i),
                    p_titles.get_str(i),
                    p_covers.get_str(i),
                    base,
                    "",
                    "",
                    "",
                    p_urls.get_str(i),
                );
            }
        }
    }
    w.s("],\"latest\":[");
    for i in 0..l_slugs.len() {
        if i > 0 {
            w.push(b',');
        }
        let manga_id = arena_concat(&["olympus_", l_slugs.get_str(i)]);
        w.s("{\"mangaId\":");
        w.quoted(manga_id);
        w.s(",\"mangaSlug\":");
        w.quoted(l_slugs.get_str(i));
        w.s(",\"mangaTitle\":");
        w.quoted(l_titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(fix_cover(base, l_covers.get_str(i)));
        w.s(",\"chapterNumber\":");
        let frac = l_fracs.get_str(i);
        w.number_parts(
            false,
            l_ints.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        w.s(",\"chapterUrl\":");
        w.quoted(l_urls.get_str(i));
        w.s(",\"timeAgo\":");
        w.quoted(l_times.get_str(i));
        w.s(",\"isNew\":");
        w.s(if l_new.get_str(i) == "1" {
            "true"
        } else {
            "false"
        });
        w.push(b'}');
    }
    w.s("],\"trending\":[");
    match &grid_fallback {
        Some(items) => write_grid_shell(&mut w, items, usize::MAX, base),
        None => {
            for i in 0..p_slugs.len() {
                write_item(
                    &mut w,
                    i == 0,
                    p_slugs.get_str(i),
                    p_titles.get_str(i),
                    p_covers.get_str(i),
                    base,
                    "",
                    "",
                    "",
                    p_urls.get_str(i),
                );
            }
        }
    }
    w.s("]}");
    w.packed()
}

// ─── Search / browse ─────────────────────────────────────────────────────────

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("").trim();
    // Site form contract (live-verified 2026-12-13): forms GET /search
    // with input name=keyword. The previous /?search= shape hit the
    // home-page widget search instead of the results page.
    let url = arena_concat(&[
        base,
        "/search?keyword=",
        form_encode(query),
        "&page=",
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
    let items = parse_grid(doc);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    for i in 0..items.len() {
        write_item(
            &mut w,
            i == 0,
            items.slugs.get_str(i),
            items.titles.get_str(i),
            items.covers.get_str(i),
            base,
            items.statuses.get_str(i),
            items.types.get_str(i),
            items.latest_ints.get_str(i),
            items.urls.get_str(i),
        );
    }
    w.push(b']');
    w.packed()
}

fn cmp_lower(a: &str, b: &str) -> i32 {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let n = core::cmp::min(ab.len(), bb.len());
    let mut i = 0usize;
    while i < n {
        let x = ab[i].to_ascii_lowercase();
        let y = bb[i].to_ascii_lowercase();
        if x != y {
            return if x < y { -1 } else { 1 };
        }
        i += 1;
    }
    if ab.len() == bb.len() {
        0
    } else if ab.len() < bb.len() {
        -1
    } else {
        1
    }
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let mut url = arena_concat(&[base, "/series?page=", page_text(ctx)]);
    if let Some(genre) = ctx.genre {
        if !genre.is_empty() {
            url = arena_concat(&[url, "&genre=", form_encode(genre)]);
        }
    }
    if let Some(status) = ctx.status {
        if status != "UNKNOWN" {
            let raw: &'static str = match status {
                "ONGOING" => "مستمرة",
                "COMPLETED" => "مكتمل",
                "HIATUS" => "متوقف",
                "CANCELLED" => "متروك",
                _ => "",
            };
            if !raw.is_empty() {
                url = arena_concat(&[url, "&state=", form_encode(raw)]);
            }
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
    let items = parse_grid(doc);
    let sort = ctx.sort.unwrap_or("LATEST");

    // Stable selection over the grid with the builtin's type filter and
    // applyBrowseSort (RATING reads ratings the grid never sets -> all
    // zero -> order unchanged, as in the builtin).
    let n = items.len();
    let pending = arena_alloc(n.max(1));
    for i in 0..n {
        unsafe {
            *pending.add(i) = 1;
        }
    }
    let type_filter = ctx.type_;
    let passes = |i: usize| -> bool {
        match type_filter {
            None => true,
            Some(t) => {
                let it = type_from(items.types.get_str(i));
                it == t || it == "UNKNOWN"
            }
        }
    };
    let latest_val = |i: usize| -> i64 {
        let s = items.latest_ints.get_str(i);
        if s.is_empty() {
            0
        } else {
            parse_i64_full(s).unwrap_or(0)
        }
    };
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut first = true;
    loop {
        let mut best: Option<usize> = None;
        for i in 0..n {
            let is_pending = unsafe { *pending.add(i) } == 1;
            if !is_pending || !passes(i) {
                continue;
            }
            match best {
                None => best = Some(i),
                Some(b) => {
                    let better = match sort {
                        "OLDEST" => cmp_lower(items.titles.get_str(i), items.titles.get_str(b)) < 0,
                        "POPULARITY" => latest_val(i) > latest_val(b),
                        _ => false,
                    };
                    if better {
                        best = Some(i);
                    }
                }
            }
        }
        let idx = match best {
            Some(v) => v,
            None => break,
        };
        unsafe {
            *pending.add(idx) = 0;
        }
        write_item(
            &mut w,
            first,
            items.slugs.get_str(idx),
            items.titles.get_str(idx),
            items.covers.get_str(idx),
            base,
            items.statuses.get_str(idx),
            items.types.get_str(idx),
            items.latest_ints.get_str(idx),
            items.urls.get_str(idx),
        );
        first = false;
    }
    w.push(b']');
    w.packed()
}

// ─── Chapter pages ───────────────────────────────────────────────────────────

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let chapter_url = ctx.chapter_url();
    let base = ctx.base();
    let referer = arena_concat(&[base, "/"]);
    let mut hw = Writer::new(256);
    hw.s("{\"Referer\":");
    hw.quoted(referer);
    hw.s("}");
    let headers = str_of(unsafe { core::slice::from_raw_parts(hw.ptr, hw.len) });
    let doc = parse_doc(fetch_get_h(chapter_url, headers), Some(chapter_url));

    let sel = ".reading-content .page-break img.manga-chapter-img, .reading-content img";
    let data_srcs = select_attr(doc, sel, "data-src");
    let lazy_srcs = select_attr(doc, sel, "data-lazy-src");
    let srcs = select_attr(doc, sel, "src");

    let mut seen = StrList::new(srcs.len());
    let mut urls = StrList::new(srcs.len());
    for i in 0..srcs.len() {
        let mut data: &'static str = data_srcs.get_str(i);
        if data.is_empty() {
            data = lazy_srcs.get_str(i);
        }
        // Builtin: non-blank data-src/data-lazy wins outright (even a
        // data: placeholder, which the next check drops); otherwise the
        // absolutised src. Host select_attr absolutises src/data-*.
        let chosen: &'static str = if !data.is_empty() {
            to_static(data.trim())
        } else {
            to_static(srcs.get_str(i).trim())
        };
        if chosen.is_empty() || chosen.starts_with("data:") {
            continue;
        }
        let u = encode_for_url(chosen);
        if u.is_empty() || u.starts_with("data:") {
            continue;
        }
        if !seen_push(&mut seen, u) {
            continue;
        }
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
        w.quoted(encode_header_url(chapter_url));
        w.s("}}");
    }
    w.push(b']');
    w.packed()
}

// ─── Genres ──────────────────────────────────────────────────────────────────

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/series"]);
    let doc = match try_fetch_get_h(url, "{}") {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let texts = select_text(doc, "a.subtitle[href*=\"genre\"]");
    let mut seen = StrList::new(texts.len());
    let mut out = StrList::new(texts.len());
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
