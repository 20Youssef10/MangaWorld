// Shared string/logic helpers ported from the Kotlin builtin helpers
// (`BaseScraperImpl` extensions + `ScraperText` + `MangaStatus.from` /
// `MangaType.from`). All guest strings live in the bump arena or the
// host-written ctx/select buffers and are never moved or freed during the
// single call, so subslices can soundly be widened to &'static str.

use crate::json::StrList;
use crate::{arena_alloc, str_of};

// Byte-identical shared core lives in guest-common (Phase 3);
// the guest-local variants below (fix_cover and any guest-only
// fns) keep this guest's exact pre-migration semantics.
pub(crate) use guest_common::helpers::{to_static, clean_text, starts_with_data, contains_sub, find_sub, contains_ci_ascii, char_len, replace_all, encode_for_url, form_encode, first_num, parse_full_num, parse_i64_full, slug_from_href, slug_after_series, after_last_slash, last_segment_number, status_from, type_from, preferred_at, encode_header_url, float_id_str};

/// `BaseScraperImpl.preferredImageUrl` over doc-wide parallel attribute
/// lists (data-src, data-lazy-src, src), index-aligned by the caller:
/// data-src/data-lazy-src first, then src, skipping blank and `data:`
/// values; `""` when the element has no usable URL. The host absolutises
/// all three attributes (`URL_ATTRS`), matching Jsoup's `abs:src` leg.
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

