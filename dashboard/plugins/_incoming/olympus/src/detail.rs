// Detail entry (OlympusScraper.getMangaDetail): cover/title/genres/
// artist/description/status/type plus the chapter-card list with its
// bounded `?page=N` pagination merge (max 100 pages, break on an empty
// page or a page that adds no new chapter URL — builtin semantics).

use crate::ctx::Ctx;
use crate::helpers::{
    char_len, clean_text, contains_ci_ascii, contains_sub, encode_for_url, extract_views,
    fix_cover, float_id_str, parse_full_num, parse_i64_full, preferred_at,
};
use crate::host::{fetch_get, parse_doc, select_attr, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

struct Chapters {
    negs: StrList,
    ints: StrList,
    fracs: StrList,
    titles: StrList,
    has_title: StrList,
    urls: StrList,
    covers: StrList,
    dates: StrList, // "" = absent, else epoch-ms decimal
    date_texts: StrList,
    has_date_text: StrList,
    views: StrList, // "" = absent
}

impl Chapters {
    fn new(cap: usize) -> Self {
        Chapters {
            negs: StrList::new(cap),
            ints: StrList::new(cap),
            fracs: StrList::new(cap),
            titles: StrList::new(cap),
            has_title: StrList::new(cap),
            urls: StrList::new(cap),
            covers: StrList::new(cap),
            dates: StrList::new(cap),
            date_texts: StrList::new(cap),
            has_date_text: StrList::new(cap),
            views: StrList::new(cap),
        }
    }
    fn len(&self) -> usize {
        self.urls.len()
    }
    fn has_url(&self, url: &str) -> bool {
        for i in 0..self.urls.len() {
            if self.urls.get_str(i) == url {
                return true;
            }
        }
        false
    }
}

fn num_str(v: u64) -> &'static str {
    let mut w = Writer::new(24);
    w.num_u64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

fn parts_value(int_part: &str, frac_part: &str) -> f64 {
    let mut v = 0.0f64;
    for &b in int_part.as_bytes() {
        if b.is_ascii_digit() {
            v = v * 10.0 + (b - b'0') as f64;
        }
    }
    let mut frac = 0.0f64;
    let mut scale = 1.0f64;
    for &b in frac_part.as_bytes() {
        if b.is_ascii_digit() {
            frac = frac * 10.0 + (b - b'0') as f64;
            scale *= 10.0;
        }
    }
    v + frac / scale
}

/// Parses one detail page's `.chapter-card[data-number]` rows into the
/// merge lists. Returns (rows parsed before URL dedup, rows added).
fn collect_chapters(doc: i32, chapters: &mut Chapters) -> (usize, usize) {
    let sel = ".chapter-card[data-number]";
    let nums = select_attr(doc, sel, "data-number");
    let hrefs = select_attr(doc, arena_concat(&[sel, " a.chapter-link"]), "href");
    let titles = select_text(doc, arena_concat(&[sel, " .chapter-title"]));
    let covers = select_attr(doc, arena_concat(&[sel, " img.chapter-image"]), "src");
    let dates = select_attr(doc, sel, "data-date");
    let views = select_attr(doc, sel, "data-views");
    let date_texts = select_text(doc, arena_concat(&[sel, " .chapter-date span"]));

    let before = chapters.len();
    let mut raw = 0usize;
    for i in 0..nums.len() {
        let (neg, int_part, frac_part, value) = match parse_full_num(nums.get_str(i)) {
            Some(v) => v,
            None => continue,
        };
        let _ = value;
        if i >= hrefs.len() {
            continue;
        }
        let href = hrefs.get_str(i);
        // Locked/paid card (live fareeqx.com 2026-12-19): the buy-modal
        // anchor is href="#" (host absolutises it to "<series-url>#"),
        // which would otherwise emit the series page itself as a bogus
        // chapter URL. Skip fragment-only hrefs entirely.
        if href == "#" || href.ends_with('#') {
            continue;
        }
        raw += 1;
        if chapters.has_url(href) {
            continue;
        }
        // Cap guard: never push past the arena — StrList::push traps on
        // overflow, which would lose the whole detail call. Reaching this
        // means the server returned more distinct cards/page than the
        // live 40/page contract across the <=100-page budget; the host
        // ceiling is 4,096 anyway (see the Chapters::new note below).
        if chapters.len() >= chapters.urls.cap {
            break;
        }
        let has_title = i < titles.len();
        let title: &'static str = if has_title {
            clean_text(titles.get_str(i))
        } else {
            ""
        };
        let cover: &'static str = if i < covers.len() {
            encode_for_url(covers.get_str(i))
        } else {
            ""
        };
        let date_str: &'static str = if i < dates.len() {
            match parse_i64_full(dates.get_str(i)) {
                Some(secs) => match secs.checked_mul(1000) {
                    Some(ms) => {
                        let mut w = Writer::new(24);
                        if ms < 0 {
                            w.s("-");
                            w.num_u64((-ms) as u64);
                        } else {
                            w.num_u64(ms as u64);
                        }
                        str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
                    }
                    None => "",
                },
                None => "",
            }
        } else {
            ""
        };
        let view_str: &'static str = if i < views.len() {
            match parse_i64_full(views.get_str(i)) {
                Some(v) => {
                    let mut w = Writer::new(24);
                    if v < 0 {
                        w.s("-");
                        w.num_u64((-v) as u64);
                    } else {
                        w.num_u64(v as u64);
                    }
                    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
                }
                None => "",
            }
        } else {
            ""
        };
        chapters
            .negs
            .push(arena_copy(if neg { b"1" } else { b"0" }));
        chapters.ints.push(arena_copy(int_part.as_bytes()));
        chapters
            .fracs
            .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        chapters.titles.push(arena_copy(title.as_bytes()));
        chapters
            .has_title
            .push(arena_copy(if has_title { b"1" } else { b"0" }));
        chapters.urls.push(arena_copy(href.as_bytes()));
        chapters.covers.push(arena_copy(cover.as_bytes()));
        chapters.dates.push(arena_copy(date_str.as_bytes()));
        if i < date_texts.len() {
            chapters
                .date_texts
                .push(arena_copy(clean_text(date_texts.get_str(i)).as_bytes()));
            chapters.has_date_text.push(arena_copy(b"1"));
        } else {
            chapters.date_texts.push(arena_copy(b""));
            chapters.has_date_text.push(arena_copy(b"0"));
        }
        chapters.views.push(arena_copy(view_str.as_bytes()));
    }
    (raw, chapters.len() - before)
}

