// Chapter rows + the Madara chapter ladder (MadaraBaseScraper
// tryAjaxChapters / parseChapterLi): inline DOM rows, then the slugAjax
// POST (replaces inline only when at least as long), then — only when
// still empty — the numeric admin-ajax actions (configured action
// first). Rows are parsed card-scoped via fragment re-parse (areascans
// precedent); very long lists fall back to doc-wide parallel lists whose
// optional-date alignment is best-effort (see README.md).

use crate::ajax::numeric_payload;
use crate::cfg::Cfg;
use crate::grid::seen_push;
use crate::helpers::{
    clean_text, encode_header_url, first_num, float_id_str, form_encode, parse_full_num, to_static,
    USER_AGENT,
};
use crate::host::{parse_doc, select_attr, select_html, select_text, try_fetch_post};
use crate::json::{StrList, Writer};
use crate::text::{i64_to_string, parse_arabic_date, strip_chapter_prefix, upgrade_confined};
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

const DATE_SEL: &str =
    ".chapter-release-date .timediff i, .chapter-release-date i, .chapter-release-date span, .post-on";
const AJAX_ROW_SEL: &str = "li.wp-manga-chapter, li";
const NUMERIC_ACTIONS: &[&str] = &[
    "manga_get_chapters",
    "wp_manga_get_chapters",
    "wp-manga-get-chapters",
    "manga-get-chapters",
];
// Fragment budget: the host allows 100 parsed documents per call and the
// detail entry already spent up to 4 on probes + ~10 meta rows, and the
// AJAX payload may itself need scoped rows — so scoped parsing stops at
// 40 rows per list and the parallel path takes over beyond that.
const FRAGMENT_ROW_LIMIT: usize = 40;

pub(crate) struct ChapterLists {
    pub(crate) negs: StrList,
    pub(crate) ints: StrList,
    pub(crate) fracs: StrList,
    pub(crate) titles: StrList,
    pub(crate) has_title: StrList,
    pub(crate) urls: StrList,
    pub(crate) dates: StrList,
    pub(crate) has_date: StrList,
    pub(crate) date_texts: StrList,
    pub(crate) has_date_text: StrList,
}

