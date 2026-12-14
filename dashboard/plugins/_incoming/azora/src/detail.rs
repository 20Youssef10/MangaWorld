// Detail entry: Astro-island path (SeriesChaptersPanelIsland) with the
// static-HTML/RSC path as fallback, exactly as AzoraScraper.getMangaDetail
// dispatches them (island present in the raw fetch wins).

use crate::chapters::{float_id, num_token_of, ChapterRow, Chapters};
use crate::ctx::Ctx;
use crate::dates::parse_date_ms;
use crate::frag::{elem_text, find_tag_start, open_tag_end, strip_tags};
use crate::helpers::{
    byte_find, clean_text, contains_ci, first_num, parse_f64_full, parse_i64_full, push_distinct,
    take_chars, trim,
};
use crate::host::{fetch_get_headers, parse_doc, select_attr, select_html, select_text};
use crate::items::f64_token;
use crate::json::{StrList, Writer};
use crate::wire::{
    dec_bool, dec_f64, dec_field, dec_list_elem, dec_list_len, dec_str, decode,
    extract_island_props, range_of, Dec,
};
use crate::{arena_alloc, arena_concat, arena_copy, str_of, trap};

const HTML_HEADERS: &str =
    "{\"Accept\":\"text/html,application/xhtml+xml\",\"Accept-Language\":\"ar,en;q=0.9\"}";

// ─── Entry ───────────────────────────────────────────────────────────────────

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/series/", slug, "/"]);
    let raw = fetch_get_headers(url, HTML_HEADERS);
    if let Some(props) = extract_island_props(raw, "SeriesChaptersPanelIsland", true) {
        return detail_from_island(raw, props, slug, url, base);
    }
    let doc = parse_doc(raw, Some(url));
    detail_from_static(doc, raw, slug, url, base)
}

fn replace_all(s: &str, from: &str, to: &str) -> &'static str {
    if !s.contains(from) {
        let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(s) };
        return s;
    }
    // Arena build without alloc: two-pass (count) then fill.
    let bytes = s.as_bytes();
    let fb = from.as_bytes();
    let mut count = 0usize;
    let mut pos = 0usize;
    while let Some(rel) = byte_find(bytes, fb, pos) {
        count += 1;
        pos = rel + fb.len();
    }
    let cap = s.len() - count * fb.len() + count * to.len() + 1;
    let buf = arena_alloc(cap);
    let mut w = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if byte_find(bytes, fb, i) == Some(i) {
            unsafe {
                core::ptr::copy_nonoverlapping(to.as_ptr(), buf.add(w), to.len());
            }
            w += to.len();
            i += fb.len();
        } else {
            unsafe {
                *buf.add(w) = bytes[i];
            }
            w += 1;
            i += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(buf, w) })
}

