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
use crate::{arena_alloc, str_of};

// Byte-identical shared core lives in guest-common (Phase 3);
// the guest-local variants below (fix_cover and any guest-only
// fns) keep this guest's exact pre-migration semantics.
pub(crate) use guest_common::helpers::{to_static, clean_text, starts_with_data, contains_sub, find_sub, contains_ci_ascii, char_len, replace_all, encode_for_url, form_encode, first_num, parse_full_num, parse_i64_full, slug_from_href, slug_after_series, after_last_slash, last_segment_number, status_from, type_from, preferred_at, encode_header_url, float_id_str, find_assign_digits, absolute_url_base};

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

