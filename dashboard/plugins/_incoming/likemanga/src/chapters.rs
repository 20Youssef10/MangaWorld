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
use crate::host::{parse_doc, resolve_url, select_attr, select_html, select_text, try_fetch_post};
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
// Fragment budget: the host allows 100 parsed documents per call
// (WasmContract.MAX_DOCS_PER_CALL). Detail spends docs on probes, meta
// rows and AJAX payloads before/instead of row fragments, so parsing is
// budget-aware: fragment-scoped (exact) rows first, doc-wide parallel
// tail with cursors pre-advanced past the fragment-consumed anchors and
// dates (CI run 49106857219: a flat 40-row cap pushed 59-row lists into
// the misaligning parallel path wholesale).
const MAX_DOCS_PER_CALL: usize = 100;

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
    pub(crate) views: StrList,
    pub(crate) has_views: StrList,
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
            views: StrList::new(cap),
            has_views: StrList::new(cap),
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
    views_text: Option<&str>,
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
    // Chapter views (asq3 slugAjax payloads carry `<span class="views">`
    // counts; the descriptor-era base never emitted them — the DTO and
    // the shared validator both carry `views`, and unrated/absent rows
    // stay absent rather than 0). Digits-only parse of the element text.
    let views_val: Option<i64> = views_text.and_then(|t| {
        let mut acc: Option<i64> = None;
        for b in t.bytes() {
            if b.is_ascii_digit() {
                let d = (b - b'0') as i64;
                acc = Some(acc.unwrap_or(0).checked_mul(10)?.checked_add(d)?);
            }
        }
        acc
    });
    lists
        .views
        .push(arena_copy(i64_to_string(views_val.unwrap_or(0)).as_bytes()));
    lists
        .has_views
        .push(arena_copy(if views_val.is_some() { b"1" } else { b"0" }));
    true
}

// ─── Row-HTML string extraction (budget tail) ────────────────────────────────
//
// Beyond the fragment budget, rows are parsed from their outerHTML strings
// (host `mw_select_html` output) with a small tag scanner instead of
// doc-wide cursor lists: cursors provably desync when rows lack anchors/
// dates or the row selector also matches non-chapter rows (CI runs
// 49106857219/49111325253 — lekmanga lost its first chapter through the
// AJAX tail, likemanga dates lagged by consumed rows; the generated
// cross-product date selector also exceeded the bridge's 500-char cap).
// Scoped extraction mirrors the fragment path row-for-row: first `a[href]`
// (raw href resolved via the host against the payload document, exactly
// like fragment `select_attr`), its inner text, and the first DATE_SEL
// element in document order — no document quota consumed, no generated
// selector at all.

fn decode_entities(s: &str) -> &'static str {
    if !s.contains('&') {
        return to_static(s);
    }
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut i = 0usize;
    // Byte-wise scan: '&' and ';' are ASCII, never inside multi-byte
    // sequences, so byte indexes here cannot split a char (the entity
    // span itself is ASCII-delimited).
    while i < bytes.len() {
        if bytes[i] == b'&' {
            let mut j = i + 1;
            while j < bytes.len() && j - i <= 10 && bytes[j] != b';' && bytes[j] != b'&' {
                j += 1;
            }
            if j < bytes.len() && bytes[j] == b';' && j > i + 1 {
                let ent = &s[i + 1..j];
                let cp: Option<u32> = match ent {
                    "amp" => Some('&' as u32),
                    "lt" => Some('<' as u32),
                    "gt" => Some('>' as u32),
                    "quot" => Some('"' as u32),
                    "apos" => Some('\'' as u32),
                    "nbsp" => Some(' ' as u32),
                    _ => {
                        if let Some(hex) = ent.strip_prefix("#x").or_else(|| ent.strip_prefix("#X"))
                        {
                            u32::from_str_radix(hex, 16).ok()
                        } else if let Some(dec) = ent.strip_prefix('#') {
                            dec.parse::<u32>().ok()
                        } else {
                            None
                        }
                    }
                };
                if let Some(cp) = cp.filter(|c| *c < 0x110000) {
                    if let Some(ch) = core::char::from_u32(cp) {
                        let mut buf = [0u8; 4];
                        let enc = ch.encode_utf8(&mut buf);
                        unsafe {
                            core::ptr::copy_nonoverlapping(enc.as_ptr(), out.add(w), enc.len());
                        }
                        w += enc.len();
                        i = j + 1;
                        continue;
                    }
                }
            }
        }
        unsafe {
            *out.add(w) = bytes[i];
        }
        w += 1;
        i += 1;
    }
    crate::str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Index just past the `>` closing the tag starting at `lt` (quote-aware).
