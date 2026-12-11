// WordPress AJAX payload parsing for areascans: the ts_ac_do_search
// JSON (search fallback) and the get_secure_chapter_images POST
// response/plugins (pages Strategy 1), plus chapter-id extraction and
// the ts_reader.run() Strategy-3 scan. Split from entries.rs for the
// new-file size gate (see README.md module map).

use crate::grid::{seen_push, Cards};
use crate::helpers::{absolute_url_base, clean_text, find_assign_digits, find_sub, to_static};
use crate::host::{select_attr, select_html};
use crate::json::{decode_string, skip_value, skip_ws, StrList};
use crate::{arena_copy, str_of};

// ─── Search (+ ts_ac_do_search AJAX fallback) ────────────────────────────────

/// Next object key at/after `pos`: (key, position of the value start).
/// None at `}`/end/malformed input.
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

pub(crate) fn emit_ajax_item(
    cards: &mut Cards,
    seen: &mut StrList,
    base: &str,
    post_link: &str,
    post_title: &str,
    post_image_html: &str,
) {
    if post_link.is_empty() {
        return;
    }
    // slug = link.trimEnd('/').substringAfterLast('/').substringBefore('?')
    let no_trail = post_link.trim_end_matches('/');
    let seg = match no_trail.rfind('/') {
        Some(idx) => &no_trail[idx + 1..],
        None => no_trail,
    };
    let slug: &'static str = to_static(seg.split('?').next().unwrap_or(seg));
    if !seen_push(seen, slug) {
        return;
    }
    // cover: first src="..." in post_image_html, absolutised (builtin).
    let mut cover: &'static str = "";
    if let Some(idx) = find_sub(post_image_html, "src=\"") {
        let rest = &post_image_html[idx + 5..];
        if let Some(end) = rest.find('"') {
            cover = absolute_url_base(base, &rest[..end]);
        }
    }
    let title_clean = clean_text(post_title);
    let title: &'static str = if title_clean.is_empty() {
        slug
    } else {
        title_clean
    };
    cards.slugs.push(arena_copy(slug.as_bytes()));
    cards.titles.push(arena_copy(title.as_bytes()));
    cards.covers.push(arena_copy(cover.as_bytes()));
    cards
        .urls
        .push(arena_copy(absolute_url_base(base, post_link).as_bytes()));
    cards.types.push(arena_copy(b""));
}

