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
    clean_text, contains_ci_ascii, find_sub, first_num, fix_cover, float_id_str, parse_full_num,
    replace_all, to_static,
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

/// Stellarsaber (FlavoUr theme) chapter rows — live-verified 2026-12-14
/// (`.volume-group a.chapter-item`, 36 rows; the `__items` variant is the
/// 2026-09-24 audit shape, kept as a harmless superset alternative).
/// Their number/title/date spans use `chapter-item__*` classes, read via
/// separate cursor lists below (core chip/date unions stay on
/// CHAPTER_PARTS so their selector lengths are unchanged).
const FLAVOR_CHAPTER_PARTS: &[&str] = &[
    ".volume-group a.chapter-item",
    ".volume-group__items > a.chapter-item",
    ".detail-content a.chapter-item",
];

const CHAPTER_PARTS_ALL: &[&str] = &[
    "#chapterlist > ul > li",
    ".eplister > ul > li",
    ".bxcl ul li",
    ".ch-list-grid .ch-item",
    ".chapters-list a.chapter-item",
    ".volume-group a.chapter-item",
    ".volume-group__items > a.chapter-item",
    ".detail-content a.chapter-item",
];

fn is_detail_shape(doc: i32) -> bool {
    let titles = select_html(
        doc,
        "h1.entry-title, h1.manga-title-large, .lh-title, .detail-info__title, h1",
    );
    if titles.is_empty() {
        return false;
    }
    let body = select_html(
        doc,
        "#chapterlist, .eplister, .ch-list-grid, .chapters-list, .entry-content, \
         .detail-content, .volume-group",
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
    paid: StrList,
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
        ".detail-poster img",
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
        ".detail-info__title",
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
         .lh-story-content, .manga-synopsis, .manga-description, #detail-desc, .detail-desc",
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
    // Sibling/inner lists computed once and shared with author/artist
    // extraction below (same uniform-list index assumption as status).
    let sib_sel = suffixed_union(status_parts, &[" + *"]);
    let sibs = select_text(doc, sib_sel);
    let inner_sel = suffixed_union(status_parts, &[" i", " a"]);
    let inners = select_text(doc, inner_sel);
    if let Some(m) = match_idx {
        if m < sibs.len() {
            status_text = clean_text(sibs.get_str(m));
        } else if m < inners.len() {
            status_text = clean_text(inners.get_str(m));
        } else {
            status_text = clean_text(rows.get_str(m));
        }
    }

    // Author/artist (full-metadata pass, 2026-12-14 reports): first
    // label-matched meta row; value = inner i/a text (tsinfo shape:
    // "المؤلف <i>name</i>"), else row text with the label stripped.
    // Unlike status, the sibling text is NOT used (it is the NEXT row).
    let meta_value = |keys: &[&str]| -> &'static str {
        for i in 0..rows.len() {
            let r = rows.get_str(i);
            let hit = keys
                .iter()
                .find(|k| r.contains(**k) || contains_ci_ascii(r, k));
            if let Some(key) = hit {
                if i < inners.len() {
                    let v = clean_text(inners.get_str(i));
                    if !v.is_empty() {
                        return v;
                    }
                }
                let cleaned = clean_text(r);
                return match find_sub(cleaned, key) {
                    Some(idx) => {
                        let mut rest = &cleaned[idx + key.len()..];
                        while let Some(stripped) =
                            rest.strip_prefix(':').or_else(|| rest.strip_prefix(' '))
                        {
                            rest = stripped;
                        }
                        clean_text(rest)
                    }
                    None => cleaned,
                };
            }
        }
        ""
    };
    let mut author_name = meta_value(&["المؤلف", "المؤلّف", "author"]);
    let mut artist_name = meta_value(&["الرسام", "الرسّام", "artist"]);

    // FlavoUr meta pairs (stellarsaber live-verified 2026-12-14):
    // `.detail-meta` holds classless structure as label/value span pairs
    // (`<span class="detail-meta__label">المؤلف</span>
    //  <span class="detail-meta__value">Koyama Hirokazu</span>` …;
    // الرسّام carries a shadda in the live markup). Index-aligned lists;
    // used only where the tsinfo extraction above yielded nothing, and
    // for status/type when those are still empty. Year (سنة الإصدار) has
    // no DTO field and is not emitted; rating is absent live (unchanged).
    let meta_labels = select_text(doc, ".detail-meta__label");
    let meta_values = select_text(doc, ".detail-meta__value");
    let flavor_pair = |keys: &[&str]| -> &'static str {
        for i in 0..meta_labels.len() {
            let lab = clean_text(meta_labels.get_str(i));
            if keys
                .iter()
                .any(|k| lab.contains(*k) || contains_ci_ascii(lab, k))
            {
                if i < meta_values.len() {
                    return clean_text(meta_values.get_str(i));
                }
                return "";
            }
        }
        ""
    };
    if author_name.is_empty() {
        author_name = flavor_pair(&["المؤلف", "المؤلّف", "author"]);
    }
    if artist_name.is_empty() {
        artist_name = flavor_pair(&["الرسام", "الرسّام", "artist"]);
    }
    if status_text.is_empty() {
        status_text = flavor_pair(&["الحالة", "status"]);
    }
    let flavor_type = flavor_pair(&["النوع", "type"]);
    // Diagnostic checkpoints (meta-extraction parity debugging).
    log_line(
        "info",
        if meta_labels.is_empty() {
            "meta: labels EMPTY"
        } else {
            "meta: labels ok"
        },
    );
    log_line("info", arena_concat(&["meta author=", author_name]));
    log_line(
        "info",
        arena_concat(&["meta label0=", meta_labels.get_str(0)]),
    );
    log_line(
        "info",
        arena_concat(&["meta value0=", meta_values.get_str(0)]),
    );

    // Rating: hijala `[itemprop=ratingValue]` content attr (fixture
    // goldens: content="9.9"), else its text; stellarsaber
    // `.detail-rating__score` text (2026-09-24 audit shape, absent on
    // the 2026-12-14 live sample — emits only when present).
    let mut rating: Option<(bool, &'static str, Option<&'static str>)> = None;
    let rv = select_attr(doc, "[itemprop=\"ratingValue\"]", "content");
    if !rv.get_str(0).is_empty() {
        if let Some((neg, ip, fp, _)) = parse_full_num(rv.get_str(0)) {
            rating = Some((neg, ip, fp));
        }
    }
    if rating.is_none() {
        let rt = select_text(doc, "[itemprop=\"ratingValue\"]");
        if let Some((ip, fp, _)) = first_num(rt.get_str(0)) {
            rating = Some((false, ip, fp));
        }
    }
    if rating.is_none() {
        let st = select_text(doc, ".detail-rating__score");
        if let Some((ip, fp, _)) = first_num(st.get_str(0)) {
            rating = Some((false, ip, fp));
        }
    }

    // Alternative titles (hijala `span.alternative`; stellarsaber
    // `.detail-info__alt-title`, live-verified 2026-12-14).
    let mut alt_titles = StrList::new(4);
    let mut seen_alt = StrList::new(4);
    for sel in [".alternative", ".detail-info__alt-title"] {
        let texts = select_text(doc, sel);
        for i in 0..texts.len() {
            let t = clean_text(texts.get_str(i));
            if !t.is_empty() && seen_push(&mut seen_alt, t) {
                alt_titles.push(arena_copy(t.as_bytes()));
            }
        }
    }

    log_line("info", "detail: status done");
    // Genres (base union, cleaned, distinct, blanks dropped).
    let genre_texts = select_text(
        doc,
        ".seriestugenre a, .wd-full .mgen > a, .genre-info a, ul.genrez li label, \
         .lh-meta-item a[href*='genre'], .manga-tags a, .lh-genres a, .detail-genres a",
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
    let mut type_: &'static str =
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
    if type_.is_empty() {
        type_ = flavor_type;
    }

    // Chapters (parallel lists; see file header). Row/href/attr lists use
    // the full part set (core + FlavoUr); chip/date subsequence lists stay
    // on the core parts (selector-length budget), with FlavoUr
    // number/title/date spans as separate cursor lists consumed only
    // when the core chip/date is absent for the row.
    let chap_sel = union_sel(CHAPTER_PARTS_ALL);
    let outer_hrefs = select_attr(doc, chap_sel, "href");
    let inner_hrefs = select_attr(doc, suffixed(CHAPTER_PARTS_ALL, " a[href]"), "href");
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
    let flavor_nums = select_text(
        doc,
        suffixed(FLAVOR_CHAPTER_PARTS, " .chapter-item__number"),
    );
    let flavor_titles = select_text(doc, suffixed(FLAVOR_CHAPTER_PARTS, " .chapter-item__title"));
    let flavor_dates = select_text(doc, suffixed(FLAVOR_CHAPTER_PARTS, " .chapter-item__date"));
    // Coin-locked rows (lavascans live 2026-12-14: `.ch-item.locked` +
    // data-coin="yes"; free rows are `.ch-item.free` + data-coin="no").
    // Both lists are index-aligned with outer_hrefs (same selector).
    let data_coin = select_attr(doc, chap_sel, "data-coin");
    let row_classes = select_attr(doc, chap_sel, "class");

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
        paid: StrList::new(cap),
    };
    let (mut inner_cur, mut chap_cur, mut date_cur) = (0usize, 0usize, 0usize);
    let (mut fnum_cur, mut ftitle_cur, mut fdate_cur) = (0usize, 0usize, 0usize);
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
        // FlavoUr spans: consumed only when the core chip/date is absent
        // for this row (theme pages are uniform; mixed pages approximate).
        let (fnum_present, fnum_text) = if !chap_present && fnum_cur < flavor_nums.len() {
            let t: &'static str = flavor_nums.get_str(fnum_cur);
            fnum_cur += 1;
            (true, t)
        } else {
            (false, "")
        };
        let (ftitle_present, ftitle_text) = if !chap_present && ftitle_cur < flavor_titles.len() {
            let t: &'static str = flavor_titles.get_str(ftitle_cur);
            ftitle_cur += 1;
            (true, t)
        } else {
            (false, "")
        };
        let (fdate_present, fdate_text) = if !date_present && fdate_cur < flavor_dates.len() {
            let t: &'static str = flavor_dates.get_str(fdate_cur);
            fdate_cur += 1;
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
                } else if fnum_present {
                    first_num(fnum_text)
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
        } else if ftitle_present {
            clean_text(ftitle_text)
        } else if fnum_present {
            let cleaned = clean_text(fnum_text);
            let replaced = replace_all(cleaned, "الفصل", "");
            replaced.trim()
        } else {
            ""
        };
        let show_title = (chap_present || ftitle_present || fnum_present) && !title_val.is_empty();

        let (dt_present, dt_clean, epoch) = if date_present {
            let c = clean_text(date_text_raw);
            (true, c, parse_arabic_date(c))
        } else if fdate_present {
            // FlavoUr relative dates ("منذ 4 أيام"): preserved as dateText,
            // epoch stays None (not the absolute shape parseArabicDate takes).
            let c = clean_text(fdate_text);
            (true, c, parse_arabic_date(c))
        } else {
            (false, "", None)
        };
        let is_paid =
            data_coin.get_str(i).trim() == "yes" || row_classes.get_str(i).contains("locked");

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
        cols.paid
            .push(arena_copy(if is_paid { b"1" } else { b"0" }));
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
    if !alt_titles.is_empty() {
        w.s(",\"alternativeTitles\":[");
        for i in 0..alt_titles.len() {
            if i > 0 {
                w.push(b',');
            }
            w.quoted(alt_titles.get_str(i));
        }
        w.push(b']');
    }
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
    if !author_name.is_empty() {
        w.s(",\"authorName\":");
        w.quoted(author_name);
    }
    if !artist_name.is_empty() {
        w.s(",\"artistName\":");
        w.quoted(artist_name);
    }
    if let Some((neg, ip, fp)) = rating {
        w.s(",\"rating\":");
        w.number_parts(neg, ip, fp);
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
        if cols.paid.get_str(idx) == "1" {
            w.s(",\"isPaid\":true");
        }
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
