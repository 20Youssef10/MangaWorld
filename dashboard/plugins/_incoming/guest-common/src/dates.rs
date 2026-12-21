// Date parsing ports — moved verbatim from the azora/mangasid pair
// (code-identical files; Phase 3). starz keeps its local strict-parse
// variant (see starz/src/dates.rs).

// Date parsing ports: Instant.parse ?: ScraperText.parseArabicDate
// (AzoraScraper / MangaSidScraper chapter and latest-chapter dates).

// ─── Dates (Instant.parse ?: ScraperText.parseArabicDate) ────────────────────

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    // Howard Hinnant's days_from_civil (proleptic Gregorian, epoch 1970-01-01).
    let y_adj = if m <= 2 { y - 1 } else { y };
    let era = if y_adj >= 0 { y_adj } else { y_adj - 399 } / 400;
    let yoe = y_adj - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

fn digits_at(s: &str, start: usize, count: usize) -> Option<i64> {
    let b = s.as_bytes();
    if start + count > b.len() {
        return None;
    }
    let mut v: i64 = 0;
    for k in 0..count {
        if !b[start + k].is_ascii_digit() {
            return None;
        }
        v = v * 10 + (b[start + k] - b'0') as i64;
    }
    Some(v)
}

/// java.time.Instant.parse subset: YYYY-MM-DDTHH:MM:SS(.fff)?(Z|±HH:MM).
pub fn iso_to_epoch_ms(s: &str) -> Option<i64> {
    let t = s.trim();
    let b = t.as_bytes();
    if b.len() < 19 {
        return None;
    }
    let year = digits_at(t, 0, 4)?;
    if b[4] != b'-' {
        return None;
    }
    let month = digits_at(t, 5, 2)?;
    if b[7] != b'-' {
        return None;
    }
    let day = digits_at(t, 8, 2)?;
    if b[10] != b'T' && b[10] != b' ' {
        return None;
    }
    let hh = digits_at(t, 11, 2)?;
    if b[13] != b':' {
        return None;
    }
    let mm = digits_at(t, 14, 2)?;
    if b[16] != b':' {
        return None;
    }
    let ss = digits_at(t, 17, 2)?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) || hh > 23 || mm > 59 || ss > 60 {
        return None;
    }
    let mut i = 19usize;
    let mut millis: i64 = 0;
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let start = i;
        let mut frac: i64 = 0;
        let mut digits = 0usize;
        while i < b.len() && b[i].is_ascii_digit() {
            if digits < 3 {
                frac = frac * 10 + (b[i] - b'0') as i64;
                digits += 1;
            }
            i += 1;
        }
        if i == start {
            return None;
        }
        while digits < 3 {
            frac *= 10;
            digits += 1;
        }
        millis = frac;
    }
    let mut offset_ms: i64 = 0;
    if i < b.len() {
        match b[i] {
            b'Z' | b'z' => {
                i += 1;
            }
            b'+' | b'-' => {
                let sign: i64 = if b[i] == b'-' { -1 } else { 1 };
                let oh = digits_at(t, i + 1, 2)?;
                let mut j = i + 3;
                let mut om: i64 = 0;
                if j < b.len() && b[j] == b':' {
                    j += 1;
                }
                om = digits_at(t, j, 2)?;
                i = j + 2;
                offset_ms = sign * (oh * 3600 + om * 60) * 1000;
            }
            _ => return None,
        }
    }
    if i != b.len() {
        return None;
    }
    let days = days_from_civil(year, month, day);
    Some((((days * 24 + hh) * 60 + mm) * 60 + ss) * 1000 + millis - offset_ms)
}

const ARABIC_MONTHS: &[(&str, i64)] = &[
    ("يناير", 1),
    ("فبراير", 2),
    ("مارس", 3),
    ("أبريل", 4),
    ("مايو", 5),
    ("يونيو", 6),
    ("يوليو", 7),
    ("أغسطس", 8),
    ("سبتمبر", 9),
    ("أكتوبر", 10),
    ("نوفمبر", 11),
    ("ديسمبر", 12),
];

/// ScraperText.parseArabicDate: "d MMM yyyy" after Arabic-month replacement,
/// at UTC midnight.
pub fn arabic_date_to_epoch_ms(s: &str) -> Option<i64> {
    let t = s.trim();
    if t.is_empty() {
        return None;
    }
    let mut month: Option<i64> = None;
    for (name, num) in ARABIC_MONTHS {
        if t.contains(name) {
            month = Some(*num);
            break;
        }
    }
    let month = month?;
    // Day = first digit run, year = last digit run of 4.
    let mut day: Option<i64> = None;
    let mut year: Option<i64> = None;
    let bytes = t.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() {
            let start = i;
            let mut v: i64 = 0;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                v = v * 10 + (bytes[i] - b'0') as i64;
                i += 1;
            }
            let len = i - start;
            if day.is_none() {
                day = Some(v);
            }
            if len == 4 {
                year = Some(v);
            }
        } else {
            i += 1;
        }
    }
    let (day, year) = (day?, year?);
    if !(1..=31).contains(&day) {
        return None;
    }
    Some(days_from_civil(year, month, day) * 86_400_000)
}

pub fn parse_date_ms(s: &str) -> Option<i64> {
    iso_to_epoch_ms(s).or_else(|| arabic_date_to_epoch_ms(s))
}
