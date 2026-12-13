// Shared string/logic helpers ported from the Kotlin builtin helpers
// (`BaseScraperImpl` extensions + `ScraperText` + `MangaStatus.from` /
// `MangaType.from`), plus the WordPress-AJAX parsing helpers this source
// needs (chapter-id assignment scan, builtin `absoluteUrl` mirror).
// All guest strings live in the bump arena or the host-written
// ctx/select buffers and are never moved or freed during the single
// call, so subslices can soundly be widened to &'static str.

/// `BaseScraperImpl.USER_AGENT` (the builtin sends it explicitly on its
/// raw OkHttp AJAX calls; the host fetcher defaults to the same literal).
pub(crate) const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36";

use crate::json::StrList;
use crate::{arena_alloc, str_of};

/// Widens a subslice of an arena/ctx string to &'static str (see file doc).
pub(crate) fn to_static(s: &str) -> &'static str {
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(s) };
    s
}

/// Kotlin `String.cleanText()`: trim + collapse every `\s+` run to one space.
pub(crate) fn clean_text(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut pending_space = false;
    for &b in bytes {
        if matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0B | 0x0C) {
            if w > 0 {
                pending_space = true;
            }
        } else {
            if pending_space {
                unsafe {
                    *out.add(w) = b' ';
                }
                w += 1;
                pending_space = false;
            }
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Case-sensitive `data:` prefix test (the Kotlin `startsWith("data:")`).
pub(crate) fn starts_with_data(s: &str) -> bool {
    s.starts_with("data:")
}

/// Exact byte-substring containment (Arabic keywords, path needles).
pub(crate) fn contains_sub(hay: &str, needle: &str) -> bool {
    find_sub(hay, needle).is_some()
}

/// First byte index of `needle` in `hay`, if any.
pub(crate) fn find_sub(hay: &str, needle: &str) -> Option<usize> {
    let h = hay.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() {
        return Some(0);
    }
    if h.len() < n.len() {
        return None;
    }
    let mut i = 0usize;
    while i + n.len() <= h.len() {
        if &h[i..i + n.len()] == n {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// ASCII case-insensitive containment (`needle_lower` must be lowercase).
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

/// Kotlin `String.length` approximation (UTF-16 units vs chars only differ
/// outside the BMP; Arabic/Latin fixture text is unaffected).
pub(crate) fn char_len(s: &str) -> usize {
    s.chars().count()
}

/// Removes every occurrence of `needle` (Kotlin `String.replace(needle, "")`
/// / `replace(needle, repl)` for the literal needles this guest uses).
pub(crate) fn replace_all(s: &str, needle: &str, repl: &str) -> &'static str {
    if !contains_sub(s, needle) {
        return to_static(s);
    }
    let extra = s.len() * (repl.len() + 1) + 1;
    let out = arena_alloc(extra);
    let mut w = 0usize;
    let mut rest = s;
    loop {
        match find_sub(rest, needle) {
            Some(idx) => {
                let head = &rest[..idx];
                unsafe {
                    core::ptr::copy_nonoverlapping(head.as_ptr(), out.add(w), head.len());
                }
                w += head.len();
                unsafe {
                    core::ptr::copy_nonoverlapping(repl.as_ptr(), out.add(w), repl.len());
                }
                w += repl.len();
                rest = &rest[idx + needle.len()..];
            }
            None => {
                unsafe {
                    core::ptr::copy_nonoverlapping(rest.as_ptr(), out.add(w), rest.len());
                }
                w += rest.len();
                break;
            }
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Kotlin `encodeForUrl()`: spaces become `%20`, nothing else changes.
pub(crate) fn encode_for_url(s: &str) -> &'static str {
    if !s.contains(' ') {
        return to_static(s);
    }
    replace_all(s, " ", "%20")
}

/// Java `URLEncoder.encode(s, "UTF-8")` (the builtin's search/genre/state
/// params): alphanumerics and `. - * _` pass, space becomes `+`, every
/// other UTF-8 byte becomes uppercase `%XX`.
pub(crate) fn form_encode(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        let unreserved = b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'*' | b'_');
        if unreserved {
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

/// `first_num` (manonga helper, ScraperText.firstChapterNumber): first
/// `[0-9]+(\.[0-9]+)?` run as (int part, frac part, value).
pub(crate) fn first_num(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    let s = to_static(text);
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
        }
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    Some((int_part, frac_part, int_val + frac_val / frac_scale))
}

/// Kotlin `toFloatOrNull()` over a whole attribute string (Java
/// `Float.parseFloat` trims whitespace; accepts `12`, `12.5`, `.5`, `12.`,
/// exponents). Returns (neg, int part, frac part, value).
pub(crate) fn parse_full_num(
    text: &str,
) -> Option<(bool, &'static str, Option<&'static str>, f64)> {
    let s = text.trim();
    if s.is_empty() {
        return None;
    }
    let (neg, rest) = match s.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    if rest.is_empty() {
        return None;
    }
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
        let fs = i + 1;
        let mut j = fs;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > fs {
            frac_part = Some(to_static(&rest[fs..j]));
            for &b in &bytes[fs..j] {
                frac_val = frac_val * 10.0 + (b - b'0') as f64;
                frac_scale *= 10.0;
            }
        }
        i = j;
    }
    if int_part.is_empty() && frac_part.is_none() {
        return None;
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    let mut value = int_val + frac_val / frac_scale;
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        let mut j = i + 1;
        let mut eneg = false;
        if j < bytes.len() && (bytes[j] == b'-' || bytes[j] == b'+') {
            eneg = bytes[j] == b'-';
            j += 1;
        }
        if j >= bytes.len() || !bytes[j].is_ascii_digit() {
            return None;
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
        i = j;
    }
    if i != bytes.len() {
        return None;
    }
    Some((
        neg,
        to_static(int_part),
        frac_part.map(to_static),
        if neg { -value } else { value },
    ))
}

/// Kotlin `Float.toString()` shape for the magnitudes chapter numbers
/// take (`12.0`, `12.5`): the builtin interpolates the Float into chapter
/// ids (`"${slug}_$chapterNum"`), and DTO parity needs the same spelling.
pub(crate) fn float_id_str(int_part: &str, frac_part: Option<&str>) -> &'static str {
    let int_trim = int_part.trim_start_matches('0');
    let int_out = if int_trim.is_empty() { "0" } else { int_trim };
    let frac_out = match frac_part {
        Some(f) => f.trim_end_matches('0'),
        None => "",
    };
    if frac_out.is_empty() {
        crate::arena_concat(&[int_out, ".0"])
    } else {
        crate::arena_concat(&[int_out, ".", frac_out])
    }
}

/// Whole-string signed decimal parse (Kotlin `toIntOrNull`/`toLongOrNull`
/// over trimmed attribute text; overflow -> None).
pub(crate) fn parse_i64_full(text: &str) -> Option<i64> {
    let s = text.trim();
    if s.is_empty() {
        return None;
    }
    let (neg, digits) = match s.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let mut v: i64 = 0;
    for &b in digits.as_bytes() {
        v = v.checked_mul(10)?.checked_add((b - b'0') as i64)?;
    }
    Some(if neg { -v } else { v })
}

/// `ScraperText.slugFromHref`: last path segment before `?`, trailing
/// slashes trimmed, `page*` and all-digit segments rejected.
pub(crate) fn slug_from_href(href: &str) -> Option<&'static str> {
    let clean = href.split('?').next().unwrap_or("");
    let trimmed = clean.trim_end_matches('/');
    let last = trimmed.rsplit('/').next().unwrap_or("");
    let valid =
        !last.is_empty() && !last.starts_with("page") && !last.bytes().all(|b| b.is_ascii_digit());
    if valid {
        let t = last.trim();
        if t.is_empty() {
            None
        } else {
            Some(to_static(t))
        }
    } else {
        None
    }
}

/// Kotlin `href.substringAfterLast("/series/").trimEnd('/')` (returns the
/// whole href when the delimiter is absent — the builtin's home/grid slug
/// rule). Blank result is the caller's skip signal.
pub(crate) fn slug_after_series(href: &str) -> &'static str {
    match href.rfind("/series/") {
        Some(idx) => to_static(href[idx + "/series/".len()..].trim_end_matches('/')),
        None => to_static(href.trim_end_matches('/')),
    }
}

/// Segment after the last `/`, exactly as-is (Kotlin
/// `substringAfterLast('/')` — no query strip, no trailing-slash trim).
pub(crate) fn after_last_slash(s: &str) -> &'static str {
    match s.rfind('/') {
        Some(idx) => to_static(&s[idx + 1..]),
        None => to_static(s),
    }
}

/// `ScraperText.lastSegmentNumber`: `?`-stripped last segment as a float.
pub(crate) fn last_segment_number(
    url: &str,
) -> Option<(bool, &'static str, Option<&'static str>, f64)> {
    let clean = url.split('?').next().unwrap_or("");
    let trimmed = clean.trim_end_matches('/');
    let last = trimmed.rsplit('/').next().unwrap_or(trimmed);
    parse_full_num(last)
}

/// `MangaStatus.from` (Models.kt): first matching rule wins. Returns the
/// enum name, `"UNKNOWN"` when nothing matches.
pub(crate) fn status_from(text: &str) -> &'static str {
    if contains_ci_ascii(text, "ongoing") || text.contains("مستمر") {
        "ONGOING"
    } else if contains_ci_ascii(text, "completed") || text.contains("مكتمل") {
        "COMPLETED"
    } else if contains_ci_ascii(text, "cancelled") || text.contains("ملغي") {
        "CANCELLED"
    } else if contains_ci_ascii(text, "hiatus") || text.contains("متوقف") {
        "HIATUS"
    } else {
        "UNKNOWN"
    }
}

/// `MangaType.from` (Models.kt), rule order preserved.
pub(crate) fn type_from(text: &str) -> &'static str {
    if text.contains("مانجا") {
        "MANGA"
    } else if text.contains("مانهوا") {
        "MANHWA"
    } else if contains_ci_ascii(text, "manhua") {
        "MANHUA"
    } else if contains_ci_ascii(text, "manhwa") {
        "MANHWA"
    } else if contains_ci_ascii(text, "manga") {
        "MANGA"
    } else {
        "UNKNOWN"
    }
}

