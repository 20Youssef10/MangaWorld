// Entity decoding, tag stripping and outerHTML-fragment scanning.
// The host select surface cannot scope a query to one element, so the
// scoped builtin queries (per-card fields, meta rows, anchor internals)
// run over the host-returned outerHTML fragments of each element — the
// same bytes Jsoup scoped over in the builtin. See cards.rs / entries.rs.

use crate::helpers::byte_find;
use crate::json::StrList;
use crate::{arena_alloc, arena_concat, str_of};

pub(crate) fn transmute_static(s: &str) -> &'static str {
    // SAFETY: same arena invariant as helpers.rs (one instance == one call).
    unsafe { core::mem::transmute::<&str, &'static str>(s) }
}

fn write_bytes(out: *mut u8, w: &mut usize, b: &[u8]) {
    unsafe {
        core::ptr::copy_nonoverlapping(b.as_ptr(), out.add(*w), b.len());
    }
    *w += b.len();
}

// ─── Entity handling (builtin htmlUnesc chain + Jsoup-text approximation) ────

/// The builtins' htmlUnesc: &quot; &amp; &lt; &gt; &#39; &#x27; in one pass
/// (single-pass equals the Kotlin replace-chain on these spellings).
pub(crate) fn html_unesc(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    if !bytes.contains(&b'&') {
        return transmute_static(s);
    }
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'&' {
            let rest = &s[i..];
            let (rep, len): (&[u8], usize) = if rest.starts_with("&quot;") {
                (b"\"", 6)
            } else if rest.starts_with("&amp;") {
                (b"&", 5)
            } else if rest.starts_with("&lt;") {
                (b"<", 4)
            } else if rest.starts_with("&gt;") {
                (b">", 4)
            } else if rest.starts_with("&#39;") {
                (b"'", 5)
            } else if rest.starts_with("&#x27;") {
                (b"'", 6)
            } else {
                (b"&", 1)
            };
            write_bytes(out, &mut w, rep);
            i += len;
        } else {
            unsafe {
                *out.add(w) = bytes[i];
            }
            w += 1;
            i += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Fuller entity decode for host-returned outerHTML fragments (Jsoup
/// text() semantics approximation): named + numeric character references.
pub(crate) fn decode_entities(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    if !bytes.contains(&b'&') {
        return transmute_static(s);
    }
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'&' {
            let rest = &s[i..];
            if let Some(semi) = rest.find(';') {
                if semi <= 12 {
                    let ent = &rest[..=semi];
                    let decoded: Option<(&[u8], usize)> = match ent {
                        "&amp;" => Some((b"&", 5)),
                        "&lt;" => Some((b"<", 4)),
                        "&gt;" => Some((b">", 4)),
                        "&quot;" => Some((b"\"", 6)),
                        "&apos;" => Some((b"'", 6)),
                        "&nbsp;" => Some((b" ", 6)),
                        _ => {
                            if let Some(hex) =
                                ent.strip_prefix("&#x").or_else(|| ent.strip_prefix("&#X"))
                            {
                                u32::from_str_radix(hex.trim_end_matches(';'), 16)
                                    .ok()
                                    .map(|cp| (cp, ent.len()))
                                    .and_then(|(cp, l)| {
                                        let mut buf = [0u8; 4];
                                        match char::from_u32(cp) {
                                            Some(c) => {
                                                let e = c.encode_utf8(&mut buf);
                                                // copy out before buf reuse: leak into arena
                                                let owned = arena_alloc(e.len().max(1));
                                                unsafe {
                                                    core::ptr::copy_nonoverlapping(
                                                        e.as_ptr(),
                                                        owned,
                                                        e.len(),
                                                    );
                                                }
                                                let slice: &'static [u8] = unsafe {
                                                    core::slice::from_raw_parts(owned, e.len())
                                                };
                                                Some((slice, l))
                                            }
                                            None => None,
                                        }
                                    })
                            } else if let Some(dec) = ent.strip_prefix("&#") {
                                dec.trim_end_matches(';')
                                    .parse::<u32>()
                                    .ok()
                                    .and_then(|cp| {
                                        let mut buf = [0u8; 4];
                                        match char::from_u32(cp) {
                                            Some(c) => {
                                                let e = c.encode_utf8(&mut buf);
                                                let owned = arena_alloc(e.len().max(1));
                                                unsafe {
                                                    core::ptr::copy_nonoverlapping(
                                                        e.as_ptr(),
                                                        owned,
                                                        e.len(),
                                                    );
                                                }
                                                let slice: &'static [u8] = unsafe {
                                                    core::slice::from_raw_parts(owned, e.len())
                                                };
                                                Some((slice, ent.len()))
                                            }
                                            None => None,
                                        }
                                    })
                            } else {
                                None
                            }
                        }
                    };
                    if let Some((rep, len)) = decoded {
                        write_bytes(out, &mut w, rep);
                        i += len;
                        continue;
                    }
                }
            }
            unsafe {
                *out.add(w) = b'&';
            }
            w += 1;
            i += 1;
        } else {
            unsafe {
                *out.add(w) = bytes[i];
            }
            w += 1;
            i += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Regex `<[^>]+>` removal (Azora island description stripping).
pub(crate) fn strip_tags(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    if !bytes.contains(&b'<') {
        return transmute_static(s);
    }
    let out = arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'<' {
            match bytes[i + 1..].iter().position(|&b| b == b'>') {
                Some(rel) if rel >= 1 => {
                    i += rel + 2;
                    continue;
                }
                _ => {}
            }
        }
        unsafe {
            *out.add(w) = bytes[i];
        }
        w += 1;
        i += 1;
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

/// Fragment inner-content -> Jsoup-text approximation.
pub(crate) fn text_of_fragment(inner: &str) -> &'static str {
    decode_entities(strip_tags(inner))
}

// ─── Fragment scanning (host outerHTML fragments; see cards.rs rationale) ───

/// Quote-aware end of the opening tag starting at `start` (the index of
/// '<'), porting Azora/MangaSid findOpenTagEnd.
pub(crate) fn open_tag_end(s: &str, start: usize) -> Option<usize> {
    let bytes = s.as_bytes();
    let mut in_quote = false;
    let mut quote = b' ';
    let mut i = start;
    while i < bytes.len() {
        let c = bytes[i];
        if in_quote {
            if c == quote {
                in_quote = false;
            }
        } else if c == b'"' || c == b'\'' {
            in_quote = true;
            quote = c;
        } else if c == b'>' {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Raw attribute value inside one tag slice. Requires a whitespace (or the
/// '<tag' boundary handled by callers) before the name, so `src` never
/// matches the tail of `data-src`. Value is the raw (still-escaped) text.
pub(crate) fn attr_value(tag: &str, name: &str) -> Option<&'static str> {
    let bytes = tag.as_bytes();
    let mut from = 0usize;
    while let Some(rel) = byte_find(bytes, name.as_bytes(), from) {
        let before_ok = rel == 0 || matches!(bytes[rel - 1], b' ' | b'\t' | b'\n' | b'\r');
        let mut i = rel + name.len();
        if before_ok {
            while i < bytes.len() && matches!(bytes[i], b' ' | b'\t' | b'\n' | b'\r') {
                i += 1;
            }
            if i < bytes.len() && bytes[i] == b'=' {
                i += 1;
                while i < bytes.len() && matches!(bytes[i], b' ' | b'\t' | b'\n' | b'\r') {
                    i += 1;
                }
                if i < bytes.len() && (bytes[i] == b'"' || bytes[i] == b'\'') {
                    let q = bytes[i];
                    let vstart = i + 1;
                    let mut j = vstart;
                    while j < bytes.len() && bytes[j] != q {
                        j += 1;
                    }
                    if j <= bytes.len() {
                        return Some(transmute_static(&tag[vstart..j.min(tag.len())]));
                    }
                }
            }
        }
        from = rel + 1;
    }
    None
}

/// Find `<tag` (boundary-checked) at or after `from`.
pub(crate) fn find_tag_start(s: &str, from: usize, tag: &str) -> Option<usize> {
    let bytes = s.as_bytes();
    let needle = arena_concat(&["<", tag]);
    let mut pos = from;
    while let Some(rel) = byte_find(bytes, needle.as_bytes(), pos) {
        let after = rel + needle.len();
        if after >= bytes.len()
            || matches!(bytes[after], b' ' | b'\t' | b'\n' | b'\r' | b'>' | b'/')
        {
            return Some(rel);
        }
        pos = rel + 1;
    }
    None
}

/// Text content between `content_start` and the first `</close_tag>`,
/// tag-stripped and entity-decoded (Jsoup .text() approximation).
pub(crate) fn elem_text(frag: &str, content_start: usize, close_tag: &str) -> &'static str {
    let close = arena_concat(&["</", close_tag]);
    let end = byte_find(frag.as_bytes(), close.as_bytes(), content_start).unwrap_or(frag.len());
    let inner = if content_start <= end && end <= frag.len() {
        &frag[content_start..end]
    } else {
        ""
    };
    text_of_fragment(inner)
}

