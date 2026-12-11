// Detail entry: slug search-lookup, then the full series API document
// (description + chapters), ported from ProComicScraper.getMangaDetail.
// Chapter `totalPages` (metadata image counts) exists only in the builtin
// DTO — the shared result validator has no such field, so it is dropped
// guest->host by construction (see README.md).

use crate::api::{api_get, item_fields, ApiOut, ItemFields};
use crate::ctx::Ctx;
use crate::helpers::{decimal_i64, find_index_str, float_kotlin, form_encode, parse_number_parts};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, obj_get, obj_i64, obj_str, Kind};
use crate::{arena_alloc, arena_concat, arena_copy, trap};

const MAX_CHAPTERS: usize = 8192;

struct ChapterStore {
    ids: StrList,
    titles: StrList, // "" = omit (builtin null)
    urls: StrList,
    int_parts: StrList,
    frac_parts: StrList,
    negs: StrList, // "1"/"" per row
    numbers: *mut f64,
    count: usize,
}

impl ChapterStore {
    fn new() -> Self {
        ChapterStore {
            ids: StrList::new(MAX_CHAPTERS),
            titles: StrList::new(MAX_CHAPTERS),
            urls: StrList::new(MAX_CHAPTERS),
            int_parts: StrList::new(MAX_CHAPTERS),
            frac_parts: StrList::new(MAX_CHAPTERS),
            negs: StrList::new(MAX_CHAPTERS),
            numbers: arena_alloc(MAX_CHAPTERS * core::mem::size_of::<f64>()) as *mut f64,
            count: 0,
        }
    }

    fn number(&self, i: usize) -> f64 {
        unsafe { core::ptr::read(self.numbers.add(i)) }
    }
}

fn replace_dash_space(s: &str) -> &'static str {
    let b = s.as_bytes();
    let out = arena_alloc(b.len().max(1));
    for (i, &c) in b.iter().enumerate() {
        unsafe {
            *out.add(i) = if c == b'-' { b' ' } else { c };
        }
    }
    crate::str_of(unsafe { core::slice::from_raw_parts(out, b.len()) })
}

