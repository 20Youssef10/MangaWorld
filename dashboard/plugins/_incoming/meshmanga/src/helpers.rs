// Shared logic helpers ported from MeshmangaScraper.kt / BaseScraper.kt /
// ScraperText.kt: cleanText, encodeForUrl, the first-number chapter rule,
// URLEncoder form encoding (Java), ISO-8601 + Arabic date parsing
// (Instant.parse, then ScraperText.parseArabicDate), the MangaStatus /
// MangaType `from()` vocabularies, and Kotlin number display forms.

use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, str_of};

// ─── text helpers (BaseScraperImpl) ──────────────────────────────────────────

/// `cleanText()`: trim, then collapse ASCII whitespace runs to one space.
/// Cover scheme normalisation (Issue 4): http:// covers for the base host
/// upgrade to https://; http:// for any other host blank (per-image
/// placeholder) instead of failing the whole list in the host validator.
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
            return crate::arena_concat(&["https://", rest]);
        }
        return "";
    }
    unsafe { core::mem::transmute::<&str, &'static str>(url) }
}

pub(crate) fn clean_text(s: &str) -> &'static str {
    let t = s.trim();
    let bytes = t.as_bytes();
    let out = arena_alloc(bytes.len().max(1));
    let mut w = 0usize;
    let mut in_ws = false;
    let mut started = false;
    for &b in bytes {
        if matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r') {
            if started {
                in_ws = true;
            }
        } else {
            if in_ws {
                unsafe {
                    *out.add(w) = b' ';
                }
                w += 1;
                in_ws = false;
            }
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
            started = true;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// `encodeForUrl()`: only spaces are escaped (`%20`).
pub(crate) fn encode_for_url(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    if !bytes.contains(&b' ') {
        // SAFETY: callers pass arena/ctx `'static` strings (manonga pattern).
        return unsafe { core::mem::transmute::<&str, &'static str>(s) };
    }
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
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
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Java `URLEncoder.encode(s, "UTF-8")`: alphanumerics and `. - * _` pass,
/// space becomes `+`, everything else uppercase `%XX` of the UTF-8 bytes.
pub(crate) fn form_encode(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        let safe = b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'*' | b'_');
        if safe {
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

// ─── chapter numbers (MeshmangaScraper.parseChapterNumber) ──────────────────

/// First `[0-9]+(\.[0-9]+)?` run, as digit parts plus its f64 value
/// (manonga guest's `first_num`, same shape).
pub(crate) fn first_num(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    // SAFETY of 'static: text is always an arena/ctx slice in this guest.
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

/// Kotlin `buildChapterUrl` display form: integral values print without a
/// fraction (`12`), others as the normalised decimal (`11.5`).
pub(crate) fn display_number(int_part: &str, frac_part: Option<&str>) -> &'static str {
    let int_t = int_part.trim_start_matches('0');
    let int_out: &str = if int_t.is_empty() { "0" } else { int_t };
    let frac_out = frac_part.unwrap_or("").trim_end_matches('0');
    // Always arena-copy: `int_out` borrows the caller's (short-lived)
    // parameter, while the return must be the arena-owned `'static` form
    // the manonga guest's `arena_concat` produces.
    arena_concat(&[
        int_out,
        if frac_out.is_empty() { "" } else { "." },
        frac_out,
    ])
}

/// Decimal rendering of a signed 64-bit id/count (Kotlin `toString()`).
pub(crate) fn decimal_i64(v: i64) -> &'static str {
    let mut w = Writer::new(24);
    if v < 0 {
        w.push(b'-');
    }
    w.num_u64(v.unsigned_abs());
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

// ─── MangaStatus / MangaType vocabularies (Models.kt `from`) ────────────────

pub(crate) const CODE_UNKNOWN: u8 = 0;
pub(crate) const CODE_ONGOING: u8 = 1;
pub(crate) const CODE_COMPLETED: u8 = 2;
pub(crate) const CODE_CANCELLED: u8 = 3;
pub(crate) const CODE_HIATUS: u8 = 4;
pub(crate) const TYPE_MANGA: u8 = 1;
pub(crate) const TYPE_MANHWA: u8 = 2;
pub(crate) const TYPE_MANHUA: u8 = 3;

/// `MangaStatus.from(text)` (order and needles verbatim from Models.kt).
pub(crate) fn status_code_from_text(text: &str) -> u8 {
    if contains_ci_ascii(text, "ongoing") || text.contains("مستمر") {
        CODE_ONGOING
    } else if contains_ci_ascii(text, "completed") || text.contains("مكتمل") {
        CODE_COMPLETED
    } else if contains_ci_ascii(text, "cancelled") || text.contains("ملغي") {
        CODE_CANCELLED
    } else if contains_ci_ascii(text, "hiatus") || text.contains("متوقف") {
        CODE_HIATUS
    } else {
        CODE_UNKNOWN
    }
}

/// `MangaType.from(text)` (order verbatim from Models.kt).
pub(crate) fn type_code_from_text(text: &str) -> u8 {
    if text.contains("مانجا") {
        TYPE_MANGA
    } else if text.contains("مانهوا") {
        TYPE_MANHWA
    } else if contains_ci_ascii(text, "manhua") {
        TYPE_MANHUA
    } else if contains_ci_ascii(text, "manhwa") {
        TYPE_MANHWA
    } else if contains_ci_ascii(text, "manga") {
        TYPE_MANGA
    } else {
        CODE_UNKNOWN
    }
}

/// ctx `status` enum name (`MangaStatus.name`) -> code.
pub(crate) fn status_code_from_ctx(name: &str) -> u8 {
    match name {
        "ONGOING" => CODE_ONGOING,
        "COMPLETED" => CODE_COMPLETED,
        "CANCELLED" => CODE_CANCELLED,
        "HIATUS" => CODE_HIATUS,
        _ => CODE_UNKNOWN,
    }
}

/// ctx `type` enum name (`MangaType.name`) -> code.
pub(crate) fn type_code_from_ctx(name: &str) -> u8 {
    match name {
        "MANGA" => TYPE_MANGA,
        "MANHWA" => TYPE_MANHWA,
        "MANHUA" => TYPE_MANHUA,
        _ => CODE_UNKNOWN,
    }
}

// ─── dates (Instant.parse, then ScraperText.parseArabicDate) ────────────────

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y_adj = if m <= 2 { y - 1 } else { y };
    let era = if y_adj >= 0 { y_adj } else { y_adj - 399 } / 400;
    let yoe = y_adj - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

fn take_digits(b: &[u8], i: &mut usize, max: usize) -> Option<i64> {
    let mut v: i64 = 0;
    let mut n = 0usize;
    while *i < b.len() && b[*i].is_ascii_digit() && n < max {
        v = v * 10 + (b[*i] - b'0') as i64;
        *i += 1;
        n += 1;
    }
    if n == 0 {
        None
    } else {
        Some(v)
    }
}

/// `java.time.Instant.parse` for the shapes the live API emits
/// (`2026-12-11T16:07:13.629408Z`, optional fractional seconds and numeric
/// offset). Returns epoch milliseconds (sub-millisecond digits truncated,
/// as `Instant.toEpochMilli` does).
pub(crate) fn parse_instant_ms(s: &str) -> Option<i64> {
    let b = s.trim().as_bytes();
    let mut i = 0usize;
    let mut sign: i64 = 1;
    if i < b.len() && b[i] == b'-' {
        sign = -1;
        i += 1;
    }
    let year = take_digits(b, &mut i, 10)? * sign;
    if i >= b.len() || b[i] != b'-' {
        return None;
    }
    i += 1;
    let month = take_digits(b, &mut i, 2)?;
    if !(1..=12).contains(&month) || i >= b.len() || b[i] != b'-' {
        return None;
    }
    i += 1;
    let day = take_digits(b, &mut i, 2)?;
    if !(1..=31).contains(&day) || i >= b.len() || b[i] != b'T' {
        return None;
    }
    i += 1;
    let hh = take_digits(b, &mut i, 2)?;
    if i >= b.len() || b[i] != b':' {
        return None;
    }
    i += 1;
    let mm = take_digits(b, &mut i, 2)?;
    if i >= b.len() || b[i] != b':' {
        return None;
    }
    i += 1;
    let ss = take_digits(b, &mut i, 2)?;
    if hh > 23 || mm > 59 || ss > 60 {
        return None;
    }
    let mut ms: i64 = 0;
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let mut place = 100i64;
        let mut any = false;
        while i < b.len() && b[i].is_ascii_digit() {
            if place > 0 {
                ms += (b[i] - b'0') as i64 * place;
                place /= 10;
            }
            i += 1;
            any = true;
        }
        if !any {
            return None;
        }
    }
    let mut offset_secs: i64 = 0;
    if i < b.len() && (b[i] == b'Z' || b[i] == b'z') {
        i += 1;
    } else if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
        let osign: i64 = if b[i] == b'-' { -1 } else { 1 };
        i += 1;
        let oh = take_digits(b, &mut i, 2)?;
        if i < b.len() && b[i] == b':' {
            i += 1;
        }
        let om = take_digits(b, &mut i, 2)?;
        offset_secs = osign * (oh * 3600 + om * 60);
    } else {
        return None;
    }
    if i != b.len() {
        return None;
    }
    let days = days_from_civil(year, month, day);
    let secs = days * 86_400 + hh * 3600 + mm * 60 + ss - offset_secs;
    Some(secs * 1000 + ms)
}

const AR_MONTHS: &[&str] = &[
    "يناير",
    "فبراير",
    "مارس",
    "أبريل",
    "مايو",
    "يونيو",
    "يوليو",
    "أغسطس",
    "سبتمبر",
    "أكتوبر",
    "نوفمبر",
    "ديسمبر",
];
const EN_MONTHS: &[&str] = &[
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
];

/// `ScraperText.parseArabicDate`: "d MMM yyyy" after Arabic-month
/// replacement, at UTC midnight. Accepts Arabic month names and English
/// month abbreviations/names (the formatter's `MMM`).
pub(crate) fn parse_arabic_date(s: &str) -> Option<i64> {
    let mut it = s.split_whitespace();
    let day_tok = it.next()?;
    let mon_tok = it.next()?;
    let year_tok = it.next()?;
    if it.next().is_some() {
        return None;
    }
    let day: i64 = day_tok.parse().ok()?;
    let year: i64 = year_tok.parse().ok()?;
    if !(1..=31).contains(&day) || year == 0 {
        return None;
    }
    let mut month: Option<i64> = None;
    for (idx, name) in AR_MONTHS.iter().enumerate() {
        if mon_tok == *name {
            month = Some(idx as i64 + 1);
            break;
        }
    }
    let month = match month {
        Some(m) => m,
        None => {
            let mut found: Option<i64> = None;
            for (idx, name) in EN_MONTHS.iter().enumerate() {
                let nb = name.as_bytes();
                let tb = mon_tok.as_bytes();
                if tb.len() >= 3
                    && tb[..3]
                        .iter()
                        .zip(nb.iter())
                        .all(|(a, b)| a.eq_ignore_ascii_case(b))
                {
                    found = Some(idx as i64 + 1);
                    break;
                }
            }
            found?
        }
    };
    Some(days_from_civil(year, month, day) * 86_400_000)
}

/// Meshmanga chapter-date rule: `Instant.parse` first, Arabic date second.
pub(crate) fn parse_date_ms(s: &str) -> Option<i64> {
    parse_instant_ms(s).or_else(|| parse_arabic_date(s))
}

// ─── string lists ─────────────────────────────────────────────────────────────

pub(crate) fn find_index(list: &StrList, needle: &str) -> Option<usize> {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return Some(i);
        }
    }
    None
}

/// Ascending sort (Kotlin `sorted()` on strings: UTF-8 byte order equals
/// UTF-16 code-unit order for the BMP text these lists carry).
pub(crate) fn sort_strs(list: &StrList) -> StrList {
    let n = list.len();
    let mut out = StrList::new(n);
    if n <= 1 {
        for i in 0..n {
            let s = list.get_str(i);
            out.push(s.as_bytes());
        }
        return out;
    }
    let p = arena_alloc(n * core::mem::size_of::<&str>()) as *mut &'static str;
    for i in 0..n {
        unsafe {
            core::ptr::write(p.add(i), list.get_str(i));
        }
    }
    let arr = unsafe { core::slice::from_raw_parts_mut(p, n) };
    arr.sort_unstable();
    for i in 0..n {
        out.push(arr[i].as_bytes());
    }
    out
}
