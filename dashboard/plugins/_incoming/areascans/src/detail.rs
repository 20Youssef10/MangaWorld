// Detail entry (AreaScansScraper.getMangaDetail): poster cover (with the
// style url() fallback), title, synopsis, .info-row metadata
// (author/artist/status), language-derived type, genre tags, and the
// chapter rows with colliding numbers preserved (distinct by URL only).

use crate::ctx::Ctx;
use crate::grid::seen_push;
use crate::helpers::{
    char_len, clean_text, contains_ci_ascii, find_sub, first_num, float_id_str,
    fix_cover, last_segment_number, parse_full_num, preferred_at, replace_all, status_from,
    to_static,
};
use crate::host::{fetch_get, parse_doc, select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, arena_copy};

/// Extracts the URL from a CSS `url(...)` in a style attribute (the
/// builtin's regex: `url\((?:['"]?)([^'")]+)(?:['"]?)\)`).
fn style_url(style: &str) -> &'static str {
    let idx = match find_sub(style, "url(") {
        Some(v) => v,
        None => return "",
    };
    let rest = &style[idx + 4..];
    let bytes = rest.as_bytes();
    if !bytes.is_empty() && (bytes[0] == b'"' || bytes[0] == b'\'') {
        let q = bytes[0] as char;
        let inner = &rest[1..];
        return match inner.find(q) {
            Some(end) => to_static(&inner[..end]),
            None => "",
        };
    }
    let mut end = 0usize;
    while end < bytes.len() && bytes[end] != b')' && bytes[end] != b'"' && bytes[end] != b'\'' {
        end += 1;
    }
    to_static(&rest[..end])
}

struct ChapterLists {
    negs: StrList,
    ints: StrList,
    fracs: StrList,
    titles: StrList,
    has_title: StrList,
    urls: StrList,
}

impl ChapterLists {
    fn len(&self) -> usize {
        self.urls.len()
    }
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/manga/", slug, "/"]);
    let doc = parse_doc(fetch_get(url), Some(base));

    // Cover: first poster/backdrop element, preferred image URL, else its
    // style url() (builtin order).
    let cover_sel = ".manga-poster img, .hero-backdrop, .header-bg img";
    let c_ds = select_attr(doc, cover_sel, "data-src");
    let c_lz = select_attr(doc, cover_sel, "data-lazy-src");
    let c_srcs = select_attr(doc, cover_sel, "src");
    let c_styles = select_attr(doc, cover_sel, "style");
    let mut cover: &'static str = "";
    if !c_srcs.is_empty() {
        cover = fix_cover(base, preferred_at(0, (&c_ds, &c_lz, &c_srcs)));
    }
    if cover.is_empty() && !c_styles.is_empty() {
        cover = style_url(c_styles.get_str(0));
    }