fn tag_end(bytes: &[u8], mut i: usize) -> Option<usize> {
    let mut quote: u8 = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if quote != 0 {
            if b == quote {
                quote = 0;
            }
        } else if b == b'"' || b == b'\'' {
            quote = b;
        } else if b == b'>' {
            return Some(i + 1);
        }
        i += 1;
    }
    None
}

/// Tag name slice for a tag starting at `lt` (`<name…` or `</name…`).
fn tag_name<'a>(bytes: &'a [u8], lt: usize) -> Option<(&'a str, bool)> {
    let mut i = lt + 1;
    let closing = if i < bytes.len() && bytes[i] == b'/' {
        i += 1;
        true
    } else {
        false
    };
    let start = i;
    while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'-') {
        i += 1;
    }
    if i == start {
        return None;
    }
    Some((
        crate::str_of(unsafe { core::slice::from_raw_parts(bytes.as_ptr().add(start), i - start) }),
        closing,
    ))
}

fn attr_value<'a>(tag_inner: &'a str, name: &str) -> Option<&'a str> {
    let bytes = tag_inner.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        // Attribute names start at a word boundary (start, whitespace, '/').
        if i == 0 || matches!(bytes[i - 1], b' ' | b'\t' | b'\n' | b'\r' | 0x0C | b'/') {
            let start = i;
            while i < bytes.len()
                && (bytes[i].is_ascii_alphanumeric() || matches!(bytes[i], b'-' | b'_' | b':'))
            {
                i += 1;
            }
            if i == start {
                // Boundary byte that cannot start a name ('<', '"', '=',
                // '/'…): advance explicitly — without this the loop
                // revisits the same index forever (the iteration-3 tail
                // hang: every row's `<li …>` starts exactly here).
                i += 1;
                continue;
            }
            if i > start && &tag_inner[start..i] == name {
                let mut j = i;
                while j < bytes.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | b'\r') {
                    j += 1;
                }
                if j < bytes.len() && bytes[j] == b'=' {
                    j += 1;
                    while j < bytes.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | b'\r') {
                        j += 1;
                    }
                    if j < bytes.len() {
                        if bytes[j] == b'"' || bytes[j] == b'\'' {
                            let q = bytes[j];
                            let vs = j + 1;
                            let mut k = vs;
                            while k < bytes.len() && bytes[k] != q {
                                k += 1;
                            }
                            return Some(&tag_inner[vs..k]);
                        }
                        let vs = j;
                        let mut k = vs;
                        while k < bytes.len()
                            && !matches!(bytes[k], b' ' | b'\t' | b'\n' | b'\r' | b'>' | b'/')
                        {
                            k += 1;
                        }
                        return Some(&tag_inner[vs..k]);
                    }
                }
                return None;
            }
            continue;
        }
        i += 1;
    }
    None
}

fn class_has(cls: &str, tok: &str) -> bool {
    cls.split_whitespace().any(|t| t == tok)
}

fn is_void_tag(name: &str) -> bool {
    matches!(
        name,
        "area"
            | "base"
            | "br"
            | "col"
            | "embed"
            | "hr"
            | "img"
            | "input"
            | "link"
            | "meta"
            | "param"
            | "source"
            | "track"
            | "wbr"
    )
}

