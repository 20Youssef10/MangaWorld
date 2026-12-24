// Shared string/logic helpers ported from the Kotlin builtin helpers
// (`BaseScraperImpl` extensions + `ScraperText` + `MangaStatus.from` /
// `MangaType.from`), plus the WordPress-AJAX parsing helpers this source
// needs (chapter-id assignment scan, builtin `absoluteUrl` mirror).
// All guest strings live in the bump arena or the host-written
// ctx/select buffers and are never moved or freed during the single
// call, so subslices can soundly be widened to &'static str.

/// `BaseScraperImpl.USER_AGENT` (the builtin sends it explicitly on its
/// raw OkHttp AJAX calls; the host fetcher defaults to the same literal).
pub(crate) const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36";

use crate::json::StrList;
use crate::{arena_alloc, arena_copy, str_of};

// Byte-identical shared core lives in guest-common (Phase 3);
// the guest-local variants below (fix_cover and any guest-only
// fns) keep this guest's exact pre-migration semantics.
pub(crate) use guest_common::helpers::{to_static, clean_text, starts_with_data, contains_sub, find_sub, contains_ci_ascii, char_len, replace_all, encode_for_url, form_encode, first_num, parse_full_num, parse_i64_full, slug_from_href, slug_after_series, after_last_slash, last_segment_number, status_from, type_from, encode_header_url, float_id_str, find_assign_digits};

pub(crate) fn list_contains(list: &StrList, needle: &str) -> bool {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return true;
        }
    }
    false
}

/// `encodeForHeader` approximation (BaseScraper.kt:192-196): non-ASCII /
/// control / space bytes become `%XX` (java.net.URI.toASCIIString
/// percent-encodes the same set for path/query text). Used for Referer
/// header values. Mangasid guest port, verbatim semantics.
pub(crate) fn encode_for_header(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let mut simple = true;
    for &b in bytes {
        if b <= 0x20 || b >= 0x7f {
            simple = false;
            break;
        }
    }
    if simple {
        return to_static(s);
    }
    let out = arena_alloc(bytes.len() * 3);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        if b <= 0x20 || b >= 0x7f {
            unsafe {
                *out.add(w) = b'%';
                *out.add(w + 1) = HEX[(b >> 4) as usize];
                *out.add(w + 2) = HEX[(b & 15) as usize];
            }
            w += 3;
        } else {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Cover scheme normalisation (Issue 4): http:// covers for the base host
/// upgrade to https://; http:// for any other host blank (per-image
/// placeholder) instead of failing the whole list in the host validator.
pub(crate) fn fix_cover(base: &str, url: &str) -> &'static str {
    if url.is_empty() || url.starts_with("https://") {
        // SAFETY: url is an arena/host slice for the whole invoke (the same
        // widening every helper in this guest already relies on); callers
        // consume the result synchronously into the output JSON.
        return to_static(url);
    }
    if let Some(rest) = url.strip_prefix("http://") {
        let host = rest.split('/').next().unwrap_or("");
        let base_host = base
            .strip_prefix("https://")
            .or_else(|| base.strip_prefix("http://"))
            .unwrap_or(base)
            .split('/')
            .next()
            .unwrap_or("");
        if !base_host.is_empty() && host.eq_ignore_ascii_case(base_host) {
            return crate::arena_concat(&["https://", rest]);
        }
        return "";
    }
    to_static(url)
}

/// Mirrors `BaseScraperImpl.absoluteUrl(base)` for strings that arrive
/// inside JSON payloads (no Jsoup document to absolutise against):
/// http(s) pass through, `//` gains https:, leading `/` joins the base,
/// `data:` and blank pass through, anything else joins base + "/".
pub(crate) fn absolute_url_base(base: &str, s: &str) -> &'static str {
    let t = s.trim();
    if t.is_empty() || t.starts_with("data:") {
        return to_static(t);
    }
    if let Some(rest) = t.strip_prefix("http://") {
        // Issue 2 mirror: same-host http upgrades to https (cleartext can
        // never load on device); foreign http passes through unchanged.
        let host = rest.split('/').next().unwrap_or("");
        let base_host = base
            .strip_prefix("https://")
            .or_else(|| base.strip_prefix("http://"))
            .unwrap_or(base)
            .split('/')
            .next()
            .unwrap_or("");
        if !base_host.is_empty() && host.eq_ignore_ascii_case(base_host) {
            return crate::arena_concat(&["https://", rest]);
        }
        return to_static(t);
    }
    if t.starts_with("https://") {
        return to_static(t);
    }
    if let Some(rest) = t.strip_prefix("//") {
        return crate::arena_concat(&["https://", rest]);
    }
    if t.starts_with('/') {
        return crate::arena_concat(&[base, t]);
    }
    crate::arena_concat(&[base, "/", t])
}

