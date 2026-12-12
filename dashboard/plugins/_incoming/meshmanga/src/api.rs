// Meshmanga API layer: appswat.com v2 endpoints + the builtin's JSON
// mappers (seriesItemFrom / latestChapterItemFrom / chapterFrom and their
// extract* helpers), ported field-for-field from MeshmangaScraper.kt.

use crate::helpers::{
    clean_text, decimal_i64, display_number, encode_for_url, find_index, first_num, form_encode,
    parse_date_ms,
};
use crate::host::{fetch_opt_h, json_headers};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, first_non_ws, obj_get, obj_i64, obj_str, val_str, Kind};
use crate::{arena_concat, trap};

/// The builtin's default API host (`SourceDomainOverrides.apiHostFor(
/// "meshmanga", "appswat.com")`). The RC override (`source_meshmanga_api_host`)
/// has no guest equivalent: a moved API host ships as a new signed guest
/// version (the manifest baseUrl the guest receives still drives site URLs
/// and the Referer). Live check 2026-12-11: the same API path on
/// meshmanga.com itself is Cloudflare-403, so the pin is load-bearing.
pub(crate) const API_BASE: &str = "https://appswat.com/v2/api/v2";

pub(crate) fn api_headers(base: &str) -> &'static str {
    let referer = arena_concat(&[base, "/"]);
    json_headers(&[("Accept", "application/json"), ("Referer", referer)])
}

/// `apiGetObject` success path; `None` mirrors its named failure
/// (blank/non-`{` body, or a failed fetch — the WASM bridge has no cookies
/// to attach, the host attaches solver cookies per hop itself).
pub(crate) fn api_get_object_opt(url: &str, base: &str) -> Option<&'static [u8]> {
    let body = fetch_opt_h(url, api_headers(base))?;
    if first_non_ws(body) == b'{' {
        Some(body)
    } else {
        None
    }
}

/// Trapping variant for call sites where the builtin propagates the failure
/// (`fetchSeriesPage`, detail series, chapter pages).
pub(crate) fn api_get_object(url: &str, base: &str) -> &'static [u8] {
    match api_get_object_opt(url, base) {
        Some(b) => b,
        None => trap(),
    }
}

/// `apiGetArray` success path: the body must be a top-level JSON array
/// (the live genres endpoint returns one; a paginated object would throw
/// in `JSONArray(body)` and yield null in the builtin).
pub(crate) fn api_get_array_opt(url: &str, base: &str) -> Option<&'static [u8]> {
    let body = fetch_opt_h(url, api_headers(base))?;
    if first_non_ws(body) == b'[' {
        Some(body)
    } else {
        None
    }
}

pub(crate) fn write_i64(w: &mut Writer, v: i64) {
    if v < 0 {
        w.push(b'-');
    }
    w.num_u64(v.unsigned_abs());
}

fn decimal_parts(s: &str) -> Option<(bool, &'static str, Option<&'static str>)> {
    let t = s.trim();
    // SAFETY of 'static: s is always an arena/body slice in this guest.
    let t: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(t) };
    let (neg, rest) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    let b = rest.as_bytes();
    let mut i = 0usize;
    while i < b.len() && b[i].is_ascii_digit() {
        i += 1;
    }
    if i == 0 {
        return None;
    }
    let int_part = &rest[..i];
    let mut frac_part: Option<&'static str> = None;
    if i < b.len() && b[i] == b'.' {
        let fs = i + 1;
        let mut j = fs;
        while j < b.len() && b[j].is_ascii_digit() {
            j += 1;
        }
        if j == fs {
            return None;
        }
        frac_part = Some(&rest[fs..j]);
        i = j;
    }
    if i != b.len() {
        return None;
    }
    Some((neg, int_part, frac_part))
}

/// `rating` emission: `optString("rating").toFloatOrNull()` in the builtin;
/// emitted as a JSON number when it parses as a plain decimal.
pub(crate) fn write_rating(w: &mut Writer, body: &'static [u8], obj: usize) {
    let raw = obj_str(body, obj, "rating");
    if let Some((neg, int_part, frac_part)) = decimal_parts(raw) {
        w.s(",\"rating\":");
        w.number_parts(neg, int_part, frac_part);
    }
}

