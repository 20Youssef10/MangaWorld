// MangaReader-specific helpers ported from MangaReaderBaseScraper /
// BaseScraperImpl / ScraperText (see README.md module map). Generic text
// helpers (clean_text, slug_from_href, first_num, parse_full_num,
// float_id_str, preferred_at, fix_cover, encode_for_url,
// encode_header_url, absolute_url_base, form_encode) live in helpers.rs,
// copied from the areascans guest.

use crate::helpers::{parse_full_num, percent_decode_nonascii, replace_all, to_static};
use crate::{arena_concat, str_of};

// ─── slug extraction: MangaReaderBaseScraper.parseLatestChapters /
// parsePopularManga inline rule (NOT ScraperText.slugFromHref) ─────────────

/// Exact port of the base's inline slug rule:
/// `href.substringBefore("?").trimEnd('/')`, then last segment unless it is
/// blank or starts with "page" (in which case the previous segment), then
/// a final `trimEnd('/')`. An all-digit last segment is KEPT here (unlike
/// slugFromHref) — the base only skips blank/`manga` (Pattern 1) or blank
/// (latest/popular) afterwards.
pub(crate) fn slug_latest(href: &str) -> &'static str {
    let clean = href.split('?').next().unwrap_or("");
    let trimmed = clean.trim_end_matches('/');
    // split('/') keeping empty segments, mirroring Kotlin String.split.
    let mut segs: [&str; 64] = [""; 64];
    let mut n = 0usize;
    let mut rest = trimmed;
    loop {
        if n >= segs.len() {
            break;
        }
        match rest.find('/') {
            Some(idx) => {
                segs[n] = &rest[..idx];
                n += 1;
                rest = &rest[idx + 1..];
            }
            None => {
                segs[n] = rest;
                n += 1;
                break;
            }
        }
    }
    if n == 0 {
        return "";
    }
    let last = segs[n - 1];
    let chosen = if !last.is_empty() && !last.starts_with("page") {
        last
    } else if n >= 2 {
        segs[n - 2]
    } else {
        ""
    };
    to_static(chosen.trim_end_matches('/'))
}

// ─── Chapter-number fallbacks ──────────────────────────────────────────────

/// `ScraperText.lastSegmentNumber` with the DETAIL parser's exact ordering:
/// `chHref.trimEnd('/').substringAfterLast("/").substringBefore("?")` parsed
/// as a whole-segment float. (helpers::last_segment_number strips the query
/// first; the two agree except for a `?` before the last `/`, which cannot
/// occur in a path segment — kept exact here anyway.)
pub(crate) fn last_segment_number_exact(
    url: &str,
) -> Option<(bool, &'static str, Option<&'static str>, f64)> {
    let trimmed = url.trim_end_matches('/');
    let seg = match trimmed.rfind('/') {
        Some(idx) => &trimmed[idx + 1..],
        None => trimmed,
    };
    let seg = seg.split('?').next().unwrap_or(seg);
    parse_full_num(seg)
}

// ─── hijalaOwnsChapter (MangaReaderSourceScrapers.kt:28-31) ───────────────

/// Exact port of `hijalaOwnsChapter(seriesSlug, chapterUrl)`:
/// `segment = chapterUrl.trimEnd('/').substringAfterLast("/")`;
/// owned iff `segment == seriesSlug || segment.startsWith("$seriesSlug-")`.
/// No query stripping (the Kotlin has none). Pinned by HijalaOwnershipTest
/// (lookism-625 / wind-breaker-556-5 accepted; kokuma-musou-8 and
/// top-1-fighting-tutoring-01-2 for other slugs rejected).
pub(crate) fn hijala_owns_chapter(series_slug: &str, chapter_url: &str) -> bool {
    let trimmed = chapter_url.trim_end_matches('/');
    let segment = match trimmed.rfind('/') {
        Some(idx) => &trimmed[idx + 1..],
        None => trimmed,
    };
    if segment == series_slug {
        return true;
    }
    let prefix = arena_concat(&[series_slug, "-"]);
    segment.starts_with(prefix)
}

// ─── Reader-page URL scheme fix (absoluteUrl best effort) ──────────────────

/// Host part of an absolute URL (between `://` and the next `/`), or "".
pub(crate) fn host_of(url: &str) -> &'static str {
    let rest = match url.find("://") {
        Some(idx) => &url[idx + 3..],
        None => return "",
    };
    to_static(rest.split('/').next().unwrap_or(""))
}

/// Best-effort mirror of `BaseScraperImpl.absoluteUrl`'s declared-host
/// http->https upgrade for reader page URLs. The guest knows only the
/// base host (ctx carries no allowedHosts), so: https passes through;
/// http on the BASE host upgrades to https; http on any other host is
/// dropped ("" — the caller skips the page) because the host validator
/// rejects non-https page URLs outright and a foreign http URL is
/// unloadable under cleartext block anyway. Divergence vs the base
/// (which upgrades http for every manifest-declared host and passes
/// foreign http through) is documented in README.md; all three live
/// manifests' page hosts serve https (audit §§1, 2, 16).
pub(crate) fn fix_page_url(base: &str, url: &str) -> &'static str {
    let t = url.trim();
    if t.starts_with("https://") {
        return percent_decode_nonascii(to_static(t));
    }
    if let Some(rest) = t.strip_prefix("http://") {
        let host = rest.split('/').next().unwrap_or("");
        let base_host = host_of(base);
        if !base_host.is_empty() && host.eq_ignore_ascii_case(base_host) {
            return percent_decode_nonascii(arena_concat(&["https://", rest]));
        }
        return "";
    }
    ""
}

