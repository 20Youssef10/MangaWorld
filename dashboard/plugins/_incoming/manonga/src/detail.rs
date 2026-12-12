// Detail entry and its h3/title helpers; moved verbatim, see README.md.

use crate::ctx::Ctx;
use crate::helpers::{contains_ci_ascii, first_num, fix_cover};
use crate::host::{fetch_get, parse_doc, resolve_url, select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, arena_copy, str_of, trap};

fn h3_value(lines: &StrList, label: &str) -> &'static str {
    for i in 0..lines.len() {
        let t: &'static str = lines.get_str(i).trim();
        if let Some(rest) = t.strip_prefix(label) {
            return rest.trim();
        }
    }
    ""
}

/// JS detail title cleanup:
/// `trim(raw.replace(/^مانجا\s+/, "").replace(/\s*مترجمة\s*\|\s*مانجا اون لاين\s*$/, ""))`
fn clean_detail_title(raw: &str) -> &'static str {
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(raw) };
    let after_prefix: &'static str = match s.strip_prefix("مانجا") {
        Some(rest)
            if rest
                .chars()
                .next()
                .map(|c| c.is_whitespace())
                .unwrap_or(false) =>
        {
            rest.trim_start()
        }
        _ => s,
    };
    let trimmed_end = after_prefix.trim_end();
    let after_suffix: &'static str = {
        let suf = "مانجا اون لاين";
        let mut result: &'static str = after_prefix;
        if let Some(u) = trimmed_end.strip_suffix(suf) {
            if let Some(v) = u.trim_end().strip_suffix('|') {
                if let Some(wrec) = v.trim_end().strip_suffix("مترجمة") {
                    result = wrec.trim_end();
                }
            }
        }
        result
    };
    after_suffix.trim()
}

fn extract_views(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && !bytes[i].is_ascii_digit() && bytes[i] != b',' {
        i += 1;
    }
    if i >= bytes.len() {
        return "";
    }
    let start = i;
    while i < bytes.len() && (bytes[i].is_ascii_digit() || bytes[i] == b',') {
        i += 1;
    }
    let run = &bytes[start..i];
    let out = arena_alloc(run.len().max(1));
    let mut w = 0usize;
    for &b in run {
        if b != b',' {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/manga/", slug, "/"]);
    let doc = parse_doc(fetch_get(url), Some(base));

    let title_lines = select_text(doc, "title");
    let raw_title = title_lines.get_str(0);
    let title = clean_detail_title(raw_title);
    if title.is_empty() {
        trap(); // JS: throw new Error("no title")
    }

    let cover_imgs = select_attr(doc, "img.img-responsive", "src");
    let mut cover: &'static str = "";
    for i in 0..cover_imgs.len() {
        let u = resolve_url(doc, cover_imgs.get_str(i));
        if u.contains("/uploads/manga/") {
            cover = u;
            break;
        }
    }

    let h3s = select_text(doc, "h3");
    let author = h3_value(&h3s, "المؤلف :");
    let artist = h3_value(&h3s, "الرسام :");
    let status = h3_value(&h3s, "الحالة :");
    let genres_raw = h3_value(&h3s, "التصنيفات :");
    let type_raw = h3_value(&h3s, "النوع :");
    let type_val: &'static str =
        if type_raw.contains("صينية") || contains_ci_ascii(type_raw, "manhua") {
            "manhua"
        } else if type_raw.contains("كورية") || contains_ci_ascii(type_raw, "manhwa") {
            "manhwa"
        } else if type_raw.contains("مانجا") || contains_ci_ascii(type_raw, "manga") {
            "manga"
        } else {
            type_raw
        };
    let views = extract_views(h3_value(&h3s, "الزيارة :"));

    // Genres: JS `value.split(",").map(trim).filter(Boolean)`.
    let mut genres = StrList::new(16);
    for part in genres_raw.split(',') {
        let t: &'static str = part.trim();
        // SAFETY of 'static: part is a subslice of the arena h3 string.
        let t: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(t) };
        if !t.is_empty() {
            genres.push(arena_copy(t.as_bytes()));
        }
    }

    let ch_texts = select_text(doc, "ul.chapters li h5 a");
    let ch_hrefs = select_attr(doc, "ul.chapters li h5 a", "href");
    let mut c_ints = StrList::new(ch_texts.len());
    let mut c_fracs = StrList::new(ch_texts.len());
    let mut c_titles = StrList::new(ch_texts.len());
    let mut c_urls = StrList::new(ch_texts.len());
    for i in 0..ch_texts.len() {
        let (int_part, frac_part, value) = match first_num(ch_texts.get_str(i)) {
            Some(v) => v,
            None => continue,
        };
        if !value.is_finite() {
            continue;
        }
        let ch_url = resolve_url(doc, ch_hrefs.get_str(i));
        if ch_url.is_empty() {
            continue;
        }
        c_ints.push(arena_copy(int_part.as_bytes()));
        c_fracs.push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        c_titles.push(arena_copy(ch_texts.get_str(i).trim().as_bytes()));
        c_urls.push(arena_copy(ch_url.as_bytes()));
    }

    let mut w = Writer::new(32 * 1024);
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(fix_cover(base, cover));
    w.s(",\"authorName\":");
    w.quoted(author);
    w.s(",\"artistName\":");
    w.quoted(artist);
    w.s(",\"status\":");
    w.quoted(status);
    w.s(",\"type\":");
    w.quoted(type_val);
    w.s(",\"genres\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"views\":");
    w.quoted(views);
    w.s(",\"totalChapters\":");
    w.num_u64(c_ints.len() as u64);
    w.s(",\"chapters\":[");
    for i in 0..c_ints.len() {
        if i > 0 {
            w.push(b',');
        }
        let frac = c_fracs.get_str(i);
        w.s("{\"number\":");
        w.number_parts(
            false,
            c_ints.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        w.s(",\"title\":");
        w.quoted(c_titles.get_str(i));
        w.s(",\"url\":");
        w.quoted(c_urls.get_str(i));
        w.push(b'}');
    }
    w.s("]}");
    w.packed()
}
