// Astro wire-format ([type, value]) decoding over raw JSON ranges, plus
// the <astro-island> props extractor. Both builtins duplicate this logic
// (AzoraScraper.decodeWire/extractIslandProps, MangaSidScraper.decodeWire/
// extractIslandProps); the guest runs it on the fetched HTML bytes exactly
// as they do — Jsoup never sees the island attributes, which also keeps a
// 264-chapter props payload clear of the host 64 KiB select-item cap.
//
// Range-based (no tree materialisation): Dec is a classified view into the
// props document; accessors re-scan small objects per lookup, which is
// ample at these sizes. Semantics mirror decodeWire branch-for-branch:
//   [0, x]        -> decode(x)            (scalar passthrough, object/array recurse)
//   [1, [...]]    -> list of decode(elem)
//   {..}          -> object, values decoded on access
//   anything else -> the raw value (plain arrays stay raw: decodeList of a
//                    plain array is empty in the builtin too)

use crate::frag::{attr_value, html_unesc, open_tag_end};
use crate::helpers::{byte_find, parse_f64_full, parse_i64_full};
use crate::json::{decode_string, skip_value, skip_ws};
use crate::str_of;

#[derive(Clone, Copy)]
pub(crate) struct Range {
    pub(crate) start: usize,
    pub(crate) end: usize,
}

pub(crate) fn range_of(doc: &[u8]) -> Range {
    Range {
        start: 0,
        end: doc.len(),
    }
}

fn trim_range(doc: &[u8], r: Range) -> Range {
    let start = skip_ws(doc, r.start.min(doc.len()));
    let mut end = r.end.min(doc.len());
    while end > start && matches!(doc[end - 1], b' ' | b'\t' | b'\n' | b'\r') {
        end -= 1;
    }
    Range { start, end }
}

pub(crate) fn arr_count(doc: &[u8], arr: Range) -> usize {
    let r = trim_range(doc, arr);
    if r.start >= r.end || doc[r.start] != b'[' {
        return 0;
    }
    let mut pos = r.start + 1;
    let mut count = 0usize;
    loop {
        pos = skip_ws(doc, pos);
        if pos >= r.end || doc[pos] == b']' {
            return count;
        }
        pos = skip_value(doc, pos);
        count += 1;
        pos = skip_ws(doc, pos);
        if pos < doc.len() && doc[pos] == b',' {
            pos += 1;
            continue;
        }
        return count;
    }
}

pub(crate) fn arr_elem(doc: &[u8], arr: Range, idx: usize) -> Option<Range> {
    let r = trim_range(doc, arr);
    if r.start >= r.end || doc[r.start] != b'[' {
        return None;
    }
    let mut pos = r.start + 1;
    let mut count = 0usize;
    loop {
        pos = skip_ws(doc, pos);
        if pos >= r.end || doc[pos] == b']' {
            return None;
        }
        let vstart = pos;
        pos = skip_value(doc, pos);
        if count == idx {
            return Some(Range {
                start: vstart,
                end: pos,
            });
        }
        count += 1;
        pos = skip_ws(doc, pos);
        if pos < doc.len() && doc[pos] == b',' {
            pos += 1;
            continue;
        }
        return None;
    }
}

