// Shared helpers ported from ProComicScraper.kt / BaseScraper.kt:
// cleanText, encodeForUrl, Java URLEncoder form encoding, Kotlin
// Float.toString chapter-number formatting, HTML entity unescaping
// (org.jsoup Parser.unescapeEntities subset), and the procomic
// Turnstile-interstitial detection (detection only — the WebView solver
// stays host-side; see api.rs / README.md).

use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, str_of};

/// Serving-family host check for cover scheme normalisation: the base host
/// or any procomic-family serving host (audit §11 host tally: `.pro` /
/// `.net` app hosts, the `.im` app host, `app.prochan.net`). Hostname
/// suffix checks are on the raw (lowercase in live payloads) host token;
/// an uppercase variant simply blanks, the safe fallback.
fn is_serving_host(host: &str, base: &str) -> bool {
    if host.is_empty() {
        return false;
    }
    let base_host = base
        .strip_prefix("https://")
        .or_else(|| base.strip_prefix("http://"))
        .unwrap_or(base)
        .split('/')
        .next()
        .unwrap_or("");
    host.eq_ignore_ascii_case(base_host)
        || host == "procomic.pro"
        || host == "procomic.im"
        || host == "procomic.net"
        || host == "prochan.net"
        || host.ends_with(".procomic.pro")
        || host.ends_with(".procomic.im")
        || host.ends_with(".procomic.net")
        || host.ends_with(".prochan.net")
}

/// Cover scheme normalisation (Issue 4, extended 2026-12-12): the host
/// validator rejects ANY non-https coverUrl and fails the whole home
/// list — fleet 9.9.2 smoke died on exactly that ("coverUrl must be
/// https", device logcat) for a serving-family cover arriving as http://,
/// protocol-relative or schemeless, which the old passthrough branch
/// forwarded untouched. Now: trim first (padded values defeated every
/// prefix check); http:// / `//` / schemeless forms for SERVING hosts
/// upgrade to https://; foreign-host http forms blank (per-image
/// placeholder) instead of failing the list; relative paths blank.
pub(crate) fn fix_cover(base: &str, url: &str) -> &'static str {
    let url = url.trim();
    if url.is_empty() || url.starts_with("https://") {
        // SAFETY: url is an arena/host slice for the whole invoke (the same
        // widening every helper in this guest already relies on); callers
        // consume the result synchronously into the output JSON.
        return unsafe { core::mem::transmute::<&str, &'static str>(url) };
    }
    if let Some(rest) = url.strip_prefix("http://") {
        let host = rest.split('/').next().unwrap_or("");
        if is_serving_host(host, base) {
            return crate::arena_concat(&["https://", rest]);
        }
        return "";
    }
    if let Some(rest) = url.strip_prefix("//") {
        let host = rest.split('/').next().unwrap_or("");
        if is_serving_host(host, base) {
            return crate::arena_concat(&["https://", rest]);
        }
        return "";
    }
    // Schemeless serving-host form ("app.<host>/..."): upgrade. Anything
    // else (relative path, foreign schemeless host) blanks rather than
    // poisoning the whole list at the validator.
    let host = url.split('/').next().unwrap_or("");
    if is_serving_host(host, base) {
        return crate::arena_concat(&["https://", url]);
    }
    ""
}

pub(crate) fn find_index_str(list: &StrList, needle: &str) -> Option<usize> {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return Some(i);
        }
    }
    None
}

/// `cleanText()`: trim, then collapse ASCII whitespace runs to one space.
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
/// (The builtin encodes query/genre/slug-search text with this, NOT
/// encodeURIComponent.)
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
    contains_ci_bytes(hay.as_bytes(), needle_lower.as_bytes())
}

