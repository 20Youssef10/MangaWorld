// Numeric admin-ajax chapter payload shaping (MadaraBaseScraper ladder
// step 3): the response is either JSON `{success, data:"<html>"}` or RAW
// HTML (mangalik-family serves `<ul class="main version-chap">` directly).
// Mirrors the Kotlin branch exactly: a leading `{` means JSON (success
// gate, `data` string only); anything else is the payload itself.

use crate::json::{decode_string, skip_value, skip_ws};
use crate::str_of;

/// Next object key at/after `pos`: (key, position of the value start).
/// None at `}`/end/malformed input. (areascans ajax.rs helper, verbatim.)
pub(crate) fn next_key(body: &[u8], pos: usize) -> Option<(&'static str, usize)> {
    let mut p = skip_ws(body, pos);
    if p >= body.len() || body[p] == b'}' {
        return None;
    }
    let (kb, next) = decode_string(body, p)?;
    let key = str_of(kb);
    p = skip_ws(body, next);
    if p < body.len() && body[p] == b':' {
        p += 1;
    }
    p = skip_ws(body, p);
    Some((key, p))
}

/// The HTML payload of a numeric-action response, or `""` when the JSON
/// envelope refuses (not an object, `success != true`, missing/non-string
/// `data`) — the Kotlin `optBoolean("success")`/`optString("data")` gate.
pub(crate) fn numeric_payload(body: &'static [u8]) -> &'static str {
    let first = skip_ws(body, 0);
    if first >= body.len() || body[first] != b'{' {
        // Raw HTML branch (or a CF interstitial — Jsoup yields no chapters
        // downstream and the ladder continues; bridge CF typing is
        // host-side and untouched by this shaping).
        return str_of(body);
    }
    let mut success = false;
    let mut data: &'static str = "";
    let mut pos = first + 1;
    loop {
        let (key, vpos) = match next_key(body, pos) {
            Some(v) => v,
            None => break,
        };
        pos = vpos;
        match key {
            "success" => {
                success = body[pos..].starts_with(b"true");
                pos = skip_value(body, pos);
            }
            "data" => {
                if pos < body.len() && body[pos] == b'"' {
                    match decode_string(body, pos) {
                        Some((vb, vn)) => {
                            data = str_of(vb);
                            pos = vn;
                        }
                        None => pos = skip_value(body, pos),
                    }
                } else {
                    pos = skip_value(body, pos);
                }
            }
            _ => pos = skip_value(body, pos),
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        break;
    }
    if success {
        data
    } else {
        ""
    }
}
