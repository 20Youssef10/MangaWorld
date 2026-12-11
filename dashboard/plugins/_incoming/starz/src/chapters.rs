// Chapter collection (parallel arena lists, "" == absent) for the
// three-source detail merge, plus the admin-ajax JSON scanner.

use crate::dates::{arabic_date_to_epoch_ms, iso_to_epoch_ms};
use crate::helpers::{clean_text, list_contains};
use crate::json::{decode_string, skip_value, skip_ws, StrList, Writer};
use crate::{arena_copy, str_of};

// ─── Chapter collection ──────────────────────────────────────────────────────

pub(crate) struct Chapters {
    pub(crate) negs: StrList,
    pub(crate) ints: StrList,
    pub(crate) fracs: StrList,
    pub(crate) titles: StrList,
    pub(crate) has_title: StrList,
    pub(crate) urls: StrList,
    pub(crate) dates: StrList, // "" = absent, else epoch-ms decimal
    pub(crate) has_date: StrList,
    pub(crate) date_texts: StrList,
    seen: StrList,
}

impl Chapters {
    pub(crate) fn new(cap: usize) -> Self {
        Chapters {
            negs: StrList::new(cap),
            ints: StrList::new(cap),
            fracs: StrList::new(cap),
            titles: StrList::new(cap),
            has_title: StrList::new(cap),
            urls: StrList::new(cap),
            dates: StrList::new(cap),
            has_date: StrList::new(cap),
            date_texts: StrList::new(cap),
            seen: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.urls.len()
    }
    /// Pushes unless the URL was already seen (builtin distinctBy{url},
    /// first occurrence wins). Returns true when added.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn push(
        &mut self,
        neg: bool,
        int_part: &str,
        frac_part: Option<&str>,
        title: &str,
        url: &str,
        date_tok: &str,
        date_text: &str,
        has_date: bool,
    ) -> bool {
        if list_contains(&self.seen, url) {
            return false;
        }
        self.seen.push(arena_copy(url.as_bytes()));
        self.negs.push(arena_copy(if neg { b"1" } else { b"0" }));
        self.ints.push(arena_copy(int_part.as_bytes()));
        self.fracs
            .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        let has_title = !title.is_empty();
        self.titles.push(arena_copy(title.as_bytes()));
        self.has_title
            .push(arena_copy(if has_title { b"1" } else { b"0" }));
        self.urls.push(arena_copy(url.as_bytes()));
        self.dates.push(arena_copy(date_tok.as_bytes()));
        self.has_date
            .push(arena_copy(if has_date { b"1" } else { b"0" }));
        self.date_texts.push(arena_copy(date_text.as_bytes()));
        true
    }
}

pub(crate) fn num_token_i64(v: i64) -> &'static str {
    let mut w = Writer::new(24);
    w.num_i64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

/// parseChapterDate: dateText + epoch (datetime attr Instant.parse,
/// else Arabic date). Returns (has_date_el, date_text, epoch token).
pub(crate) fn chapter_date(
    date_text_raw: Option<(&str, &str)>, // (text, datetime attr)
) -> (bool, &'static str, &'static str) {
    match date_text_raw {
        None => (false, "", ""),
        Some((raw_text, datetime_attr)) => {
            let text = clean_text(raw_text);
            let dt = datetime_attr.trim();
            let ms = if !dt.is_empty() {
                iso_to_epoch_ms(dt)
            } else {
                None
            }
            .or_else(|| arabic_date_to_epoch_ms(&text));
            let tok = match ms {
                Some(v) => num_token_i64(v),
                None => "",
            };
            (true, text, tok)
        }
    }
}

pub(crate) fn parts_value(neg: bool, int_part: &str, frac_part: &str) -> f64 {
    let mut v = 0.0f64;
    for &b in int_part.as_bytes() {
        if b.is_ascii_digit() {
            v = v * 10.0 + (b - b'0') as f64;
        }
    }
    let mut frac = 0.0f64;
    let mut scale = 1.0f64;
    for &b in frac_part.as_bytes() {
        if b.is_ascii_digit() {
            frac = frac * 10.0 + (b - b'0') as f64;
            scale *= 10.0;
        }
    }
    let v = v + frac / scale;
    if neg {
        -v
    } else {
        v
    }
}

// ─── Related collection ──────────────────────────────────────────────────────

pub(crate) struct Related {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
}

impl Related {
    pub(crate) fn new(cap: usize) -> Self {
        Related {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            urls: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
    pub(crate) fn push(&mut self, slug: &str, title: &str, cover: &str, url: &str) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.urls.push(arena_copy(url.as_bytes()));
    }
}

/// Structural scan of the admin-ajax payload `{"success":bool,"data":"<html>"}`:
/// top-level keys only, so lookalike text inside the HTML cannot spoof flags.
pub(crate) fn parse_admin_json(body: &[u8]) -> (bool, &'static str) {
    let mut success = false;
    let mut data: &'static str = "";
    let mut pos = skip_ws(body, 0);
    if pos >= body.len() || body[pos] != b'{' {
        return (false, "");
    }
    pos += 1;
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() || body[pos] == b'}' {
            break;
        }
        let (kb, next) = match decode_string(body, pos) {
            Some(v) => v,
            None => break,
        };
        let key = str_of(kb);
        pos = skip_ws(body, next);
        if pos < body.len() && body[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(body, pos);
        if key == "success" {
            success = body[pos..].starts_with(b"true");
            pos = skip_value(body, pos);
        } else if key == "data" && pos < body.len() && body[pos] == b'"' {
            match decode_string(body, pos) {
                Some((vb, vn)) => {
                    data = str_of(vb);
                    pos = vn;
                }
                None => break,
            }
        } else {
            pos = skip_value(body, pos);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        break;
    }
    (success, data)
}