fn find_matched(body: &'static [u8], base: &str, slug: &str) -> Option<ItemFields> {
    let data = obj_get(body, 0, "data");
    if data.kind != Kind::Arr {
        return None;
    }
    let suffix = arena_concat(&["/", slug]);
    let n = arr_len(body, data.start);
    for i in 0..n {
        let el = arr_elem(body, data.start, i);
        if el.kind != Kind::Obj {
            continue;
        }
        let f = match item_fields(body, el.start, base) {
            Some(f) => f,
            None => continue,
        };
        if f.slug == slug || f.url.ends_with(suffix) {
            return Some(f);
        }
    }
    None
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();

    // Lookup: search by the de-slashed slug text, match by slug or URL tail.
    let encoded = form_encode(replace_dash_space(slug));
    let search_url = arena_concat(&[
        base,
        "/api/public/series/search?status=approved&limit=50&page=1&sort=latest&search=",
        encoded,
    ]);
    let matched: Option<ItemFields> = match api_get(search_url, base, true) {
        ApiOut::Body(b) => find_matched(b, base, slug),
        _ => None, // generic failure is swallowed, then "not found" below
    };
    let matched = match matched {
        Some(m) => m,
        None => trap(), // builtin: error("Series $slug not found")
    };

    // /series/{type}/{id}/{slug} from the matched item URL.
    let after = match matched.url.find("/series/") {
        Some(p) => &matched.url[p + "/series/".len()..],
        None => "",
    };
    let rest = after.trim_end_matches('/');
    let mut it = rest.split('/');
    let series_type: &'static str = it.next().unwrap_or("manga");
    let series_id: &'static str = it.next().unwrap_or("");
    // SAFETY of 'static: matched.url is an arena string; the slices above
    // borrow it. (split() yields subslices of the same 'static str.)
    let series_type: &'static str =
        unsafe { core::mem::transmute::<&str, &'static str>(series_type) };
    let series_id: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(series_id) };

    let detail_url = arena_concat(&[
        base,
        "/api/public/series/",
        series_type,
        "/",
        series_id,
        "/",
        slug,
    ]);
    let detail_body: Option<&'static [u8]> = match api_get(detail_url, base, true) {
        ApiOut::Body(b) => Some(b),
        _ => None,
    };
    let description: &'static str = match detail_body {
        Some(b) => crate::jsonx::obj_str_def(b, 0, "description", ""),
        None => "",
    };

    let mut store = ChapterStore::new();
    if let Some(b) = detail_body {
        let chapters = obj_get(b, 0, "chapters");
        if chapters.kind == Kind::Arr {
            let n = arr_len(b, chapters.start);
            for i in 0..n {
                let el = arr_elem(b, chapters.start, i);
                if el.kind != Kind::Obj {
                    continue;
                }
                let num_str = obj_str(b, el.start, "chapter_number");
                let (neg, int_part, frac_part, value) = match parse_number_parts(num_str) {
                    Some(v) => v,
                    None => continue,
                };
                let ch_id = obj_i64(b, el.start, "id", 0);
                let ch_url: &'static str = if ch_id > 0 {
                    arena_concat(&[
                        base,
                        "/series/",
                        series_type,
                        "/",
                        series_id,
                        "/",
                        slug,
                        "/",
                        decimal_i64(ch_id),
                    ])
                } else {
                    arena_concat(&[
                        base,
                        "/series/",
                        series_type,
                        "/",
                        series_id,
                        "/",
                        slug,
                        "/",
                        float_kotlin(neg, int_part, frac_part),
                    ])
                };
                let chapter_id = arena_concat(&[
                    slug,
                    "_",
                    decimal_i64(ch_id),
                    "_",
                    float_kotlin(neg, int_part, frac_part),
                ]);
                if find_index_str(&store.ids, chapter_id).is_some() {
                    continue; // distinctBy(id) happens before the sort
                }
                if store.count >= MAX_CHAPTERS {
                    trap();
                }
                store.ids.push(arena_copy(chapter_id.as_bytes()));
                store
                    .titles
                    .push(arena_copy(obj_str(b, el.start, "title").as_bytes()));
                store.urls.push(arena_copy(ch_url.as_bytes()));
                store.int_parts.push(arena_copy(int_part.as_bytes()));
                store
                    .frac_parts
                    .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
                store
                    .negs
                    .push(arena_copy(if neg { b"1" as &[u8] } else { b"".as_slice() }));
                unsafe {
                    core::ptr::write(store.numbers.add(store.count), value);
                }
                store.count += 1;
            }
        }
    }

    // Stable number-descending order over the deduped rows.
    let order = arena_alloc(store.count.max(1) * core::mem::size_of::<usize>()) as *mut usize;
    for i in 0..store.count {
        unsafe {
            core::ptr::write(order.add(i), i);
        }
    }
    for i in 1..store.count {
        let key = unsafe { core::ptr::read(order.add(i)) };
        let kv = store.number(key);
        let mut j = i;
        while j > 0 {
            let prev = unsafe { core::ptr::read(order.add(j - 1)) };
            if store.number(prev) < kv {
                unsafe {
                    core::ptr::write(order.add(j), prev);
                }
                j -= 1;
            } else {
                break;
            }
        }
        unsafe {
            core::ptr::write(order.add(j), key);
        }
    }

    let mut w = Writer::new(32 * 1024);
    w.s("{\"id\":");
    w.quoted(matched.id);
    w.s(",\"slug\":");
    w.quoted(matched.slug);
    w.s(",\"title\":");
    w.quoted(matched.title);
    w.s(",\"coverUrl\":");
    w.quoted(matched.cover);
    w.s(",\"description\":");
    w.quoted(description);
    w.s(",\"genres\":[");
    for i in 0..matched.genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(matched.genres.get_str(i));
    }
    w.s("],\"status\":");
    w.quoted(matched.status);
    w.s(",\"type\":");
    w.quoted(matched.type_raw);
    w.s(",\"totalChapters\":");
    w.num_u64(store.count as u64);
    w.s(",\"chapters\":[");
    for k in 0..store.count {
        let i = unsafe { core::ptr::read(order.add(k)) };
        if k > 0 {
            w.push(b',');
        }
        w.s("{\"id\":");
        w.quoted(store.ids.get_str(i));
        w.s(",\"number\":");
        let frac = store.frac_parts.get_str(i);
        w.number_parts(
            store.negs.get_str(i) == "1",
            store.int_parts.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        let t = store.titles.get_str(i);
        if !t.trim().is_empty() {
            w.s(",\"title\":");
            w.quoted(t);
        }
        w.s(",\"url\":");
        w.quoted(store.urls.get_str(i));
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(matched.url);
    w.push(b'}');
    w.packed()
}
