// Parallel arena chapter lists ("" == absent) shared by the detail paths:
// island chapters, static-HTML DOM chapters and RSC flight chapters all
// collect into this shape, then sort descending by number (stable, like
// Kotlin's sortedByDescending) and write out through the detail writer.

use crate::helpers::{list_contains, sort_indices_desc};
use crate::items::f64_token;
use crate::json::StrList;
use crate::wire::Dec;
use crate::{arena_alloc, arena_concat, arena_copy, str_of};

// ─── Chapter collection (parallel arena lists, "" == absent) ─────────────────

pub(crate) struct Chapters {
    pub(crate) num_tok: StrList,
    pub(crate) ids: StrList,
    pub(crate) titles: StrList,
    pub(crate) urls: StrList,
    pub(crate) covers: StrList,
    pub(crate) dates_tok: StrList,
    pub(crate) date_texts: StrList,
    pub(crate) paids: StrList,
}

impl Chapters {
    pub(crate) fn new(cap: usize) -> Self {
        let cap = cap.max(1);
        Chapters {
            num_tok: StrList::new(cap),
            ids: StrList::new(cap),
            titles: StrList::new(cap),
            urls: StrList::new(cap),
            covers: StrList::new(cap),
            dates_tok: StrList::new(cap),
            date_texts: StrList::new(cap),
            paids: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.urls.len()
    }
    pub(crate) fn urls_contains(&self, url: &str) -> bool {
        crate::helpers::list_contains(&self.urls, url)
    }
    pub(crate) fn push(&mut self, c: ChapterRow) {
        self.num_tok.push(arena_copy(c.num_tok.as_bytes()));
        self.ids.push(arena_copy(c.id.as_bytes()));
        self.titles.push(arena_copy(c.title.as_bytes()));
        self.urls.push(arena_copy(c.url.as_bytes()));
        self.covers.push(arena_copy(c.cover.as_bytes()));
        self.dates_tok.push(arena_copy(c.date_tok.as_bytes()));
        self.date_texts.push(arena_copy(c.date_text.as_bytes()));
        self.paids
            .push(arena_copy(if c.paid { b"1" } else { b"0" }));
    }
    pub(crate) fn sort_desc(&mut self) {
        let n = self.len();
        if n <= 1 {
            return;
        }
        let ptr = arena_alloc(n * 4) as *mut u32;
        let idx: &mut [u32] = unsafe { core::slice::from_raw_parts_mut(ptr, n) };
        for i in 0..n {
            idx[i] = i as u32;
        }
        sort_indices_desc(idx, &self.num_tok);
        // Reorder every parallel list through the index permutation.
        let mut reorder = |list: &StrList| -> StrList {
            let mut out = StrList::new(n);
            for i in 0..n {
                out.push(arena_copy(list.get_str(idx[i] as usize).as_bytes()));
            }
            out
        };
        self.num_tok = reorder(&self.num_tok);
        self.ids = reorder(&self.ids);
        self.titles = reorder(&self.titles);
        self.urls = reorder(&self.urls);
        self.covers = reorder(&self.covers);
        self.dates_tok = reorder(&self.dates_tok);
        self.date_texts = reorder(&self.date_texts);
        self.paids = reorder(&self.paids);
    }
}

pub(crate) struct ChapterRow<'a> {
    pub(crate) num_tok: &'a str,
    pub(crate) id: &'a str,
    pub(crate) title: &'a str,
    pub(crate) url: &'a str,
    pub(crate) cover: &'a str,
    pub(crate) date_tok: &'a str,
    pub(crate) date_text: &'a str,
    /// Server-gated (coin-locked) chapter — island `isLocked` evidence only;
    /// DOM/RSC paths carry no evidenced per-row lock field and stay false.
    pub(crate) paid: bool,
}

/// Kotlin "${slug}_$num" (Float.toString) for ordinary chapter numbers.
pub(crate) fn float_id(slug: &str, num: f64, num_tok: &str) -> &'static str {
    let suffix = if num == num as i64 as f64 && num.abs() < 9.0e15 {
        arena_concat(&[f64_token(num), ".0"])
    } else {
        let _ = num_tok;
        f64_token(num)
    };
    arena_concat(&[slug, "_", suffix])
}

pub(crate) fn num_token_of(doc: &'static [u8], d: &Dec, v: f64) -> &'static str {
    match d {
        Dec::Num(r) => str_of(&doc[r.start..r.end]),
        _ => f64_token(v),
    }
}
