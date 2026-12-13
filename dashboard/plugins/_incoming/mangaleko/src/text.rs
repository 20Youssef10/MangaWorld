// Madara text/URL helpers split out of helpers.rs for the new-file size
// gate: declared-host upgrade, views extraction, Arabic dates, chapter
// title strip, alternative-title split (see the section docs inside).

use crate::helpers::{parse_i64_full, replace_all, to_static};
use crate::json::StrList;
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

// ─── Madara guest additions (Phase 8) ────────────────────────────────────────
//
// Ports of the remaining `BaseScraperImpl` / `ScraperText` helpers the
// Madara base uses: declared-host http→https upgrade (guest-side
// approximation — see `upgrade_confined`), view-count extraction,
// Arabic-date parsing, the chapter-title prefix strip, and the
// alternative-title split. Config-axis validation lives in `cfg.rs`,
// mirroring `DescriptorScraper`'s companion validators.

/// `str::trim` widened to the arena lifetime (Kotlin `trim()`).
pub(crate) fn trim_static(s: &str) -> &'static str {
    to_static(s.trim())
}

/// Kotlin `Char.isWhitespace` presence test (DescriptorScraper's axis
/// validators reject any whitespace in listPath/ajaxPath/action values).
pub(crate) fn contains_ws(s: &str) -> bool {
    s.chars().any(|c| c.is_whitespace())
}

/// Host part of an absolute URL (scheme and any `:port` cut, trailing dot
/// dropped — `java.net.URI.getHost` + `trimEnd('.')` host-policy shape).
pub(crate) fn host_of(url: &str) -> &'static str {
    let rest = match url.find("://") {
        Some(i) => &url[i + 3..],
        None => url,
    };
    let mut end = rest.len();
    for (i, b) in rest.bytes().enumerate() {
        if matches!(b, b'/' | b'?' | b'#' | b':') {
            end = i;
            break;
        }
    }
    // Userinfo never occurs in host-absolutised values; cut defensively.
    let host = &rest[..end];
    let host = match host.rfind('@') {
        Some(i) => &host[i + 1..],
        None => host,
    };
    to_static(host.trim_end_matches('.'))
}

fn ends_with_ci(hay: &str, needle: &str) -> bool {
    if hay.len() < needle.len() {
        return false;
    }
    hay[hay.len() - needle.len()..].eq_ignore_ascii_case(needle)
}

/// Guest-side declared-host test: the URL host is the base host, a
/// subdomain of it, or a parent of it. The Kotlin base consults the full
/// signed allow-list (`effectiveHosts`); the guest only knows `baseUrl`
/// from ctx, so declared SIBLING subdomains under a different registrable
/// domain (e.g. `tempsolo.mangalik.net` under a `mangaleknet.com` base)
/// are NOT upgraded here — see README.md divergences.
fn host_related(base: &str, host: &str) -> bool {
    if host.is_empty() {
        return false;
    }
    let base_host = host_of(base);
    if base_host.is_empty() {
        return false;
    }
    if host.eq_ignore_ascii_case(base_host) {
        return true;
    }
    let dot_base = crate::arena_concat(&[".", base_host]);
    if host.len() > dot_base.len() && ends_with_ci(host, dot_base) {
        return true;
    }
    let dot_host = crate::arena_concat(&[".", host]);
    base_host.len() > dot_host.len() && ends_with_ci(base_host, dot_host)
}

/// `BaseScraperImpl.absoluteUrl`'s declared-host upgrade applied to a
/// validator-confined field (coverUrl / chapter url / page url / latest
/// chapterUrl): https passes, http upgrades when the host is base-related
/// (see `host_related`), any other scheme or unrelated http blanks —
/// the areascans/procomic `fix_cover` precedent (one bad cover must not
/// fail the whole host-validated result). `""` means "drop/blank".
pub(crate) fn upgrade_confined(base: &str, url: &str) -> &'static str {
    let t = url.trim();
    if t.is_empty() {
        return "";
    }
    if t.starts_with("https://") {
        return to_static(t);
    }
    if let Some(rest) = t.strip_prefix("http://") {
        if host_related(base, host_of(t)) {
            return crate::arena_concat(&["https://", rest]);
        }
        return "";
    }
    ""
}

/// Same upgrade for opaque (non-confined) URL fields — card `url`, where
/// the Kotlin base passes foreign http through untouched.
pub(crate) fn upgrade_pass(base: &str, url: &str) -> &'static str {
    let t = url.trim();
    if let Some(rest) = t.strip_prefix("http://") {
        if host_related(base, host_of(t)) {
            return crate::arena_concat(&["https://", rest]);
        }
    }
    to_static(t)
}

