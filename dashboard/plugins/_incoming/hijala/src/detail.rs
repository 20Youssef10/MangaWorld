// Detail entry (MangaReaderBaseScraper.getMangaDetail): progressive
// /manga/<slug>/ -> /<slug>/ probe with the base's detail-shape predicate,
// sequential cover/title selector priority (never a comma-union — Jsoup
// selectFirst on a union returns DOM order, the Madara-family logo-bug
// class), status/genres/type extraction, and the chapter ladder
// (data-num -> data-ch -> chapter chip -> URL tail) with the hijala
// ownership gate, empty-fallback, distinct-by-URL and stable descending
// sort. Chapter rows use doc-wide parallel lists with per-row cursors for
// the subsequence lists (inner anchors, chapter chips, dates): a
// fragment-per-row parse cannot serve hijala's 181-row lists under the
// 100-document per-call quota, and on uniform theme lists the cursors
// align exactly (alignment limits in README.md).

use crate::ctx::Ctx;
use crate::grid::{seen_push, suffixed, suffixed_union, union_sel};
use crate::helpers::{
    clean_text, contains_ci_ascii, first_num, fix_cover, float_id_str, parse_full_num, replace_all,
    to_static,
};
use crate::host::{
    fetch_get, log_line, parse_doc, resolve_url, select_attr, select_html, select_text,
    try_fetch_get_h,
};
use crate::json::{StrList, Writer};
use crate::mr::{
    hijala_owns_chapter, i64_to_str, last_segment_number_exact, parse_arabic_date, srcset_first,
};
use crate::{arena_concat, arena_copy};

const CHAPTER_PARTS: &[&str] = &[
    "#chapterlist > ul > li",
    ".eplister > ul > li",
    ".bxcl ul li",
    ".ch-list-grid .ch-item",
    ".chapters-list a.chapter-item",
];

fn is_detail_shape(doc: i32) -> bool {
    let titles = select_html(doc, "h1.entry-title, h1.manga-title-large, .lh-title, h1");
    if titles.is_empty() {
        return false;
    }
    let body = select_html(
        doc,
        "#chapterlist, .eplister, .ch-list-grid, .chapters-list, .entry-content",
    );
    !body.is_empty()
}

/// One cover candidate from an `<img>`'s attribute slots, mirroring the
/// base coverFrom priority: data-src, then src (host-absolutised, the
/// abs:src leg), then the srcset fallback. Returns the raw (possibly
/// relative srcset) candidate; the caller resolves + fixes the scheme.
fn cover_candidate(doc: i32, sel: &str) -> Option<&'static str> {
    let ds = select_attr(doc, sel, "data-src");
    let v = ds.get_str(0).trim();
    if !v.is_empty() && !v.starts_with("data:") {
        return Some(to_static(v));
    }
    let srcs = select_attr(doc, sel, "src");
    let s = srcs.get_str(0).trim();
    if !s.is_empty() && !s.starts_with("data:") && !s.contains("readerarea.svg") {
        return Some(to_static(s));
    }
    let dss = select_attr(doc, sel, "data-srcset");
    let ss = select_attr(doc, sel, "srcset");
    srcset_first(dss.get_str(0), ss.get_str(0))
}

struct ChapterCols {
    negs: StrList,
    ints: StrList,
    fracs: StrList,
    titles: StrList,
    has_title: StrList,
    dates: StrList,
    date_texts: StrList,
    has_date_text: StrList,
    urls: StrList,
}

impl ChapterCols {
    fn len(&self) -> usize {
        self.urls.len()
    }
    fn number_at(&self, i: usize) -> f64 {
        let mut v = 0.0f64;
        for &b in self.ints.get_str(i).as_bytes() {
            if b.is_ascii_digit() {
                v = v * 10.0 + (b - b'0') as f64;
            }
        }
        let mut frac = 0.0f64;
        let mut scale = 1.0f64;
        for &b in self.fracs.get_str(i).as_bytes() {
            if b.is_ascii_digit() {
                frac = frac * 10.0 + (b - b'0') as f64;
                scale *= 10.0;
            }
        }
        v += frac / scale;
        if self.negs.get_str(i) == "1" {
            -v
        } else {
            v
        }
    }
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let prefix = ctx.source_prefix();

