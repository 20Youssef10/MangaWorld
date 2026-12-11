// Detail entry: series object + the bounded paged chapter crawl
// (`fetchAllChapters`: visited-set + 50-page guard, distinct-by-url,
// number-descending), ported from MeshmangaScraper.kt.

use crate::api::{
    chapter_from, extract_alternative, extract_person, genres_of, poster_url, write_rating,
    write_str_list, API_BASE,
};
use crate::ctx::Ctx;
use crate::helpers::{clean_text, decimal_i64, find_index};
use crate::json::{StrList, Writer};
use crate::jsonx::{arr_elem, arr_len, obj_get, obj_i64, obj_str, val_str, Kind};
use crate::{arena_alloc, arena_concat};

const MAX_CHAPTERS: usize = 8192;

struct ChapterStore {
    ids: StrList,
    urls: StrList,
    titles: StrList,
    date_texts: StrList,
    int_parts: StrList,
    frac_parts: StrList,
    dates: StrList, // decimal ms or ""
    views: StrList, // decimal or ""
    numbers: *mut f64,
    count: usize,
}

impl ChapterStore {
    fn new() -> Self {
        ChapterStore {
            ids: StrList::new(MAX_CHAPTERS),
            urls: StrList::new(MAX_CHAPTERS),
            titles: StrList::new(MAX_CHAPTERS),
            date_texts: StrList::new(MAX_CHAPTERS),
            int_parts: StrList::new(MAX_CHAPTERS),
            frac_parts: StrList::new(MAX_CHAPTERS),
            dates: StrList::new(MAX_CHAPTERS),
            views: StrList::new(MAX_CHAPTERS),
            numbers: arena_alloc(MAX_CHAPTERS * core::mem::size_of::<f64>()) as *mut f64,
            count: 0,
        }
    }

    fn push(&mut self, ch: &crate::api::ChapterData) {
        if self.count >= MAX_CHAPTERS {
            crate::trap();
        }
        self.ids.push(crate::arena_copy(ch.id.as_bytes()));
        self.urls.push(crate::arena_copy(ch.url.as_bytes()));
        self.titles.push(crate::arena_copy(ch.title.as_bytes()));
        self.date_texts
            .push(crate::arena_copy(ch.date_text.as_bytes()));
        self.int_parts
            .push(crate::arena_copy(ch.int_part.as_bytes()));
        self.frac_parts
            .push(crate::arena_copy(ch.frac_part.unwrap_or("").as_bytes()));
        let date_s = match ch.date_ms {
            Some(ms) => decimal_i64(ms),
            None => "",
        };
        self.dates.push(crate::arena_copy(date_s.as_bytes()));
        let views_s = match ch.views {
            Some(v) => decimal_i64(v),
            None => "",
        };
        self.views.push(crate::arena_copy(views_s.as_bytes()));
        unsafe {
            core::ptr::write(self.numbers.add(self.count), ch.number);
        }
        self.count += 1;
    }

    fn number(&self, i: usize) -> f64 {
        unsafe { core::ptr::read(self.numbers.add(i)) }
    }
}

/// The paged crawl (`fetchAllChapters`): follows `next` with a visited-set
/// and a 50-page guard; a failed page ends the crawl with what we have.
fn fetch_all_chapters(series_id: &str, base: &str, store: &mut ChapterStore) {
    let mut next: Option<&'static str> = Some(arena_concat(&[
        API_BASE,
        "/chapters/?serie=",
        series_id,
        "&page_size=100&order_by=-order",
    ]));
    let mut visited = StrList::new(64);
    let mut guard = 0usize;
    while let Some(url) = next {
        if guard >= 50 {
            break;
        }
        guard += 1;
        if find_index(&visited, url).is_some() {
            break;
        }
        visited.push(crate::arena_copy(url.as_bytes()));
        let body = match crate::api::api_get_object_opt(url, base) {
            Some(b) => b,
            None => break,
        };
        let results = obj_get(body, 0, "results");
        if results.kind == Kind::Arr {
            let n = arr_len(body, results.start);
            for i in 0..n {
                let el = arr_elem(body, results.start, i);
                if el.kind != Kind::Obj {
                    continue;
                }
                if let Some(ch) = chapter_from(body, el.start, series_id, base) {
                    store.push(&ch);
                }
            }
        }
        let nv = obj_get(body, 0, "next");
        let ns = val_str(body, nv);
        next = if nv.kind != Kind::Missing && !ns.trim().is_empty() && ns != "null" {
            Some(ns)
        } else {
            None
        };
    }
}

