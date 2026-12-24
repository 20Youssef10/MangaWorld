// List-like entries: home, search, browse, pages, genres — ported from
// MeshmangaScraper.kt entry-for-entry (URLs, page sizes, ordering params
// and failure rules included).

use crate::api::{
    api_get_object, api_get_object_opt, genre_names, resolve_genre_id, search_param,
    write_latest_chapter_item, write_series_item, write_series_results, API_BASE,
};
use crate::ctx::Ctx;
use crate::helpers::{
    decimal_i64, encode_for_url, status_code_from_ctx, status_code_from_text, type_code_from_ctx,
    type_code_from_text,
};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, obj_get, obj_i64, obj_str, Kind};
use crate::{arena_alloc, arena_concat, str_of, trap};

fn page_text(ctx: &Ctx) -> &'static str {
    let (neg, int_part, frac_part) = ctx.page_value();
    let mut pw = Writer::new(32);
    pw.number_parts(neg, int_part, frac_part);
    str_of(unsafe { core::slice::from_raw_parts(pw.ptr, pw.len) })
}

pub(crate) fn entry_home(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    // Featured/trending source: a failure here fails the whole entry
    // (`fetchSeriesPage` errors), exactly as in the builtin.
    let hot_url = arena_concat(&[API_BASE, "/series/?is_hot=true&page_size=20"]);
    let hot = api_get_object(hot_url, base);
    // Latest chapters degrade to empty on failure (`.getOrNull()`).
    let latest_url = arena_concat(&[API_BASE, "/chapters/?page_size=20&order_by=-created_at"]);
    let latest = api_get_object_opt(latest_url, base);

    let mut w = Writer::new(32 * 1024);
    w.s("{\"featured\":[");
    let mut first = true;
    write_series_results(&mut w, hot, base, &mut first, 8);
    w.s("],\"latest\":[");
    let mut first_latest = true;
    if let Some(lb) = latest {
        let results = obj_get(lb, 0, "results");
        if results.kind == Kind::Arr {
            let n = arr_len(lb, results.start);
            for i in 0..n {
                let el = arr_elem(lb, results.start, i);
                if el.kind != Kind::Obj {
                    continue;
                }
                write_latest_chapter_item(&mut w, lb, el.start, base, &mut first_latest);
            }
        }
    }
    w.s("],\"trending\":[");
    let mut first_trending = true;
    write_series_results(&mut w, hot, base, &mut first_trending, usize::MAX);
    w.s("]}");
    w.packed()
}

pub(crate) fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("");
    let url = arena_concat(&[
        API_BASE,
        "/series/?search=",
        search_param(query),
        "&page=",
        page_text(ctx),
        "&page_size=30",
    ]);
    let body = api_get_object(url, base);
    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut first = true;
    write_series_results(&mut w, body, base, &mut first, usize::MAX);
    w.push(b']');
    w.packed()
}

fn nested_name_code(body: &'static [u8], obj: usize, key: &str, is_status: bool) -> u8 {
    let v = obj_get(body, obj, key);
    if v.kind != Kind::Obj {
        return 0;
    }
    let name = obj_str(body, v.start, "name");
    if is_status {
        status_code_from_text(name)
    } else {
        type_code_from_text(name)
    }
}

pub(crate) fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let mut url = arena_concat(&[API_BASE, "/series/?page=", page_text(ctx), "&page_size=30"]);
    if let Some(genre) = ctx.genre {
        if !genre.trim().is_empty() {
            if let Some(id) = resolve_genre_id(genre, base) {
                url = arena_concat(&[url, "&genre=", decimal_i64(id)]);
            }
        }
    }
    // The API sorts on `order_by` (DRF silently ignores unknown params,
    // so the old `ordering=` was a no-op — live-proven 2026-12-19);
    // `-updated_at` is invalid (400), latest is `-created_at`.
    let order_by: &str = match ctx.sort.unwrap_or("LATEST") {
        "POPULARITY" => "&order_by=-views_count",
        "RATING" => "&order_by=-rating",
        "OLDEST" => "&order_by=title",
        _ => "&order_by=-created_at",
    };
    url = arena_concat(&[url, order_by]);
    let body = api_get_object(url, base);

    let status_filter: Option<u8> = ctx.status.map(status_code_from_ctx);
    let type_filter: Option<u8> = ctx.type_.map(type_code_from_ctx);

    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut first = true;
    let results = obj_get(body, 0, "results");
    if results.kind == Kind::Arr {
        let n = arr_len(body, results.start);
        for i in 0..n {
            let el = arr_elem(body, results.start, i);
            if el.kind != Kind::Obj {
                continue;
            }
            // Builtin client-side filter: UNKNOWN items always pass.
            if let Some(want) = status_filter {
                let got = nested_name_code(body, el.start, "status", true);
                if got != want && got != 0 {
                    continue;
                }
            }
            if let Some(want) = type_filter {
                let got = nested_name_code(body, el.start, "type", false);
                if got != want && got != 0 {
                    continue;
                }
            }
            write_series_item(&mut w, body, el.start, base, &mut first);
        }
    }
    w.push(b']');
    w.packed()
}

