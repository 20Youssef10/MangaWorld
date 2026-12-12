// JS-logic helpers shared by the entries; moved verbatim, see README.md.

use crate::host::resolve_url;
use crate::json::StrList;
use crate::{arena_alloc, arena_concat, str_of};

// ─── JS-logic helpers ────────────────────────────────────────────────────────

/// `lastSegment` (source.js): last non-empty `/` segment before any `?`.
pub(crate) fn last_segment(href: &str) -> &'static str {
    // SAFETY of 'static: href is always an arena/ctx slice in this guest.
    let href: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(href) };
    let no_query = href.split('?').next().unwrap_or("");
    let mut last: &'static str = "";
    for seg in no_query.split('/') {
        if !seg.is_empty() {
            last = seg;
        }
    }
    last
}

/// Second-to-last non-empty segment (home `latest` manga slug derivation).
pub(crate) fn second_last_segment(url: &str) -> &'static str {
    let url: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(url) };
    let no_query = url.split('?').next().unwrap_or("");
    let mut prev: &'static str = "";
    let mut last: &'static str = "";
    for seg in no_query.split('/') {
        if !seg.is_empty() {
            prev = last;
            last = seg;
        }
    }
    prev
}

/// `firstNum` (source.js): first `[0-9]+(\.[0-9]+)?` run, as digit parts.
pub(crate) fn first_num(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    // SAFETY of 'static: text is always an arena slice in this guest.
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(text) };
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
            i = j;
        }
    }
    let _ = i;
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    Some((int_part, frac_part, int_val + frac_val / frac_scale))
}

pub(crate) fn starts_with_data_ci(s: &str) -> bool {
    s.len() >= 5 && s[..5].eq_ignore_ascii_case("data:")
}

pub(crate) fn contains_ci_ascii(hay: &str, needle_lower: &str) -> bool {
    let h = hay.as_bytes();
    let n = needle_lower.as_bytes();
    if n.is_empty() {
        return true;
    }
    if h.len() < n.len() {
        return false;
    }
    let mut i = 0usize;
    while i + n.len() <= h.len() {
        let mut ok = true;
        for k in 0..n.len() {
            if h[i + k].to_ascii_lowercase() != n[k] {
                ok = false;
                break;
            }
        }
        if ok {
            return true;
        }
        i += 1;
    }
    false
}

/// JS `pickSrc`, minus its per-card re-query (both attribute lists are
/// selected once by the caller; the selection semantics are identical).
pub(crate) fn pick_src(doc: i32, data_srcs: &StrList, srcs: &StrList, index: usize) -> &'static str {
    let mut raw: &'static str = data_srcs.get_str(index).trim();
    if raw.is_empty() {
        raw = srcs.get_str(index).trim();
    }
    if raw.is_empty() || starts_with_data_ci(raw) {
        return "";
    }
    resolve_url(doc, raw)
}

/// Cover scheme normalisation (Issue 4): http:// covers for the base host
/// are upgraded to https:// (cleartext can never load on device, and the
/// host validator rejects http); http:// covers for any other host are
/// blanked (per-image placeholder) instead of failing the whole list.
/// https/relative-resolved covers pass through unchanged.
pub(crate) fn fix_cover(base: &str, url: &str) -> &'static str {
    if url.is_empty() || url.starts_with("https://") {
        // SAFETY: url is an arena/host slice for the whole invoke (the same
        // widening every helper in this guest already relies on); callers
        // consume the result synchronously into the output JSON.
        return unsafe { core::mem::transmute::<&str, &'static str>(url) };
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
            return arena_concat(&["https://", rest]);
        }
        return "";
    }
    unsafe { core::mem::transmute::<&str, &'static str>(url) }
}

pub(crate) fn find_index(list: &StrList, needle: &str) -> Option<usize> {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return Some(i);
        }
    }
    None
}

/// `encodeURIComponent` (source.js search): JS unreserved set passes through,
/// everything else becomes uppercase `%XX` of the UTF-8 bytes.
pub(crate) fn encode_component(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        let unreserved = b.is_ascii_alphanumeric()
            || matches!(
                b,
                b'-' | b'_' | b'.' | b'!' | b'~' | b'*' | b'\'' | b'(' | b')'
            );
        if unreserved {
            unsafe {
                *out.add(w) = b;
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

// GENRE_CATS (source.js browse): Arabic genre name -> ?cat= id. Exact-key
// lookup, as in JS; unknown genres fall back to the unfiltered list.
const GENRE_CATS: &[(&str, &str)] = &[
    ("أكشن", "1"),
    ("مغامرة", "2"),
    ("كوميدي", "3"),
    ("شياطين", "4"),
    ("دراما", "5"),
    ("إيتشي", "6"),
    ("خيال", "7"),
    ("انحراف جنسي", "8"),
    ("حريم", "9"),
    ("تاريخي", "10"),
    ("رعب", "11"),
    ("جوسي", "12"),
    ("فنون قتالية", "13"),
    ("ناضج", "14"),
    ("ميكا", "15"),
    ("غموض", "16"),
    ("وان شوت", "17"),
    ("نفسي", "18"),
    ("رومنسي", "19"),
    ("حياة مدرسية", "20"),
    ("خيال علمي", "21"),
    ("سينين", "22"),
    ("شوجو", "23"),
    ("شوجو أي", "24"),
    ("شونين", "25"),
    ("شونين أي", "26"),
    ("شريحة من الحياة", "27"),
    ("رياضة", "28"),
    ("خارق للطبيعة", "29"),
    ("مأساة", "30"),
    ("مصاصي الدماء", "31"),
    ("سحر", "32"),
    ("ويب تون", "35"),
    ("دوجينشي", "36"),
];

pub(crate) fn genre_cat(genre: &str) -> Option<&'static str> {
    for &(name, id) in GENRE_CATS {
        if name == genre {
            return Some(id);
        }
    }
    None
}

