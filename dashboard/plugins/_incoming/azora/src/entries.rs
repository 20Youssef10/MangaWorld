// List-like entries: home (API-first, island fallback), pages, search
// (API), browse, genres.
// Ported entry-for-entry from AzoraScraper.kt; see README for the scoped
// -selector approximations (the host select surface has no per-element
// scoping, so card-adjacent fields use aligned parallel lists/fragments).

use crate::ctx::Ctx;
use crate::frag::{attr_value, decode_entities, elem_text, find_tag_start, open_tag_end};
use crate::helpers::{
    absolutize, byte_find, clean_text, encode_for_header, encode_for_url, form_encode, from_status,
    from_type, list_contains, lower_owned, parse_i64_full, push_distinct, slug_from_href,
    starts_with_data_ci, take_chars, trim,
};
use crate::host::{
    fetch_get, fetch_get_headers, fetch_opt, fetch_opt_headers, parse_doc, select_attr,
    select_html, select_text,
};
use crate::items::{f64_token, rating_tok, write_item, ItemFields};
use crate::json::{StrList, Writer};
use crate::wire::{
    arr_count, arr_elem, dec_f64, dec_field, dec_list_elem, dec_list_len, dec_str, decode,
    extract_island_props, obj_get, plain_f64, plain_str, range_of, Dec, Range,
};
use crate::{arena_concat, arena_copy, str_of, trap};

// ─── Home (islands only, exactly like the builtin) ───────────────────────────

/// buildMangaItem from a decoded island post map.
fn write_island_item(
    w: &mut Writer,
    first: &mut bool,
    doc: &'static [u8],
    post: &Dec,
    slug: &str,
    base: &str,
) {
    let mut genres = StrList::new(16);
    let gl = dec_field(doc, post, "genres");
    for i in 0..dec_list_len(doc, &gl) {
        if let Some(g) = dec_list_elem(doc, &gl, i) {
            match &g {
                Dec::Obj(_) => {
                    let name = clean_text(dec_str(doc, &dec_field(doc, &g, "name")));
                    if !name.is_empty() {
                        genres.push(arena_copy(name.as_bytes()));
                    }
                }
                Dec::Str(_) => {
                    let raw = dec_str(doc, &g);
                    if !raw.is_empty() {
                        genres.push(arena_copy(raw.as_bytes()));
                    }
                }
                _ => {}
            }
        }
    }
    let title_raw = clean_text(dec_str(doc, &dec_field(doc, post, "postTitle")));
    let title = if title_raw.is_empty() {
        slug
    } else {
        title_raw
    };
    let rating_dec = dec_field(doc, post, "averageRating");
    let id = arena_concat(&["azora_", slug]);
    let url = arena_concat(&[base, "/series/", slug]);
    write_item(
        w,
        first,
        &ItemFields {
            id,
            slug,
            title,
            cover: dec_str(doc, &dec_field(doc, post, "featuredImage")),
            genres: Some(&genres),
            status: Some(dec_str(doc, &dec_field(doc, post, "seriesStatus"))),
            type_: Some(dec_str(doc, &dec_field(doc, post, "seriesType"))),
            rating_tok: rating_tok(doc, &rating_dec),
            latest: None,
            url,
        },
        base,
    );
}

// ─── REST API posts (search + API home, live-probed 2026-12-19) ─────────────
//
// The live site is no longer Astro (zero <astro-island> elements since the
// vcomics/Next migration), so the island home below returns empty live.
// The same-origin catalogue API the site itself uses is the live source:
//   GET api.azorafly.com/api/query?orderBy=totalViews&orderDirection=desc
//       &perPage=30&page=1   (bundle-proven `aX` query builder; trending)
//   GET api.azorafly.com/api/query?orderBy=latest&orderDirection=desc
//       &perPage=30&page=1   (observed newest-chapter-first ordering)
// Response shape (both): {"posts":[{slug, postTitle, featuredImage,
// seriesType, seriesStatus, genres:[{name}], chapters:[{number, title,
// slug, createdAt}], averageRating}], "totalCount":N} — identical to the
// search response entry_search already parses.