/// Parses one `all` array starting at `[`; returns the position past `]`.
pub(crate) fn parse_all_array(
    body: &[u8],
    mut pos: usize,
    base: &str,
    cards: &mut Cards,
    seen: &mut StrList,
) -> usize {
    pos += 1; // consume '['
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() {
            return pos;
        }
        if body[pos] == b']' {
            return pos + 1;
        }
        let mut was_obj = false;
        let (mut link, mut title, mut img_html): (&'static str, &'static str, &'static str) =
            ("", "", "");
        if body[pos] == b'{' {
            was_obj = true;
            pos += 1;
            loop {
                let (k, vpos) = match next_key(body, pos) {
                    Some(v) => v,
                    None => break,
                };
                pos = vpos;
                if pos < body.len() && body[pos] == b'"' {
                    match decode_string(body, pos) {
                        Some((vb, vn)) => {
                            let val = str_of(vb);
                            match k {
                                "post_link" => link = val,
                                "post_title" => title = val,
                                "post_image_html" => img_html = val,
                                _ => {}
                            }
                            pos = vn;
                        }
                        None => {
                            pos = skip_value(body, pos);
                        }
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
            pos = skip_ws(body, pos);
            if pos < body.len() && body[pos] == b'}' {
                pos += 1;
            }
        } else {
            pos = skip_value(body, pos);
        }
        if was_obj {
            emit_ajax_item(cards, seen, base, link, title, img_html);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < body.len() && body[pos] == b']' {
            return pos + 1;
        }
        if pos >= body.len() {
            return pos;
        }
    }
}

/// `{"series":[{"all":[{post_link, post_title, post_image_html}]}]}`.
pub(crate) fn parse_ajax_search(body: &'static [u8], base: &str) -> Cards {
    let mut cards = Cards {
        slugs: StrList::new(64),
        titles: StrList::new(64),
        covers: StrList::new(64),
        urls: StrList::new(64),
        types: StrList::new(64),
    };
    let mut seen = StrList::new(64);
    let mut pos = skip_ws(body, 0);
    if pos >= body.len() || body[pos] != b'{' {
        return cards;
    }
    pos += 1;
    loop {
        let (key, vpos) = match next_key(body, pos) {
            Some(v) => v,
            None => break,
        };
        pos = vpos;
        if key == "series" && pos < body.len() && body[pos] == b'[' {
            pos += 1;
            loop {
                pos = skip_ws(body, pos);
                if pos >= body.len() {
                    break;
                }
                if body[pos] == b']' {
                    pos += 1;
                    break;
                }
                if body[pos] == b'{' {
                    pos += 1;
                    loop {
                        let (k2, v2) = match next_key(body, pos) {
                            Some(v) => v,
                            None => break,
                        };
                        pos = v2;
                        if k2 == "all" && pos < body.len() && body[pos] == b'[' {
                            pos = parse_all_array(body, pos, base, &mut cards, &mut seen);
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
                    pos = skip_ws(body, pos);
                    if pos < body.len() && body[pos] == b'}' {
                        pos += 1;
                    }
                } else {
                    pos = skip_value(body, pos);
                }
                pos = skip_ws(body, pos);
                if pos < body.len() && body[pos] == b',' {
                    pos += 1;
                    continue;
                }
                if pos < body.len() && body[pos] == b']' {
                    pos += 1;
                    break;
                }
                if pos >= body.len() {
                    break;
                }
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
    cards
}

// ─── Chapter pages ───────────────────────────────────────────────────────────

pub(crate) struct Secure {
    pub(crate) success: bool,
    pub(crate) status: &'static str,
    pub(crate) content: &'static str,
}

/// Parses the get_secure_chapter_images payload
/// `{"success":bool,"data":{"status":..,"content":"<html>"}}`
/// structurally (keys are matched at their object level, so lookalike
/// strings inside `content` cannot spoof the flags).
pub(crate) fn parse_secure(body: &[u8]) -> Secure {
    let mut out = Secure {
        success: false,
        status: "",
        content: "",
    };
    let mut pos = skip_ws(body, 0);
    if pos >= body.len() || body[pos] != b'{' {
        return out;
    }
    pos += 1;
    loop {
        let (key, vpos) = match next_key(body, pos) {
            Some(v) => v,
            None => break,
        };
        pos = vpos;
        if key == "success" {
            out.success = body[pos..].starts_with(b"true");
            pos = skip_value(body, pos);
        } else if key == "data" && pos < body.len() && body[pos] == b'{' {
            pos += 1;
            loop {
                let (k2, v2) = match next_key(body, pos) {
                    Some(v) => v,
                    None => break,
                };
                pos = v2;
                if pos < body.len() && body[pos] == b'"' {
                    match decode_string(body, pos) {
                        Some((vb, vn)) => {
                            match k2 {
                                "status" => out.status = str_of(vb),
                                "content" => out.content = str_of(vb),
                                _ => {}
                            }
                            pos = vn;
                        }
                        None => {
                            pos = skip_value(body, pos);
                        }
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
            pos = skip_ws(body, pos);
            if pos < body.len() && body[pos] == b'}' {
                pos += 1;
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
    out
}

pub(crate) fn chapter_id_of(doc: i32) -> Option<&'static str> {
    let scripts = select_html(doc, "script");
    for i in 0..scripts.len() {
        let h = scripts.get_str(i);
        if let Some(d) = find_assign_digits(h, "chapterId") {
            return Some(d);
        }
        if let Some(d) = find_assign_digits(h, "ARYA_CHAPTER_ID") {
            return Some(d);
        }
    }
    let classes = select_attr(doc, "body", "class");
    if !classes.is_empty() {
        let c = classes.get_str(0);
        if let Some(idx) = find_sub(c, "postid-") {
            let rest = &c[idx + "postid-".len()..];
            let bytes = rest.as_bytes();
            let mut j = 0usize;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j > 0 {
                return Some(to_static(&rest[..j]));
            }
        }
    }
    None
}

/// `ts_reader.run({... "images":[...]} )` image strings (Strategy 3).
pub(crate) fn ts_reader_images(html: &str) -> StrList {
    let mut out = StrList::new(128);
    let start = match find_sub(html, "ts_reader.run(") {
        Some(v) => v,
        None => return out,
    };
    let hay = &html[start..];
    let img_idx_rel = match find_sub(hay, "\"images\"") {
        Some(v) => v,
        None => return out,
    };
    let after = &hay[img_idx_rel..];
    let bracket_rel = match find_sub(after, "[") {
        Some(v) => v,
        None => return out,
    };
    let body = html.as_bytes();
    let mut pos = start + img_idx_rel + bracket_rel + 1;
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() {
            return out;
        }
        if body[pos] == b']' {
            return out;
        }
        if body[pos] == b'"' {
            match decode_string(body, pos) {
                Some((vb, vn)) => {
                    out.push(vb);
                    pos = vn;
                }
                None => return out,
            }
        } else {
            pos = skip_value(body, pos);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < body.len() && body[pos] == b']' {
            return out;
        }
        if pos >= body.len() {
            return out;
        }
    }
}