/// `extractPosterUrl`: poster.medium, else poster.thumbnail, `encodeForUrl`.
/// A JSON-null/blank medium falls through to thumbnail (the builtin's
/// `optString` would yield the literal "null" there — a guard deviation,
/// unreachable on live payloads which always carry both fields).
pub(crate) fn poster_url(body: &'static [u8], obj: usize) -> &'static str {
    let poster = obj_get(body, obj, "poster");
    if poster.kind != Kind::Obj {
        return "";
    }
    for key in ["medium", "thumbnail"] {
        let v = obj_get(body, poster.start, key);
        if matches!(v.kind, Kind::Str | Kind::Num) {
            let s = val_str(body, v);
            if !s.trim().is_empty() {
                return encode_for_url(s);
            }
        }
    }
    ""
}

/// `extractGenres`: genres[].name, cleaned, blanks dropped.
pub(crate) fn genres_of(body: &'static [u8], obj: usize) -> StrList {
    let mut out = StrList::new(128);
    let arr = obj_get(body, obj, "genres");
    if arr.kind != Kind::Arr {
        return out;
    }
    let n = arr_len(body, arr.start);
    for i in 0..n {
        let el = arr_elem(body, arr.start, i);
        if el.kind != Kind::Obj {
            continue;
        }
        let name = clean_text(obj_str(body, el.start, "name"));
        if !name.is_empty() {
            out.push(crate::arena_copy(name.as_bytes()));
        }
    }
    out
}

pub(crate) fn write_str_list(w: &mut Writer, list: &StrList) {
    for i in 0..list.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(list.get_str(i));
    }
}

fn nested_name(body: &'static [u8], obj: usize, key: &str) -> &'static str {
    let v = obj_get(body, obj, key);
    if v.kind == Kind::Obj {
        obj_str(body, v.start, "name")
    } else {
        ""
    }
}

/// `seriesItemFrom` -> result JSON object. Returns false (writing nothing)
/// for rows the builtin drops (non-positive id, blank title).
pub(crate) fn write_series_item(
    w: &mut Writer,
    body: &'static [u8],
    obj: usize,
    base: &str,
    first: &mut bool,
) -> bool {
    let id_i = obj_i64(body, obj, "id", 0);
    if id_i <= 0 {
        return false;
    }
    let title = clean_text(obj_str(body, obj, "title"));
    if title.is_empty() {
        return false;
    }
    let id_num = decimal_i64(id_i);
    let id_full = arena_concat(&["meshmanga_", id_num]);
    if !*first {
        w.push(b',');
    }
    *first = false;
    w.s("{\"id\":");
    w.quoted(id_full);
    w.s(",\"slug\":");
    w.quoted(id_num);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(crate::helpers::fix_cover(base, poster_url(body, obj)));
    let genres = genres_of(body, obj);
    w.s(",\"genres\":[");
    write_str_list(w, &genres);
    w.s("],\"status\":");
    w.quoted(nested_name(body, obj, "status"));
    w.s(",\"type\":");
    w.quoted(nested_name(body, obj, "type"));
    write_rating(w, body, obj);
    let total = obj_i64(body, obj, "chapters_count", 0);
    if total > 0 {
        w.s(",\"totalChapters\":");
        w.num_u64(total as u64);
    }
    let url = arena_concat(&[base, "/series/", id_num]);
    w.s(",\"url\":");
    w.quoted(url);
    w.push(b'}');
    true
}

/// Iterates a paginated series body's `results`, writing valid items until
/// `limit` have been emitted. Returns the emitted count.
pub(crate) fn write_series_results(
    w: &mut Writer,
    body: &'static [u8],
    base: &str,
    first: &mut bool,
    limit: usize,
) -> usize {
    let results = obj_get(body, 0, "results");
    if results.kind != Kind::Arr {
        return 0;
    }
    let n = arr_len(body, results.start);
    let mut emitted = 0usize;
    for i in 0..n {
        if emitted >= limit {
            break;
        }
        let el = arr_elem(body, results.start, i);
        if el.kind != Kind::Obj {
            continue;
        }
        if write_series_item(w, body, el.start, base, first) {
            emitted += 1;
        }
    }
    emitted
}

/// `buildChapterUrl`: `{base}/read/{seriesId}/cid-{chapterId}/chapter-{n}`.
pub(crate) fn build_chapter_url(
    base: &str,
    series_id: &str,
    chapter_id: i64,
    int_part: &str,
    frac_part: Option<&str>,
) -> &'static str {
    let cid = decimal_i64(chapter_id);
    arena_concat(&[
        base,
        "/read/",
        series_id,
        "/cid-",
        cid,
        "/chapter-",
        display_number(int_part, frac_part),
    ])
}