fn api_headers(base: &str) -> &'static str {
    arena_concat(&[
        "{\"Accept\":\"application/json\",\"Referer\":\"",
        base,
        "/\"}",
    ])
}

/// Fetch a /api/query document; None on fetch failure or a non-object body
/// (the fake/empty case), so list entries degrade to the next source.
fn api_posts_fetch(url: &str, base: &str) -> Option<&'static [u8]> {
    let body = fetch_opt_headers(url, api_headers(base))?;
    let text = str_of(body);
    if text.trim().is_empty() || !text.trim_start().starts_with('{') {
        return None;
    }
    Some(body)
}

/// One /api/query post as a MangaItem (the entry_search mapping). Returns
/// false when the post carries no slug (skipped, as entry_search did).
fn write_api_post_item(
    w: &mut Writer,
    first: &mut bool,
    body: &'static [u8],
    pr: Range,
    base: &str,
    with_genres: bool,
) -> bool {
    let slug = obj_get(body, pr, "slug")
        .map(|r| plain_str(body, r))
        .unwrap_or("");
    if slug.is_empty() {
        return false;
    }
    let title = obj_get(body, pr, "postTitle")
        .map(|r| plain_str(body, r))
        .unwrap_or(slug);
    let cover = obj_get(body, pr, "featuredImage")
        .map(|r| plain_str(body, r))
        .unwrap_or("");
    let status = obj_get(body, pr, "seriesStatus").map(|r| plain_str(body, r));
    let type_ = obj_get(body, pr, "seriesType").map(|r| plain_str(body, r));
    let rating_tok = obj_get(body, pr, "averageRating")
        .and_then(|r| plain_f64(body, r))
        .filter(|v| *v > 0.0)
        .map(f64_token);
    let mut genres_owned = StrList::new(16);
    let genres_ref = if with_genres {
        if let Some(gr) = obj_get(body, pr, "genres") {
            for i in 0..arr_count(body, gr) {
                let Some(ge) = arr_elem(body, gr, i) else {
                    continue;
                };
                let name = clean_text(
                    obj_get(body, ge, "name")
                        .map(|r| plain_str(body, r))
                        .unwrap_or(""),
                );
                if !name.is_empty() {
                    genres_owned.push(arena_copy(name.as_bytes()));
                }
            }
        }
        Some(&genres_owned)
    } else {
        None
    };
    let id = arena_concat(&["azora_", slug]);
    let item_url = arena_concat(&[base, "/series/", slug]);
    write_item(
        w,
        first,
        &ItemFields {
            id,
            slug,
            title,
            cover,
            genres: genres_ref,
            status,
            type_,
            rating_tok,
            latest: None,
            url: item_url,
        },
        base,
    );
    true
}

/// The /api/query `posts` array as a MangaItem JSON array (created empty +
/// count 0 when no usable post is present).
fn api_items_array(body: &'static [u8], base: &str, with_genres: bool) -> (Writer, usize) {
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    let mut count = 0usize;
    if let Some(posts) = obj_get(body, range_of(body), "posts") {
        for i in 0..arr_count(body, posts) {
            let Some(pr) = arr_elem(body, posts, i) else {
                continue;
            };
            if write_api_post_item(&mut w, &mut first, body, pr, base, with_genres) {
                count += 1;
            }
        }
    }
    w.push(b']');
    (w, count)
}

