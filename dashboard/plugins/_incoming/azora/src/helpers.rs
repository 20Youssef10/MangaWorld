// Shared string/logic helpers ported from the Kotlin builtin (BaseScraper
// cleanText/encode helpers, ScraperText, Models.from) plus the small
// fragment scanners the scoped-source entries need. Everything routed
// through here is an arena/ctx slice (one instance == one call, freeze
// §1.1), hence the 'static transmutes manonga's helpers.rs uses.

use crate::json::StrList;
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

fn transmute_static(s: &str) -> &'static str {
    // SAFETY: every string reaching these helpers is an arena slice or a
    // string literal; the arena never moves or frees within a call.
    unsafe { core::mem::transmute::<&str, &'static str>(s) }
}

// ─── cleanText / case helpers (BaseScraper.kt:183, Models.kt:26-57) ─────────

/// Kotlin `String.trim()` approx: leading/trailing whitespace removed.
/// Cover scheme normalisation (Issue 4): http:// covers for the base host
/// upgrade to https://; http:// for any other host blank (per-image
/// placeholder) instead of failing the whole list in the host validator.
pub(crate) fn fix_cover(base: &str, url: &str) -> &'static str {
    if url.is_empty() || url.starts_with("https://") {
        // SAFETY: url is an arena/host slice for the whole invoke (the same
        // widening every helper in this guest already relies on); callers
        // consume the result synchronously into the output JSON.
        return transmute_static(url);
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
    transmute_static(url)
}

pub(crate) fn trim(s: &str) -> &'static str {
    transmute_static(s.trim())
}