/// Inner text of the element whose content starts at `from` (just past its
/// start tag): nested tags stripped (depth-counted on the same tag name),
/// entities decoded. Mirrors Jsoup `Element.text()` closely enough for
/// chapter-row fragments (single text nodes / simple spans).
fn extract_inner_text(html: &'static str, from: usize, tag: &str) -> &'static str {
    let bytes = html.as_bytes();
    if from >= bytes.len() || is_void_tag(tag) {
        return "";
    }
    let mut texts: StrList = StrList::new(16);
    let mut depth = 1usize;
    let mut i = from;
    let mut seg_start = from;
    while i < bytes.len() {
        if bytes[i] == b'<' {
            if i > seg_start {
                texts.push(decode_entities(&html[seg_start..i]).as_bytes());
            }
            let end = match tag_end(bytes, i) {
                Some(e) => e,
                None => break,
            };
            match tag_name(bytes, i) {
                Some((name, closing)) => {
                    if name.eq_ignore_ascii_case(tag) {
                        if closing {
                            depth -= 1;
                            if depth == 0 {
                                break;
                            }
                        } else if !is_void_tag(name) && !(end >= 2 && bytes[end - 2] == b'/') {
                            depth += 1;
                        }
                    }
                }
                None => {}
            }
            i = end;
            seg_start = i;
        } else {
            i += 1;
        }
    }
    if seg_start < i && depth > 0 {
        texts.push(decode_entities(&html[seg_start..i]).as_bytes());
    }
    let mut joined: &'static str = "";
    for t in 0..texts.len() {
        joined = if joined.is_empty() {
            texts.get_str(t)
        } else {
            arena_concat(&[joined, " ", texts.get_str(t)])
        };
    }
    joined
}

/// Scoped row extraction: (raw href, anchor text, date text if a DATE_SEL
/// element exists, views text if a `.views` element exists). First anchor /
/// first date / first views candidate in document order.
fn parse_tail_row(
    html: &'static str,
) -> Option<(
    &'static str,
    &'static str,
    Option<&'static str>,
    Option<&'static str>,
)> {
    let bytes = html.as_bytes();
    // Ancestor stack (tag, class) — chapter rows nest shallowly.
    let mut stack: [(&str, &str); 48] = [("", ""); 48];
    let mut depth = 0usize;
    let mut anchor: Option<(&'static str, usize)> = None; // (raw href, content_from)
    let mut anchor_tag: &'static str = "";
    let mut date_cand: Option<(&'static str, usize)> = None;
    let mut views_cand: Option<(&'static str, usize)> = None;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] != b'<' {
            i += 1;
            continue;
        }
        if i + 1 < bytes.len() && (bytes[i + 1] == b'!' || bytes[i + 1] == b'?') {
            i = tag_end(bytes, i).unwrap_or(bytes.len());
            continue;
        }
        let end = match tag_end(bytes, i) {
            Some(e) => e,
            None => break,
        };
        let (name, closing) = match tag_name(bytes, i) {
            Some(v) => v,
            None => {
                i = end;
                continue;
            }
        };
        if closing {
            // Pop to the matching open frame (tolerant of misnesting).
            let mut k = depth;
            while k > 0 {
                k -= 1;
                if stack[k].0.eq_ignore_ascii_case(name) {
                    depth = k;
                    break;
                }
            }
            i = end;
            continue;
        }
        let inner: &'static str = &html[i..end];
        let cls: &'static str = attr_value(inner, "class").unwrap_or("");
        let self_closing = end >= 2 && bytes[end - 2] == b'/';
        if anchor.is_none() && name.eq_ignore_ascii_case("a") {
            if let Some(href) = attr_value(inner, "href") {
                anchor = Some((decode_entities(href), end));
                anchor_tag = name;
            }
        }
        if date_cand.is_none() {
            let in_crd = stack[..depth]
                .iter()
                .any(|(_, c)| class_has(c, "chapter-release-date"));
            let is_date = class_has(cls, "post-on")
                || (in_crd
                    && (name.eq_ignore_ascii_case("i") || name.eq_ignore_ascii_case("span")));
            if is_date {
                date_cand = Some((name, end));
            }
        }
        if views_cand.is_none() && class_has(cls, "views") {
            views_cand = Some((name, end));
        }
        if anchor.is_some() && date_cand.is_some() && views_cand.is_some() {
            break;
        }
        if !is_void_tag(name) && !self_closing && depth < 48 {
            stack[depth] = (name, cls);
            depth += 1;
        }
        i = end;
    }
    let (raw_href, content_from) = anchor?;
    let anchor_text = extract_inner_text(html, content_from, anchor_tag);
    let date_text = date_cand.map(|(tag, from)| extract_inner_text(html, from, tag));
    let views_text = views_cand.map(|(tag, from)| extract_inner_text(html, from, tag));
    Some((raw_href, anchor_text, date_text, views_text))
}

fn parse_chapter_rows_tail(
    doc: i32,
    base: &str,
    lists: &mut ChapterLists,
    seen: &mut StrList,
    row_htmls: &StrList,
    start: usize,
) {
    for i in start..row_htmls.len() {
        let html = row_htmls.get_str(i);
        let Some((raw_href, text, date_text, views_text)) = parse_tail_row(html) else {
            continue;
        };
        let href = resolve_url(doc, raw_href);
        append_chapter(lists, seen, base, href, text, date_text, views_text);
    }
}

/// Parses chapter rows under `selector` in `doc` (inline list or an AJAX
/// payload document): fragment-scoped (exact) for the first `frag_budget`
/// rows, doc-wide parallel tail beyond it. `frag_base` is the base the
/// host absolutises fragment URLs against (the detail page URL inline;
/// the manifest baseUrl for AJAX payloads, matching
/// `Jsoup.parse(body, resolvedBaseUrl)`). Returns the lists plus the
/// number of fragment documents consumed, for the caller's budget.
pub(crate) fn parse_chapter_rows(
    doc: i32,
    selector: &str,
    base: &str,
    frag_base: &str,
    frag_budget: usize,
) -> (ChapterLists, usize) {
    let row_htmls = select_html(doc, selector);
    let cap = row_htmls.len();
    let mut lists = ChapterLists::new(cap);
    let mut seen = StrList::new(cap);
    let frag_rows = core::cmp::min(cap, frag_budget);
    for i in 0..frag_rows {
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
        let views_texts = select_text(frag, ".views");
        let views_text: Option<&'static str> = if views_texts.is_empty() {
            None
        } else {
            Some(views_texts.get_str(0))
        };
        append_chapter(
            &mut lists,
            &mut seen,
            base,
            hrefs.get_str(0),
            text,
            date_text,
            views_text,
        );
    }
    if frag_rows < cap {
        parse_chapter_rows_tail(doc, base, &mut lists, &mut seen, &row_htmls, frag_rows);
    }
    (lists, frag_rows)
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
/// `used_docs` is the caller's already-spent document count (probes +
/// meta fragments); each ladder step budgets its row fragments against
/// the remaining quota, reserving one document per AJAX payload parse.
pub(crate) fn collect_chapters(
    cfg: &Cfg,
    doc: i32,
    page_url: &str,
    base: &str,
    used_docs: usize,
) -> ChapterLists {
    // Reserve: slugAjax payload doc (1) + numeric payload doc (1).
    let inline_budget = MAX_DOCS_PER_CALL.saturating_sub(used_docs + 2);
    let (inline, inline_frags) = parse_chapter_rows(
        doc,
        cfg.chapter_list_selector,
        base,
        page_url,
        inline_budget,
    );
    if cfg.strategy_embedded {
        return inline;
    }
    let mut current = inline;
    let mut used = used_docs + inline_frags;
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
            used += 1; // the payload document itself
            let ajax_budget = MAX_DOCS_PER_CALL.saturating_sub(used + 1);
            let (ajax_lists, ajax_frags) =
                parse_chapter_rows(chap_doc, AJAX_ROW_SEL, base, base, ajax_budget);
            used += ajax_frags;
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
                used += 1;
                let num_budget = MAX_DOCS_PER_CALL.saturating_sub(used);
                let (ajax_lists, num_frags) =
                    parse_chapter_rows(chap_doc, AJAX_ROW_SEL, base, base, num_budget);
                used += num_frags;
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
        if lists.has_views.get_str(idx) == "1" {
            w.s(",\"views\":");
            w.s(lists.views.get_str(idx));
        }
        w.push(b'}');
    }
}
