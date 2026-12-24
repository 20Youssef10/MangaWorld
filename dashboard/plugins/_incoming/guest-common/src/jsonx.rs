// JSON navigation helpers (jsonx) — moved verbatim from the
// meshmanga/procomic pair (byte-identical files; Phase 3). Only the
// crate paths changed (`crate::str_of` -> `crate::arena::str_of`).

// Minimal JSON navigation for API response bodies, with org.json `opt*`
// coercion semantics matching the Kotlin builtins:
//   - `optString` coerces numbers/booleans to their token text and a JSON
//     null to the literal string "null" (org.json `JSONObject.NULL`
//     toString) — the builtins' explicit `== "null"` checks depend on it;
//   - `optString(key, default)` uses the default only when the key is
//     absent;
//   - `optInt`/`optLong` accept JSON numbers (truncated) and numeric
//     strings, else the caller-supplied default.
// Values are (kind, start, end) slices into a `'static` body (fetch results
// and arena strings only), so navigation never copies except when a string
// token must be decoded (`decode_string`, arena-backed).

use crate::json::{decode_string, skip_value, skip_ws};
use crate::arena::str_of;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Missing,
    Null,
    Bool,
    Num,
    Str,
    Arr,
    Obj,
}

#[derive(Clone, Copy)]
pub struct Val {
    pub kind: Kind,
    /// Byte offset of the value's first byte (for `Str`, the opening quote).
    pub start: usize,
    /// Byte offset just past the value.
    pub end: usize,
}

impl Val {
    pub fn missing(len: usize) -> Self {
        Val {
            kind: Kind::Missing,
            start: len,
            end: len,
        }
    }
    pub fn is_missing(&self) -> bool {
        self.kind == Kind::Missing
    }
}

/// Classifies the JSON value at/after `pos` (whitespace tolerant).
pub fn classify(body: &'static [u8], pos: usize) -> Val {
    let i = skip_ws(body, pos);
    if i >= body.len() {
        return Val::missing(body.len());
    }
    let kind = match body[i] {
        b'"' => Kind::Str,
        b'{' => Kind::Obj,
        b'[' => Kind::Arr,
        b't' | b'f' => Kind::Bool,
        b'n' => Kind::Null,
        _ => Kind::Num,
    };
    Val {
        kind,
        start: i,
        end: skip_value(body, i),
    }
}

/// First non-whitespace byte of a body, or 0 when blank. The builtins gate
/// object bodies on `trimStart().startsWith("{")`.
pub fn first_non_ws(body: &'static [u8]) -> u8 {
    let i = skip_ws(body, 0);
    if i < body.len() {
        body[i]
    } else {
        0
    }
}