/// Latest-chapter rows from a /api/query document: each post's first
/// (newest) chapter, in the ChapterUpdatesSectionIsland item shape.
fn api_latest_array(body: &'static [u8], base: &str) -> (Writer, usize) {
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    let mut count = 0usize;
    if let Some(posts) = obj_get(body, range_of(body), "posts") {
        for i in 0..arr_count(body, posts) {
            let Some(pr) = arr_elem(body, posts, i) else {
                continue;
            };
            let slug = obj_get(body, pr, "slug")
                .map(|r| plain_str(body, r))
                .unwrap_or("");
            if slug.is_empty() {
                continue;
            }
            let Some(chapters) = obj_get(body, pr, "chapters") else {
                continue;
            };
            let Some(ch) = arr_elem(body, chapters, 0) else {
                continue;
            };
            let plain_get = |key: &str| -> &'static str {
                obj_get(body, ch, key)
                    .map(|r| plain_str(body, r))
                    .unwrap_or("")
            };
            let chapter_num = obj_get(body, ch, "number")
                .and_then(|r| plain_f64(body, r))
                .unwrap_or(0.0);
            let cslug_raw = plain_get("slug");
            let cslug = if cslug_raw.is_empty() {
                arena_concat(&["chapter-", &int_token(chapter_num as i64)])
            } else {
                cslug_raw
            };
            let created_at = plain_get("createdAt");
            let title = obj_get(body, pr, "postTitle")
                .map(|r| plain_str(body, r))
                .unwrap_or(slug);
            let cover = obj_get(body, pr, "featuredImage")
                .map(|r| plain_str(body, r))
                .unwrap_or("");
            if !first {
                w.push(b',');
            }
            first = false;
            count += 1;
            w.s("{\"mangaId\":");
            w.quoted(arena_concat(&["azora_", slug]));
            w.s(",\"mangaSlug\":");
            w.quoted(slug);
            w.s(",\"mangaTitle\":");
            w.quoted(title);
            w.s(",\"coverUrl\":");
            w.quoted(cover);
            w.s(",\"chapterNumber\":");
            w.num_f64(chapter_num);
            let ctitle = plain_get("title");
            if !ctitle.is_empty() {
                w.s(",\"chapterTitle\":");
                w.quoted(ctitle);
            }
            w.s(",\"chapterUrl\":");
            w.quoted(arena_concat(&[base, "/series/", slug, "/", cslug]));
            w.s(",\"timeAgo\":");
            w.quoted(take_chars(created_at, 10));
            if let Some(ms) = crate::dates::parse_date_ms(created_at) {
                w.s(",\"publishedAt\":");
                w.num_i64(ms);
            }
            w.push(b'}');
        }
    }
    w.push(b']');
    (w, count)
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();

    // API-first shelves: featured+trending <- totalViews ordering (the
    // bundle-proven popular query; there is no curated-slider API, so
    // featured mirrors trending exactly as the builtin's trending->featured
    // fallback did), latest <- newest-chapter ordering.
    let mut featured_w = Writer::new(2);
    featured_w.s("[]");
    let mut latest_w = Writer::new(2);
    latest_w.s("[]");
    let mut have_featured = false;
    let mut have_latest = false;
    let views_url = arena_concat(&[
        "https://api.azorafly.com/api/query?orderBy=totalViews&orderDirection=desc&perPage=30&page=1",
    ]);
    if let Some(body) = api_posts_fetch(views_url, base) {
        let (w, count) = api_items_array(body, base, true);
        if count > 0 {
            featured_w = w;
            have_featured = true;
        }
    }
    let latest_url = arena_concat(&[
        "https://api.azorafly.com/api/query?orderBy=latest&orderDirection=desc&perPage=30&page=1",
    ]);
    if let Some(body) = api_posts_fetch(latest_url, base) {
        let (w, count) = api_latest_array(body, base);
        if count > 0 {
            latest_w = w;
            have_latest = true;
        }
    }

    // Island fallback per empty shelf (the pre-migration Astro home): the
    // homepage HTML is fetched only when an API shelf came back empty.
    let mut raw: &'static [u8] = &[];
    if !have_featured || !have_latest {
        let headers =
            "{\"Accept\":\"text/html,application/xhtml+xml\",\"Accept-Language\":\"ar,en;q=0.9\"}";
        if let Some(b) = fetch_opt_headers(base, headers) {
            if !str_of(b).trim().is_empty() {
                raw = b;
            }
        }
    }

    // Latest chapters <- ChapterUpdatesSectionIsland.items
    let mut latest_first = true;
    if !have_latest {
        latest_w = Writer::new(16 * 1024);
        latest_w.push(b'[');
        if let Some(props) = extract_island_props(raw, "ChapterUpdatesSectionIsland", true) {
            let top = decode(props, range_of(props));
            let items = dec_field(props, &top, "items");
            for i in 0..dec_list_len(props, &items) {
                let Some(obj) = dec_list_elem(props, &items, i) else {
                    continue;
                };
                let series_slug = dec_str(props, &dec_field(props, &obj, "seriesSlug"));
                if series_slug.is_empty() {
                    continue;
                }
                let chapter_num =
                    dec_f64(props, &dec_field(props, &obj, "chapterNumber")).unwrap_or(0.0);
                let cslug_raw = dec_str(props, &dec_field(props, &obj, "chapterSlug"));
                let cslug = if cslug_raw.is_empty() {
                    arena_concat(&["chapter-", &int_token(chapter_num as i64)])
                } else {
                    cslug_raw
                };
                let created_at = dec_str(props, &dec_field(props, &obj, "createdAt"));
                let date_long = crate::dates::parse_date_ms(created_at);
                if !latest_first {
                    latest_w.push(b',');
                }
                latest_first = false;
                latest_w.s("{\"mangaId\":");
                latest_w.quoted(arena_concat(&["azora_", series_slug]));
                latest_w.s(",\"mangaSlug\":");
                latest_w.quoted(series_slug);
                latest_w.s(",\"mangaTitle\":");
                latest_w.quoted(dec_str(props, &dec_field(props, &obj, "seriesTitle")));
                latest_w.s(",\"coverUrl\":");
                latest_w.quoted(dec_str(props, &dec_field(props, &obj, "seriesImage")));
                latest_w.s(",\"chapterNumber\":");
                latest_w.num_f64(chapter_num);
                let ctitle = dec_str(props, &dec_field(props, &obj, "chapterTitle"));
                if !ctitle.is_empty() {
                    latest_w.s(",\"chapterTitle\":");
                    latest_w.quoted(ctitle);
                }
                latest_w.s(",\"chapterUrl\":");
                latest_w.quoted(arena_concat(&[base, "/series/", series_slug, "/", cslug]));
                latest_w.s(",\"timeAgo\":");
                latest_w.quoted(take_chars(created_at, 10));
                if let Some(ms) = date_long {
                    latest_w.s(",\"publishedAt\":");
                    latest_w.num_i64(ms);
                }
                // isNew is not emitted: the guest has no clock, so the 24h
                // freshness flag the builtin computes stays false here (the
                // validator default). Documented in README.
                latest_w.push(b'}');
            }
        }
        latest_w.push(b']');
    }

    // Featured <- HomepageMainSliderIsland.sliderPosts
    let mut featured_first = true;
    if !have_featured {
        featured_w = Writer::new(16 * 1024);
        featured_w.push(b'[');
    }
    if !have_featured {
        if let Some(props) = extract_island_props(raw, "HomepageMainSliderIsland", true) {
            let top = decode(props, range_of(props));
            let posts = dec_field(props, &top, "sliderPosts");
            for i in 0..dec_list_len(props, &posts) {
                let Some(obj) = dec_list_elem(props, &posts, i) else {
                    continue;
                };
                let slug = dec_str(props, &dec_field(props, &obj, "slug"));
                if slug.is_empty() {
                    continue;
                }
                write_island_item(
                    &mut featured_w,
                    &mut featured_first,
                    props,
                    &obj,
                    slug,
                    base,
                );
            }
        }
        if !have_featured {
            featured_w.push(b']');
        }
    }

    // Trending <- HomepageSharedSliderIsland.posts (fallback: featured)
    let mut trending_w = Writer::new(16 * 1024);
    trending_w.push(b'[');
    let mut trending_first = true;
    if let Some(props) = extract_island_props(raw, "HomepageSharedSliderIsland", true) {
        let top = decode(props, range_of(props));
        let posts = dec_field(props, &top, "posts");
        for i in 0..dec_list_len(props, &posts) {
            let Some(obj) = dec_list_elem(props, &posts, i) else {
                continue;
            };
            let slug = dec_str(props, &dec_field(props, &obj, "slug"));
            if slug.is_empty() {
                continue;
            }
            write_island_item(
                &mut trending_w,
                &mut trending_first,
                props,
                &obj,
                slug,
                base,
            );
        }
    }
    trending_w.push(b']');

    let mut w = Writer::new(32 * 1024);
    w.s("{\"featured\":");
    w.bytes(unsafe { core::slice::from_raw_parts(featured_w.ptr, featured_w.len) });
    w.s(",\"latest\":");
    w.bytes(unsafe { core::slice::from_raw_parts(latest_w.ptr, latest_w.len) });
    w.s(",\"trending\":");
    if trending_first {
        // builtin: trending.ifEmpty { featured }
        w.bytes(unsafe { core::slice::from_raw_parts(featured_w.ptr, featured_w.len) });
    } else {
        w.bytes(unsafe { core::slice::from_raw_parts(trending_w.ptr, trending_w.len) });
    }
    w.s("}");
    w.packed()
}