fn write_detail(
    slug: &str,
    title: &str,
    cover: &str,
    alt_titles: Option<&StrList>,
    artist: Option<&str>,
    description: &str,
    genres: &StrList,
    status: &str,
    type_: &str,
    rating_tok: Option<&str>,
    total: i64,
    views: Option<&str>,
    chapters: &Chapters,
    related_json: Option<&'static [u8]>,
    url: &str,
    base: &str,
) -> i64 {
    let mut w = Writer::new(64 * 1024);
    w.s("{\"id\":");
    w.quoted(arena_concat(&["azora_", slug]));
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(crate::helpers::fix_cover(base, cover));
    if let Some(alts) = alt_titles {
        w.s(",\"alternativeTitles\":[");
        for i in 0..alts.len() {
            if i > 0 {
                w.push(b',');
            }
            w.quoted(alts.get_str(i));
        }
        w.push(b']');
    }
    if let Some(a) = artist {
        w.s(",\"artistName\":");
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
    w.quoted(status);
    w.s(",\"type\":");
    w.quoted(type_);
    if let Some(r) = rating_tok {
        w.s(",\"rating\":");
        w.num_token(r);
    }
    w.s(",\"totalChapters\":");
    w.num_i64(total);
    if let Some(v) = views {
        w.s(",\"views\":");
        w.quoted(v);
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
        let c = chapters.covers.get_str(i);
        if !c.is_empty() {
            w.s(",\"coverUrl\":");
            w.quoted(c);
        }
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
        if chapters.paids.get_str(i) == "1" {
            w.s(",\"isPaid\":true");
        }
        w.push(b'}');
    }
    w.s("],\"relatedManga\":");
    match related_json {
        Some(bytes) => w.bytes(bytes),
        None => w.s("[]"),
    }
    w.s(",\"url\":");
    w.quoted(url);
    w.s("}");
    w.packed()
}

// ─── Island path ─────────────────────────────────────────────────────────────

fn detail_from_island(
    raw: &'static [u8],
    props: &'static [u8],
    slug: &str,
    url: &str,
    base: &str,
) -> i64 {
    let top = decode(props, range_of(props));
    let post = dec_field(props, &top, "post");
    if !matches!(post, Dec::Obj(_)) {
        trap(); // builtin: error("post is null in $url")
    }
    let title_clean = clean_text(dec_str(props, &dec_field(props, &post, "postTitle")));
    let title = if title_clean.is_empty() {
        slug
    } else {
        title_clean
    };
    let cover = dec_str(props, &dec_field(props, &post, "featuredImage"));
    let status = dec_str(props, &dec_field(props, &post, "seriesStatus"));
    let type_ = dec_str(props, &dec_field(props, &post, "seriesType"));
    let rating_dec = dec_field(props, &post, "averageRating");
    let rating_tok = match dec_f64(props, &rating_dec) {
        Some(v) if v > 0.0 => Some(num_token_of(props, &rating_dec, v)),
        _ => None,
    };
    let views_raw = dec_str(props, &dec_field(props, &post, "totalViews"));
    let views = if views_raw.is_empty() {
        None
    } else {
        Some(views_raw)
    };

    let mut genres = StrList::new(16);
    let gl = dec_field(props, &post, "genres");
    for i in 0..dec_list_len(props, &gl) {
        if let Some(g) = dec_list_elem(props, &gl, i) {
            if matches!(g, Dec::Obj(_)) {
                let name = clean_text(dec_str(props, &dec_field(props, &g, "name")));
                if !name.is_empty() {
                    genres.push(arena_copy(name.as_bytes()));
                }
            }
        }
    }
    let alt_titles = crate::helpers::split_alt_titles(dec_str(
        props,
        &dec_field(props, &post, "alternativeTitles"),
    ));
    let artist_clean = clean_text(dec_str(props, &dec_field(props, &post, "artist")));
    let artist = if artist_clean.is_empty() {
        None
    } else {
        Some(artist_clean)
    };
    let description = clean_text(&replace_all(
        &strip_tags(dec_str(props, &dec_field(props, &post, "postContent"))),
        "&nbsp;",
        " ",
    ));
    let count_dec = dec_field(props, &post, "_count");
    let chapter_count = dec_f64(props, &dec_field(props, &count_dec, "chapters"))
        .map(|v| v as i64)
        .unwrap_or(0);
    let total_from_prop = dec_f64(props, &dec_field(props, &top, "totalChapterCount"))
        .map(|v| v as i64)
        .unwrap_or(0);

    let mut chapters = Chapters::new(64);
    let raw_chapters = dec_field(props, &top, "initialChap");
    for i in 0..dec_list_len(props, &raw_chapters) {
        let Some(obj) = dec_list_elem(props, &raw_chapters, i) else {
            continue;
        };
        let num_dec = dec_field(props, &obj, "number");
        let num = match dec_f64(props, &num_dec) {
            Some(v) if v > 0.0 => v,
            _ => continue,
        };
        let cslug_raw = dec_str(props, &dec_field(props, &obj, "slug"));
        let cslug = if cslug_raw.is_empty() {
            arena_concat(&["chapter-", &f64_token(num as i64 as f64)])
        } else {
            cslug_raw
        };
        let mp = dec_field(props, &obj, "mangaPost");
        let chapter_cover = if matches!(mp, Dec::Obj(_)) {
            dec_str(props, &dec_field(props, &mp, "featuredImage"))
        } else {
            ""
        };
        let cdate = dec_str(props, &dec_field(props, &obj, "createdAt"));
        let date_tok = match parse_date_ms(cdate) {
            Some(ms) => {
                let mut tw = Writer::new(24);
                tw.num_i64(ms);
                str_of(unsafe { core::slice::from_raw_parts(tw.ptr, tw.len) })
            }
            None => "",
        };
        let title_c = clean_text(dec_str(props, &dec_field(props, &obj, "title")));
        // Island chapter objects carry the backend lock flag verbatim
        // (`isLocked:!1` free rows across the captured fixture; the
        // api/query payload exposes the same per-chapter fields —
        // browser-analysis azora.md). Only this evidenced field maps.
        let paid = dec_bool(&dec_field(props, &obj, "isLocked"));
        chapters.push(ChapterRow {
            num_tok: num_token_of(props, &num_dec, num),
            id: float_id(slug, num, ""),
            title: title_c,
            url: arena_concat(&[base, "/series/", slug, "/", cslug]),
            cover: chapter_cover,
            date_tok,
            date_text: take_chars(cdate, 10),
            paid,
        });
    }
    chapters.sort_desc();

    // Related <- SeriesRecommendationsIsland.posts in the same raw HTML.
    let mut related_w: Option<Writer> = None;
    if let Some(rprops) = extract_island_props(raw, "SeriesRecommendationsIsland", true) {
        let rtop = decode(rprops, range_of(rprops));
        let posts = dec_field(rprops, &rtop, "posts");
        let mut rw = Writer::new(8 * 1024);
        rw.push(b'[');
        let mut rfirst = true;
        let mut seen = StrList::new(16);
        for i in 0..dec_list_len(rprops, &posts) {
            let Some(obj) = dec_list_elem(rprops, &posts, i) else {
                continue;
            };
            let rslug = dec_str(rprops, &dec_field(rprops, &obj, "slug"));
            if rslug.is_empty() {
                continue;
            }
            let rid = arena_concat(&["azora_", rslug]);
            if crate::helpers::list_contains(&seen, rid) {
                continue;
            }
            seen.push(arena_copy(rid.as_bytes()));
            let mut rgenres = StrList::new(8);
            let glist = dec_field(rprops, &obj, "genres");
            for gi in 0..dec_list_len(rprops, &glist) {
                if let Some(g) = dec_list_elem(rprops, &glist, gi) {
                    if matches!(g, Dec::Obj(_)) {
                        let name = clean_text(dec_str(rprops, &dec_field(rprops, &g, "name")));
                        if !name.is_empty() {
                            rgenres.push(arena_copy(name.as_bytes()));
                        }
                    }
                }
            }
            let rt = clean_text(dec_str(rprops, &dec_field(rprops, &obj, "postTitle")));
            let mut first_dummy = false;
            let _ = &mut first_dummy;
            if !rfirst {
                rw.push(b',');
            }
            rfirst = false;
            rw.s("{\"id\":");
            rw.quoted(rid);
            rw.s(",\"slug\":");
            rw.quoted(rslug);
            rw.s(",\"title\":");
            rw.quoted(if rt.is_empty() { rslug } else { rt });
            rw.s(",\"coverUrl\":");
            rw.quoted(dec_str(rprops, &dec_field(rprops, &obj, "featuredImage")));
            rw.s(",\"genres\":[");
            for gi in 0..rgenres.len() {
                if gi > 0 {
                    rw.push(b',');
                }
                rw.quoted(rgenres.get_str(gi));
            }
            rw.s("],\"status\":");
            rw.quoted(dec_str(rprops, &dec_field(rprops, &obj, "seriesStatus")));
            rw.s(",\"type\":");
            rw.quoted(dec_str(rprops, &dec_field(rprops, &obj, "seriesType")));
            rw.s(",\"url\":");
            rw.quoted(arena_concat(&[base, "/series/", rslug]));
            rw.push(b'}');
        }
        rw.push(b']');
        related_w = Some(rw);
    }

    let total = if total_from_prop > 0 {
        total_from_prop
    } else {
        chapter_count
    };
    let related_slice: Option<&'static [u8]> = related_w
        .as_ref()
        .map(|rw| unsafe { core::slice::from_raw_parts(rw.ptr, rw.len) });
    write_detail(
        slug,
        title,
        cover,
        Some(&alt_titles),
        artist,
        description,
        &genres,
        status,
        type_,
        rating_tok,
        total,
        views,
        &chapters,
        related_slice,
        url,
        base,
    )
}

// ─── Static HTML path (live site since 2026-11) ──────────────────────────────

fn dl_row_pairs(doc: i32) -> Option<(StrList, StrList)> {
    // Per-pair wrapper rows (`<div><dt/><dd/></div>`, the live structure):
    // first dt/dd text of each row fragment, in document order. The
    // builtin's parent() is this wrapper, so row-scoped pairing is what
    // its sibling/fallback logic actually sees.
    let rows = select_html(doc, "div:has(> dt)");
    if rows.len() == 0 {
        return None;
    }
    let mut dts = StrList::new(rows.len());
    let mut dds = StrList::new(rows.len());
    for r in 0..rows.len() {
        let frag = rows.get_str(r);
        let dt_text = find_tag_start(frag, 0, "dt")
            .and_then(|st| open_tag_end(frag, st))
            .map(|en| elem_text(frag, en + 1, "dt"))
            .unwrap_or("");
        let dd_text = find_tag_start(frag, 0, "dd")
            .and_then(|st| open_tag_end(frag, st))
            .map(|en| elem_text(frag, en + 1, "dd"))
            .unwrap_or("");
        dts.push(arena_copy(dt_text.as_bytes()));
        dds.push(arena_copy(dd_text.as_bytes()));
    }
    Some((dts, dds))
}

fn dl_val(dts: &StrList, dds: &StrList, labels: &[&str], row_mode: bool) -> &'static str {
    // Port of the builtin's dlVal (AzoraScraper.kt:449-460): for each label,
    // first match wins over dt list, else dd list; the value is the match's
    // nextElementSibling text, falling back to parent().selectFirst("dd").
    // In the live wrapper-row DOM (row_mode) a dd is its wrapper's last
    // child, so the sibling is null and the fallback yields the dd itself;
    // in a flat <dl> the dd's sibling is the next dt (zip model).
    for label in labels {
        let mut hit = false;
        let mut val: &'static str = "";
        for i in 0..dts.len() {
            if contains_ci(dts.get_str(i), label) {
                hit = true;
                val = if i < dds.len() { dds.get_str(i) } else { "" };
                break;
            }
        }
        if !hit {
            for i in 0..dds.len() {
                if contains_ci(dds.get_str(i), label) {
                    hit = true;
                    val = if row_mode {
                        // No sibling inside the wrapper: parent's first dd
                        // is this row's dd.
                        dds.get_str(i)
                    } else if i + 1 < dts.len() {
                        dts.get_str(i + 1)
                    } else {
                        ""
                    };
                    break;
                }
            }
        }
        let v = clean_text(val);
        if !v.is_empty() {
            return v;
        }
        if hit && dds.len() > 0 {
            // Parent's first dd: the row's own dd in row mode, the first
            // dd overall in the flat zip model.
            let f = clean_text(if row_mode { val } else { dds.get_str(0) });
            if !f.is_empty() {
                return f;
            }
        }
    }
    ""
}