/// `ScraperText.extractViews`: number + optional K/M + a
/// مشاهدة/مشاهدات/views/view label, returned as the decimal count string
/// the builtin stores (`extractViews(...)?.toString()`).
pub(crate) fn extract_views(text: &str) -> Option<&'static str> {
    let bytes = text.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if !bytes[i].is_ascii_digit() {
            i += 1;
            continue;
        }
        let run_start = i;
        while i < bytes.len() && (bytes[i].is_ascii_digit() || bytes[i] == b',' || bytes[i] == b'.')
        {
            i += 1;
        }
        let run = &text[run_start..i];
        let trimmed_end = run_start + run.trim_end_matches(|c| c == ',' || c == '.').len();
        // Parse the run with commas stripped (trailing ,/. trimmed the
        // way the regex's greedy-but-backtracking match would settle).
        let cleaned: &'static str = {
            let trimmed = &text[run_start..trimmed_end];
            let out = arena_alloc(trimmed.len() + 1);
            let mut w = 0usize;
            for &b in trimmed.as_bytes() {
                if b != b',' {
                    unsafe {
                        *out.add(w) = b;
                    }
                    w += 1;
                }
            }
            str_of(unsafe { core::slice::from_raw_parts(out, w) })
        };
        let (neg, int_part, frac_part, base) = match parse_full_num(cleaned) {
            Some(v) => v,
            None => continue,
        };
        let _ = (neg, int_part, frac_part);
        // After the run: whitespace, optional K/M, whitespace, keyword.
        let after_num = &text[trimmed_end..];
        let rest = after_num.trim_start_matches(|c: char| c.is_whitespace());
        let (mult, after_mult) = match rest.chars().next() {
            Some(c @ ('K' | 'k')) => (1_000f64, &rest[c.len_utf8()..]),
            Some(c @ ('M' | 'm')) => (1_000_000f64, &rest[c.len_utf8()..]),
            _ => (1.0f64, rest),
        };
        let tail = after_mult.trim_start_matches(|c: char| c.is_whitespace());
        let tb = tail.as_bytes();
        let has_kw = tail.starts_with("مشاهدات")
            || tail.starts_with("مشاهدة")
            || (tb.len() >= 4 && tb[..4].eq_ignore_ascii_case(b"view"));
        if has_kw {
            let total = (base * mult) as u64;
            let out = arena_alloc(24);
            let mut tmp = [0u8; 20];
            let mut pos = 20usize;
            let mut v = total;
            if v == 0 {
                tmp[19] = b'0';
                pos = 19;
            }
            while v > 0 {
                pos -= 1;
                tmp[pos] = b'0' + (v % 10) as u8;
                v /= 10;
            }
            unsafe {
                core::ptr::copy_nonoverlapping(tmp.as_ptr().add(pos), out, 20 - pos);
            }
            return Some(str_of(unsafe {
                core::slice::from_raw_parts(out, 20 - pos)
            }));
        }
        // No match at this run: i already sits past it; keep scanning.
    }
    None
}

/// Starz `parseChapterTitle`: removes every `الفصل\s*[0-9.,]+\s*[:.]*\s*`
/// match (Kotlin Regex.replace, all occurrences), trims, empty -> None
/// (title omitted). Input is already cleanText()ed by callers.
pub(crate) fn parse_chapter_title(full: &'static str) -> &'static str {
    let mut out: &'static str = full;
    loop {
        let idx = match find_sub(out, "الفصل") {
            Some(i) => i,
            None => break,
        };
        let after = &out[idx + "الفصل".len()..];
        let after_ws = after.trim_start();
        let bytes = after_ws.as_bytes();
        let mut j = 0usize;
        while j < bytes.len() && (bytes[j].is_ascii_digit() || bytes[j] == b',' || bytes[j] == b'.')
        {
            j += 1;
        }
        if j == 0 {
            break;
        }
        let mut tail = &after_ws[j..];
        loop {
            let t = tail.trim_start();
            if t.starts_with(':') || t.starts_with('.') {
                tail = &t[1..];
            } else {
                tail = t;
                break;
            }
        }
        let tail = tail.trim_start();
        let mut joined = crate::arena_concat(&[&out[..idx], tail]);
        joined = joined.trim();
        out = joined;
    }
    out.trim()
}

/// Starz alternative-titles pipeline: split on `/`, `|`, `،`, `,`
/// (Kotlin `split("/", "|", "،", ",")` literal delimiters), clean,
/// drop blanks, distinct. Returns the cleaned parts list.
pub(crate) fn split_alt_titles(raw: &str) -> StrList {
    let mut out = StrList::new(16);
    let mut start = 0usize;
    for (idx, ch) in raw.char_indices() {
        if matches!(ch, '/' | '|' | ',' | '،') {
            let part = clean_text(&raw[start..idx]);
            if !part.is_empty() && !list_contains(&out, part) {
                out.push(arena_copy(part.as_bytes()));
            }
            start = idx + ch.len_utf8();
        }
    }
    let part = clean_text(&raw[start..]);
    if !part.is_empty() && !list_contains(&out, part) {
        out.push(arena_copy(part.as_bytes()));
    }
    out
}

/// Raw attribute value from an HTML tag string (first `name="..."` /
/// `name='...'` preceded by whitespace), "" when absent. Unlike the host
/// `mw_select_attr` (which absolutises URL attrs via
/// `URI.resolve().toASCIIString()`, percent-encoding non-ASCII path
/// bytes), this returns the attribute exactly as written — matching
/// Jsoup `abs:src`/raw attr behaviour for cover URLs (e.g. Arabic-digit
/// filenames stay raw; the builtin's `.absoluteUrl()` then only joins
/// against the base, never encodes).
pub(crate) fn raw_attr(tag: &str, name: &str) -> &'static str {
    let bytes = tag.as_bytes();
    let nb = name.as_bytes();
    if nb.is_empty() || bytes.len() < nb.len() {
        return "";
    }
    let mut i = 0usize;
    while i + nb.len() <= bytes.len() {
        if &bytes[i..i + nb.len()] == nb
            && (i == 0 || matches!(bytes[i - 1], b' ' | b'\t' | b'\n' | b'\r'))
        {
            let mut j = i + nb.len();
            while j < bytes.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | b'\r') {
                j += 1;
            }
            if j < bytes.len() && bytes[j] == b'=' {
                j += 1;
                while j < bytes.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | b'\r') {
                    j += 1;
                }
                if j < bytes.len() && (bytes[j] == b'"' || bytes[j] == b'\'') {
                    let q = bytes[j];
                    let start = j + 1;
                    let mut k = start;
                    while k < bytes.len() && bytes[k] != q {
                        k += 1;
                    }
                    return to_static(&tag[start..k]);
                }
            }
        }
        i += 1;
    }
    ""
}

