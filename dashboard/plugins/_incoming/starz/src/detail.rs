// Detail entry (StarzScraper.getMangaDetail): progressive path probe,
// meta-row fields (status/alternative titles/author/artist/genres with
// the builtin's fallback chain), then the THREE-source chapter merge
// (inline list + <select> options + AJAX primary/admin-ajax fallback),
// distinctBy url, stable descending sort, related extraction, views.

use crate::chapters::{chapter_date, parse_admin_json, parts_value, Chapters, Related};
use crate::ctx::Ctx;
use crate::helpers::{
    absolute_url_base, clean_text, contains_ci_ascii, contains_sub, encode_for_header, fix_cover,
    extract_views, first_img_raw, first_num, float_id_str, last_segment_number, list_contains,
    parse_chapter_title, preferred_raw, split_alt_titles, to_static, USER_AGENT,
};
use crate::host::{
    fetch_get, parse_doc, select_attr, select_html, select_text, try_fetch_get_h, try_fetch_post,
};
use crate::json::{StrList, Writer};
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

fn headers_json(pairs: &[(&str, &str)]) -> &'static str {
    let mut w = Writer::new(512);
    w.s("{");
    for (i, (k, v)) in pairs.iter().enumerate() {
        if i > 0 {
            w.s(",");
        }
        w.quoted(k);
        w.s(":");
        w.quoted(v);
    }
    w.s("}");
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

fn ajax_headers(url: &str) -> &'static str {
    headers_json(&[
        ("User-Agent", USER_AGENT),
        ("Accept", "*/*"),
        ("Accept-Language", "ar,en;q=0.9"),
        ("Referer", encode_for_header(url)),
        ("X-Requested-With", "XMLHttpRequest"),
        ("Content-Type", "application/x-www-form-urlencoded"),
    ])
}

/// Chapter number from link text first, else href tail (builtin order
/// for list/ajax chapters): (neg, int, frac).
fn chapter_num(text: &str, href: &str) -> Option<(bool, &'static str, Option<&'static str>)> {
    if let Some((ip, fp, _)) = first_num(text) {
        return Some((false, ip, fp));
    }
    match last_segment_number(href) {
        Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
        None => None,
    }
}