    // Progressive probe (base: /manga/<slug>/ then /<slug>/, each via
    // runCatching.getOrNull — a failed probe falls through; the final
    // mandatory fetch traps typed on failure).
    let mut resolved_url: &'static str = "";
    let mut doc: i32 = 0;
    for path in ["/manga/", "/"] {
        let try_url = arena_concat(&[base, path, slug, "/"]);
        if let Some(body) = try_fetch_get_h(try_url, "{}") {
            log_line("info", "detail: probe fetch ok");
            let d = parse_doc(body, Some(try_url));
            log_line("info", "detail: probe parsed");
            let shape_ok = is_detail_shape(d);
            log_line("info", "detail: probe shape checked");
            if shape_ok {
                resolved_url = try_url;
                doc = d;
                break;
            }
        }
    }
    if doc == 0 {
        log_line("info", "detail: final fetch");
        let url = arena_concat(&[base, "/manga/", slug, "/"]);
        doc = parse_doc(fetch_get(url), Some(url));
        resolved_url = url;
    }
    log_line("info", "detail: doc resolved");

    // Cover: sequential selector priority (base coverFrom per selector).
    let mut cover: &'static str = "";
    for sel in [
        ".manga-info .thumb img",
        ".imgseries img",
        ".postbody img",
        ".thumb img",
        ".sorthumb img",
        ".lh-poster img",
        ".manga-poster img",
        "img.wp-post-image",
        ".bigcover img",
        ".manga-cover img",
        ".sb-cover img",
        ".hero-cover-area img",
        ".manga-cover-wrap img",
    ] {
        if let Some(raw) = cover_candidate(doc, sel) {
            let resolved = resolve_url(doc, raw);
            let fixed = fix_cover(base, resolved);
            if !fixed.is_empty() {
                cover = fixed;
                break;
            }
        }
    }
    if cover.is_empty() {
        // metaImageUrl fallback: og:image then twitter:image, first
        // trimmed non-data: value wins (base reads one value only).
        let mut meta_raw: &'static str = "";
        for sel in ["meta[property=og:image]", "meta[name=twitter:image]"] {
            let vals = select_attr(doc, sel, "content");
            let v = vals.get_str(0).trim();
            if !v.is_empty() && !v.starts_with("data:") {
                meta_raw = to_static(v);
                break;
            }
        }
        if !meta_raw.is_empty() {
            let resolved = resolve_url(doc, meta_raw);
            cover = fix_cover(base, resolved);
        }
    }

    // Title: sequential priority; og:title only when no h1 yields text.
    let mut title: &'static str = "";
    for sel in [
        "h1.entry-title",
        ".seriestucont h1",
        ".bigcontent .infox h1",
        ".lh-title",
        ".manga-title",
        "h1",
    ] {
        let texts = select_text(doc, sel);
        if !texts.is_empty() {
            let t = clean_text(texts.get_str(0));
            if !t.is_empty() {
                title = t;
                break;
            }
        }
    }
    if title.is_empty() {
        let vals = select_attr(doc, "meta[property=og:title]", "content");
        let t = clean_text(vals.get_str(0).trim());
        title = if t.is_empty() { slug } else { t };
    }