fn int_token(v: i64) -> &'static str {
    let mut w = Writer::new(24);
    w.num_i64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

// ─── Chapter pages ───────────────────────────────────────────────────────────

fn storage_year_match(src: &str) -> bool {
    // Regex .*storage\.azorafly\.com/\d{4}/.*
    let bytes = src.as_bytes();
    let mut from = 0usize;
    while let Some(rel) = byte_find(bytes, b"storage.azorafly.com/", from) {
        let i = rel + "storage.azorafly.com/".len();
        if i + 5 <= bytes.len()
            && bytes[i].is_ascii_digit()
            && bytes[i + 1].is_ascii_digit()
            && bytes[i + 2].is_ascii_digit()
            && bytes[i + 3].is_ascii_digit()
            && bytes[i + 4] == b'/'
        {
            return true;
        }
        from = rel + 1;
    }
    false
}

/// preferredImageUrl over aligned bridge lists (data-src/data-lazy-src are
/// absolutised by the host for URL attrs; data: passes through untouched).
fn preferred_from_lists(
    datas: &StrList,
    lazys: &StrList,
    srcs: &StrList,
    i: usize,
) -> &'static str {
    let mut raw = trim(datas.get_str(i));
    if raw.is_empty() {
        raw = trim(lazys.get_str(i));
    }
    if !raw.is_empty() && !starts_with_data_ci(raw) {
        return raw;
    }
    let s = trim(srcs.get_str(i));
    if s.is_empty() || starts_with_data_ci(s) {
        ""
    } else {
        s
    }
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let chapter_url = ctx.chapter_url();
    let doc = parse_doc(fetch_get(chapter_url), Some(chapter_url));
    let sel = "img[src*='WP-manga'], img[src*='storage.azorafly.com'], img[data-src]";
    let srcs = select_attr(doc, sel, "src");
    let datas = select_attr(doc, sel, "data-src");
    let lazys = select_attr(doc, sel, "data-lazy-src");
    let ridxs = select_attr(doc, sel, "data-reader-index");

    let mut idxs = StrList::new(srcs.len().max(1));
    let mut urls = StrList::new(srcs.len().max(1));
    let mut filtered_pos = 0usize;
    for i in 0..srcs.len() {
        let src = srcs.get_str(i);
        let has_data_src = !datas.get_str(i).is_empty();
        let pass = src.contains("WP-manga") || storage_year_match(src) || has_data_src;
        if !pass {
            continue;
        }
        let raw = preferred_from_lists(&datas, &lazys, &srcs, i);
        let pos = filtered_pos;
        filtered_pos += 1;
        if raw.is_empty() {
            continue;
        }
        let ridx = parse_i64_full(ridxs.get_str(i)).unwrap_or(pos as i64);
        idxs.push(arena_copy(int_token(ridx).as_bytes()));
        urls.push(arena_copy(encode_for_url(raw).as_bytes()));
    }

    if urls.len() == 0 {
        // Coin-locked chapter (live: "فصل مقفل … تكلفة الفتح" lock text +
        // cover/placeholder imgs only, no WP-manga page imgs): emit the
        // locked sentinel instead of trapping or letting the storage
        // fallback below sell the cover as a one-page chapter (no
        // stale/false data). The host mapping translates
        // `{"locked":true}` to the typed ChapterLockedException.
        let body_texts = select_text(doc, "body");
        if body_texts.len() > 0 && body_texts.get_str(0).contains("فصل مقفل") {
            let mut lw = Writer::new(32);
            lw.s("{\"locked\":true}");
            return lw.packed();
        }
        // Fallback: any img with storage.azorafly.com, minus logo/avatar.
        let sel2 = "img[src*='storage.azorafly.com']";
        let srcs2 = select_attr(doc, sel2, "src");
        let datas2 = select_attr(doc, sel2, "data-src");
        let lazys2 = select_attr(doc, sel2, "data-lazy-src");
        let mut pos = 0usize;
        for i in 0..srcs2.len() {
            let src = srcs2.get_str(i);
            if src.contains("logo") || src.contains("avatar") {
                continue;
            }
            let my_pos = pos;
            pos += 1;
            let raw = preferred_from_lists(&datas2, &lazys2, &srcs2, i);
            if raw.is_empty() {
                continue;
            }
            idxs.push(arena_copy(int_token(my_pos as i64).as_bytes()));
            urls.push(arena_copy(encode_for_url(raw).as_bytes()));
        }
    }

    // Stable ascending sort by reader index (builtin sortedBy { it.index }).
    // (The frozen validator renumbers pages by array position, so only the
    // order is observable — reader-index gaps are not expressible.)
    for i in 1..idxs.len() {
        let key_idx = arena_copy(idxs.get_str(i).as_bytes());
        let key_url = arena_copy(urls.get_str(i).as_bytes());
        let key_val = parse_i64_full(str_of(key_idx)).unwrap_or(0);
        let mut j = i;
        while j > 0 {
            let prev_val = parse_i64_full(idxs.get_str(j - 1)).unwrap_or(0);
            if prev_val > key_val {
                let pu = arena_copy(urls.get_str(j - 1).as_bytes());
                let pi = arena_copy(idxs.get_str(j - 1).as_bytes());
                urls.set(j, pu);
                idxs.set(j, pi);
                j -= 1;
            } else {
                break;
            }
        }
        urls.set(j, key_url);
        idxs.set(j, key_idx);
    }

    let referer = encode_for_header(chapter_url);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(referer);
        w.s("}}");
    }
    w.push(b']');
    w.packed()
}