// ─── Entry ───────────────────────────────────────────────────────────────────

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();

    // Progressive path probe: /manga/ -> /comics/ -> /manhwa/ -> bare.
    let candidates: [&'static str; 4] = [
        arena_concat(&[base, "/manga/", slug, "/"]),
        arena_concat(&[base, "/comics/", slug, "/"]),
        arena_concat(&[base, "/manhwa/", slug, "/"]),
        arena_concat(&[base, "/", slug, "/"]),
    ];
    let mut resolved: Option<(i32, &'static str)> = None;
    for cand in candidates {
        let body = match try_fetch_get_h(cand, "{}") {
            Some(b) => b,
            None => continue,
        };
        if body
            .iter()
            .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
        {
            continue;
        }
        let d = parse_doc(body, Some(cand));
        let looks = !select_text(
            d,
            ".summary_image, .listing-chapters_wrap, h1.entry-title, .post-title h1",
        )
        .is_empty();
        let is404 = !select_text(d, "body.error-404, .page-404, .error-page").is_empty();
        if !is404 && looks {
            resolved = Some((d, cand));
            break;
        }
    }
    let (doc, url): (i32, &'static str) = match resolved {
        Some(v) => v,
        None => {
            let u = candidates[0];
            let d = parse_doc(fetch_get(u), Some(u));
            (d, u)
        }
    };

    // Cover: first .summary_image/.profile-manga img, preferred slots.
    // Cover: first .summary_image/.profile-manga img, preferred slots
    // over RAW attrs (host lists percent-encode non-ASCII paths).
    let cover_htmls = select_html(doc, ".summary_image img, .profile-manga img");
    let cover: &'static str = if cover_htmls.is_empty() {
        ""
    } else {
        match first_img_raw(cover_htmls.get_str(0), None) {
            Some((ds, lz, sr)) => fix_cover(base, absolute_url_base(base, preferred_raw(ds, lz, sr))),
            None => "",
        }
    };

    let h1s = select_text(doc, ".post-title h1");
    let title: &'static str = if !h1s.is_empty() {
        clean_text(h1s.get_str(0))
    } else {
        let alt = select_text(doc, "h1.entry-title, .manga-title");
        if !alt.is_empty() {
            clean_text(alt.get_str(0))
        } else {
            slug
        }
    };

    let desc_ps = select_text(doc, ".description-summary p, .summary__content p");
    let description: &'static str = if !desc_ps.is_empty() {
        clean_text(desc_ps.get_str(0))
    } else {
        let desc = select_text(doc, ".description-summary, .summary__content");
        if !desc.is_empty() {
            clean_text(desc.get_str(0))
        } else {
            ""
        }
    };

    // Meta rows (.post-content_item), fragment-scoped per row.
    let row_htmls = select_html(doc, ".post-content_item");
    let row_n = core::cmp::min(row_htmls.len(), 60);
    let mut headings = StrList::new(row_n);
    let mut has_heading = StrList::new(row_n);
    let mut contents = StrList::new(row_n);
    let mut has_content = StrList::new(row_n);
    let mut genre_fallback = StrList::new(16);
    let mut genre_fallback_set = false;
    for i in 0..row_n {
        let frag = parse_doc(row_htmls.get_str(i).as_bytes(), Some(url));
        let hs = select_text(frag, ".summary-heading");
        let heading: &'static str = if hs.is_empty() { "" } else { hs.get_str(0) };
        let cs = select_text(frag, ".summary-content");
        let content: &'static str = if cs.is_empty() { "" } else { cs.get_str(0) };
        headings.push(arena_copy(heading.as_bytes()));
        has_heading.push(arena_copy(if hs.is_empty() { b"0" } else { b"1" }));
        contents.push(arena_copy(content.as_bytes()));
        has_content.push(arena_copy(if cs.is_empty() { b"0" } else { b"1" }));
        if !genre_fallback_set
            && (heading.contains("التصنيف")
                || heading.contains("Genre")
                || heading.contains("الفئات"))
        {
            let links = select_text(frag, ".summary-content a");
            for j in 0..links.len() {
                genre_fallback.push(arena_copy(links.get_str(j).as_bytes()));
            }
            genre_fallback_set = true;
        }
    }
    let meta_value = |label: &str| -> Option<&'static str> {
        for i in 0..headings.len() {
            if has_heading.get_str(i) == "1" && headings.get_str(i).contains(label) {
                if has_content.get_str(i) == "1" {
                    let c = clean_text(contents.get_str(i));
                    if !c.is_empty() {
                        return Some(c);
                    }
                }
                return None;
            }
        }
        None
    };
    // Status: first row heading containing الحالة/Status (builtin search).
    let mut status_raw: &'static str = "";
    for i in 0..headings.len() {
        if has_heading.get_str(i) == "1"
            && (headings.get_str(i).contains("الحالة") || headings.get_str(i).contains("Status"))
        {
            if has_content.get_str(i) == "1" {
                status_raw = clean_text(contents.get_str(i));
            }
            break;
        }
    }
    let alternative = match meta_value("Alternative") {
        Some(v) => split_alt_titles(v),
        None => StrList::new(1),
    };
    let author = meta_value("الكاتب").or_else(|| meta_value("Author"));
    let artist = meta_value("الرسام").or_else(|| meta_value("Artist"));

    // Genres: primary anchors, else the التصنيف/Genre/الفئات meta row.
    let prim_genres = select_text(doc, ".genres-content a, .c-cat-list a");
    let mut genres = StrList::new(32);
    if !prim_genres.is_empty() {
        for i in 0..prim_genres.len() {
            let g = clean_text(prim_genres.get_str(i));
            if !g.is_empty() {
                genres.push(arena_copy(g.as_bytes()));
            }
        }
    } else if genre_fallback_set {
        for i in 0..genre_fallback.len() {
            let g = clean_text(genre_fallback.get_str(i));
            if !g.is_empty() {
                genres.push(arena_copy(g.as_bytes()));
            }
        }
    }

    let body_texts = select_text(doc, "body");
    let body_text: &'static str = if body_texts.is_empty() {
        ""
    } else {
        body_texts.get_str(0)
    };
    let type_: &'static str =
        if body_text.contains("مانهوا") || contains_ci_ascii(body_text, "manhwa") {
            "manhwa"
        } else if contains_ci_ascii(body_text, "manhua") {
            "manhua"
        } else if contains_ci_ascii(body_text, "manga") || body_text.contains("مانجا") {
            "manga"
        } else {
            ""
        };

    // ── Chapters source 1: inline .listing-chapters_wrap li ──────────────
    // Anchor-stream with li-boundary reconstruction: the builtin reads
    // each li's FIRST anchor; a li may carry extra anchors (the live
    // first li has a duplicate-href second anchor) which would shift a
    // naive 1-anchor-per-li cursor (losing the last chapter and every
    // later date). Skip consecutive anchors repeating the chapter-start
    // href; consume exactly one date slot per chapter-start anchor
    // (that li's date element, whether or not its number parses).
    let mut chapters = Chapters::new(512);
    let li_hrefs = select_attr(doc, ".listing-chapters_wrap li a[href]", "href");
    let li_texts = select_text(doc, ".listing-chapters_wrap li a[href]");
    let date_sel = ".listing-chapters_wrap li .chapter-release-date i, .listing-chapters_wrap li .chapter-release-date span";
    let li_date_texts = select_text(doc, date_sel);
    let li_datetimes = select_attr(doc, date_sel, "datetime");
    let mut idx = 0usize;
    let mut date_cursor = 0usize;
    while idx < li_hrefs.len() {
        let href = li_hrefs.get_str(idx);
        let ch_text = clean_text(li_texts.get_str(idx));
        idx += 1;
        while idx < li_hrefs.len() && li_hrefs.get_str(idx) == href {
            idx += 1;
        }
        let (has_date, date_text, date_tok) = if date_cursor < li_date_texts.len() {
            let raw = li_date_texts.get_str(date_cursor);
            let dt = li_datetimes.get_str(date_cursor);
            date_cursor += 1;
            chapter_date(Some((raw, dt)))
        } else {
            (false, "", "")
        };
        let (neg, ip, fp) = match chapter_num(ch_text, href) {
            Some(v) => v,
            None => continue,
        };
        let title = parse_chapter_title(ch_text);
        chapters.push(neg, ip, fp, title, href, date_tok, date_text, has_date);
    }

    // ── Chapters source 2: <select> options ──────────────────────────────
    let opt_sel = "select.single-chapter-select option[data-redirect], select.single-chapter-select option[value]";
    let opt_redirects = select_attr(doc, opt_sel, "data-redirect");
    let opt_values = select_attr(doc, opt_sel, "value");
    let opt_texts = select_text(doc, opt_sel);
    for i in 0..opt_texts.len() {
        let redir = opt_redirects.get_str(i);
        let href_raw: &'static str = if !redir.trim().is_empty() {
            redir
        } else {
            opt_values.get_str(i)
        };
        let href_trim = href_raw.trim();
        if href_trim.is_empty() || href_trim == "#" {
            continue;
        }
        let href: &'static str = if href_trim.starts_with("http") {
            to_static(href_trim)
        } else {
            absolute_url_base(base, href_raw)
        };
        let text = clean_text(opt_texts.get_str(i));
        let (neg, ip, fp) = match chapter_num(text, href) {
            Some(v) => v,
            None => continue,
        };
        let title = parse_chapter_title(text);
        chapters.push(neg, ip, fp, title, href, "", "", false);
    }

    // ── Chapters source 3a: AJAX primary (empty-form POST) ───────────────
    let mut primary_produced = 0usize;
    let ajax_url = arena_concat(&[url.trim_end_matches('/'), "/ajax/chapters/"]);
    if let Some(resp) = try_fetch_post(ajax_url, "", &ajax_headers(url)) {
        let body_str = str_of(resp);
        if contains_sub(body_str, "wp-manga-chapter") {
            let frag = parse_doc(resp, Some(base));
            let f_hrefs = select_attr(frag, "li.wp-manga-chapter a[href], li a[href]", "href");
            let f_texts = select_text(frag, "li.wp-manga-chapter a[href], li a[href]");
            // Anchor-stream (same duplicate-anchor skip as source 1).
            let mut cur = 0usize;
            while cur < f_hrefs.len() {
                let href = f_hrefs.get_str(cur);
                let ch_text = clean_text(f_texts.get_str(cur));
                cur += 1;
                while cur < f_hrefs.len() && f_hrefs.get_str(cur) == href {
                    cur += 1;
                }
                let (neg, ip, fp) = match chapter_num(ch_text, href) {
                    Some(v) => v,
                    None => continue,
                };
                primary_produced += 1;
                let title = parse_chapter_title(ch_text);
                chapters.push(neg, ip, fp, title, href, "", "", false);
            }
        }
    }

    // ── Chapters source 3b: admin-ajax fallback (only if primary empty) ──
    if primary_produced == 0 {
        let pid_inputs = select_attr(doc, "input.rating-post-id", "value");
        let mut post_id: &'static str = "";
        if !pid_inputs.is_empty() {
            post_id = pid_inputs.get_str(0);
        } else {
            let classes = select_attr(doc, "body", "class");
            if !classes.is_empty() {
                for tok in classes.get_str(0).split_whitespace() {
                    if let Some(rest) = tok.strip_prefix("postid-") {
                        post_id = to_static(rest);
                        break;
                    }
                }
            }
        }
        if !post_id.trim().is_empty() {
            let admin_url = arena_concat(&[base, "/wp-admin/admin-ajax.php"]);
            for action in ["wp-manga-get-chapters", "manga-get-chapters"] {
                let form_body = arena_concat(&["action=", action, "&manga=", post_id]);
                let resp = match try_fetch_post(admin_url, &form_body, &ajax_headers(url)) {
                    Some(r) => r,
                    None => continue,
                };
                let body_trim = str_of(resp).trim_start();
                if !body_trim.starts_with('{') {
                    continue;
                }
                let (success, data_html) = parse_admin_json(resp);
                if !success {
                    continue;
                }
                let frag = parse_doc(data_html.as_bytes(), Some(base));
                let a_hrefs = select_attr(frag, "li a[href]", "href");
                let a_texts = select_text(frag, "li a[href]");
                let a_date_sel = "li .chapter-release-date i, li .chapter-release-date span";
                let a_date_texts = select_text(frag, a_date_sel);
                let a_datetimes = select_attr(frag, a_date_sel, "datetime");
                // Anchor-stream (same duplicate-anchor skip as source 1).
                let mut cur = 0usize;
                let mut dcur = 0usize;
                let mut produced = 0usize;
                while cur < a_hrefs.len() {
                    let href = a_hrefs.get_str(cur);
                    let ch_text = clean_text(a_texts.get_str(cur));
                    cur += 1;
                    while cur < a_hrefs.len() && a_hrefs.get_str(cur) == href {
                        cur += 1;
                    }
                    let (has_date, date_text, date_tok) = if dcur < a_date_texts.len() {
                        let raw = a_date_texts.get_str(dcur);
                        let dt = a_datetimes.get_str(dcur);
                        dcur += 1;
                        chapter_date(Some((raw, dt)))
                    } else {
                        (false, "", "")
                    };
                    let (neg, ip, fp) = match chapter_num(ch_text, href) {
                        Some(v) => v,
                        None => continue,
                    };
                    produced += 1;
                    let title = parse_chapter_title(ch_text);
                    chapters.push(neg, ip, fp, title, href, date_tok, date_text, has_date);
                }
                if produced > 0 {
                    break;
                }
            }
        }
    }

    let views: &'static str = match extract_views(body_text) {
        Some(v) => v,
        None => "",
    };
    let total_chapters = chapters.len();

    // ── Related (anchor-driven; cover cursor over container imgs) ────────
    let rel_sel = ".related-posts .post-title a, .recommendation-summary .post-title a";
    let rel_hrefs = select_attr(doc, rel_sel, "href");
    let rel_texts = select_text(doc, rel_sel);
    let rel_imgs = select_attr(
        doc,
        ".related-posts .page-item-detail img, .related-posts .popular-item-wrap img, .recommendation-summary .page-item-detail img, .recommendation-summary .popular-item-wrap img",
        "src",
    );
    let mut related = Related::new(rel_hrefs.len());
    let mut img_cursor = 0usize;
    for i in 0..rel_hrefs.len() {
        let href = rel_hrefs.get_str(i);
        let trimmed = href.trim_end_matches('/');
        let after = match trimmed.rfind("/manga/") {
            Some(idx) => &trimmed[idx + "/manga/".len()..],
            None => trimmed,
        };
        let rslug: &'static str = to_static(after.trim_end_matches('/'));
        if rslug.is_empty() {
            continue;
        }
        if list_contains(&related.slugs, rslug) {
            continue;
        }
        let t = clean_text(rel_texts.get_str(i));
        let title: &'static str = if t.is_empty() { rslug } else { t };
        let cover: &'static str = if img_cursor < rel_imgs.len() {
            let c = rel_imgs.get_str(img_cursor);
            img_cursor += 1;
            c
        } else {
            ""
        };
        related.push(rslug, title, cover, href);
    }

    // ── Emit ───────────────────────────────────────────────────────────────
    // Stable descending order (selection: first maximum each round).
    let n = chapters.len();
    let pending = arena_alloc(n.max(1));
    for i in 0..n {
        unsafe {
            *pending.add(i) = 1;
        }
    }
    let mut order = StrList::new(n);
    loop {
        let mut best: Option<usize> = None;
        let mut best_val = 0.0f64;
        for i in 0..n {
            if unsafe { *pending.add(i) } == 0 {
                continue;
            }
            let v = parts_value(
                chapters.negs.get_str(i) == "1",
                chapters.ints.get_str(i),
                chapters.fracs.get_str(i),
            );
            match best {
                None => {
                    best = Some(i);
                    best_val = v;
                }
                Some(_) => {
                    if v > best_val {
                        best = Some(i);
                        best_val = v;
                    }
                }
            }
        }
        match best {
            Some(idx) => {
                unsafe {
                    *pending.add(idx) = 0;
                }
                let mut w = Writer::new(16);
                w.num_u64(idx as u64);
                order.push(arena_copy(unsafe {
                    core::slice::from_raw_parts(w.ptr, w.len)
                }));
            }
            None => break,
        }
    }

    let mut w = Writer::new(64 * 1024);
    let detail_id = arena_concat(&["starz_", slug]);
    w.s("{\"id\":");
    w.quoted(detail_id);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.s(",\"alternativeTitles\":[");
    for i in 0..alternative.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(alternative.get_str(i));
    }
    w.push(b']');
    if let Some(a) = author {
        w.s(",\"authorName\":");
        w.quoted(a);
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
    w.push(b']');
    if !status_raw.is_empty() {
        w.s(",\"status\":");
        w.quoted(status_raw);
    }
    if !type_.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_);
    }
    if !views.is_empty() {
        w.s(",\"views\":");
        w.quoted(views);
    }
    w.s(",\"totalChapters\":");
    w.num_i64(total_chapters as i64);
    w.s(",\"chapters\":[");
    for oi in 0..order.len() {
        let idx = match crate::helpers::parse_i64_full(order.get_str(oi)) {
            Some(v) => v as usize,
            None => continue,
        };
        if oi > 0 {
            w.push(b',');
        }
        let frac = chapters.fracs.get_str(idx);
        let chap_id = arena_concat(&[
            slug,
            "_",
            float_id_str(
                chapters.ints.get_str(idx),
                if frac.is_empty() { None } else { Some(frac) },
            ),
        ]);
        w.s("{\"id\":");
        w.quoted(chap_id);
        w.s(",\"number\":");
        w.number_parts(
            chapters.negs.get_str(idx) == "1",
            chapters.ints.get_str(idx),
            if frac.is_empty() { None } else { Some(frac) },
        );
        if chapters.has_title.get_str(idx) == "1" {
            w.s(",\"title\":");
            w.quoted(chapters.titles.get_str(idx));
        }
        w.s(",\"url\":");
        w.quoted(chapters.urls.get_str(idx));
        let d = chapters.dates.get_str(idx);
        if !d.is_empty() {
            w.s(",\"date\":");
            w.s(d);
        }
        if chapters.has_date.get_str(idx) == "1" {
            w.s(",\"dateText\":");
            w.quoted(chapters.date_texts.get_str(idx));
        }
        w.push(b'}');
    }
    w.s("],\"relatedManga\":[");
    for i in 0..related.len() {
        if i > 0 {
            w.push(b',');
        }
        let rid = arena_concat(&["starz_", related.slugs.get_str(i)]);
        w.s("{\"id\":");
        w.quoted(rid);
        w.s(",\"slug\":");
        w.quoted(related.slugs.get_str(i));
        w.s(",\"title\":");
        w.quoted(related.titles.get_str(i));
        w.s(",\"coverUrl\":");
        w.quoted(related.covers.get_str(i));
        w.s(",\"url\":");
        w.quoted(related.urls.get_str(i));
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(url);
    w.s("}");
    w.packed()
}