fn first_text(list: &StrList) -> &'static str {
    if list.len() > 0 {
        list.get_str(0)
    } else {
        ""
    }
}

fn first_attr(list: &StrList) -> &'static str {
    first_text(list)
}

fn detail_from_static(doc: i32, raw: &'static [u8], slug: &str, url: &str, base: &str) -> i64 {
    let html = str_of(raw);

    let title_sel = select_text(doc, "h1[itemprop=name], h1");
    let mut title = clean_text(first_text(&title_sel));
    if title.is_empty() {
        let og = select_attr(doc, "meta[property=og:title]", "content");
        title = clean_text(first_attr(&og));
    }
    if title.is_empty() {
        title = slug;
    }

    // Portrait cover first; the og:image banner is 1200x630.
    let cover_sel = "img[itemprop=image], img[alt^='Cover of ']";
    let c_srcs = select_attr(doc, cover_sel, "src");
    let c_datas = select_attr(doc, cover_sel, "data-src");
    let c_lazys = select_attr(doc, cover_sel, "data-lazy-src");
    let mut cover: &'static str = "";
    for i in 0..c_srcs.len() {
        let mut cand = trim(c_datas.get_str(i));
        if cand.is_empty() || crate::helpers::starts_with_data_ci(cand) {
            cand = trim(c_lazys.get_str(i));
        }
        if !cand.is_empty() && !crate::helpers::starts_with_data_ci(cand) {
            cover = cand;
            break;
        }
        let s = trim(c_srcs.get_str(i));
        if !s.is_empty() && !crate::helpers::starts_with_data_ci(s) {
            cover = s;
            break;
        }
    }
    if cover.is_empty() {
        let fb_srcs = select_attr(doc, "img[src*='storage.azorafly.com']", "src");
        cover = trim(first_attr(&fb_srcs));
    }

    // Description: full div wins; og:description / meta description are
    // attr-presence fallbacks (blank still stops the chain, as builtin).
    let mut description: &'static str = "";
    let d1 = select_text(doc, "div[itemprop=description]");
    if d1.len() > 0 {
        let c = clean_text(d1.get_str(0));
        if !c.is_empty() {
            description = c;
        }
    }
    if description.is_empty() {
        let og = select_attr(doc, "meta[property=og:description]", "content");
        if og.len() > 0 {
            description = clean_text(og.get_str(0));
        } else {
            let md = select_attr(doc, "meta[name=description]", "content");
            if md.len() > 0 {
                description = clean_text(md.get_str(0));
            }
        }
    }

    let (dts, dds, dl_row_mode) = match dl_row_pairs(doc) {
        Some((row_dts, row_dds)) => (row_dts, row_dds, true),
        None => (select_text(doc, "dt"), select_text(doc, "dd"), false),
    };
    let status_text = dl_val(
        &dts,
        &dds,
        &["ONGOING", "الحالة", "مستمر", "COMPLETED", "مكتمل"],
        dl_row_mode,
    );
    let type_text = dl_val(
        &dts,
        &dds,
        &["مانهوا", "مانجا", "مانهوا كورية", "manhwa", "manhua"],
        dl_row_mode,
    );

    let rating_tok = {
        let r1 = select_attr(
            doc,
            "meta[itemprop=ratingvalue], [itemprop=ratingValue]",
            "content",
        );
        let v1 = parse_f64_full(first_attr(&r1));
        match v1 {
            Some(v) => Some(f64_token(v)),
            None => {
                let r2 = select_attr(doc, "meta[property=og:ratingValue]", "content");
                parse_f64_full(first_attr(&r2)).map(f64_token)
            }
        }
    };

    let genre_texts = select_text(doc, "a[itemprop=genre]");
    let mut genres = StrList::new(12);
    for i in 0..genre_texts.len() {
        if genres.len() >= 12 {
            break;
        }
        let t = clean_text(genre_texts.get_str(i));
        let chars = t.chars().count();
        if !t.is_empty() && (2..=30).contains(&chars) {
            push_distinct(&mut genres, t);
        }
    }

    // DOM chapters (newest window) vs RSC flight list (full).
    let prefix = arena_concat(&["/series/", slug, "/chapter-"]);
    let dom_sel = arena_concat(&["a[href*='", &prefix, "']"]);
    let hrefs = select_attr(doc, &dom_sel, "href");
    let texts = select_text(doc, &dom_sel);
    let mut dom = Chapters::new(hrefs.len().max(1));
    for i in 0..hrefs.len() {
        let href_full = hrefs.get_str(i);
        let href = href_full.trim_end_matches('/');
        let Some(marker) = href.find(&prefix) else {
            continue;
        };
        let tail_full = &href[marker + prefix.len()..];
        let tail = tail_full.split('?').next().unwrap_or("");
        let tail = tail.split('/').next().unwrap_or("");
        let text = texts.get_str(i);
        let num = parse_f64_full(tail).or_else(|| first_num(text).map(|n| n.2));
        let Some(num) = num else { continue };
        if num <= 0.0 {
            continue;
        }
        if dom.urls_contains(href) {
            continue;
        }
        let title_c = clean_text(text);
        dom.push(ChapterRow {
            num_tok: f64_token(num),
            id: float_id(slug, num, tail),
            title: title_c,
            url: href,
            cover: "",
            date_tok: "",
            date_text: "",
            paid: false,
        });
    }
    dom.sort_desc();

    let rsc = rsc_chapters(html, slug, base);
    let total_rsc = rsc_total_count(html);
    let mut chapters = if rsc.len() > dom.len() { rsc } else { dom };
    chapters.sort_desc();
    let total = match total_rsc {
        Some(t) => t,
        None => chapters.len() as i64,
    };

    write_detail(
        slug,
        title,
        cover,
        None,
        None,
        description,
        &genres,
        status_text,
        type_text,
        rating_tok,
        total,
        None,
        &chapters,
        None,
        url,
        base,
    )
}