/// distinct-by-url (first wins), then stable number-descending order —
/// returns arena indices into the store.
fn dedup_sorted_indices(store: &ChapterStore) -> (*mut usize, usize) {
    let p = arena_alloc(store.count.max(1) * core::mem::size_of::<usize>()) as *mut usize;
    let mut m = 0usize;
    for i in 0..store.count {
        let url = store.urls.get_str(i);
        let mut dup = false;
        for j in 0..m {
            let kept = unsafe { core::ptr::read(p.add(j)) };
            if store.urls.get_str(kept) == url {
                dup = true;
                break;
            }
        }
        if !dup {
            unsafe {
                core::ptr::write(p.add(m), i);
            }
            m += 1;
        }
    }
    // Stable insertion sort, descending by chapter number.
    for i in 1..m {
        let key = unsafe { core::ptr::read(p.add(i)) };
        let kv = store.number(key);
        let mut j = i;
        while j > 0 {
            let prev = unsafe { core::ptr::read(p.add(j - 1)) };
            if store.number(prev) < kv {
                unsafe {
                    core::ptr::write(p.add(j), prev);
                }
                j -= 1;
            } else {
                break;
            }
        }
        unsafe {
            core::ptr::write(p.add(j), key);
        }
    }
    (p, m)
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    // `slug.substringBefore('-').substringBefore('_').ifBlank { slug }`
    let mut series_id: &'static str = slug.split('-').next().unwrap_or("");
    series_id = series_id.split('_').next().unwrap_or("");
    if series_id.is_empty() {
        series_id = slug;
    }
    let series_url = arena_concat(&[API_BASE, "/series/", series_id, "/"]);
    let body = crate::api::api_get_object(series_url, base);

    let mut store = ChapterStore::new();
    fetch_all_chapters(series_id, base, &mut store);
    let (order, chapter_count) = dedup_sorted_indices(&store);

    let cleaned_title = clean_text(obj_str(body, 0, "title"));
    let title: &'static str = if cleaned_title.is_empty() {
        series_id
    } else {
        cleaned_title
    };
    let alternative = extract_alternative(body, 0);
    let author = extract_person(body, obj_get(body, 0, "author"), obj_str(body, 0, "author"));
    let artist = extract_person(body, obj_get(body, 0, "artist"), obj_str(body, 0, "artist"));
    let genres = genres_of(body, 0);
    let chapters_count = obj_i64(body, 0, "chapters_count", 0);
    let total_chapters: i64 = if chapters_count > 0 {
        chapters_count
    } else {
        chapter_count as i64
    };
    let views_count = obj_i64(body, 0, "views_count", 0);
    let updated = obj_str(body, 0, "updated_at_humanized");

    let mut w = Writer::new(32 * 1024);
    w.s("{\"id\":");
    w.quoted(arena_concat(&["meshmanga_", series_id]));
    w.s(",\"slug\":");
    w.quoted(series_id);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(poster_url(body, 0));
    w.s(",\"alternativeTitles\":[");
    write_str_list(&mut w, &alternative);
    w.s("],\"authorName\":");
    // Omitted-vs-null parity: the validator maps a missing field to null,
    // exactly the builtin's null author/artist (live artist is JSON null).
    match author {
        Some(a) => w.quoted(a),
        None => w.s("null"),
    }
    w.s(",\"artistName\":");
    match artist {
        Some(a) => w.quoted(a),
        None => w.s("null"),
    }
    w.s(",\"description\":");
    w.quoted(clean_text(obj_str(body, 0, "story")));
    w.s(",\"genres\":[");
    write_str_list(&mut w, &genres);
    w.s("],\"tags\":[");
    write_str_list(&mut w, &genres);
    w.s("],\"status\":");
    w.quoted(nested(body, "status"));
    w.s(",\"type\":");
    w.quoted(nested(body, "type"));
    // rating sits after type in the builtin's constructor; field order in
    // the result JSON is irrelevant to the shared validator.
    write_rating(&mut w, body, 0);
    w.s(",\"totalChapters\":");
    w.num_u64(total_chapters as u64);
    if views_count > 0 {
        w.s(",\"views\":");
        w.quoted(decimal_i64(views_count));
    }
    if !updated.trim().is_empty() {
        w.s(",\"lastUpdated\":");
        w.quoted(updated);
    }
    w.s(",\"chapters\":[");
    for k in 0..chapter_count {
        let i = unsafe { core::ptr::read(order.add(k)) };
        if k > 0 {
            w.push(b',');
        }
        w.s("{\"id\":");
        w.quoted(store.ids.get_str(i));
        w.s(",\"number\":");
        let frac = store.frac_parts.get_str(i);
        w.number_parts(
            false,
            store.int_parts.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        let t = store.titles.get_str(i);
        if !t.is_empty() {
            w.s(",\"title\":");
            w.quoted(t);
        }
        w.s(",\"url\":");
        w.quoted(store.urls.get_str(i));
        let d = store.dates.get_str(i);
        if !d.is_empty() {
            w.s(",\"date\":");
            w.s(d);
        }
        let dt = store.date_texts.get_str(i);
        if !dt.is_empty() {
            w.s(",\"dateText\":");
            w.quoted(dt);
        }
        let v = store.views.get_str(i);
        if !v.is_empty() {
            w.s(",\"views\":");
            w.s(v);
        }
        w.push(b'}');
    }
    w.s("],\"url\":");
    w.quoted(arena_concat(&[base, "/series/", series_id]));
    w.push(b'}');
    w.packed()
}

fn nested(body: &'static [u8], key: &str) -> &'static str {
    let v = obj_get(body, 0, key);
    if v.kind == Kind::Obj {
        obj_str(body, v.start, "name")
    } else {
        ""
    }
}