// ─── srcset (MangaReaderBaseScraper coverFrom fallback) ────────────────────

/// `BaseScraperImpl.srcsetImageUrl`: `data-srcset` (raw .ifEmpty srcset),
/// trimmed; blank or leading `data:` yields None; first comma candidate's
/// first whitespace token, kept only when non-blank and not `data:`.
pub(crate) fn srcset_first(data_srcset: &str, srcset: &str) -> Option<&'static str> {
    let raw = if !data_srcset.is_empty() {
        data_srcset
    } else {
        srcset
    };
    let t = raw.trim();
    if t.is_empty() || t.starts_with("data:") {
        return None;
    }
    let first = t.split(',').next().unwrap_or("");
    let token = first.split_whitespace().next()?;
    if token.is_empty() || token.starts_with("data:") {
        return None;
    }
    Some(to_static(token))
}

// ─── Arabic date parsing (ScraperText.parseArabicDate) ─────────────────────

const ARABIC_MONTHS: &[(&str, &str)] = &[
    ("يناير", "Jan"),
    ("فبراير", "Feb"),
    ("مارس", "Mar"),
    ("أبريل", "Apr"),
    ("مايو", "May"),
    ("يونيو", "Jun"),
    ("يوليو", "Jul"),
    ("أغسطس", "Aug"),
    ("سبتمبر", "Sep"),
    ("أكتوبر", "Oct"),
    ("نوفمبر", "Nov"),
    ("ديسمبر", "Dec"),
];

const ENGLISH_MONTHS: &[(&str, i64)] = &[
    ("Jan", 1),
    ("Feb", 2),
    ("Mar", 3),
    ("Apr", 4),
    ("May", 5),
    ("Jun", 6),
    ("Jul", 7),
    ("Aug", 8),
    ("Sep", 9),
    ("Oct", 10),
    ("Nov", 11),
    ("Dec", 12),
];

fn is_leap(y: i64) -> bool {
    (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
}

fn days_in_month(y: i64, m: i64) -> i64 {
    match m {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if is_leap(y) {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

/// Howard Hinnant's days_from_civil (proleptic Gregorian, epoch 1970-01-01).
fn days_from_civil(y_in: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y_in - 1 } else { y_in };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

/// `ScraperText.parseArabicDate`: trim, replace Arabic month names with
/// English abbreviations, then parse the strict `d MMM yyyy` shape
/// (LocalDate, UTC midnight) to epoch milliseconds. Anything else —
/// including the month-first shape the live hijala site serves
/// ("أكتوبر 22, 2024"), which the Kotlin parser also rejects — is None.
pub(crate) fn parse_arabic_date(raw: &str) -> Option<i64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut normalized: &'static str = to_static(trimmed);
    for (ar, en) in ARABIC_MONTHS {
        normalized = replace_all(normalized, ar, en);
    }
    let mut parts = normalized.split_whitespace();
    let day_s = parts.next()?;
    let mon_s = parts.next()?;
    let year_s = parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    if day_s.is_empty() || day_s.len() > 2 || !day_s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if year_s.len() != 4 || !year_s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let month = ENGLISH_MONTHS
        .iter()
        .find(|(name, _)| *name == mon_s)
        .map(|(_, m)| *m)?;
    let day: i64 = day_s.bytes().fold(0i64, |a, b| a * 10 + (b - b'0') as i64);
    let year: i64 = year_s.bytes().fold(0i64, |a, b| a * 10 + (b - b'0') as i64);
    if day < 1 || day > days_in_month(year, month) {
        return None;
    }
    Some(days_from_civil(year, month, day) * 86_400_000)
}

/// Serialises an epoch-ms value (the date parser's output range fits i64
/// days*86400000 for yyyy 0000..9999) for the JSON writer.
pub(crate) fn i64_to_str(v: i64) -> &'static str {
    if v == 0 {
        return "0";
    }
    let neg = v < 0;
    let mut n = if neg { v.wrapping_neg() } else { v };
    let mut buf = [0u8; 21];
    let mut i = 21usize;
    while n > 0 {
        i -= 1;
        buf[i] = b'0' + (n % 10) as u8;
        n /= 10;
    }
    if neg {
        i -= 1;
        buf[i] = b'-';
    }
    // SAFETY: digits and optional '-' only, valid UTF-8 by construction;
    // the buffer is stack garbage afterwards, so copy into the arena.
    let s = str_of(unsafe { core::slice::from_raw_parts(buf.as_ptr().add(i), 21 - i) });
    str_of(crate::arena_copy(s.as_bytes()))
}