pub(crate) fn contains_ci_bytes(hay: &[u8], needle_lower: &[u8]) -> bool {
    if needle_lower.is_empty() {
        return true;
    }
    if hay.len() < needle_lower.len() {
        return false;
    }
    let mut i = 0usize;
    while i + needle_lower.len() <= hay.len() {
        let mut ok = true;
        for k in 0..needle_lower.len() {
            if hay[i + k].to_ascii_lowercase() != needle_lower[k] {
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

/// ProComic `throwIfTurnstile` markers, verbatim (case-insensitive):
/// the builtin requires one of these exact substrings, so passive
/// Turnstile widgets in normal Next.js bundles do NOT fire anywhere the
/// builtin applies the check. Detection only: the caller traps, and the
/// host-side disposition (WebView solver is builtin-path only today) is
/// documented in README.md — no guest solver is invented.
pub(crate) fn is_interstitial_html(html: &[u8]) -> bool {
    contains_ci_bytes(html, b"__cf_chl_")
        || contains_ci_bytes(html, b"challenges.cloudflare.com/turnstile")
        || contains_ci_bytes(html, b"just a moment")
        || contains_ci_bytes(html, b"attention required")
}

/// API-message Turnstile check (`apiGet`): the `message` field contains
/// "Turnstile" or "cloudflare" (case-insensitive).
pub(crate) fn message_is_turnstile(message: &str) -> bool {
    contains_ci_ascii(message, "turnstile") || contains_ci_ascii(message, "cloudflare")
}

// ─── chapter numbers (ProComic detail/pages) ─────────────────────────────────

/// Strict plain-decimal parse of the whole token (`chapter_number`
/// strings are plain decimals live). Returns digit parts + f64 value.
/// Exponent spellings and digit strings overflowing to non-finite are
/// rejected (the builtin's `toFloatOrNull` would yield Infinity there;
/// the shared result validator rejects non-finite chapter numbers, so
/// dropping the row is the compatible disposition).
pub(crate) fn parse_number_parts(
    s: &str,
) -> Option<(bool, &'static str, Option<&'static str>, f64)> {
    let t = s.trim();
    // SAFETY of 'static: s is always an arena/body slice in this guest.
    let t: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(t) };
    let (neg, rest) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    let b = rest.as_bytes();
    let mut i = 0usize;
    while i < b.len() && b[i].is_ascii_digit() {
        i += 1;
    }
    if i == 0 {
        return None;
    }
    let int_part = &rest[..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < b.len() && b[i] == b'.' {
        let fs = i + 1;
        let mut j = fs;
        while j < b.len() && b[j].is_ascii_digit() {
            j += 1;
        }
        if j > fs {
            frac_part = Some(&rest[fs..j]);
            for &c in &b[fs..j] {
                frac_val = frac_val * 10.0 + (c - b'0') as f64;
                frac_scale *= 10.0;
            }
        }
        i = j;
    }
    if i != b.len() {
        return None;
    }
    let mut int_val = 0.0f64;
    for &c in int_part.as_bytes() {
        int_val = int_val * 10.0 + (c - b'0') as f64;
    }
    let value = int_val + frac_val / frac_scale;
    if !value.is_finite() {
        return None;
    }
    Some((neg, int_part, frac_part, if neg { -value } else { value }))
}

/// Kotlin `Float.toString` for the magnitudes chapter numbers take:
/// integral values render as `12.0`, fractions normalised (`11.5`).
pub(crate) fn float_kotlin(neg: bool, int_part: &str, frac_part: Option<&str>) -> &'static str {
    let int_t = int_part.trim_start_matches('0');
    // Borrowed (short-lived) here; every return path below arena-copies
    // via `arena_concat`, which owns the `'static` result.
    let int_out: &str = if int_t.is_empty() { "0" } else { int_t };
    let frac_out = frac_part.unwrap_or("").trim_end_matches('0');
    let is_zero = int_out == "0" && frac_out.is_empty();
    let sign: &'static str = if neg && !is_zero { "-" } else { "" };
    if frac_out.is_empty() {
        arena_concat(&[sign, int_out, ".0"])
    } else {
        arena_concat(&[sign, int_out, ".", frac_out])
    }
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

// ─── HTML entity unescaping (Parser.unescapeEntities subset) ─────────────────

fn push_char(out: *mut u8, mut w: usize, c: char) -> usize {
    let mut buf = [0u8; 4];
    let enc = c.encode_utf8(&mut buf);
    let eb = enc.as_bytes();
    for &x in eb {
        unsafe {
            *out.add(w) = x;
        }
        w += 1;
    }
    w
}

/// Unescapes the common named entities (`&amp; &lt; &gt; &quot; &apos;
/// &nbsp;`) and numeric character references (`&#123;`, `&#x1F600;`).
/// Unknown/malformed entities pass through untouched. Jsoup resolves the
/// full HTML5 named table; the chapter-page URLs this runs over only ever
/// carry `&amp;` (signed query strings), which is covered.
pub(crate) fn unescape_entities(s: &str) -> &'static str {
    let b = s.as_bytes();
    if !b.contains(&b'&') {
        // SAFETY: callers pass arena/host `'static` strings.
        return unsafe { core::mem::transmute::<&str, &'static str>(s) };
    }
    let out = arena_alloc(b.len().max(1));
    let mut w = 0usize;
    let mut i = 0usize;
    while i < b.len() {
        if b[i] == b'&' {
            // Find the terminating ';' within a short window.
            let mut j = i + 1;
            let mut semi: Option<usize> = None;
            while j < b.len() && j <= i + 12 {
                if b[j] == b';' {
                    semi = Some(j);
                    break;
                }
                if !(b[j].is_ascii_alphanumeric() || b[j] == b'#') {
                    break;
                }
                j += 1;
            }
            if let Some(end) = semi {
                let ent = &s[i + 1..end];
                let cp: Option<char> = match ent {
                    "amp" => Some('&'),
                    "lt" => Some('<'),
                    "gt" => Some('>'),
                    "quot" => Some('"'),
                    "apos" => Some('\''),
                    "nbsp" => Some('\u{00A0}'),
                    _ => {
                        if let Some(hex) = ent.strip_prefix("#x").or_else(|| ent.strip_prefix("#X"))
                        {
                            let mut v: u32 = 0;
                            let mut ok = !hex.is_empty();
                            for &c in hex.as_bytes() {
                                let d = match (c as char).to_digit(16) {
                                    Some(d) => d,
                                    None => {
                                        ok = false;
                                        break;
                                    }
                                };
                                v = v.saturating_mul(16).saturating_add(d);
                            }
                            if ok {
                                char::from_u32(v)
                            } else {
                                None
                            }
                        } else if let Some(dec) = ent.strip_prefix('#') {
                            let mut v: u32 = 0;
                            let mut ok = !dec.is_empty();
                            for &c in dec.as_bytes() {
                                if !c.is_ascii_digit() {
                                    ok = false;
                                    break;
                                }
                                v = v.saturating_mul(10).saturating_add((c - b'0') as u32);
                            }
                            if ok {
                                char::from_u32(v)
                            } else {
                                None
                            }
                        } else {
                            None
                        }
                    }
                };
                if let Some(c) = cp {
                    w = push_char(out, w, c);
                    i = end + 1;
                    continue;
                }
            }
        }
        unsafe {
            *out.add(w) = b[i];
        }
        w += 1;
        i += 1;
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}