/// `ScraperText.extractViews`: first `(\d[\d,.]*)\s*([KkMm]?)\s*(?:مشاهدة|
/// مشاهدات|views?|view)` match as a truncated long; a matched-but-
/// unparseable digit run yields None overall (Kotlin `toDoubleOrNull`
/// gate), it does not advance to a later match.
pub(crate) fn extract_views(text: &str) -> Option<u64> {
    let bytes = text.as_bytes();
    let mut start = 0usize;
    while start < bytes.len() {
        if !bytes[start].is_ascii_digit() {
            start += 1;
            continue;
        }
        let mut j = start;
        while j < bytes.len() && (bytes[j].is_ascii_digit() || bytes[j] == b'.' || bytes[j] == b',')
        {
            j += 1;
        }
        let digits = &text[start..j];
        let mut k = j;
        while k < bytes.len() && matches!(bytes[k], b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r') {
            k += 1;
        }
        let mut mult = 1.0f64;
        if k < bytes.len() && matches!(bytes[k], b'K' | b'k' | b'M' | b'm') {
            mult = if matches!(bytes[k], b'K' | b'k') {
                1_000.0
            } else {
                1_000_000.0
            };
            k += 1;
        }
        while k < bytes.len() && matches!(bytes[k], b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r') {
            k += 1;
        }
        let rest = &text[k..];
        let matched = rest.starts_with("مشاهدات")
            || rest.starts_with("مشاهدة")
            || rest.starts_with("views")
            || rest.starts_with("view");
        if !matched {
            // The regex engine advances one char and retries.
            start += 1;
            continue;
        }
        let cleaned: &'static str = if !digits.contains(',') {
            to_static(digits)
        } else {
            let out = arena_alloc(digits.len() + 1);
            let mut w = 0usize;
            for &b in digits.as_bytes() {
                if b != b',' {
                    unsafe {
                        *out.add(w) = b;
                    }
                    w += 1;
                }
            }
            crate::str_of(unsafe { core::slice::from_raw_parts(out, w) })
        };
        let value = parse_decimal_f64(cleaned)?;
        return Some((value * mult) as u64);
    }
    None
}

/// Java `Double.parseDouble` over the restricted digit/dot shapes the
/// views regex can capture (commas already stripped): `1234`, `1234.`,
/// `12.5`; multiple dots or stray bytes yield None.
fn parse_decimal_f64(s: &str) -> Option<f64> {
    let (int_part, frac_part) = match s.find('.') {
        Some(i) => {
            if s[i + 1..].contains('.') {
                return None;
            }
            (&s[..i], &s[i + 1..])
        }
        None => (s, ""),
    };
    if int_part.is_empty() && frac_part.is_empty() {
        return None;
    }
    if !int_part.bytes().all(|b| b.is_ascii_digit())
        || !frac_part.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let mut v = 0.0f64;
    for &b in int_part.as_bytes() {
        v = v * 10.0 + (b - b'0') as f64;
    }
    let mut scale = 1.0f64;
    for &b in frac_part.as_bytes() {
        v = v * 10.0 + (b - b'0') as f64;
        scale *= 10.0;
    }
    Some(v / scale)
}