/// Looks up `key` in the object whose `{` is at `obj_start`.
pub fn obj_get(body: &'static [u8], obj_start: usize, key: &str) -> Val {
    let mut pos = skip_ws(body, obj_start);
    if pos >= body.len() || body[pos] != b'{' {
        return Val::missing(body.len());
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
        let k = str_of(kb);
        pos = skip_ws(body, next);
        if pos < body.len() && body[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(body, pos);
        if pos >= body.len() {
            break;
        }
        let v = classify(body, pos);
        if k == key {
            return v;
        }
        pos = skip_ws(body, v.end);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        break;
    }
    Val::missing(body.len())
}

/// Number of elements in the array whose `[` is at `arr_start` (0 if not
/// an array).
pub fn arr_len(body: &'static [u8], arr_start: usize) -> usize {
    let mut pos = skip_ws(body, arr_start);
    if pos >= body.len() || body[pos] != b'[' {
        return 0;
    }
    pos = skip_ws(body, pos + 1);
    if pos < body.len() && body[pos] == b']' {
        return 0;
    }
    let mut n = 0usize;
    loop {
        let e = skip_value(body, pos);
        n += 1;
        pos = skip_ws(body, e);
        if pos < body.len() && body[pos] == b',' {
            pos = skip_ws(body, pos + 1);
            continue;
        }
        break;
    }
    n
}

/// The `idx`-th element of the array at `arr_start` (missing when absent).
pub fn arr_elem(body: &'static [u8], arr_start: usize, idx: usize) -> Val {
    let mut pos = skip_ws(body, arr_start);
    if pos >= body.len() || body[pos] != b'[' {
        return Val::missing(body.len());
    }
    pos = skip_ws(body, pos + 1);
    if pos < body.len() && body[pos] == b']' {
        return Val::missing(body.len());
    }
    let mut i = 0usize;
    loop {
        let v = classify(body, pos);
        if i == idx {
            return v;
        }
        i += 1;
        pos = skip_ws(body, v.end);
        if pos < body.len() && body[pos] == b',' {
            pos = skip_ws(body, pos + 1);
            continue;
        }
        break;
    }
    Val::missing(body.len())
}

/// org.json `optString` coercion of a value (see module doc).
pub fn val_str(body: &'static [u8], v: Val) -> &'static str {
    match v.kind {
        Kind::Missing => "",
        Kind::Null => "null",
        Kind::Bool => {
            if v.start < body.len() && body[v.start] == b't' {
                "true"
            } else {
                "false"
            }
        }
        Kind::Num => str_of(&body[v.start..v.end]),
        Kind::Str => match decode_string(body, v.start) {
            Some((b, _)) => str_of(b),
            None => "",
        },
        Kind::Arr | Kind::Obj => str_of(&body[v.start..v.end]),
    }
}

pub fn obj_str(body: &'static [u8], obj: usize, key: &str) -> &'static str {
    val_str(body, obj_get(body, obj, key))
}

/// `optString(key, default)`: default only when the key is absent.
pub fn obj_str_def(
    body: &'static [u8],
    obj: usize,
    key: &str,
    def: &'static str,
) -> &'static str {
    let v = obj_get(body, obj, key);
    if v.kind == Kind::Missing {
        def
    } else {
        val_str(body, v)
    }
}

/// Strict decimal parse (Kotlin `toFloatOrNull` shape, minus NaN/Infinity
/// literals which the live APIs never emit for the fields parsed here).
pub fn parse_decimal(tok: &str) -> Option<f64> {
    let s = tok.trim();
    let b = s.as_bytes();
    if b.is_empty() {
        return None;
    }
    let mut i = 0usize;
    let mut neg = false;
    if b[i] == b'-' {
        neg = true;
        i += 1;
    } else if b[i] == b'+' {
        i += 1;
    }
    let mut int_val = 0.0f64;
    let mut any = false;
    while i < b.len() && b[i].is_ascii_digit() {
        int_val = int_val * 10.0 + (b[i] - b'0') as f64;
        i += 1;
        any = true;
    }
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < b.len() && b[i] == b'.' {
        i += 1;
        while i < b.len() && b[i].is_ascii_digit() {
            frac_val = frac_val * 10.0 + (b[i] - b'0') as f64;
            frac_scale *= 10.0;
            i += 1;
            any = true;
        }
    }
    if !any {
        return None;
    }
    let mut v = int_val + frac_val / frac_scale;
    if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
        i += 1;
        let mut eneg = false;
        if i < b.len() && (b[i] == b'-' || b[i] == b'+') {
            eneg = b[i] == b'-';
            i += 1;
        }
        let mut exp: i32 = 0;
        let mut eany = false;
        while i < b.len() && b[i].is_ascii_digit() {
            // Capped: beyond +/-9999 the f64 result is 0 or infinity anyway
            // for chapter/rating magnitudes, and the validator rejects
            // non-finite values exactly as it would the Kotlin parse.
            if exp < 9999 {
                exp = exp * 10 + (b[i] - b'0') as i32;
            }
            i += 1;
            eany = true;
        }
        if !eany {
            return None;
        }
        let mut m = 1.0f64;
        let mut k = 0i32;
        while k < exp {
            m *= 10.0;
            k += 1;
        }
        v = if eneg { v / m } else { v * m };
    }
    if i != b.len() {
        return None;
    }
    Some(if neg { -v } else { v })
}

fn token_i64(tok: &str) -> Option<i64> {
    parse_decimal(tok).map(|f| f as i64)
}

/// org.json `optLong`/`optInt` coercion of a value.
pub fn val_i64(body: &'static [u8], v: Val, def: i64) -> i64 {
    match v.kind {
        Kind::Num => str_of(&body[v.start..v.end])
            .trim()
            .parse::<i64>()
            .ok()
            .or_else(|| token_i64(str_of(&body[v.start..v.end])))
            .unwrap_or(def),
        Kind::Str => token_i64(val_str(body, v)).unwrap_or(def),
        _ => def,
    }
}

pub fn obj_i64(body: &'static [u8], obj: usize, key: &str, def: i64) -> i64 {
    val_i64(body, obj_get(body, obj, key), def)
}