impl ChapterLists {
    pub(crate) fn new(cap: usize) -> ChapterLists {
        ChapterLists {
            negs: StrList::new(cap),
            ints: StrList::new(cap),
            fracs: StrList::new(cap),
            titles: StrList::new(cap),
            has_title: StrList::new(cap),
            urls: StrList::new(cap),
            dates: StrList::new(cap),
            has_date: StrList::new(cap),
            date_texts: StrList::new(cap),
            has_date_text: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.urls.len()
    }
    fn value_of(&self, i: usize) -> f64 {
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

/// One `parseChapterLi` equivalent against already-extracted fields.
/// `date_text` is Some when a date element was present (base keeps the
/// cleaned string even when blank). Returns true when appended.
#[allow(clippy::too_many_arguments)]
fn append_chapter(
    lists: &mut ChapterLists,
    seen: &mut StrList,
    base: &str,
    href_raw: &str,
    text_raw: &str,
    date_text: Option<&str>,
) -> bool {
    let href = href_raw.trim();
    if href.is_empty() {
        return false;
    }
    let ch_text = clean_text(text_raw);
    let (neg, int_part, frac_part) = match first_num(ch_text) {
        Some((ip, fp, _)) => (false, ip, fp),
        None => {
            let no_trail = href.trim_end_matches('/');
            let seg = match no_trail.rfind('/') {
                Some(i) => &no_trail[i + 1..],
                None => no_trail,
            };
            let seg = seg.split('?').next().unwrap_or("");
            match parse_full_num(seg) {
                Some((n, ip, fp, _)) => (n, ip, fp),
                None => return false,
            }
        }
    };
    // Validator-confined URL: base-side hrefs are host-absolutised already;
    // foreign http blanks here and drops the row (README divergence) —
    // keeping it would fail the whole detail in the host validator.
    let url = upgrade_confined(base, href);
    if url.is_empty() || !seen_push(seen, url) {
        return false;
    }
    let title_clean = strip_chapter_prefix(ch_text).trim();
    let (has_title, title) = if title_clean.is_empty() {
        (false, "")
    } else {
        (true, to_static(title_clean))
    };
    let (has_dt, dt, has_d, epoch) = match date_text {
        Some(t) => {
            let cleaned = clean_text(t);
            let epoch = if cleaned.is_empty() {
                None
            } else {
                parse_arabic_date(cleaned)
            };
            (true, cleaned, epoch.is_some(), epoch.unwrap_or(0))
        }
        None => (false, "", false, 0),
    };
    lists.negs.push(arena_copy(if neg { b"1" } else { b"0" }));
    lists.ints.push(arena_copy(int_part.as_bytes()));
    lists
        .fracs
        .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
    lists.titles.push(arena_copy(title.as_bytes()));
    lists
        .has_title
        .push(arena_copy(if has_title { b"1" } else { b"0" }));
    lists.urls.push(arena_copy(url.as_bytes()));
    lists
        .dates
        .push(arena_copy(i64_to_string(epoch).as_bytes()));
    lists
        .has_date
        .push(arena_copy(if has_d { b"1" } else { b"0" }));
    lists.date_texts.push(arena_copy(dt.as_bytes()));
    lists
        .has_date_text
        .push(arena_copy(if has_dt { b"1" } else { b"0" }));
    true
}

/// Appends a comma-suffix to every alternative of a selector union (a
/// suffix appended to the whole string binds only to the last one).
fn suffixed(selector: &str, suffix: &str) -> &'static str {
    let mut out = arena_concat(&[
        selector.split(',').next().unwrap_or(selector).trim(),
        suffix,
    ]);
    for part in selector.split(',').skip(1) {
        out = arena_concat(&[out, ", ", part.trim(), suffix]);
    }
    out
}

/// Doc-wide parallel fallback for long row lists (fragment quota):
/// self-link hrefs win, else inner anchors consumed in row order (the
/// areascans detail pattern); the optional date element is consumed by
/// cursor too, so a row without one shifts later dates (documented).
fn parse_chapter_rows_parallel(
    doc: i32,
    selector: &str,
    base: &str,
    lists: &mut ChapterLists,
    seen: &mut StrList,
) {
    let outer_hrefs = select_attr(doc, selector, "href");
    let inner_sel = suffixed(selector, " a[href]");
    let inner_hrefs = select_attr(doc, &inner_sel, "href");
    let inner_texts = select_text(doc, &inner_sel);
    let date_sel = suffixed(selector, &arena_concat(&[" ", DATE_SEL]));
    let dates = select_text(doc, &date_sel);
    let row_texts = select_text(doc, selector);
    let cap = outer_hrefs.len();
    let mut inner_cursor = 0usize;
    let mut date_cursor = 0usize;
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
        let text: &'static str = if !outer_hrefs.get_str(i).is_empty() {
            // Self-link row: its own text is the row text at index i.
            row_texts.get_str(i)
        } else if inner_cursor > 0 && inner_cursor - 1 < inner_texts.len() {
            inner_texts.get_str(inner_cursor - 1)
        } else {
            ""
        };
        let date_text: Option<&'static str> = if date_cursor < dates.len() {
            let t = dates.get_str(date_cursor);
            date_cursor += 1;
            Some(t)
        } else {
            None
        };
        append_chapter(lists, seen, base, href, text, date_text);
    }
}

/// Parses chapter rows under `selector` in `doc` (inline list or an AJAX
/// payload document): fragment-scoped per row up to the quota budget.
/// `frag_base` is the base the host absolutises fragment URLs against
/// (the detail page URL inline; the manifest baseUrl for AJAX payloads,
/// matching `Jsoup.parse(body, resolvedBaseUrl)`).
pub(crate) fn parse_chapter_rows(
    doc: i32,
    selector: &str,
    base: &str,
    frag_base: &str,
) -> ChapterLists {
    let row_htmls = select_html(doc, selector);
    let cap = row_htmls.len();
    let mut lists = ChapterLists::new(cap);
    let mut seen = StrList::new(cap);
    if cap > FRAGMENT_ROW_LIMIT {
        parse_chapter_rows_parallel(doc, selector, base, &mut lists, &mut seen);
        return lists;
    }
    for i in 0..cap {
        let frag = parse_doc(row_htmls.get_str(i).as_bytes(), Some(frag_base));
        let hrefs = select_attr(frag, "a[href]", "href");
        if hrefs.is_empty() || hrefs.get_str(0).is_empty() {
            continue;
        }
        let texts = select_text(frag, "a[href]");
        let text: &'static str = if texts.is_empty() {
            ""
        } else {
            texts.get_str(0)
        };
        let dates = select_text(frag, DATE_SEL);
        let date_text: Option<&'static str> = if dates.is_empty() {
            None
        } else {
            Some(dates.get_str(0))
        };
        append_chapter(
            &mut lists,
            &mut seen,
            base,
            hrefs.get_str(0),
            text,
            date_text,
        );
    }
    lists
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