/// Chapter-number source text: `chapter` field, falling back to `title`
/// when blank (builtin `optString("chapter").ifBlank { optString("title") }`).
fn chapter_number_parts(
    body: &'static [u8],
    obj: usize,
) -> Option<(&'static str, Option<&'static str>, f64)> {
    let mut text = obj_str(body, obj, "chapter");
    if text.trim().is_empty() {
        text = obj_str(body, obj, "title");
    }
    first_num(text)
}

/// `latestChapterItemFrom` -> result JSON object; false when dropped.
pub(crate) fn write_latest_chapter_item(
    w: &mut Writer,
    body: &'static [u8],
    obj: usize,
    base: &str,
    first: &mut bool,
) -> bool {
    let serie = obj_get(body, obj, "serie");
    if serie.kind != Kind::Obj {
        return false;
    }
    let series_id_i = obj_i64(body, serie.start, "id", 0);
    if series_id_i <= 0 {
        return false;
    }
    let chapter_id = obj_i64(body, obj, "id", 0);
    if chapter_id <= 0 {
        return false;
    }
    let (int_part, frac_part, value) = match chapter_number_parts(body, obj) {
        Some(v) => v,
        None => return false,
    };
    if !value.is_finite() {
        return false;
    }
    let series_id = decimal_i64(series_id_i);
    let cleaned_title = clean_text(obj_str(body, serie.start, "title"));
    let manga_title: &'static str = if cleaned_title.is_empty() {
        series_id
    } else {
        cleaned_title
    };
    let created_at = obj_str(body, obj, "created_at");
    let published_at: Option<i64> = if created_at.trim().is_empty() {
        None
    } else {
        parse_date_ms(created_at)
    };
    let humanized = obj_str(body, obj, "created_at_humanized");
    let chapter_title = clean_text(obj_str(body, obj, "title"));
    if !*first {
        w.push(b',');
    }
    *first = false;
    w.s("{\"mangaId\":");
    w.quoted(arena_concat(&["meshmanga_", series_id]));
    w.s(",\"mangaSlug\":");
    w.quoted(series_id);
    w.s(",\"mangaTitle\":");
    w.quoted(manga_title);
    w.s(",\"coverUrl\":");
    w.quoted(poster_url(body, serie.start));
    w.s(",\"chapterNumber\":");
    w.number_parts(false, int_part, frac_part);
    if !chapter_title.is_empty() {
        w.s(",\"chapterTitle\":");
        w.quoted(chapter_title);
    }
    w.s(",\"chapterUrl\":");
    w.quoted(build_chapter_url(
        base, series_id, chapter_id, int_part, frac_part,
    ));
    w.s(",\"timeAgo\":");
    w.quoted(humanized);
    if let Some(ms) = published_at {
        w.s(",\"publishedAt\":");
        write_i64(w, ms);
    }
    w.s(",\"isNew\":");
    w.s(if humanized.contains("ساعة") {
        "true"
    } else {
        "false"
    });
    w.push(b'}');
    true
}

/// One parsed chapter (`chapterFrom`), pre-sort/pre-dedup.
pub(crate) struct ChapterData {
    pub(crate) id: &'static str,
    pub(crate) number: f64,
    pub(crate) int_part: &'static str,
    pub(crate) frac_part: Option<&'static str>,
    pub(crate) title: &'static str,
    pub(crate) url: &'static str,
    pub(crate) date_ms: Option<i64>,
    pub(crate) date_text: &'static str,
    pub(crate) views: Option<i64>,
}

/// `chapterFrom` (null when the builtin drops the row).
pub(crate) fn chapter_from(
    body: &'static [u8],
    obj: usize,
    series_id: &str,
    base: &str,
) -> Option<ChapterData> {
    let chapter_id = obj_i64(body, obj, "id", 0);
    if chapter_id <= 0 {
        return None;
    }
    let (int_part, frac_part, value) = chapter_number_parts(body, obj)?;
    if !value.is_finite() {
        return None;
    }
    let created_at = obj_str(body, obj, "created_at");
    let date_ms = if created_at.trim().is_empty() {
        None
    } else {
        parse_date_ms(created_at)
    };
    let mut date_text = obj_str(body, obj, "created_at_humanized");
    if date_text.trim().is_empty() {
        date_text = "";
    }
    let views_raw = obj_i64(body, obj, "views_count", 0);
    Some(ChapterData {
        id: arena_concat(&[series_id, "_", decimal_i64(chapter_id)]),
        number: value,
        int_part,
        frac_part,
        title: clean_text(obj_str(body, obj, "title")),
        url: build_chapter_url(base, series_id, chapter_id, int_part, frac_part),
        date_ms,
        date_text,
        views: if views_raw > 0 { Some(views_raw) } else { None },
    })
}