/// Kotlin `trim().replace("\\s+".toRegex(), " ")` — Java \s is ASCII-only,
/// so only [ \t\n\x0B\f\r] runs collapse; the trim is the unicode one.
pub(crate) fn clean_text(s: &str) -> &'static str {
    let t = s.trim();
    let bytes = t.as_bytes();
    if !bytes
        .iter()
        .any(|b| matches!(b, b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r'))
    {
        return transmute_static(t);
    }
    let out = arena_alloc(t.len() + 1);
    let mut w = 0usize;
    let mut in_ws = false;
    for &b in bytes {
        if matches!(b, b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r') {
            if !in_ws {
                unsafe {
                    *out.add(w) = b' ';
                }
                w += 1;
            }
            in_ws = true;
        } else {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
            in_ws = false;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

pub(crate) fn lower_owned(s: &str) -> &'static str {
    // Cheap path: already lowercase ASCII / non-cased scripts pass through.
    let mut needs = false;
    for c in s.chars() {
        if c.is_uppercase() {
            needs = true;
            break;
        }
    }
    if !needs {
        return transmute_static(s);
    }
    let mut buf = [0u8; 4];
    let mut cap = 0usize;
    for c in s.chars() {
        cap += c.len_utf8().max(1) * 2;
    }
    let out = arena_alloc(cap.max(4));
    let mut w = 0usize;
    for c in s.chars() {
        for lc in c.to_lowercase() {
            let enc = lc.encode_utf8(&mut buf);
            let b = enc.as_bytes();
            unsafe {
                core::ptr::copy_nonoverlapping(b.as_ptr(), out.add(w), b.len());
            }
            w += b.len();
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

pub(crate) fn byte_find(hay: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if needle.is_empty() {
        return Some(from.min(hay.len()));
    }
    if hay.len() < needle.len() || from > hay.len() - needle.len() {
        // from == len-needle is still a legal last start.
        if from == hay.len() && needle.is_empty() {
            return Some(from);
        }
        if from > hay.len().saturating_sub(needle.len()) {
            return None;
        }
    }
    let mut i = from;
    while i + needle.len() <= hay.len() {
        if &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Kotlin `contains(other, ignoreCase = true)` (unicode-ish lowercasing).
pub(crate) fn contains_ci(hay: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return true;
    }
    byte_find(
        lower_owned(hay).as_bytes(),
        lower_owned(needle).as_bytes(),
        0,
    )
    .is_some()
}

/// MangaStatus.from (Models.kt:50-57), returning the enum NAME the shared
/// validator would compute host-side — used for browse filtering.
pub(crate) fn from_status(text: &str) -> &'static str {
    if contains_ci(text, "ongoing") || text.contains("مستمر") {
        "ONGOING"
    } else if contains_ci(text, "completed") || text.contains("مكتمل") {
        "COMPLETED"
    } else if contains_ci(text, "cancelled") || text.contains("ملغي") {
        "CANCELLED"
    } else if contains_ci(text, "hiatus") || text.contains("متوقف") {
        "HIATUS"
    } else {
        "UNKNOWN"
    }
}

/// MangaType.from (Models.kt:26-37) — branch order preserved verbatim
/// (مانجا is tested before مانهوا, manhua before manhwa).
pub(crate) fn from_type(text: &str) -> &'static str {
    if text.contains("مانجا") {
        "MANGA"
    } else if text.contains("مانهوا") {
        "MANHWA"
    } else if contains_ci(text, "manhua") {
        "MANHUA"
    } else if contains_ci(text, "manhwa") {
        "MANHWA"
    } else if contains_ci(text, "manga") {
        "MANGA"
    } else {
        "UNKNOWN"
    }
}

pub(crate) fn starts_with_data_ci(s: &str) -> bool {
    s.len() >= 5 && s[..5].eq_ignore_ascii_case("data:")
}

// ─── Number parsing (Kotlin toFloatOrNull/toIntOrNull: whole-token) ─────────

/// First `[0-9]+(\.[0-9]+)?` run, as digit parts (manonga first_num).
pub(crate) fn first_num(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    let s = transmute_static(text);
    let bytes = s.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && !bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i >= bytes.len() {
        return None;
    }
    let int_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let int_part = &s[int_start..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < bytes.len() && bytes[i] == b'.' {
        let fs = i + 1;
        let mut j = fs;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > fs {
            frac_part = Some(&s[fs..j]);
            for &b in &bytes[fs..j] {
                frac_val = frac_val * 10.0 + (b - b'0') as f64;
                frac_scale *= 10.0;
            }
        }
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    Some((int_part, frac_part, int_val + frac_val / frac_scale))
}

/// Whole-token decimal parse: (neg, int digits, frac digits, value).
pub(crate) fn num_parts(s: &str) -> Option<(bool, &'static str, Option<&'static str>, f64)> {
    let t = transmute_static(s.trim());
    let (neg, rest) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    let bytes = rest.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i == 0 {
        return None;
    }
    let int_part = &rest[..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < bytes.len() && bytes[i] == b'.' {
        let fs = i + 1;
        let mut j = fs;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j == fs {
            return None;
        }
        frac_part = Some(&rest[fs..j]);
        for &b in &bytes[fs..j] {
            frac_val = frac_val * 10.0 + (b - b'0') as f64;
            frac_scale *= 10.0;
        }
        i = j;
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    let mut value = int_val + frac_val / frac_scale;
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        let mut j = i + 1;
        let mut eneg = false;
        if j < bytes.len() && (bytes[j] == b'-' || bytes[j] == b'+') {
            eneg = bytes[j] == b'-';
            j += 1;
        }
        if j >= bytes.len() {
            return None;
        }
        let mut exp = 0i32;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            exp = exp * 10 + (bytes[j] - b'0') as i32;
            j += 1;
        }
        if j != bytes.len() {
            return None;
        }
        let mut m = 1.0f64;
        let mut k = 0;
        while k < exp {
            m *= 10.0;
            k += 1;
        }
        value = if eneg { value / m } else { value * m };
    }
    if i != bytes.len() {
        return None;
    }
    if neg {
        value = -value;
    }
    Some((neg, int_part, frac_part, value))
}

pub(crate) fn parse_f64_full(s: &str) -> Option<f64> {
    num_parts(s).map(|p| p.3)
}

pub(crate) fn parse_i64_full(s: &str) -> Option<i64> {
    let t = s.trim();
    let (neg, rest) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    if rest.is_empty() || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let mut v: i64 = 0;
    for b in rest.bytes() {
        v = v.checked_mul(10)?.checked_add((b - b'0') as i64)?;
    }
    Some(if neg { -v } else { v })
}

/// Leading-zero-stripped integer digits ("" and all-zero become "0").
pub(crate) fn norm_int(int_part: &str) -> &'static str {
    let t = int_part.trim_start_matches('0');
    if t.is_empty() {
        "0"
    } else {
        transmute_static(t)
    }
}

/// Kotlin `Float.toString()` shape for ordinary chapter numbers:
/// 257f -> "257.0", 11.5f -> "11.5" (used only inside chapter ids).
pub(crate) fn float_id_suffix(int_part: &str, frac_part: Option<&str>) -> &'static str {
    let norm = norm_int(int_part);
    let frac = frac_part.unwrap_or("").trim_end_matches('0');
    if frac.is_empty() {
        arena_concat(&[norm, ".0"])
    } else {
        arena_concat(&[norm, ".", frac])
    }
}

// ─── URL helpers (BaseScraper encodeForUrl/encodeForHeader/absoluteUrl) ─────

/// `encodeForUrl`: spaces become %20, nothing else changes.
pub(crate) fn encode_for_url(s: &str) -> &'static str {
    if !s.contains(' ') {
        return transmute_static(s);
    }
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        if b == b' ' {
            unsafe {
                *out.add(w) = b'%';
                *out.add(w + 1) = b'2';
                *out.add(w + 2) = b'0';
            }
            w += 3;
        } else {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
        let _ = &HEX;
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// `encodeForHeader` approximation: non-ASCII/control/space bytes become
/// %XX (java.net.URI.toASCIIString percent-encodes the same set for
/// path/query text). Used for page Referer values.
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
        return transmute_static(s);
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

/// java.net.URLEncoder.encode(s, "UTF-8"): alnum and .-*_ pass through,
/// space becomes '+', everything else %XX uppercase. (This is form
/// encoding, NOT encodeURIComponent — the builtins use URLEncoder.)
pub(crate) fn form_encode(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        let keep = b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'*' | b'_');
        if keep {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        } else if b == b' ' {
            unsafe {
                *out.add(w) = b'+';
            }
            w += 1;
        } else {
            unsafe {
                *out.add(w) = b'%';
                *out.add(w + 1) = HEX[(b >> 4) as usize];
                *out.add(w + 2) = HEX[(b & 15) as usize];
            }
            w += 3;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// BaseScraperImpl.absoluteUrl (explicit data: passthrough preserved).
pub(crate) fn absolutize(base: &str, href: &str) -> &'static str {
    let t = transmute_static(href.trim());
    if t.starts_with("http://") || t.starts_with("https://") {
        t
    } else if let Some(rest) = t.strip_prefix("//") {
        arena_concat(&["https://", rest])
    } else if t.starts_with('/') {
        arena_concat(&[base, t])
    } else if t.starts_with("data:") || t.is_empty() {
        t
    } else {
        arena_concat(&[base, "/", t])
    }
}

/// ScraperText.slugFromHref.
pub(crate) fn slug_from_href(href: &str) -> Option<&'static str> {
    let clean = href.split('?').next().unwrap_or("");
    let trimmed = clean.trim_end_matches('/');
    let last = match trimmed.rfind('/') {
        Some(i) => &trimmed[i + 1..],
        None => trimmed,
    };
    let valid =
        !last.is_empty() && !last.starts_with("page") && !last.bytes().all(|b| b.is_ascii_digit());
    if valid {
        Some(trimmed_last(last))
    } else {
        None
    }
}

fn trimmed_last(s: &str) -> &'static str {
    transmute_static(s.trim())
}

/// Last non-empty `/` segment before any `?` (manonga lastSegment).
pub(crate) fn last_segment(href: &str) -> &'static str {
    let href = transmute_static(href);
    let no_query = href.split('?').next().unwrap_or("");
    let mut last: &'static str = "";
    for seg in no_query.split('/') {
        if !seg.is_empty() {
            last = seg;
        }
    }
    last
}

// ─── List helpers ─────────────────────────────────────────────────────────────

pub(crate) fn list_contains(list: &StrList, needle: &str) -> bool {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return true;
        }
    }
    false
}

pub(crate) fn push_distinct(list: &mut StrList, value: &str) {
    if !list_contains(list, value) {
        list.push(arena_copy(value.as_bytes()));
    }
}

/// Kotlin `split("/", "|", "،", ",")` + clean + filter-blank + distinct
/// (the alternative-titles pipeline both builtins share).
pub(crate) fn split_alt_titles(raw: &str) -> StrList {
    let mut out = StrList::new(16);
    let mut start = 0usize;
    let bytes = raw.as_bytes();
    let mut i = 0usize;
    // Arabic comma is 2 UTF-8 bytes; scan chars instead of bytes.
    let mut push_part = |part: &str, out: &mut StrList| {
        let c = clean_text(part);
        if !c.is_empty() {
            push_distinct(out, c);
        }
    };
    let mut char_start = 0usize;
    for (idx, ch) in raw.char_indices() {
        if matches!(ch, '/' | '|' | ',' | '،') {
            push_part(&raw[char_start..idx], &mut out);
            char_start = idx + ch.len_utf8();
        }
        i = idx;
    }
    let _ = (start, bytes, i);
    if char_start <= raw.len() {
        push_part(&raw[char_start..], &mut out);
    }
    out
}

/// Java String.hashCode over UTF-16 code units (MangaSid visible-chapter
/// fallback ids: `"${slug}_${href.hashCode()}"`).
pub(crate) fn java_hash_code(s: &str) -> i32 {
    let mut h: i32 = 0;
    for u in s.encode_utf16() {
        h = h.wrapping_mul(31).wrapping_add(u as i32);
    }
    h
}

/// Stable descending sort of `idx` by the f64 parsed from tokens[k],
/// then by token text (the lists are reused by the detail writers).
pub(crate) fn sort_indices_desc(idx: &mut [u32], tokens: &StrList) {
    // Insertion sort, stable (strict < keeps equal keys in input order,
    // matching Kotlin's stable sortedByDescending).
    for i in 1..idx.len() {
        let key = idx[i];
        let key_val = parse_f64_full(tokens.get_str(key as usize)).unwrap_or(0.0);
        let mut j = i;
        while j > 0 {
            let prev = idx[j - 1] as usize;
            let prev_val = parse_f64_full(tokens.get_str(prev)).unwrap_or(0.0);
            if prev_val < key_val {
                idx[j] = idx[j - 1];
                j -= 1;
            } else {
                break;
            }
        }
        idx[j] = key;
    }
}

/// First `10` chars (Kotlin take(10)) — ASCII-safe for date prefixes.
pub(crate) fn take_chars(s: &str, n: usize) -> &'static str {
    let mut end = s.len();
    for (i, _) in s.char_indices() {
        if i >= 0 {
            // char index counting below via enumerate
            let _ = i;
        }
    }
    let mut count = 0usize;
    for (byte_idx, _) in s.char_indices() {
        if count == n {
            end = byte_idx;
            break;
        }
        count += 1;
    }
    if count < n {
        end = s.len();
    }
    transmute_static(&s[..end])
}