/// The full ladder. `page_url` is the resolved detail URL (probe winner);
/// the slugAjax URL is `{pageUrl.trimEnd('/')}{chapterAjaxPath}`.
pub(crate) fn collect_chapters(cfg: &Cfg, doc: i32, page_url: &str, base: &str) -> ChapterLists {
    let inline = parse_chapter_rows(doc, cfg.chapter_list_selector, base, page_url);
    if cfg.strategy_embedded {
        return inline;
    }
    let mut current = inline;
    // ── Step 2: slugAjax POST ──
    let ajax_url = arena_concat(&[page_url.trim_end_matches('/'), cfg.chapter_ajax_path]);
    let headers = headers_json(&[
        ("User-Agent", USER_AGENT),
        ("Accept", "*/*"),
        ("Accept-Language", "ar,en;q=0.9"),
        ("Referer", encode_header_url(page_url)),
        ("X-Requested-With", "XMLHttpRequest"),
        ("Content-Type", "application/x-www-form-urlencoded"),
    ]);
    if let Some(body) = try_fetch_post(ajax_url, "", headers) {
        let text = str_of(body);
        if !text.trim().is_empty() && text.contains("wp-manga-chapter") {
            let chap_doc = parse_doc(body, Some(base));
            let ajax_lists = parse_chapter_rows(chap_doc, AJAX_ROW_SEL, base, base);
            if ajax_lists.len() > 0 && ajax_lists.len() >= current.len() {
                current = ajax_lists;
            }
        }
    }
    // ── Step 3: numeric admin-ajax (only when still empty) ──
    if current.len() == 0 {
        if let Some(post_id) = numeric_post_id(doc) {
            let admin_url = arena_concat(&[base, "/wp-admin/admin-ajax.php"]);
            let mut actions: StrList = StrList::new(8);
            if let Some(a) = cfg.chapter_action {
                actions.push(arena_copy(a.as_bytes()));
            }
            for a in NUMERIC_ACTIONS {
                if cfg.chapter_action != Some(*a) {
                    actions.push(arena_copy(a.as_bytes()));
                }
            }
            for ai in 0..actions.len() {
                let action = actions.get_str(ai);
                let form_body = arena_concat(&[
                    "action=",
                    form_encode(action),
                    "&manga=",
                    form_encode(post_id),
                ]);
                let hdrs = headers_json(&[
                    ("User-Agent", USER_AGENT),
                    ("Accept", "*/*"),
                    ("Referer", encode_header_url(page_url)),
                    ("X-Requested-With", "XMLHttpRequest"),
                    ("Content-Type", "application/x-www-form-urlencoded"),
                ]);
                let Some(resp) = try_fetch_post(admin_url, form_body, hdrs) else {
                    continue;
                };
                let payload = numeric_payload(resp);
                if payload.trim().is_empty() {
                    continue;
                }
                let chap_doc = parse_doc(payload.as_bytes(), Some(base));
                let ajax_lists = parse_chapter_rows(chap_doc, AJAX_ROW_SEL, base, base);
                if ajax_lists.len() > 0 {
                    current = ajax_lists;
                    break;
                }
            }
        }
    }
    current
}

/// `input.rating-post-id` value, else the `postid-<n>` body class token
/// (the Kotlin `classNames()` prefix rule, verbatim).
fn numeric_post_id(doc: i32) -> Option<&'static str> {
    let vals = select_attr(doc, "input.rating-post-id", "value");
    if !vals.is_empty() {
        let v = vals.get_str(0);
        if !v.trim().is_empty() {
            return Some(to_static(v));
        }
    }
    let classes = select_attr(doc, "body", "class");
    if classes.is_empty() {
        return None;
    }
    for tok in classes.get_str(0).split_whitespace() {
        if let Some(rest) = tok.strip_prefix("postid-") {
            return Some(to_static(rest));
        }
    }
    None
}

/// Writes the chapters array: stable descending sort by number (ties keep
/// row order — Kotlin `sortedByDescending` is stable), `distinctBy{url}`
/// already applied at parse time (first wins, as in the base).
pub(crate) fn write_chapters(w: &mut Writer, lists: &ChapterLists, slug: &str) {
    let n = lists.len();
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
            let v = lists.value_of(i);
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
        let frac = lists.fracs.get_str(idx);
        let chap_id = arena_concat(&[
            slug,
            "_",
            float_id_str(
                lists.ints.get_str(idx),
                if frac.is_empty() { None } else { Some(frac) },
            ),
        ]);
        w.s("{\"id\":");
        w.quoted(chap_id);
        w.s(",\"number\":");
        w.number_parts(
            lists.negs.get_str(idx) == "1",
            lists.ints.get_str(idx),
            if frac.is_empty() { None } else { Some(frac) },
        );
        if lists.has_title.get_str(idx) == "1" {
            w.s(",\"title\":");
            w.quoted(lists.titles.get_str(idx));
        }
        w.s(",\"url\":");
        w.quoted(lists.urls.get_str(idx));
        if lists.has_date.get_str(idx) == "1" {
            w.s(",\"date\":");
            w.s(lists.dates.get_str(idx));
        }
        if lists.has_date_text.get_str(idx) == "1" {
            w.s(",\"dateText\":");
            w.quoted(lists.date_texts.get_str(idx));
        }
        w.push(b'}');
    }
}