/// Days since 1970-01-01 for a civil date (Hinnant's algorithm).
fn days_from_civil(y_in: i64, m: i64, d: i64) -> i64 {
    let mut y = y_in;
    if m <= 2 {
        y -= 1;
    }
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

fn days_in_month(y: i64, m: i64) -> i64 {
    match m {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

fn parse_date_tokens(day_s: &str, month: i64, year_s: &str) -> Option<i64> {
    if month < 1 || month > 12 {
        return None;
    }
    let day = parse_i64_full(day_s)?;
    let year = parse_i64_full(year_s)?;
    if !(1..=2).contains(&day_s.trim().len()) || day < 1 || day > days_in_month(year, month) {
        return None;
    }
    if year < 1 || year > 9999 {
        return None;
    }
    Some(days_from_civil(year, month, day) * 86_400_000)
}

const ARABIC_MONTHS: &[(&str, &str, i64)] = &[
    ("يناير", "Jan", 1),
    ("فبراير", "Feb", 2),
    ("مارس", "Mar", 3),
    ("أبريل", "Apr", 4),
    ("مايو", "May", 5),
    ("يونيو", "Jun", 6),
    ("يوليو", "Jul", 7),
    ("أغسطس", "Aug", 8),
    ("سبتمبر", "Sep", 9),
    ("أكتوبر", "Oct", 10),
    ("نوفمبر", "Nov", 11),
    ("ديسمبر", "Dec", 12),
];

fn ws_tokens(s: &'static str) -> StrList {
    let mut list = StrList::new(8);
    for tok in s.split_whitespace() {
        if list.len() >= 8 {
            break;
        }
        list.push(tok.as_bytes());
    }
    list
}

/// `ScraperText.parseArabicDate` + the MadaraBase `datePattern` fallback
/// (`"d MMMM، yyyy"`, Arabic locale): Arabic month names become English
/// abbreviations and parse as `d MMM yyyy` (strict, UTC midnight); on
/// failure the ORIGINAL text parses as day / Arabic-month(±`،`) / year.
/// Java's lenient rollover (e.g. "32 يناير") is NOT reproduced — strict
/// calendar validation instead (see README.md divergences).
pub(crate) fn parse_arabic_date(text: &str) -> Option<i64> {
    let t = text.trim();
    if t.is_empty() {
        return None;
    }
    let mut normalized: &'static str = to_static(t);
    for (ar, en, _) in ARABIC_MONTHS.iter() {
        normalized = replace_all(normalized, ar, en);
    }
    let toks = ws_tokens(normalized);
    if toks.len() == 3 {
        let month = ARABIC_MONTHS
            .iter()
            .find(|(_, en, _)| toks.get_str(1) == *en)
            .map(|(_, _, n)| *n);
        if let Some(m) = month {
            if let Some(v) = parse_date_tokens(toks.get_str(0), m, toks.get_str(2)) {
                return Some(v);
            }
        }
    }
    let toks = ws_tokens(to_static(t));
    if toks.len() != 3 {
        return None;
    }
    let month_tok = toks.get_str(1);
    let month_tok = month_tok.strip_suffix('،').unwrap_or(month_tok);
    let month = ARABIC_MONTHS
        .iter()
        .find(|(ar, _, _)| month_tok == *ar)
        .map(|(_, _, n)| *n)?;
    parse_date_tokens(toks.get_str(0), month, toks.get_str(2))
}

/// `parseChapterLi`'s title rule: remove every
/// `الفصل\s*[0-9.,]+\s*[:.]*\s*` match from the cleaned link text; the
/// caller trims/maps blank to null. Regex `\s` is the Java class here
/// (link text is already space-collapsed).
pub(crate) fn strip_chapter_prefix(text: &str) -> &'static str {
    let bytes = text.as_bytes();
    // Byte-slice needle test ONLY: `text[i..]` panics at non-char-boundary
    // indexes (i advances byte-by-byte through Arabic titles), and a Rust
    // panic spins in the `loop {}` panic handler instead of trapping —
    // the asq3 detail hang (CI run 49106857219). `bytes.starts_with`
    // never slices `str`.
    let needle = "الفصل".as_bytes();
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut i = 0usize;
    let is_ws = |b: u8| matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r');
    while i < bytes.len() {
        if bytes[i..].starts_with(needle) {
            let mut j = i + needle.len();
            while j < bytes.len() && is_ws(bytes[j]) {
                j += 1;
            }
            let digit_start = j;
            while j < bytes.len()
                && (bytes[j].is_ascii_digit() || bytes[j] == b'.' || bytes[j] == b',')
            {
                j += 1;
            }
            if j > digit_start {
                while j < bytes.len() && is_ws(bytes[j]) {
                    j += 1;
                }
                while j < bytes.len() && matches!(bytes[j], b':' | b'.') {
                    j += 1;
                }
                while j < bytes.len() && is_ws(bytes[j]) {
                    j += 1;
                }
                i = j;
                continue;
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

/// `metaValue("Alternative")` split rule: `/`, `|`, `،`, `,` separators.
/// Pieces arrive raw; the caller cleans/filters/distincts (Kotlin order).
pub(crate) fn split_alt_titles(s: &'static str) -> StrList {
    let mut out = StrList::new(16);
    let mut start = 0usize;
    let bytes = s.as_bytes();
    let comma_ar = "،".as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        let dlen = if matches!(bytes[i], b'/' | b'|' | b',') {
            1
        } else if bytes[i..].starts_with(comma_ar) {
            2
        } else {
            0
        };
        if dlen > 0 {
            if out.len() < 16 {
                out.push(s[start..i].as_bytes());
            }
            i += dlen;
            start = i;
        } else {
            i += 1;
        }
    }
    if out.len() < 16 {
        out.push(s[start..].as_bytes());
    }
    out
}

/// Decimal spelling of an i64 epoch-ms (chapter `date`), arena-backed.
pub(crate) fn i64_to_string(v: i64) -> &'static str {
    if v == 0 {
        return "0";
    }
    let neg = v < 0;
    let mut mag: u64 = if neg { (-(v + 1)) as u64 + 1 } else { v as u64 };
    let mut tmp = [0u8; 21];
    let mut i = 21usize;
    while mag > 0 {
        i -= 1;
        tmp[i] = b'0' + (mag % 10) as u8;
        mag /= 10;
    }
    let digits = crate::str_of(crate::arena_copy(&tmp[i..21]));
    if neg {
        crate::arena_concat(&["-", digits])
    } else {
        digits
    }
}