fn rsc_chapters(html: &str, slug: &str, base: &str) -> Chapters {
    // RSC flight objects: {id:143141,slug:"chapter-186",number:186,...}
    let mut out = Chapters::new(64);
    let bytes = html.as_bytes();
    let mut pos = 0usize;
    while let Some(start) = byte_find(bytes, b"{id:", pos) {
        let mut i = start + 4;
        let dstart = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == dstart {
            pos = start + 4;
            continue;
        }
        if byte_find(bytes, b",slug:\"", i) != Some(i) {
            pos = i;
            continue;
        }
        let sstart = i + 7; // skip ,slug:" (7 bytes)
        let Some(send_rel) = bytes[sstart..].iter().position(|&b| b == b'"') else {
            break;
        };
        let send = sstart + send_rel;
        let ch_slug = &html[sstart..send];
        let valid_slug = ch_slug
            .strip_prefix("chapter-")
            .map(|rest| {
                !rest.is_empty()
                    && rest
                        .bytes()
                        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
            })
            .unwrap_or(false);
        let after = send + 1;
        if !valid_slug || byte_find(bytes, b",number:", after) != Some(after) {
            pos = after;
            continue;
        }
        let nstart = after + 8;
        let mut j = nstart;
        while j < bytes.len() && (bytes[j].is_ascii_digit() || bytes[j] == b'.') {
            j += 1;
        }
        let tok = &html[nstart..j];
        let Some(num) = parse_f64_full(tok) else {
            pos = j;
            continue;
        };
        pos = j;
        if num <= 0.0 {
            continue;
        }
        let url = arena_concat(&[base, "/series/", slug, "/", ch_slug]);
        if out.urls_contains(url) {
            continue;
        }
        out.push(ChapterRow {
            num_tok: tok,
            id: float_id(slug, num, tok),
            title: "",
            url,
            cover: "",
            date_tok: "",
            date_text: "",
            paid: false,
        });
    }
    out.sort_desc();
    out
}

fn rsc_total_count(html: &str) -> Option<i64> {
    let bytes = html.as_bytes();
    let start = byte_find(bytes, b"totalChapterCount", 0)?;
    let mut i = start + "totalChapterCount".len();
    while i < bytes.len() && !bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i >= bytes.len() {
        return None;
    }
    let sstart = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    parse_i64_full(&html[sstart..i])
}