/// `BaseScraperImpl.preferredImageUrl` over doc-wide parallel attribute
/// lists (data-src, data-lazy-src, src), index-aligned by the caller:
/// data-src/data-lazy-src first, then src, skipping blank and `data:`
/// values; `""` when the element has no usable URL. The host absolutises
/// all three attributes (`URL_ATTRS`), matching Jsoup's `abs:src` leg.
/// Cover scheme normalisation (Issue 4): http:// covers for the base host
/// upgrade to https://; http:// for any other host blank (per-image
/// placeholder) instead of failing the whole list in the host validator.
/// Percent-decodes runs of `%XX` triples whose bytes are all non-ASCII
/// and form valid UTF-8, restoring the raw characters the Kotlin base
/// emits (Jsoup `abs:src` keeps e.g. Korean/Arabic filename characters,
/// while the bridge's `URI.toASCIIString()` absolutisation percent-
/// encodes them). ASCII triples (`%20`, `%2F`, …) and invalid runs pass
/// through unchanged (re-emitted uppercase, matching toASCIIString).
pub(crate) fn percent_decode_nonascii(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    if !bytes.contains(&b'%') {
        return to_static(s);
    }
    fn hexv(b: u8) -> Option<u8> {
        match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            b'A'..=b'F' => Some(b - b'A' + 10),
            _ => None,
        }
    }
    const HEXU: &[u8; 16] = b"0123456789ABCDEF";
    let out = arena_alloc(bytes.len() + 1);
    let run = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut run_len = 0usize;
    fn flush(out: *mut u8, w: &mut usize, run: *mut u8, run_len: &mut usize) {
        if *run_len == 0 {
            return;
        }
        let rb = unsafe { core::slice::from_raw_parts(run, *run_len) };
        if core::str::from_utf8(rb).is_ok() {
            unsafe {
                core::ptr::copy_nonoverlapping(run, out.add(*w), *run_len);
            }
            *w += *run_len;
        } else {
            for &b in rb {
                unsafe {
                    *out.add(*w) = b'%';
                    *out.add(*w + 1) = HEXU[(b >> 4) as usize];
                    *out.add(*w + 2) = HEXU[(b & 15) as usize];
                }
                *w += 3;
            }
        }
        *run_len = 0;
    }
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hexv(bytes[i + 1]), hexv(bytes[i + 2])) {
                let v = (h << 4) | l;
                if v >= 0x80 {
                    unsafe {
                        *run.add(run_len) = v;
                    }
                    run_len += 1;
                    i += 3;
                    continue;
                }
            }
        }
        flush(out, &mut w, run, &mut run_len);
        unsafe {
            *out.add(w) = bytes[i];
        }
        w += 1;
        i += 1;
    }
    flush(out, &mut w, run, &mut run_len);
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