fn find_cid(chapter_url: &str) -> Option<&'static str> {
    // `Regex("cid-(\\d+)").find(chapterUrl)` — first match wins.
    let b = chapter_url.as_bytes();
    let needle = b"cid-";
    if b.len() < needle.len() {
        return None;
    }
    let mut i = 0usize;
    while i + needle.len() <= b.len() {
        if &b[i..i + needle.len()] == needle {
            let start = i + needle.len();
            let mut j = start;
            while j < b.len() && b[j].is_ascii_digit() {
                j += 1;
            }
            if j > start {
                // SAFETY of 'static: chapter_url is a ctx slice.
                let s: &'static str =
                    unsafe { core::mem::transmute::<&str, &'static str>(chapter_url) };
                return Some(&s[start..j]);
            }
            // No digits after this occurrence: the regex engine would
            // keep scanning for a later match, so do the same.
            i += needle.len();
            continue;
        }
        i += 1;
    }
    None
}

pub(crate) fn entry_pages(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let chapter_url = ctx.chapter_url();
    let cid = match find_cid(chapter_url) {
        Some(c) => c,
        None => trap(), // builtin: error("Missing Meshmanga chapter id …")
    };
    let url = arena_concat(&[API_BASE, "/chapters/", cid, "/"]);
    let body = api_get_object(url, base);

    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let images = obj_get(body, 0, "images");
    if images.kind == Kind::Arr {
        let n = arr_len(body, images.start);
        // Collect object elements with their `order` (missing = MAX), sort
        // ascending (stable), then apply the builtin's index rule.
        let idxs = arena_alloc(n.max(1) * core::mem::size_of::<usize>()) as *mut usize;
        let ords = arena_alloc(n.max(1) * core::mem::size_of::<i64>()) as *mut i64;
        let mut m = 0usize;
        for i in 0..n {
            let el = arr_elem(body, images.start, i);
            if el.kind != Kind::Obj {
                continue;
            }
            let ord = obj_i64(body, el.start, "order", i32::MAX as i64);
            unsafe {
                core::ptr::write(idxs.add(m), i);
                core::ptr::write(ords.add(m), ord);
            }
            m += 1;
        }
        // Stable insertion sort by order, ascending.
        for i in 1..m {
            let key_idx = unsafe { core::ptr::read(idxs.add(i)) };
            let key_ord = unsafe { core::ptr::read(ords.add(i)) };
            let mut j = i;
            while j > 0 {
                let prev_ord = unsafe { core::ptr::read(ords.add(j - 1)) };
                if prev_ord > key_ord {
                    let prev_idx = unsafe { core::ptr::read(idxs.add(j - 1)) };
                    unsafe {
                        core::ptr::write(idxs.add(j), prev_idx);
                        core::ptr::write(ords.add(j), prev_ord);
                    }
                    j -= 1;
                } else {
                    break;
                }
            }
            unsafe {
                core::ptr::write(idxs.add(j), key_idx);
                core::ptr::write(ords.add(j), key_ord);
            }
        }
        // Map to (output index, src); enumeration position is pre-filter,
        // matching Kotlin's mapIndexedNotNull.
        let mut out_srcs = StrList::new(m);
        let out_idxs = arena_alloc(m.max(1) * core::mem::size_of::<i64>()) as *mut i64;
        let mut out_n = 0usize;
        for pos in 0..m {
            let ei = unsafe { core::ptr::read(idxs.add(pos)) };
            let ord = unsafe { core::ptr::read(ords.add(pos)) };
            let el = arr_elem(body, images.start, ei);
            let src = encode_for_url(obj_str(body, el.start, "image"));
            if src.trim().is_empty() {
                continue;
            }
            let out_index: i64 = if ord > 0 { ord - 1 } else { pos as i64 };
            unsafe {
                core::ptr::write(out_idxs.add(out_n), out_index);
            }
            out_srcs.push(crate::arena_copy(src.as_bytes()));
            out_n += 1;
        }
        // Final stable sort by output index (builtin `.sortedBy { it.index }`).
        let orderp = arena_alloc(out_n.max(1) * core::mem::size_of::<usize>()) as *mut usize;
        for i in 0..out_n {
            unsafe {
                core::ptr::write(orderp.add(i), i);
            }
        }
        for i in 1..out_n {
            let key = unsafe { core::ptr::read(orderp.add(i)) };
            let kv = unsafe { core::ptr::read(out_idxs.add(key)) };
            let mut j = i;
            while j > 0 {
                let prev = unsafe { core::ptr::read(orderp.add(j - 1)) };
                let pv = unsafe { core::ptr::read(out_idxs.add(prev)) };
                if pv > kv {
                    unsafe {
                        core::ptr::write(orderp.add(j), prev);
                    }
                    j -= 1;
                } else {
                    break;
                }
            }
            unsafe {
                core::ptr::write(orderp.add(j), key);
            }
        }
        let referer = arena_concat(&[base, "/"]);
        for k in 0..out_n {
            let i = unsafe { core::ptr::read(orderp.add(k)) };
            if k > 0 {
                w.push(b',');
            }
            w.s("{\"url\":");
            w.quoted(out_srcs.get_str(i));
            w.s(",\"headers\":{\"Referer\":");
            w.quoted(referer);
            w.s("}}");
        }
    }
    w.push(b']');
    w.packed()
}

pub(crate) fn entry_genres(ctx: &Ctx) -> i64 {
    let names = genre_names(ctx.base());
    let mut w = Writer::new(8 * 1024);
    w.push(b'[');
    for i in 0..names.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(names.get_str(i));
    }
    w.push(b']');
    w.packed()
}
