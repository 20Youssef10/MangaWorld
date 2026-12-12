// Detail entry: MangaChaptersLoader island (single fetch — the builtin
// reads island props from the same document's outerHtml; the guest scans
// the raw fetched bytes the same way) with DOM fallbacks for every field,
// mirroring MangaSidScraper.getMangaDetail.

use crate::chapters::{ChapterRow, Chapters};
use crate::ctx::Ctx;
use crate::dates::parse_date_ms;
use crate::frag::{elem_text, find_tag_start, open_tag_end};
use crate::helpers::{
    clean_text, contains_ci, encode_for_url, first_num, java_hash_code, lower_owned,
    parse_i64_full, push_distinct, split_alt_titles, trim,
};
use crate::host::{fetch_get, parse_doc, select_attr, select_html, select_text};
use crate::json::{StrList, Writer};
use crate::wire::{
    dec_field, dec_i64, dec_list_elem, dec_list_len, dec_str, decode, extract_island_props,
    range_of, Dec,
};
use crate::{arena_concat, arena_copy, str_of};

fn num_token_from_parts(int_part: &str, frac: Option<&str>) -> &'static str {
    let mut w = Writer::new(24);
    w.number_parts(false, int_part, frac);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

/// parseChapterNumber = first number in text (ScraperText FIRST_NUMBER via
/// the builtin's local regex): (digit parts, value).
fn parse_chapter_number(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    first_num(text)
}

fn normalize_chapter_path(text: &str, num: f64) -> &'static str {
    let raw = trim(text);
    let all_digit_form = {
        let bytes = raw.as_bytes();
        let mut ok = !bytes.is_empty();
        let mut seen_dot = false;
        let mut seen_digit = false;
        for &b in bytes {
            if b.is_ascii_digit() {
                seen_digit = true;
            } else if b == b'.' && !seen_dot {
                seen_dot = true;
            } else {
                ok = false;
            }
        }
        ok && seen_digit && !raw.ends_with('.')
    };
    if all_digit_form {
        return raw;
    }
    if num == num as i64 as f64 && num.abs() < 9.0e15 {
        let mut w = Writer::new(24);
        w.num_i64(num as i64);
        str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
    } else {
        crate::items::f64_token(num)
    }
}

// ─── Meta rows (.flex.justify-between.items-center: first=key, last=value) ──

struct Meta {
    keys: StrList,
    vals: StrList,
}

impl Meta {
    fn get(&self, key: &str) -> Option<&'static str> {
        for i in 0..self.keys.len() {
            if self.keys.get_str(i) == key {
                return Some(self.vals.get_str(i));
            }
        }
        None
    }
}

fn row_values(frag: &str) -> StrList {
    // Texts of span/a descendants in document order (builtin:
    // row.select("span, a").map { text }).
    let mut out = StrList::new(4);
    let bytes = frag.as_bytes();
    let mut pos = 0usize;
    loop {
        let next_span = find_tag_start(frag, pos, "span");
        let next_a = find_tag_start(frag, pos, "a");
        let (start, tag) = match (next_span, next_a) {
            (Some(s), Some(a)) => {
                if s < a {
                    (s, "span")
                } else {
                    (a, "a")
                }
            }
            (Some(s), None) => (s, "span"),
            (None, Some(a)) => (a, "a"),
            (None, None) => break,
        };
        let Some(end) = open_tag_end(frag, start) else {
            break;
        };
        let _ = bytes;
        let t = clean_text(elem_text(frag, end + 1, tag));
        if !t.is_empty() {
            out.push(arena_copy(t.as_bytes()));
        }
        pos = end + 1;
    }
    out
}

fn extract_meta(doc: i32) -> Meta {
    let rows = select_html(doc, ".flex.justify-between.items-center");
    let mut meta = Meta {
        keys: StrList::new(rows.len().max(1)),
        vals: StrList::new(rows.len().max(1)),
    };
    for i in 0..rows.len() {
        let vals = row_values(rows.get_str(i));
        if vals.len() >= 2 {
            meta.keys.push(arena_copy(vals.get_str(0).as_bytes()));
            meta.vals
                .push(arena_copy(vals.get_str(vals.len() - 1).as_bytes()));
        }
    }
    meta
}