// ─── Search (REST API) ───────────────────────────────────────────────────────

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let enc = form_encode(ctx.query());
    let page = int_token(ctx.page_int());
    let url = arena_concat(&[
        "https://api.azorafly.com/api/query?searchTerm=",
        enc,
        "&perPage=30&page=",
        page,
    ]);
    let headers = arena_concat(&[
        "{\"Accept\":\"application/json\",\"Referer\":\"",
        base,
        "/\"}",
    ]);
    let body: &'static [u8] = match fetch_opt_headers(url, headers) {
        Some(b) => b,
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let text = str_of(body);
    if text.trim().is_empty() || !text.trim_start().starts_with('{') {
        trap(); // builtin: error("Azora API unavailable")
    }
    let (w, _) = api_items_array(body, base, false);
    w.packed()
}

// ─── Series listing (browse / genre / popular fallback) ──────────────────────

pub(crate) struct SeriesItems {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) types: StrList,
    pub(crate) statuses: StrList,
}

/// parseMangaListPage: titled series anchors, cover img inside the anchor,
/// type badge span.text-white inside the anchor, status p.font-normal in
/// the card parent. Host selects cannot scope to the parent, so status
/// comes from the card-parent-scoped selector (div:has(> a[...]) ...) in
/// document order, aligned with the kept cards — exact on well-formed
/// listing pages, an approximation only when a card is skipped mid-list.
pub(crate) fn parse_series_list(doc: i32, base: &str) -> SeriesItems {
    let sel = "a[href^='/series/'][title]";
    let hrefs = select_attr(doc, sel, "href");
    let title_attrs = select_attr(doc, sel, "title");
    let frags = select_html(doc, sel);
    let statuses = select_text(doc, "div:has(> a[href^='/series/'][title]) p.font-normal");

    let mut items = SeriesItems {
        slugs: StrList::new(hrefs.len().max(1)),
        titles: StrList::new(hrefs.len().max(1)),
        covers: StrList::new(hrefs.len().max(1)),
        types: StrList::new(hrefs.len().max(1)),
        statuses: StrList::new(hrefs.len().max(1)),
    };
    let mut seen = StrList::new(hrefs.len().max(1));
    for i in 0..hrefs.len() {
        let href = hrefs.get_str(i);
        let slug = series_slug_of(href);
        let Some(slug) = slug else { continue };
        if list_contains(&seen, slug) {
            continue;
        }
        seen.push(arena_copy(slug.as_bytes()));
        let frag = frags.get_str(i);
        let (cover, type_text, ok) = anchor_cover_type(frag, base);
        if !ok {
            continue;
        }
        let title_raw = clean_text(title_attrs.get_str(i));
        let title = if title_raw.is_empty() {
            slug
        } else {
            title_raw
        };
        let kept = items.slugs.len();
        let status = if kept < statuses.len() {
            statuses.get_str(kept)
        } else {
            ""
        };
        items.slugs.push(arena_copy(slug.as_bytes()));
        items.titles.push(arena_copy(title.as_bytes()));
        items.covers.push(arena_copy(cover.as_bytes()));
        items.types.push(arena_copy(type_text.as_bytes()));
        items.statuses.push(arena_copy(status.as_bytes()));
    }
    let _ = slug_from_href;
    items
}