pub(crate) fn fix_cover(base: &str, url: &str) -> &'static str {
    if url.is_empty() || url.starts_with("https://") {
        // SAFETY: url is an arena/host slice for the whole invoke (the same
        // widening every helper in this guest already relies on); callers
        // consume the result synchronously into the output JSON.
        return percent_decode_nonascii(to_static(url));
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
            return percent_decode_nonascii(crate::arena_concat(&["https://", rest]));
        }
        return "";
    }
    percent_decode_nonascii(to_static(url))
}

pub(crate) fn preferred_at(i: usize, lists: (&StrList, &StrList, &StrList)) -> &'static str {
    let (ds, lz, srcs) = lists;
    let data_src = ds.get_str(i).trim();
    let chosen_data = if data_src.is_empty() {
        lz.get_str(i).trim()
    } else {
        data_src
    };
    if !chosen_data.is_empty() && !starts_with_data(chosen_data) {
        return to_static(chosen_data);
    }
    let src = srcs.get_str(i).trim();
    if !src.is_empty() && !starts_with_data(src) {
        return to_static(src);
    }
    ""
}

/// `BaseScraperImpl.encodeForHeader` approximation for Referer values:
/// non-ASCII bytes (and spaces) become uppercase `%XX`, so an Arabic
/// chapter URL can never reach OkHttp as a raw non-ASCII header value
/// (which it rejects). ASCII URLs — every fixture here — pass through
/// unchanged. (Java's URI-based version also quotes a few ASCII
/// specials in path/query; those do not occur in source URLs.)
pub(crate) fn encode_header_url(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let mut needs = false;
    for &b in bytes {
        if b >= 0x80 || b == b' ' {
            needs = true;
            break;
        }
    }
    if !needs {
        return to_static(s);
    }
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        if b >= 0x80 || b == b' ' {
            unsafe {
                *out.add(w) = b'%';
                *out.add(w + 1) = HEX[(b >> 4) as usize];
                *out.add(w + 2) = HEX[(b & 15) as usize];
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

/// Mirrors `BaseScraperImpl.absoluteUrl(base)` for strings that arrive
/// inside JSON payloads (no Jsoup document to absolutise against):
/// http(s) pass through, `//` gains https:, leading `/` joins the base,
/// `data:` and blank pass through, anything else joins base + "/".
pub(crate) fn absolute_url_base(base: &str, s: &str) -> &'static str {
    let t = s.trim();
    if t.is_empty() || t.starts_with("data:") {
        return to_static(t);
    }
    if t.starts_with("http://") || t.starts_with("https://") {
        return to_static(t);
    }
    if let Some(rest) = t.strip_prefix("//") {
        return crate::arena_concat(&["https://", rest]);
    }
    if t.starts_with('/') {
        return crate::arena_concat(&[base, t]);
    }
    crate::arena_concat(&[base, "/", t])
}

/// Finds `key\s*=\s*(\d+)` (the builtin's chapter-id script regexes) and
/// returns the digit run.
pub(crate) fn find_assign_digits(s: &str, key: &str) -> Option<&'static str> {
    let mut from = 0usize;
    loop {
        let hay = &s[from..];
        let idx = find_sub(hay, key)?;
        let after = &hay[idx + key.len()..];
        let after = after.trim_start();
        if let Some(rest) = after.strip_prefix('=') {
            let rest = rest.trim_start();
            let bytes = rest.as_bytes();
            let mut i = 0usize;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                i += 1;
            }
            if i > 0 {
                return Some(to_static(&rest[..i]));
            }
        }
        from += idx + key.len();
        if from >= s.len() {
            return None;
        }
    }
}