fn first_preferred(doc: i32, sel: &str) -> &'static str {
    let ds = select_attr(doc, sel, "data-src");
    if ds.is_empty() {
        return "";
    }
    let lz = select_attr(doc, sel, "data-lazy-src");
    let srcs = select_attr(doc, sel, "src");
    preferred_at(0, (&ds, &lz, &srcs))
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/series/", slug]);
    let doc = parse_doc(fetch_get(url), Some(base));

    // Cover: img[alt="Manga Image"], else the shadow-sm chain (builtin
    // lazySrc cascade over each single element, in order).
    let mut cover = first_preferred(doc, "img[alt=\"Manga Image\"]");
    if cover.is_empty() {
        cover = first_preferred(doc, ".text-right img.shadow-sm, .shadow-sm");
    }

    // Title: first h1, else .author-info-title h6/.title, else the slug.
    let h1s = select_text(doc, "h1");
    let title: &'static str = if !h1s.is_empty() {
        clean_text(h1s.get_str(0))
    } else {
        let alt = select_text(doc, ".author-info-title h6, .title");
        if !alt.is_empty() {
            clean_text(alt.get_str(0))
        } else {
            slug
        }
    };

    let genre_texts = select_text(doc, ".review-author-info a.subtitle");
    let mut genres = StrList::new(genre_texts.len());
    for i in 0..genre_texts.len() {
        let g = clean_text(genre_texts.get_str(i));
        if !g.is_empty() {
            genres.push(arena_copy(g.as_bytes()));
        }
    }

    // Artist: the `.full-list-info` row whose first <small> names the
    // label; value is that row's second <small> (doc-wide smalls are in
    // row order on this markup — see README alignment note).
    let smalls = select_text(doc, ".full-list-info small");
    let mut artist: &'static str = "";
    for i in 0..smalls.len() {
        if smalls.get_str(i).contains("الرسام") {
            if i + 1 < smalls.len() {
                let v = clean_text(smalls.get_str(i + 1));
                if !v.is_empty() {
                    artist = v;
                }
            }
            break;
        }
    }

    // Description: first substantial paragraph without a URL in it.
    let ps = select_text(doc, "p");
    let mut description: &'static str = "";
    for i in 0..ps.len() {
        let t = ps.get_str(i);
        if char_len(t) > 30 && !contains_sub(t, "http") {
            description = clean_text(t);
            break;
        }
    }

    let info_texts = select_text(doc, ".col-md-9");
    let info_text: &'static str = if info_texts.is_empty() {
        ""
    } else {
        info_texts.get_str(0)
    };
    let status: &'static str = if info_text.contains("مستمرة") || info_text.contains("مستمر")
    {
        "ongoing"
    } else if info_text.contains("مكتملة") || info_text.contains("مكتمل") {
        "completed"
    } else {
        ""
    };
    let type_: &'static str =
        if info_text.contains("مانهوا") || contains_ci_ascii(info_text, "manhwa") {
            "manhwa"
        } else if info_text.contains("مانجا") || contains_ci_ascii(info_text, "manga") {
            "manga"
        } else if contains_ci_ascii(info_text, "manhua") {
            "manhua"
        } else {
            ""
        };

    // Guest merge bound: arena 4,096 = the host ceiling
    // (ScriptResultMapping MAX_ITEMS = 4,096, applied via take(MAX_ITEMS)).
    // Under the live 40-chapters/page contract (p1/p2 fixtures: 40 cards
    // each) the <=100-page budget below pushes at most 4,000 distinct
    // rows — inside the arena; collect_chapters stops at the cap instead
    // of trapping if a server ever deviates from that contract.
    let mut chapters = Chapters::new(4096);
    collect_chapters(doc, &mut chapters);

    // Total from the enhanced-chapters h5 (all digits glued, builtin rule).
    let h5s = select_text(doc, ".enhanced-chapters-section h5");
    let mut total_from_h5: Option<u64> = None;
    if !h5s.is_empty() {
        let mut v: u64 = 0;
        let mut any = false;
        for &b in h5s.get_str(0).as_bytes() {
            if b.is_ascii_digit() {
                any = true;
                v = v.saturating_mul(10).saturating_add((b - b'0') as u64);
            }
        }
        if any {
            total_from_h5 = Some(v);
        }
    }

    // Pagination budget (builtin): max(pagination links, ceil(total/40)),
    // capped at 100 pages; pages merge until one adds nothing.
    let page_links = select_text(
        doc,
        "ul.pagination a.page-link, ul.pagination span.page-link",
    );
    let mut pag_max: u64 = 1;
    for i in 0..page_links.len() {
        if let Some(v) = parse_i64_full(page_links.get_str(i)) {
            if v > pag_max as i64 {
                pag_max = v as u64;
            }
        }
    }
    let pages_from_total = match total_from_h5 {
        Some(t) => (t + 39) / 40,
        None => 1,
    };
    let max_page = core::cmp::min(core::cmp::max(pag_max, pages_from_total), 100);
    let mut page_num: u64 = 2;
    while page_num <= max_page {
        let page_url = arena_concat(&[url, "?page=", num_str(page_num)]);
        let body = match try_fetch_get_h(page_url, "{}") {
            Some(b) => b,
            None => break,
        };
        // Builtin tolerance (fetchDocument failures are caught and break
        // the loop): an empty/whitespace probe body must end pagination
        // the same way. The host mw_parse refuses blank HTML as a bridge
        // error, which would trap the whole detail call — so treat a
        // blank body as the empty page it is (0 chapters -> break below
        // would never be reached through parse_doc).
        if body
            .iter()
            .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
        {
            break;
        }
        let page_doc = parse_doc(body, Some(page_url));
        let (raw, added) = collect_chapters(page_doc, &mut chapters);
        if raw == 0 || added == 0 {
            break;
        }
        page_num += 1;
    }

    // Views over the whole body text (builtin ScraperText.extractViews).
    let bodies = select_text(doc, "body");
    let views: &'static str = if bodies.is_empty() {
        ""
    } else {
        match extract_views(bodies.get_str(0)) {
            Some(v) => v,
            None => "",
        }
    };

    let total_chapters = match total_from_h5 {
        Some(t) => t,
        None => chapters.len() as u64,
    };

    // Stable descending sort by chapter number (selection: first maximum
    // each round, ties keep builtin insertion order).
    let n = chapters.len();
    let pending = arena_alloc(n.max(1));
    for i in 0..n {
        unsafe {
            *pending.add(i) = 1;
        }
    }
    let mut order = StrList::new(n);
    loop {
        let mut best: Option<usize> = None;
        let mut best_val = 0.0f64;
        for i in 0..n {
            if unsafe { *pending.add(i) } == 0 {
                continue;
            }
            let v = parts_value(chapters.ints.get_str(i), chapters.fracs.get_str(i));
            let v = if chapters.negs.get_str(i) == "1" {
                -v
            } else {
                v
            };
            match best {
                None => {
                    best = Some(i);
                    best_val = v;
                }
                Some(_) => {
                    if v > best_val {
                        best = Some(i);
                        best_val = v;
                    }
                }
            }
        }
        match best {
            Some(idx) => {
                unsafe {
                    *pending.add(idx) = 0;
                }
                order.push(arena_copy(num_str(idx as u64).as_bytes()));
            }
            None => break,
        }
    }

    let mut w = Writer::new(64 * 1024);
    let detail_id = arena_concat(&["olympus_", slug]);
    w.s("{\"id\":");
    w.quoted(detail_id);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(fix_cover(base, cover));
    if !artist.is_empty() {
        w.s(",\"artistName\":");
        w.quoted(artist);
    }
    w.s(",\"description\":");
    w.quoted(description);
    w.s(",\"genres\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"tags\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.push(b']');
    if !status.is_empty() {
        w.s(",\"status\":");
        w.quoted(status);
    }
    if !type_.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_);
    }
    if !views.is_empty() {
        w.s(",\"views\":");
        w.quoted(views);
    }
    w.s(",\"totalChapters\":");
    w.num_u64(total_chapters);
    w.s(",\"chapters\":[");
    for oi in 0..order.len() {
        let idx = match parse_i64_full(order.get_str(oi)) {
            Some(v) => v as usize,
            None => continue,
        };
        if oi > 0 {
            w.push(b',');
        }
        let frac = chapters.fracs.get_str(idx);
        let chap_id = arena_concat(&[
            slug,
            "_",
            float_id_str(
                chapters.ints.get_str(idx),
                if frac.is_empty() { None } else { Some(frac) },
            ),
        ]);
        w.s("{\"id\":");
        w.quoted(chap_id);
        w.s(",\"number\":");
        w.number_parts(
            chapters.negs.get_str(idx) == "1",
            chapters.ints.get_str(idx),
            if frac.is_empty() { None } else { Some(frac) },
        );
        if chapters.has_title.get_str(idx) == "1" {
            w.s(",\"title\":");
            w.quoted(chapters.titles.get_str(idx));
        }
        w.s(",\"url\":");
        w.quoted(chapters.urls.get_str(idx));
        w.s(",\"coverUrl\":");
        w.quoted(chapters.covers.get_str(idx));
        let date = chapters.dates.get_str(idx);
        if !date.is_empty() {
            w.s(",\"date\":");
            w.s(date);
        }
        if chapters.has_date_text.get_str(idx) == "1" {
            w.s(",\"dateText\":");
            w.quoted(chapters.date_texts.get_str(idx));
        }
        let view = chapters.views.get_str(idx);
        if !view.is_empty() {
            w.s(",\"views\":");
            w.s(view);
        }
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(url);
    w.s("}");
    w.packed()
}