/// `extractPerson`: nested `{name}` first, then the raw string form.
pub(crate) fn extract_person(
    body: &'static [u8],
    person: crate::jsonx::Val,
    raw: &'static str,
) -> Option<&'static str> {
    if person.kind == Kind::Obj {
        let name = clean_text(obj_str(body, person.start, "name"));
        if !name.is_empty() && !name.starts_with('{') {
            return Some(name);
        }
    }
    if raw.trim().is_empty() || raw == "null" || raw.starts_with('{') {
        return None;
    }
    let cleaned = clean_text(raw);
    if cleaned.is_empty() {
        None
    } else {
        Some(cleaned)
    }
}

/// `extractAlternative`: `alternative` is a delimited string ("a/b, c،d")
/// or a JSON array encoded as a string.
pub(crate) fn extract_alternative(body: &'static [u8], obj: usize) -> StrList {
    let mut out = StrList::new(64);
    let alt = obj_str(body, obj, "alternative");
    if alt.trim().is_empty() || alt == "null" {
        return out;
    }
    if alt.trim_start().starts_with('[') {
        let bytes: &'static [u8] = alt.as_bytes();
        // SAFETY of 'static: alt is an arena-decoded `'static str`.
        let first = crate::jsonx::first_non_ws(bytes);
        if first == b'[' {
            let start = crate::jsonx::classify(bytes, 0).start;
            let n = arr_len(bytes, start);
            for i in 0..n {
                let el = arr_elem(bytes, start, i);
                let s = clean_text(val_str(bytes, el));
                if !s.is_empty() {
                    out.push(crate::arena_copy(s.as_bytes()));
                }
            }
            return out;
        }
        return out;
    }
    for part in alt.split(&['/', ',', '،'][..]) {
        let s = clean_text(part);
        if !s.is_empty() {
            out.push(crate::arena_copy(s.as_bytes()));
        }
    }
    out
}

/// `resolveGenreId` without the cross-call cache (the guest is one-shot):
/// fetches the genres array inside the calling entry, exactly the
/// cold-cache builtin path. Unresolvable -> `None` (param omitted).
pub(crate) fn resolve_genre_id(genre: &str, base: &str) -> Option<i64> {
    let url = arena_concat(&[API_BASE, "/genres/?page_size=200"]);
    let body = api_get_array_opt(url, base)?;
    let n = arr_len(body, 0);
    for i in 0..n {
        let el = arr_elem(body, 0, i);
        if el.kind != Kind::Obj {
            continue;
        }
        let name = clean_text(obj_str(body, el.start, "name"));
        if name == genre {
            return Some(obj_i64(body, el.start, "id", 0));
        }
    }
    None
}

/// The genres entry list (`getGenres`): cleaned names, sorted. Failure of
/// the array fetch degrades to an empty list, as in the builtin.
pub(crate) fn genre_names(base: &str) -> StrList {
    // Live genre count is 66 (2026-12-11); headroom over it.
    let mut names = StrList::new(256);
    let url = arena_concat(&[API_BASE, "/genres/?page_size=200"]);
    let body = match api_get_array_opt(url, base) {
        Some(b) => b,
        None => return names,
    };
    let n = arr_len(body, 0);
    for i in 0..n {
        let el = arr_elem(body, 0, i);
        if el.kind != Kind::Obj {
            continue;
        }
        let name = clean_text(obj_str(body, el.start, "name"));
        if !name.is_empty() && find_index(&names, name).is_none() {
            names.push(crate::arena_copy(name.as_bytes()));
        }
    }
    crate::helpers::sort_strs(&names)
}

/// Search/browse query encoding helper re-exported for entries
/// (`URLEncoder.encode(query.trim(), "UTF-8")` for search).
pub(crate) fn search_param(query: &str) -> &'static str {
    form_encode(query.trim())
}
