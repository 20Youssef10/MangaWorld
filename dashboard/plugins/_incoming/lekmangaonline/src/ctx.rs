// Entry-call ctx JSON (freeze section 1.5); areascans base plus the
// additive `"config"` object (Phase 8): the signed manifest's `config`
// string map, threaded by `WasmScraper` only when non-empty. Guests that
// predate the key skip its object value via `skip_value` (verified in the
// areascans/meshmanga/manonga parsers' unknown-key handling); this guest
// reads entries through `Ctx::cfg_get`.

use crate::json::{decode_string, skip_value, skip_ws, StrList};
use crate::str_of;

// ─── ctx (freeze §1.5; fields ScriptScraper/WasmScraper build) ──────────────

pub(crate) struct PageNum {
    pub(crate) neg: bool,
    pub(crate) int_part: &'static str,
    pub(crate) frac_part: Option<&'static str>,
    pub(crate) value: f64,
}

pub(crate) struct Ctx {
    pub(crate) base_url: Option<&'static str>,
    pub(crate) slug: Option<&'static str>,
    pub(crate) chapter_url: Option<&'static str>,
    pub(crate) query: Option<&'static str>,
    pub(crate) genre: Option<&'static str>,
    pub(crate) status: Option<&'static str>,
    pub(crate) type_: Option<&'static str>,
    pub(crate) sort: Option<&'static str>,
    pub(crate) page: Option<PageNum>,
    /// Parallel manifest-config key/value lists (additive `"config"`).
    pub(crate) cfg_keys: StrList,
    pub(crate) cfg_vals: StrList,
}

impl Ctx {
    pub(crate) fn base(&self) -> &'static str {
        self.base_url.unwrap_or("")
    }
    pub(crate) fn slug(&self) -> &'static str {
        self.slug.unwrap_or("")
    }
    pub(crate) fn chapter_url(&self) -> &'static str {
        self.chapter_url.unwrap_or("")
    }
    /// JS `ctx.page && ctx.page > 0 ? ctx.page : 1` (browse).
    pub(crate) fn page_value(&self) -> (bool, &'static str, Option<&'static str>) {
        match &self.page {
            Some(p) if p.value > 0.0 => (p.neg, p.int_part, p.frac_part),
            _ => (false, "1", None),
        }
    }
    /// Raw integer page as the Kotlin builtin interpolates it (`page=$page`,
    /// `page <= 1` branches). Absent/non-positive collapses to 1, which is
    /// what `WasmScraper`'s callers always send anyway (page >= 1).
    /// One manifest-config entry by literal key (`PluginConfigKeys` names),
    /// first occurrence wins (host ctx is a strict duplicate-free object).
    pub(crate) fn cfg_get(&self, key: &str) -> Option<&'static str> {
        for i in 0..self.cfg_keys.len() {
            if self.cfg_keys.get_str(i) == key {
                return Some(self.cfg_vals.get_str(i));
            }
        }
        None
    }
    pub(crate) fn page_i64(&self) -> i64 {
        match &self.page {
            Some(p) if p.value > 0.0 => p.value as i64,
            _ => 1,
        }
    }
}

fn parse_number_token(tok: &'static [u8]) -> PageNum {
    let s = str_of(tok);
    let (neg, rest) = match s.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    let bytes = rest.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let int_part = &rest[..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < bytes.len() && bytes[i] == b'.' {
        let start = i + 1;
        let mut j = start;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > start {
            frac_part = Some(&rest[start..j]);
            for &b in &bytes[start..j] {
                frac_val = frac_val * 10.0 + (b - b'0') as f64;
                frac_scale *= 10.0;
            }
            i = j;
        }
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    let mut value = int_val + frac_val / frac_scale;
    // Exponent (Jackson never emits one for an Int page; handled for safety).
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        let mut j = i + 1;
        let mut eneg = false;
        if j < bytes.len() && (bytes[j] == b'-' || bytes[j] == b'+') {
            eneg = bytes[j] == b'-';
            j += 1;
        }
        let mut exp = 0i32;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            exp = exp * 10 + (bytes[j] - b'0') as i32;
            j += 1;
        }
        let mut m = 1.0f64;
        let mut k = 0;
        while k < exp {
            m *= 10.0;
            k += 1;
        }
        value = if eneg { value / m } else { value * m };
    }
    if neg {
        value = -value;
    }
    PageNum {
        neg,
        int_part,
        frac_part,
        value,
    }
}