fn extract_description(doc: i32) -> &'static str {
    // Candidates in builtin order, first with >20 chars wins:
    // h3.nextElementSibling text, parent's first p text, meta description.
    let mut candidates: [&'static str; 3] = ["", "", ""];
    let adj = select_text(doc, "h3:contains(نبذة عن العمل) + p");
    if adj.len() > 0 {
        candidates[0] = adj.get_str(0);
    }
    let parent_p = select_text(doc, "div:has(> h3:contains(نبذة عن العمل)) p");
    if parent_p.len() > 0 {
        candidates[1] = parent_p.get_str(0);
    }
    let meta_desc = select_attr(doc, "meta[name=description]", "content");
    if meta_desc.len() > 0 {
        candidates[2] = meta_desc.get_str(0);
    }
    for c in candidates {
        let t = clean_text(c);
        if t.chars().count() > 20 {
            return t;
        }
    }
    ""
}

// ─── Entry ───────────────────────────────────────────────────────────────────

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/manga/", slug]);
    let raw = fetch_get(url);
    let doc = parse_doc(raw, Some(url));
    let meta = extract_meta(doc);

    let props = extract_island_props(raw, "MangaChaptersLoader", false);
    let manga: Dec = match props {
        Some(p) => {
            let top = decode(p, range_of(p));
            dec_field(p, &top, "manga")
        }
        None => Dec::Null,
    };
    let pdoc: &'static [u8] = props.unwrap_or(&[]);
    let field = |key: &str| -> Dec { dec_field(pdoc, &manga, key) };
    let field_str = |key: &str| -> &'static str { dec_str(pdoc, &field(key)) };

    let mut title = field_str("title");
    if title.is_empty() {
        let h1 = select_text(doc, "h1");
        title = if h1.len() > 0 {
            clean_text(h1.get_str(0))
        } else {
            ""
        };
    }
    if title.is_empty() {
        title = slug;
    }

    let mut cover = encode_for_url(field_str("cover_image"));
    if cover.is_empty() {
        let sel = "img[src*='/covers/'], img[data-src*='/covers/']";
        let srcs = select_attr(doc, sel, "src");
        let datas = select_attr(doc, sel, "data-src");
        let alts = select_attr(doc, sel, "alt");
        for i in 0..srcs.len() {
            let alt = alts.get_str(i);
            if contains_ci(alt, title) || alt.contains("غلاف مانجا") {
                let cand = if !trim(srcs.get_str(i)).is_empty() {
                    srcs.get_str(i)
                } else {
                    datas.get_str(i)
                };
                cover = encode_for_url(trim(cand));
                break;
            }
        }
    }

    let mut description = clean_text(field_str("description"));
    if description.is_empty() {
        description = extract_description(doc);
    }

    let alt_titles = split_alt_titles(field_str("alternative_titles"));

    // Genres: island Tags, else genre links (suffix stripped), distinct.
    let mut genres = StrList::new(16);
    let tags = field("Tags");
    for i in 0..dec_list_len(pdoc, &tags) {
        if let Some(t) = dec_list_elem(pdoc, &tags, i) {
            if matches!(t, Dec::Obj(_)) {
                let name = clean_text(dec_str(pdoc, &dec_field(pdoc, &t, "name")));
                if !name.is_empty() {
                    push_distinct(&mut genres, name);
                }
            }
        }
    }
    if genres.len() == 0 {
        let links = select_text(doc, "a[href*='genres=']");
        for i in 0..links.len() {
            let raw_text = links.get_str(i);
            let stripped = match raw_text.strip_suffix(" مانجا تصفح") {
                Some(s) => s,
                None => raw_text,
            };
            let t = clean_text(stripped);
            if !t.is_empty() {
                push_distinct(&mut genres, t);
            }
        }
    }

    // Chapters: island MangaChapters, else visible reader anchors.
    let mut chapters = Chapters::new(64);
    let mchapters = field("MangaChapters");
    for i in 0..dec_list_len(pdoc, &mchapters) {
        let Some(cm) = dec_list_elem(pdoc, &mchapters, i) else {
            continue;
        };
        let Some(chapter_id) = dec_i64(pdoc, &dec_field(pdoc, &cm, "id")) else {
            continue;
        };
        let mut chapter_text = dec_str(pdoc, &dec_field(pdoc, &cm, "chapter_number"));
        if chapter_text.is_empty() {
            chapter_text = dec_str(pdoc, &dec_field(pdoc, &cm, "title"));
        }
        let Some((ip, fp, num)) = parse_chapter_number(chapter_text) else {
            continue;
        };
        let chapter_path = normalize_chapter_path(chapter_text, num);
        let created_at = dec_str(pdoc, &dec_field(pdoc, &cm, "created_at"));
        let date_tok = match parse_date_ms(created_at) {
            Some(ms) => {
                let mut tw = Writer::new(24);
                tw.num_i64(ms);
                str_of(unsafe { core::slice::from_raw_parts(tw.ptr, tw.len) })
            }
            None => "",
        };
        let title_c = clean_text(dec_str(pdoc, &dec_field(pdoc, &cm, "title")));
        let expected = arena_concat(&["Chapter ", chapter_path]);
        let title_out = if title_c.is_empty() || lower_owned(title_c) == lower_owned(expected) {
            ""
        } else {
            title_c
        };
        chapters.push(ChapterRow {
            num_tok: num_token_from_parts(ip, fp),
            id: arena_concat(&[slug, "_", &int_token(chapter_id)]),
            title: title_out,
            url: arena_concat(&[base, "/reader/", slug, "/", chapter_path]),
            cover: "",
            date_tok,
            date_text: created_at.split('T').next().unwrap_or(""),
        });
    }
    if chapters.len() == 0 {
        let sel = "a[href^='/reader/']";
        let hrefs = select_attr(doc, sel, "href");
        let texts = select_text(doc, sel);
        for i in 0..hrefs.len() {
            let href = hrefs.get_str(i);
            if !href.contains("/reader/") {
                continue;
            }
            let seg = href.rsplit('/').next().unwrap_or("");
            let seg = seg.split('?').next().unwrap_or(seg);
            let text = clean_text(texts.get_str(i));
            let num = parse_chapter_number(seg).or_else(|| parse_chapter_number(text));
            let Some((ip, fp, _v)) = num else { continue };
            chapters.push(ChapterRow {
                num_tok: num_token_from_parts(ip, fp),
                id: arena_concat(&[slug, "_", &int_token(java_hash_code(href) as i64)]),
                title: text,
                url: href,
                cover: "",
                date_tok: "",
                date_text: "",
            });
        }
    }
    // distinctBy url (keep first), then stable descending by number.
    {
        let mut dedup = Chapters::new(chapters.len().max(1));
        for i in 0..chapters.len() {
            let u = chapters.urls.get_str(i);
            if dedup.urls_contains(u) {
                continue;
            }
            dedup.push(ChapterRow {
                num_tok: dedup_num(&chapters, i),
                id: chapters.ids.get_str(i),
                title: chapters.titles.get_str(i),
                url: u,
                cover: chapters.covers.get_str(i),
                date_tok: chapters.dates_tok.get_str(i),
                date_text: chapters.date_texts.get_str(i),
            });
        }
        chapters = dedup;
    }
    chapters.sort_desc();

    // Related <- similarManga.
    let mut related_w = Writer::new(8 * 1024);
    related_w.push(b'[');
    {
        let mut first = true;
        let mut seen = StrList::new(16);
        let sim = field("similarManga");
        for i in 0..dec_list_len(pdoc, &sim) {
            let Some(m) = dec_list_elem(pdoc, &sim, i) else {
                continue;
            };
            let rslug = dec_str(pdoc, &dec_field(pdoc, &m, "slug"));
            if rslug.is_empty() {
                continue;
            }
            let rid = arena_concat(&["mangasid_", rslug]);
            if crate::helpers::list_contains(&seen, rid) {
                continue;
            }
            seen.push(arena_copy(rid.as_bytes()));
            if !first {
                related_w.push(b',');
            }
            first = false;
            let rt = clean_text(dec_str(pdoc, &dec_field(pdoc, &m, "title")));
            related_w.s("{\"id\":");
            related_w.quoted(rid);
            related_w.s(",\"slug\":");
            related_w.quoted(rslug);
            related_w.s(",\"title\":");
            related_w.quoted(if rt.is_empty() { rslug } else { rt });
            related_w.s(",\"coverUrl\":");
            related_w.quoted(encode_for_url(dec_str(
                pdoc,
                &dec_field(pdoc, &m, "cover_image"),
            )));
            related_w.s(",\"genres\":[]");
            related_w.s(",\"status\":");
            related_w.quoted(dec_str(pdoc, &dec_field(pdoc, &m, "status")));
            related_w.s(",\"url\":");
            related_w.quoted(arena_concat(&[base, "/manga/", rslug]));
            related_w.push(b'}');
        }
    }
    related_w.push(b']');

    let status_raw = {
        let s = field_str("status");
        if s.is_empty() {
            meta.get("الحالة").unwrap_or("")
        } else {
            s
        }
    };
    // type = MangaType.from(genres.joinToString(" ")) in the builtin; the
    // validator re-derives it from this same joined string.
    let type_raw = {
        let mut w = Writer::new(128);
        for i in 0..genres.len() {
            if i > 0 {
                w.push(b' ');
            }
            w.s(genres.get_str(i));
        }
        str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
    };
    let total = {
        let mc = select_attr(doc, "meta[name='manga:chapters']", "content");
        let parsed = if mc.len() > 0 {
            parse_i64_full(mc.get_str(0))
        } else {
            None
        };
        parsed.unwrap_or(chapters.len() as i64)
    };
    let author_clean = clean_text(field_str("author"));
    let author = if author_clean.is_empty() {
        None
    } else {
        Some(author_clean)
    };

    let mut w = Writer::new(64 * 1024);
    w.s("{\"id\":");
    w.quoted(arena_concat(&["mangasid_", slug]));
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(crate::helpers::fix_cover(base, cover));
    w.s(",\"alternativeTitles\":[");
    for i in 0..alt_titles.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(alt_titles.get_str(i));
    }
    w.push(b']');
    if let Some(a) = author {
        w.s(",\"authorName\":");
        w.quoted(a);
    }
    w.s(",\"description\":");
    w.quoted(description);
    w.s(",\"genres\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"tags\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"status\":");
    w.quoted(status_raw);
    w.s(",\"type\":");
    w.quoted(type_raw);
    w.s(",\"totalChapters\":");
    w.num_i64(total);
    if let Some(lu) = meta.get("آخر تحديث") {
        w.s(",\"lastUpdated\":");
        w.quoted(lu);
    }
    w.s(",\"chapters\":[");
    for i in 0..chapters.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"id\":");
        w.quoted(chapters.ids.get_str(i));
        w.s(",\"number\":");
        w.num_token(chapters.num_tok.get_str(i));
        let t = chapters.titles.get_str(i);
        if !t.is_empty() {
            w.s(",\"title\":");
            w.quoted(t);
        }
        w.s(",\"url\":");
        w.quoted(chapters.urls.get_str(i));
        let d = chapters.dates_tok.get_str(i);
        if !d.is_empty() {
            w.s(",\"date\":");
            w.num_token(d);
        }
        let dt = chapters.date_texts.get_str(i);
        if !dt.is_empty() {
            w.s(",\"dateText\":");
            w.quoted(dt);
        }
        w.push(b'}');
    }
    w.s("],\"relatedManga\":");
    w.bytes(unsafe { core::slice::from_raw_parts(related_w.ptr, related_w.len) });
    w.s(",\"url\":");
    w.quoted(url);
    w.s("}");
    w.packed()
}

fn dedup_num(c: &Chapters, i: usize) -> &'static str {
    c.num_tok.get_str(i)
}

fn int_token(v: i64) -> &'static str {
    let mut w = Writer::new(24);
    w.num_i64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}
