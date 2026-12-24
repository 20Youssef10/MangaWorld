// Entry-call ctx JSON (freeze section 1.5); areascans base plus the
// additive `"config"` object (Phase 8): the signed manifest's `config`
// string map, threaded by `WasmScraper` only when non-empty. Guests that
// predate the key skip its object value via `skip_value` (verified in the
// areascans/meshmanga/manonga parsers' unknown-key handling); this guest
// reads entries through `Ctx::cfg_get`.
// Phase 2 union: the MangaReader typed fields (`listPath` /
// `chapterOwnershipPrefix` / `stellarFlavourReader`) ride alongside the
// generic bounded key/value lists. Typed population is unbounded with
// last-wins assignment (the MangaReader parser's semantics); the generic
// lists keep their bounds and first-wins `cfg_get` (the Madara parser's
// semantics). Madara callers never read the typed fields (DCE); absent
// keys leave every field at its None/empty default.

use crate::json::{decode_string, skip_value, skip_ws, StrList};
use crate::arena::str_of;

// ─── ctx (freeze §1.5; fields ScriptScraper/WasmScraper build) ──────────────

pub struct PageNum {
    pub neg: bool,
    pub int_part: &'static str,
    pub frac_part: Option<&'static str>,
    pub value: f64,
}

pub struct Ctx {
    pub base_url: Option<&'static str>,
    pub slug: Option<&'static str>,
    pub chapter_url: Option<&'static str>,
    pub query: Option<&'static str>,
    pub genre: Option<&'static str>,
    pub status: Option<&'static str>,
    pub type_: Option<&'static str>,
    pub sort: Option<&'static str>,
    pub page: Option<PageNum>,
    /// Parallel manifest-config key/value lists (additive `"config"`).
    pub cfg_keys: StrList,
    pub cfg_vals: StrList,
    /// MangaReader-family typed config values (PluginConfigKeys literals),
    /// populated unbounded + last-wins from the same `"config"` object.
    pub cfg_list_path: Option<&'static str>,
    pub cfg_ownership_prefix: Option<&'static str>,
    pub cfg_stellar_flavour: Option<&'static str>,
}

impl Ctx {
    pub fn base(&self) -> &'static str {
        self.base_url.unwrap_or("")
    }
    pub fn slug(&self) -> &'static str {
        self.slug.unwrap_or("")
    }
    pub fn chapter_url(&self) -> &'static str {
        self.chapter_url.unwrap_or("")
    }
    /// azora/mangasid-line accessor (Phase 3, distinct from the field-direct
    /// reads other guests use): the query string or "" when absent.
    pub fn query(&self) -> &'static str {
        self.query.unwrap_or("")
    }
    /// JS `ctx.page && ctx.page > 0 ? ctx.page : 1` (browse).
    pub fn page_value(&self) -> (bool, &'static str, Option<&'static str>) {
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
    pub fn cfg_get(&self, key: &str) -> Option<&'static str> {
        for i in 0..self.cfg_keys.len() {
            if self.cfg_keys.get_str(i) == key {
                return Some(self.cfg_vals.get_str(i));
            }
        }
        None
    }
    pub fn page_i64(&self) -> i64 {
        match &self.page {
            Some(p) if p.value > 0.0 => p.value as i64,
            _ => 1,
        }
    }
    /// azora/mangasid-line page accessor (Phase 3): DISTINCT from
    /// `page_i64` above — no positivity guard, so page 0 / negative pages
    /// pass through as 0 / negative (their entries interpolate the raw
    /// value into API queries); only an absent page collapses to 1.
    pub fn page_int(&self) -> i64 {
        match &self.page {
            Some(p) => p.value as i64,
            None => 1,
        }
    }
    /// `DescriptorScraper.listPath()` validation, replicated exactly:
    /// strict `/.../` shape, length <= 64, no whitespace; anything else
    /// (or absent) falls back to the theme default `/manga/`.
    pub fn list_path(&self) -> &'static str {
        match self.cfg_list_path {
            Some(raw)
                if raw.starts_with('/')
                    && raw.ends_with('/')
                    && raw.len() <= 64
                    && !raw
                        .bytes()
                        .any(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0B | 0x0C)) =>
            {
                raw
            }
            _ => "/manga/",
        }
    }
    /// `DescriptorScraper.chapterOwnershipEnabled()`: key presence with a
    /// non-blank value enables the hijala ownership rule; the value itself
    /// is not interpreted beyond presence.
    pub fn ownership_enabled(&self) -> bool {
        match self.cfg_ownership_prefix {
            Some(v) => !v.trim().is_empty(),
            None => false,
        }
    }
    /// `DescriptorScraper.stellarFlavourReaderEnabled()`: exact `"true"`.
    pub fn stellar_flavour(&self) -> bool {
        self.cfg_stellar_flavour == Some("true")
    }
    /// Source-id prefix for DTO ids (`<id>_<slug>`). The frozen ctx carries
    /// no sourceId field and this guest's source is identical for three ids,
    /// so the prefix is derived as the first host label of `baseUrl`
    /// (hijala.com -> `hijala`, lavascans.com -> `lavascans`,
    /// stellarsaber.pro -> `stellarsaber` — all three match their manifest
    /// ids). Recorded as a follow-up in the MangaReader README: a host whose
    /// first label differs from the manifest id would need ctx.sourceId.
    pub fn source_prefix(&self) -> &'static str {
        let base = self.base();
        let rest = base
            .strip_prefix("https://")
            .or_else(|| base.strip_prefix("http://"))
            .unwrap_or(base);
        let host = rest.split('/').next().unwrap_or("");
        let label = host.split('.').next().unwrap_or("");
        if label.is_empty() {
            "source"
        } else {
            label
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
fn parse_config_object(ctx: &'static [u8], mut pos: usize, out: &mut Ctx) -> usize {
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
        if ctx[pos] == b'"' {
            let (val_bytes, vnext) = match decode_string(ctx, pos) {
                Some(v) => v,
                None => return ctx.len(),
            };
            // Typed MangaReader fields: unbounded + last-wins (their
            // parser's semantics), independent of the generic-list bounds.
            let val = str_of(val_bytes);
            match key {
                "listPath" => out.cfg_list_path = Some(val),
                "chapterOwnershipPrefix" => out.cfg_ownership_prefix = Some(val),
                "stellarFlavourReader" => out.cfg_stellar_flavour = Some(val),
                _ => {}
            }
            if out.cfg_keys.len() < 64 && key.len() <= 256 && val_bytes.len() <= 4096 {
                out.cfg_keys.push(key_bytes);
                out.cfg_vals.push(val_bytes);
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

pub fn parse_ctx(ctx: &'static [u8]) -> Ctx {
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
        cfg_list_path: None,
        cfg_ownership_prefix: None,
        cfg_stellar_flavour: None,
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
            pos = parse_config_object(ctx, pos, &mut out);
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