pub(crate) fn obj_get(doc: &[u8], obj: Range, key: &str) -> Option<Range> {
    let r = trim_range(doc, obj);
    if r.start >= r.end || doc[r.start] != b'{' {
        return None;
    }
    let mut pos = r.start + 1;
    loop {
        pos = skip_ws(doc, pos);
        if pos >= r.end || doc[pos] == b'}' {
            return None;
        }
        let (kb, next) = decode_string(doc, pos)?;
        pos = skip_ws(doc, next);
        if pos < doc.len() && doc[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(doc, pos);
        let vstart = pos;
        let vend = skip_value(doc, pos);
        if str_of(kb) == key {
            return Some(Range {
                start: vstart,
                end: vend,
            });
        }
        pos = skip_ws(doc, vend);
        if pos < doc.len() && doc[pos] == b',' {
            pos += 1;
            continue;
        }
        return None;
    }
}

pub(crate) enum Dec {
    Null,
    Bool(bool),
    Num(Range),
    Str(Range),
    Obj(Range),
    List(Range),
    Raw(Range),
}

pub(crate) fn decode(doc: &'static [u8], r: Range) -> Dec {
    let r = trim_range(doc, r);
    if r.start >= r.end {
        return Dec::Null;
    }
    match doc[r.start] {
        b'{' => Dec::Obj(r),
        b'[' => {
            if arr_count(doc, r) == 2 {
                if let Some(e0) = arr_elem(doc, r, 0) {
                    let tok = str_of(&doc[e0.start..e0.end]);
                    if let Some(t) = parse_i64_full(tok) {
                        if let Some(e1) = arr_elem(doc, r, 1) {
                            if t == 0 {
                                return decode(doc, e1);
                            }
                            if t == 1 {
                                return Dec::List(e1);
                            }
                        }
                    }
                }
            }
            Dec::Raw(r)
        }
        b'"' => Dec::Str(r),
        b't' => Dec::Bool(true),
        b'f' => Dec::Bool(false),
        b'n' => Dec::Null,
        b'-' | b'0'..=b'9' => Dec::Num(r),
        _ => Dec::Raw(r),
    }
}

/// decodeStr: decoded scalar to string (numbers keep their JSON token —
/// org.json toString of ordinary ints/decimals renders the same).
pub(crate) fn dec_str(doc: &'static [u8], d: &Dec) -> &'static str {
    match d {
        Dec::Str(r) => match decode_string(doc, r.start) {
            Some((bytes, _)) => str_of(bytes),
            None => "",
        },
        Dec::Num(r) => str_of(&doc[r.start..r.end]),
        Dec::Bool(true) => "true",
        Dec::Bool(false) => "false",
        _ => "",
    }
}

pub(crate) fn dec_f64(doc: &'static [u8], d: &Dec) -> Option<f64> {
    match d {
        Dec::Num(r) => parse_f64_full(str_of(&doc[r.start..r.end])),
        _ => None,
    }
}

pub(crate) fn dec_i64(doc: &'static [u8], d: &Dec) -> Option<i64> {
    match d {
        Dec::Num(r) => parse_i64_full(str_of(&doc[r.start..r.end])),
        _ => None,
    }
}

pub(crate) fn dec_bool(d: &Dec) -> bool {
    matches!(d, Dec::Bool(true))
}

pub(crate) fn dec_get(doc: &'static [u8], d: &Dec, key: &str) -> Option<Dec> {
    match d {
        Dec::Obj(r) => obj_get(doc, *r, key).map(|vr| decode(doc, vr)),
        _ => None,
    }
}

/// Field accessor used with the builtin's `obj["key"]` idiom: missing key
/// decodes as Null (decodeStr -> "", decodeList -> [], numbers -> 0/None).
pub(crate) fn dec_field(doc: &'static [u8], d: &Dec, key: &str) -> Dec {
    dec_get(doc, d, key).unwrap_or(Dec::Null)
}

pub(crate) fn dec_list_len(doc: &[u8], d: &Dec) -> usize {
    match d {
        Dec::List(r) => arr_count(doc, *r),
        _ => 0,
    }
}

pub(crate) fn dec_list_elem(doc: &'static [u8], d: &Dec, idx: usize) -> Option<Dec> {
    match d {
        Dec::List(r) => arr_elem(doc, *r, idx).map(|er| decode(doc, er)),
        _ => None,
    }
}

// ─── Plain (non-wire) JSON accessors — Azora's REST API responses ────────────

pub(crate) fn plain_str(doc: &'static [u8], r: Range) -> &'static str {
    let r = trim_range(doc, r);
    if r.start >= r.end {
        return "";
    }
    match doc[r.start] {
        b'"' => match decode_string(doc, r.start) {
            Some((bytes, _)) => str_of(bytes),
            None => "",
        },
        b'n' => "",
        b'{' | b'[' => "",
        _ => str_of(&doc[r.start..r.end]),
    }
}

pub(crate) fn plain_f64(doc: &'static [u8], r: Range) -> Option<f64> {
    let s = plain_str(doc, r);
    parse_f64_full(s)
}

// ─── <astro-island> extraction (quote-aware raw scan, as in the builtins) ───

/// Finds the first `<astro-island>` whose opts (Azora) or component-url
/// (MangaSid) contains `token`, returns its props attribute html-unescaped
/// as JSON bytes. `match_opts` selects the Azora matching rule.
pub(crate) fn extract_island_props(
    html: &'static [u8],
    token: &str,
    match_opts: bool,
) -> Option<&'static [u8]> {
    let s = str_of(html);
    let bytes = s.as_bytes();
    let mut pos = 0usize;
    loop {
        let start = byte_find(bytes, b"<astro-island", pos)?;
        let end = open_tag_end(s, start)?;
        pos = end + 1;
        let tag = &s[start..=end];
        if match_opts {
            let Some(opts) = attr_value(tag, "opts") else {
                continue;
            };
            if !html_unesc(opts).contains(token) {
                continue;
            }
        } else {
            let Some(cu) = attr_value(tag, "component-url") else {
                continue;
            };
            if !cu.contains(token) {
                continue;
            }
        }
        let Some(props) = attr_value(tag, "props") else {
            continue;
        };
        let unescaped = html_unesc(props);
        return Some(unescaped.as_bytes());
    }
}