    log_line("info", "detail: cover+title done");
    let desc_texts = select_text(
        doc,
        ".entry-content, .seriestucont .seriestucontr .wd-full, div.description, \
         .lh-story-content, .manga-synopsis, .manga-description",
    );
    let description: &'static str = if desc_texts.is_empty() {
        ""
    } else {
        clean_text(desc_texts.get_str(0))
    };

    // Status: first matching row; sibling text wins when present (the
    // base's quirk — hijala's first row's sibling is the NEXT info row),
    // else the row's inner i/a text, else the row text. Sibling/inner
    // lists are subsequences consumed at the match index (uniform-list
    // assumption, README.md).
    let status_parts: &[&str] = &[".tsinfo div", ".infotable td", ".lh-meta-item"];
    let status_sel = union_sel(status_parts);
    let rows = select_text(doc, status_sel);
    let mut status_text: &'static str = "";
    let mut match_idx: Option<usize> = None;
    for i in 0..rows.len() {
        let r = rows.get_str(i);
        if r.contains("الحالة")
            || contains_ci_ascii(r, "status")
            || contains_ci_ascii(r, "ongoing")
            || contains_ci_ascii(r, "completed")
        {
            match_idx = Some(i);
            break;
        }
    }
    if let Some(m) = match_idx {
        let sib_sel = suffixed_union(status_parts, &[" + *"]);
        let sibs = select_text(doc, sib_sel);
        if m < sibs.len() {
            status_text = clean_text(sibs.get_str(m));
        } else {
            let inner_sel = suffixed_union(status_parts, &[" i", " a"]);
            let inners = select_text(doc, inner_sel);
            if m < inners.len() {
                status_text = clean_text(inners.get_str(m));
            } else {
                status_text = clean_text(rows.get_str(m));
            }
        }
    }

    log_line("info", "detail: status done");
    // Genres (base union, cleaned, distinct, blanks dropped).
    let genre_texts = select_text(
        doc,
        ".seriestugenre a, .wd-full .mgen > a, .genre-info a, ul.genrez li label, \
         .lh-meta-item a[href*='genre'], .manga-tags a",
    );
    let mut genres = StrList::new(genre_texts.len());
    let mut seen_genres = StrList::new(genre_texts.len());
    for i in 0..genre_texts.len() {
        let g = clean_text(genre_texts.get_str(i));
        if !g.is_empty() && seen_push(&mut seen_genres, g) {
            genres.push(arena_copy(g.as_bytes()));
        }
    }

    // Type (base body scan translated through MangaType.from literals).
    let body_texts = select_text(doc, "body");
    let body_text: &'static str = if body_texts.is_empty() {
        ""
    } else {
        body_texts.get_str(0)
    };
    let type_: &'static str =
        if body_text.contains("مانهوا كورية") || contains_ci_ascii(body_text, "manhwa") {
            "manhwa"
        } else if body_text.contains("مانهوا صينية") || contains_ci_ascii(body_text, "manhua")
        {
            "manhua"
        } else if body_text.contains("مانجا") || contains_ci_ascii(body_text, "manga") {
            "manga"
        } else {
            ""
        };

    // Chapters (parallel lists; see file header).
    let chap_sel = union_sel(CHAPTER_PARTS);
    let outer_hrefs = select_attr(doc, chap_sel, "href");
    let inner_hrefs = select_attr(doc, suffixed(CHAPTER_PARTS, " a[href]"), "href");
    let data_num = select_attr(doc, chap_sel, "data-num");
    let data_ch = select_attr(doc, chap_sel, "data-ch");
    let chap_elems = select_text(
        doc,
        suffixed_union(CHAPTER_PARTS, &[" .chapternum", " .ch-num"]),
    );
    let date_elems = select_text(
        doc,
        suffixed_union(CHAPTER_PARTS, &[" .chapterdate", " .ch-date", " .dt a"]),
    );

    log_line("info", "detail: chapter lists done");
    let cap = outer_hrefs.len();
    let mut cols = ChapterCols {
        negs: StrList::new(cap),
        ints: StrList::new(cap),
        fracs: StrList::new(cap),
        titles: StrList::new(cap),
        has_title: StrList::new(cap),
        dates: StrList::new(cap),
        date_texts: StrList::new(cap),
        has_date_text: StrList::new(cap),
        urls: StrList::new(cap),
    };
    let (mut inner_cur, mut chap_cur, mut date_cur) = (0usize, 0usize, 0usize);
    for i in 0..cap {
        // Consume this row's chip/date slots up-front (uniform assumption):
        // the base reads them per-row regardless of the number source.
        let (chap_present, chap_text) = if chap_cur < chap_elems.len() {
            let t: &'static str = chap_elems.get_str(chap_cur);
            chap_cur += 1;
            (true, t)
        } else {
            (false, "")
        };
        let (date_present, date_text_raw) = if date_cur < date_elems.len() {
            let t: &'static str = date_elems.get_str(date_cur);
            date_cur += 1;
            (true, t)
        } else {
            (false, "")
        };

        let href: &'static str = if !outer_hrefs.get_str(i).is_empty() {
            outer_hrefs.get_str(i)
        } else if inner_cur < inner_hrefs.len() {
            let h: &'static str = inner_hrefs.get_str(inner_cur);
            inner_cur += 1;
            h
        } else {
            continue;
        };

        let num = match parse_full_num(data_num.get_str(i)) {
            Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
            None => match parse_full_num(data_ch.get_str(i)) {
                Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
                None => match if chap_present {
                    first_num(chap_text)
                } else {
                    None
                } {
                    Some((ip, fp, _)) => Some((false, ip, fp)),
                    None => match last_segment_number_exact(href) {
                        Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
                        None => None,
                    },
                },
            },
        };
        let (neg, int_part, frac_part) = match num {
            Some(v) => v,
            None => continue,
        };

        let title_val: &'static str = if chap_present {
            let cleaned = clean_text(chap_text);
            let replaced = replace_all(cleaned, "الفصل", "");
            replaced.trim()
        } else {
            ""
        };
        let show_title = chap_present && !title_val.is_empty();

        let (dt_present, dt_clean, epoch) = if date_present {
            let c = clean_text(date_text_raw);
            (true, c, parse_arabic_date(c))
        } else {
            (false, "", None)
        };

        cols.negs.push(arena_copy(if neg { b"1" } else { b"0" }));
        cols.ints.push(arena_copy(int_part.as_bytes()));
        cols.fracs
            .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        cols.titles.push(arena_copy(title_val.as_bytes()));
        cols.has_title
            .push(arena_copy(if show_title { b"1" } else { b"0" }));
        let epoch_bytes: &'static [u8] = match epoch {
            Some(e) => i64_to_str(e).as_bytes(),
            None => &[],
        };
        cols.dates.push(arena_copy(epoch_bytes));
        cols.date_texts.push(arena_copy(dt_clean.as_bytes()));
        cols.has_date_text
            .push(arena_copy(if dt_present { b"1" } else { b"0" }));
        cols.urls.push(arena_copy(href.as_bytes()));
    }

    // Ownership gate (hijala only, config-present) with the base's
    // empty-fallback, then distinct-by-URL (first occurrence wins).
    let owned = ctx.ownership_enabled();
    let n = cols.len();
    let mut kept_any = false;
    let mut passes = |idx: usize| -> bool {
        if owned && !hijala_owns_chapter(slug, cols.urls.get_str(idx)) {
            return false;
        }
        true
    };
    if owned {
        for i in 0..n {
            if passes(i) {
                kept_any = true;
                break;
            }
        }
    }
    let mut order = StrList::new(n.max(1));
    let mut seen_urls = StrList::new(n.max(1));
    for i in 0..n {
        if owned && kept_any && !passes(i) {
            continue;
        }
        let u = cols.urls.get_str(i);
        if seen_push(&mut seen_urls, u) {
            // decimal index, arena-copied
            let mut buf = [0u8; 8];
            let mut w = 8usize;
            let mut v = i;
            if v == 0 {
                w = 7;
                buf[w] = b'0';
            }
            while v > 0 {
                w -= 1;
                buf[w] = b'0' + (v % 10) as u8;
                v /= 10;
            }
            order.push(arena_copy(&buf[w..]));
        }
    }
    let total = order.len();

    let mut w = Writer::new(64 * 1024);
    let detail_id = arena_concat(&[prefix, "_", slug]);
    w.s("{\"id\":");
    w.quoted(detail_id);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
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
    if !type_.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_);
    }
    if !status_text.is_empty() {
        w.s(",\"status\":");
        w.quoted(status_text);
    }
    w.s(",\"totalChapters\":");
    w.num_u64(total as u64);
    w.s(",\"chapters\":[");

    // Stable descending sort by number (selection; ties keep row order).
    let m = order.len();
    let pending = crate::arena_alloc(m.max(1));
    for i in 0..m {
        unsafe {
            *pending.add(i) = 1;
        }
    }
    let row_at = |k: usize, cols: &ChapterCols| -> usize {
        order
            .get_str(k)
            .bytes()
            .fold(0usize, |a, b| a * 10 + (b - b'0') as usize)
    };
    let mut first = true;
    loop {
        let mut best: Option<usize> = None;
        let mut best_val = 0.0f64;
        for k in 0..m {
            if unsafe { *pending.add(k) } == 0 {
                continue;
            }
            let v = cols.number_at(row_at(k, &cols));
            let better = match best {
                None => true,
                Some(_) => v > best_val,
            };
            if better {
                best = Some(k);
                best_val = v;
            }
        }
        let bk = match best {
            Some(v) => v,
            None => break,
        };
        unsafe {
            *pending.add(bk) = 0;
        }
        let idx = row_at(bk, &cols);
        if !first {
            w.push(b',');
        }
        first = false;
        let frac = cols.fracs.get_str(idx);
        let chap_id = arena_concat(&[
            slug,
            "_",
            float_id_str(
                cols.ints.get_str(idx),
                if frac.is_empty() { None } else { Some(frac) },
            ),
        ]);
        w.s("{\"id\":");
        w.quoted(chap_id);
        w.s(",\"number\":");
        w.number_parts(
            cols.negs.get_str(idx) == "1",
            cols.ints.get_str(idx),
            if frac.is_empty() { None } else { Some(frac) },
        );
        if cols.has_title.get_str(idx) == "1" {
            w.s(",\"title\":");
            w.quoted(cols.titles.get_str(idx));
        }
        w.s(",\"url\":");
        w.quoted(cols.urls.get_str(idx));
        if cols.has_date_text.get_str(idx) == "1" {
            let epoch_s = cols.dates.get_str(idx);
            if !epoch_s.is_empty() {
                w.s(",\"date\":");
                w.s(epoch_s);
            }
            w.s(",\"dateText\":");
            w.quoted(cols.date_texts.get_str(idx));
        }
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(resolved_url);
    w.s("}");
    log_line("info", "detail: done");
    w.packed()
}