/// First `<img>` tag in an HTML fragment and its raw
/// (data-src, data-lazy-src, src) attributes. When `require_class` is
/// set, only imgs whose class token list contains it qualify (the
/// builtin's `.item-thumb img.img-responsive` presence rule read off
/// the fragment string). None when no matching img exists.
pub(crate) fn first_img_raw(
    html: &str,
    require_class: Option<&str>,
) -> Option<(&'static str, &'static str, &'static str)> {
    let bytes = html.as_bytes();
    let mut pos = 0usize;
    loop {
        let rel = find_sub(&html[pos..], "<img")?;
        let start = pos + rel;
        let after = start + 4;
        if after < bytes.len()
            && !matches!(bytes[after], b' ' | b'\t' | b'\n' | b'\r' | b'/' | b'>')
        {
            pos = after;
            continue;
        }
        // Tag end: first '>' outside quotes.
        let mut j = after;
        let mut quote: u8 = 0;
        while j < bytes.len() {
            let b = bytes[j];
            if quote != 0 {
                if b == quote {
                    quote = 0;
                }
            } else if b == b'"' || b == b'\'' {
                quote = b;
            } else if b == b'>' {
                break;
            }
            j += 1;
        }
        if j >= bytes.len() {
            return None;
        }
        let tag = &html[start..=j];
        if let Some(req) = require_class {
            let class = raw_attr(tag, "class");
            if !class.split_whitespace().any(|t| t == req) {
                pos = j + 1;
                continue;
            }
        }
        return Some((
            raw_attr(tag, "data-src"),
            raw_attr(tag, "data-lazy-src"),
            raw_attr(tag, "src"),
        ));
    }
}

/// `preferredImageUrl` over RAW attribute values (data-src/data-lazy
/// first, then src; blank and `data:` skipped). Callers absolutise the
/// result with `absolute_url_base` (no encoding), mirroring the
/// builtin's `preferredImageUrl()?.absoluteUrl()` chain.
pub(crate) fn preferred_raw(data_src: &str, data_lazy: &str, src: &str) -> &'static str {
    let ds = data_src.trim();
    let chosen = if ds.is_empty() { data_lazy.trim() } else { ds };
    if !chosen.is_empty() && !chosen.starts_with("data:") {
        return to_static(chosen);
    }
    let src = src.trim();
    if !src.is_empty() && !src.starts_with("data:") {
        return to_static(src);
    }
    ""
}

/// `preferred_at` (starz-local, Phase 3): identical body to the common
/// helpers version, but typed on this guest's grow-line `StrList` shim ---
/// the common signature binds guest-common's trap-on-overflow `StrList`.
pub(crate) fn preferred_at(i: usize, lists: (&StrList, &StrList, &StrList)) -> &'static str {
    let (ds, lz, srcs) = lists;
    let data_src = ds.get_str(i).trim();
    let chosen_data = if data_src.is_empty() {
        lz.get_str(i).trim()
    } else {
        data_src
    };
    if !chosen_data.is_empty() && !starts_with_data(chosen_data) {
        return to_static(chosen_data);
    }
    let src = srcs.get_str(i).trim();
    if !src.is_empty() && !starts_with_data(src) {
        return to_static(src);
    }
    ""
}