fn series_slug_of(href: &str) -> Option<&'static str> {
    // Builtin: href.removePrefix("/series/").trimEnd('/').substringBefore("/")
    // over the RAW href; the bridge absolutises href, so anchor on the
    // "/series/" segment instead (identical slugs for root-relative hrefs).
    let idx = href.find("/series/")?;
    let tail = &href[idx + "/series/".len()..];
    let tail = tail.split('?').next().unwrap_or("");
    let tail = tail.trim_end_matches('/');
    let slug = tail.split('/').next().unwrap_or("");
    if slug.is_empty() {
        None
    } else {
        Some(crate::arena_concat(&[slug]))
    }
}

/// First img[src] inside the anchor fragment: (cover, span.text-white text).
fn anchor_cover_type(frag: &str, base: &str) -> (&'static str, &'static str, bool) {
    let mut cover: &'static str = "";
    let mut ok = false;
    let mut pos = 0usize;
    while let Some(start) = find_tag_start(frag, pos, "img") {
        let Some(end) = open_tag_end(frag, start) else {
            break;
        };
        let tag = &frag[start..=end];
        if let Some(src) = attr_value(tag, "src") {
            let raw = preferred_in_tag(tag, src);
            cover = absolutize(base, decode_entities(raw));
            ok = true;
            break;
        }
        pos = end + 1;
    }
    let mut type_text: &'static str = "";
    let mut pos = 0usize;
    while let Some(start) = find_tag_start(frag, pos, "span") {
        let Some(end) = open_tag_end(frag, start) else {
            break;
        };
        let tag = &frag[start..=end];
        if let Some(class) = attr_value(tag, "class") {
            if class.split_whitespace().any(|t| t == "text-white") {
                type_text = elem_text(frag, end + 1, "span");
                break;
            }
        }
        pos = end + 1;
    }
    (cover, type_text, ok)
}