    let title_texts = select_text(doc, ".manga-title-large, .manga-title, h1");
    let title: &'static str = if title_texts.is_empty() {
        slug
    } else {
        clean_text(title_texts.get_str(0))
    };

    let desc_texts = select_text(
        doc,
        ".story-text p, .story-text, .manga-synopsis, .manga-description",
    );
    let description: &'static str = if desc_texts.is_empty() {
        ""
    } else {
        clean_text(desc_texts.get_str(0))
    };

    // .info-row label/value pairs: labels are each row's first child,
    // values are the row text with that label prefix stripped, cleaned.
    let rows = select_text(doc, ".info-row");
    let labels = select_text(doc, ".info-row > :first-child");
    let info_value = |i: usize| -> &'static str {
        let row = rows.get_str(i);
        let label: &'static str = if i < labels.len() {
            labels.get_str(i).trim()
        } else {
            ""
        };
        let v: &str = if !label.is_empty() {
            match row.strip_prefix(label) {
                Some(rest) => rest,
                None => row,
            }
        } else {
            row
        };
        clean_text(v)
    };
    // First label match wins; an "Unknown"/blank value there yields None
    // (builtin takeIf semantics — no fall-through to later rows).
    let info_contains = |keys: &[&str]| -> Option<&'static str> {
        for i in 0..rows.len() {
            let lab: &'static str = if i < labels.len() {
                labels.get_str(i)
            } else {
                ""
            };
            let hit = keys
                .iter()
                .any(|k| lab.contains(*k) || contains_ci_ascii(lab, k));
            if hit {
                let v = info_value(i);
                if !v.is_empty() && !v.eq_ignore_ascii_case("Unknown") {
                    return Some(v);
                }
                return None;
            }
        }
        None
    };

    let status_texts = select_text(
        doc,
        ".meta-tag:contains(مستمرة), .meta-tag:contains(مكتملة), .badge.status",
    );
    let status_text: &'static str = if status_texts.is_empty() {
        ""
    } else {
        clean_text(status_texts.get_str(0))
    };
    let status_raw: &'static str = if status_from(status_text) != "UNKNOWN" {
        status_text
    } else {
        match info_contains(&["status", "الحالة"]) {
            Some(v) => v,
            None => "",
        }
    };
    let author = info_contains(&["author", "المؤلف"]);
    let artist = info_contains(&["artist", "الرسام"]);

    // Genres: filter-tags and non-status meta-tags, short non-team labels.
    let genre_texts = select_text(
        doc,
        ".filter-tag, .meta-tag:not(:contains(مستمرة)):not(:contains(مكتملة))",
    );
    let mut genres = StrList::new(genre_texts.len());
    let mut seen_genres = StrList::new(genre_texts.len());
    for i in 0..genre_texts.len() {
        let g = clean_text(genre_texts.get_str(i));
        let n = char_len(g);
        if n < 2 || n > 20 || g.contains("فريق") {
            continue;
        }
        if seen_push(&mut seen_genres, g) {
            genres.push(arena_copy(g.as_bytes()));
        }
    }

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

    // Chapters (builtin selector union; per row: self-link or first inner
    // anchor; number from data-ch, .chap-num, link text, or URL tail).
    // NOTE: a suffix appended to a comma-union binds only to the LAST
    // alternative, so the inner/chap-num selectors are rebuilt per
    // alternative (suffixed()).
    const SEL_PARTS: &[&str] = &[
        "#chapters-list-container .chapter-item.ch-item",
        ".chapters-list .chapter-item.ch-item",
        ".chapters-list a.chapter-item",
        ".chapters-list a[href]",
        ".chapters-list .chapter-row",
    ];
    fn suffixed(parts: &[&str], suffix: &str) -> &'static str {
        let mut s = arena_concat(&[parts[0], suffix]);
        for p in &parts[1..] {
            s = arena_concat(&[s, ", ", p, suffix]);
        }
        s
    }
    let sel = suffixed(SEL_PARTS, "");
    let outer_hrefs = select_attr(doc, sel, "href");
    let inner_hrefs = select_attr(doc, suffixed(SEL_PARTS, " a[href]"), "href");
    let data_ch = select_attr(doc, sel, "data-ch");
    let outer_texts = select_text(doc, sel);
    let chap_nums = select_text(doc, suffixed(SEL_PARTS, " .chap-num"));

    let cap = outer_hrefs.len();
    let mut chapters = ChapterLists {
        negs: StrList::new(cap),
        ints: StrList::new(cap),
        fracs: StrList::new(cap),
        titles: StrList::new(cap),
        has_title: StrList::new(cap),
        urls: StrList::new(cap),
    };
    let mut seen_urls = StrList::new(cap);
    let mut inner_cursor = 0usize;
    let mut num_cursor = 0usize;
    for i in 0..cap {
        let href: &'static str = if !outer_hrefs.get_str(i).is_empty() {
            outer_hrefs.get_str(i)
        } else if inner_cursor < inner_hrefs.len() {
            let h = inner_hrefs.get_str(inner_cursor);
            inner_cursor += 1;
            h
        } else {
            continue;
        };
        let chap_num_present = num_cursor < chap_nums.len();
        let chap_num_text: &'static str = if chap_num_present {
            let t = chap_nums.get_str(num_cursor);
            num_cursor += 1;
            t
        } else {
            ""
        };
        let (neg, int_part, frac_part) = match parse_full_num(data_ch.get_str(i)) {
            Some((n, ip, fp, _)) => (n, ip, fp),
            None => match first_num(chap_num_text) {
                Some((ip, fp, _)) => (false, ip, fp),
                None => match first_num(outer_texts.get_str(i)) {
                    Some((ip, fp, _)) => (false, ip, fp),
                    None => match last_segment_number(href) {
                        Some((n, ip, fp, _)) => (n, ip, fp),
                        None => continue,
                    },
                },
            },
        };
        if !seen_push(&mut seen_urls, href) {
            continue;
        }
        let title_clean = clean_text(replace_all(clean_text(chap_num_text), "الفصل", ""));
        let show_title = chap_num_present && !title_clean.is_empty();
        chapters
            .negs
            .push(arena_copy(if neg { b"1" } else { b"0" }));
        chapters.ints.push(arena_copy(int_part.as_bytes()));
        chapters
            .fracs
            .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        chapters.titles.push(arena_copy(title_clean.as_bytes()));
        chapters
            .has_title
            .push(arena_copy(if show_title { b"1" } else { b"0" }));
        chapters.urls.push(arena_copy(href.as_bytes()));
    }

    let total_chapters = chapters.len();

    let mut w = Writer::new(64 * 1024);
    let detail_id = arena_concat(&["areascans_", slug]);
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
    if !status_raw.is_empty() {
        w.s(",\"status\":");
        w.quoted(status_raw);
    }
    if let Some(v) = author {
        w.s(",\"authorName\":");
        w.quoted(v);
    }
    if let Some(v) = artist {
        w.s(",\"artistName\":");
        w.quoted(v);
    }
    w.s(",\"totalChapters\":");
    w.num_u64(total_chapters as u64);
    w.s(",\"chapters\":[");

    // Stable descending sort by number (selection; ties keep row order,
    // so colliding part numbers both survive in builtin order).
    let n = chapters.len();
    let pending = arena_alloc(n.max(1));
    for i in 0..n {
        unsafe {
            *pending.add(i) = 1;
        }
    }
    let mut first = true;
    loop {
        let mut best: Option<usize> = None;
        let mut best_val = 0.0f64;
        for i in 0..n {
            if unsafe { *pending.add(i) } == 0 {
                continue;
            }
            let mut v = 0.0f64;
            for &b in chapters.ints.get_str(i).as_bytes() {
                if b.is_ascii_digit() {
                    v = v * 10.0 + (b - b'0') as f64;
                }
            }
            let mut frac = 0.0f64;
            let mut scale = 1.0f64;
            for &b in chapters.fracs.get_str(i).as_bytes() {
                if b.is_ascii_digit() {
                    frac = frac * 10.0 + (b - b'0') as f64;
                    scale *= 10.0;
                }
            }
            v += frac / scale;
            if chapters.negs.get_str(i) == "1" {
                v = -v;
            }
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
        let idx = match best {
            Some(v) => v,
            None => break,
        };
        unsafe {
            *pending.add(idx) = 0;
        }
        if !first {
            w.push(b',');
        }
        first = false;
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
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(url);
    w.s("}");
    w.packed()
}