/// Parses the `"config"` object starting at `{`: string entries only,
/// bounded (64 entries, key <= 256 chars, value <= 4096 chars — anything
/// beyond is skipped by value, the fail-closed shape the Kotlin axis
/// validators apply at use sites). Returns the position past `}`.
fn parse_config_object(
    ctx: &'static [u8],
    mut pos: usize,
    keys: &mut StrList,
    vals: &mut StrList,
) -> usize {
    pos += 1; // consume '{'
    loop {
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() || ctx[pos] == b'}' {
            return if pos < ctx.len() { pos + 1 } else { pos };
        }
        let (key_bytes, next) = match decode_string(ctx, pos) {
            Some(v) => v,
            None => return ctx.len(),
        };
        let key = str_of(key_bytes);
        pos = skip_ws(ctx, next);
        if pos < ctx.len() && ctx[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() {
            return pos;
        }
        if key == "config" && ctx[pos] == b'{' {
            pos = parse_config_object(ctx, pos, &mut out.cfg_keys, &mut out.cfg_vals);
        } else if ctx[pos] == b'"' {
            let (val_bytes, vnext) = match decode_string(ctx, pos) {
                Some(v) => v,
                None => return ctx.len(),
            };
            if keys.len() < 64 && key.len() <= 256 && val_bytes.len() <= 4096 {
                keys.push(key_bytes);
                vals.push(val_bytes);
            }
            pos = vnext;
        } else {
            pos = skip_value(ctx, pos);
        }
        pos = skip_ws(ctx, pos);
        if pos < ctx.len() && ctx[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < ctx.len() && ctx[pos] == b'}' {
            return pos + 1;
        }
        if pos >= ctx.len() {
            return pos;
        }
    }
}

pub(crate) fn parse_ctx(ctx: &'static [u8]) -> Ctx {
    let mut out = Ctx {
        base_url: None,
        slug: None,
        chapter_url: None,
        query: None,
        genre: None,
        status: None,
        type_: None,
        sort: None,
        page: None,
        cfg_keys: StrList::new(64),
        cfg_vals: StrList::new(64),
    };
    let mut pos = skip_ws(ctx, 0);
    if pos >= ctx.len() || ctx[pos] != b'{' {
        return out;
    }
    pos += 1;
    loop {
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() || ctx[pos] == b'}' {
            break;
        }
        let (key_bytes, next) = match decode_string(ctx, pos) {
            Some(v) => v,
            None => break,
        };
        let key = str_of(key_bytes);
        pos = skip_ws(ctx, next);
        if pos < ctx.len() && ctx[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() {
            break;
        }
        if key == "config" && ctx[pos] == b'{' {
            pos = parse_config_object(ctx, pos, &mut out.cfg_keys, &mut out.cfg_vals);
        } else if ctx[pos] == b'"' {
            let (val_bytes, vnext) = match decode_string(ctx, pos) {
                Some(v) => v,
                None => break,
            };
            let val = str_of(val_bytes);
            match key {
                "baseUrl" => out.base_url = Some(val),
                "slug" => out.slug = Some(val),
                "chapterUrl" => out.chapter_url = Some(val),
                "query" => out.query = Some(val),
                "genre" => out.genre = Some(val),
                "status" => out.status = Some(val),
                "type" => out.type_ = Some(val),
                "sort" => out.sort = Some(val),
                _ => {}
            }
            pos = vnext;
        } else if ctx[pos] == b'-' || ctx[pos].is_ascii_digit() {
            let start = pos;
            let mut i = pos;
            while i < ctx.len() && matches!(ctx[i], b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E')
            {
                i += 1;
            }
            if key == "page" {
                out.page = Some(parse_number_token(&ctx[start..i]));
            }
            pos = i;
        } else {
            pos = skip_value(ctx, pos);
        }
        pos = skip_ws(ctx, pos);
        if pos < ctx.len() && ctx[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < ctx.len() && ctx[pos] == b'}' {
            break;
        }
        // Tolerate trailing junk by stopping (host ctx is well-formed).
        if pos >= ctx.len() {
            break;
        }
    }
    out
}