/// preferredImageUrl within one tag (data-src, data-lazy-src, then src),
/// skipping data: placeholders; values are raw fragment attribute text.
fn preferred_in_tag(tag: &str, src_fallback: &str) -> &'static str {
    for name in ["data-src", "data-lazy-src"] {
        if let Some(v) = attr_value(tag, name) {
            let t = trim(decode_entities(v));
            if !t.is_empty() && !starts_with_data_ci(t) {
                return t;
            }
        }
    }
    let s = trim(decode_entities(src_fallback));
    if s.is_empty() || starts_with_data_ci(s) {
        ""
    } else {
        s
    }
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let page = int_token(ctx.page_int());
    let mut url = arena_concat(&[base, "/series/?page=", page]);
    if let Some(g) = ctx.genre {
        if !g.is_empty() {
            url = arena_concat(&[url, "&genres=%2B", form_encode(g)]);
        }
    }
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let items = parse_series_list(doc, base);

    // Filter (UNKNOWN passes, as in the builtin) then sort.
    let mut kept_idx: StrList = StrList::new(items.slugs.len().max(1));
    for i in 0..items.slugs.len() {
        let st = from_status(items.statuses.get_str(i));
        if let Some(want) = ctx.status {
            if !want.is_empty() && st != want && st != "UNKNOWN" {
                continue;
            }
        }
        let ty = from_type(items.types.get_str(i));
        if let Some(want) = ctx.type_ {
            if !want.is_empty() && ty != want && ty != "UNKNOWN" {
                continue;
            }
        }
        kept_idx.push(arena_copy(int_token(i as i64).as_bytes()));
    }
    // Sorts: RATING/POPULARITY sort on fields parseMangaListPage never sets
    // (null -> 0), so they are stable no-ops; OLDEST is title-ascending.
    if ctx.sort == Some("OLDEST") {
        sort_kept_by_title(&mut kept_idx, &items.titles);
    }

    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    for k in 0..kept_idx.len() {
        let i = parse_i64_full(kept_idx.get_str(k)).unwrap_or(0) as usize;
        let slug = items.slugs.get_str(i);
        write_item(
            &mut w,
            &mut first,
            &ItemFields {
                id: arena_concat(&["azora_", slug]),
                slug,
                title: items.titles.get_str(i),
                cover: items.covers.get_str(i),
                genres: None,
                status: Some(items.statuses.get_str(i)),
                type_: Some(items.types.get_str(i)),
                rating_tok: None,
                latest: None,
                url: arena_concat(&[base, "/series/", slug]),
            },
            base,
        );
    }
    w.push(b']');
    w.packed()
}

fn sort_kept_by_title(idx: &mut StrList, titles: &StrList) {
    // Stable insertion sort on lowercase title (Kotlin lowercase()).
    for i in 1..idx.len() {
        let key = arena_copy(idx.get_str(i).as_bytes());
        let key_title =
            lower_owned(titles.get_str(parse_i64_full(str_of(key)).unwrap_or(0) as usize));
        let mut j = i;
        while j > 0 {
            let prev = idx.get_str(j - 1);
            let prev_title =
                lower_owned(titles.get_str(parse_i64_full(prev).unwrap_or(0) as usize));
            if prev_title.as_bytes() > key_title.as_bytes() {
                let moved = arena_copy(idx.get_str(j - 1).as_bytes());
                idx.set(j, moved);
                j -= 1;
            } else {
                break;
            }
        }
        idx.set(j, key);
    }
}

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/series"]);
    let doc = match fetch_opt(url) {
        Some(body) => parse_doc(body, Some(base)),
        None => {
            let mut w = Writer::new(16);
            w.s("[]");
            return w.packed();
        }
    };
    let names = select_text(doc, "a[href*='/series?genres='], a[href*='genres=']");
    let mut out = StrList::new(names.len().max(1));
    for i in 0..names.len() {
        let t = clean_text(names.get_str(i));
        if !t.is_empty() {
            push_distinct(&mut out, t);
        }
    }
    let mut w = Writer::new(8 * 1024);
    w.push(b'[');
    for i in 0..out.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(out.get_str(i));
    }
    w.push(b']');
    w.packed()
}
