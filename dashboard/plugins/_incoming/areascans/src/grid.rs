// `div.manga-card` parsing shared by home/browse/search/genre/popular
// (the builtin's `parseMangaCards`). Per-card fields come from doc-wide
// parallel lists aligned by index (see README.md "Alignment").

use crate::helpers::{clean_text, preferred_at, slug_from_href};
use crate::host::{select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::{arena_concat, arena_copy};

/// Columnar card items (index-aligned lists).
pub(crate) struct Cards {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
    pub(crate) types: StrList,
}

impl Cards {
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
}

pub(crate) fn seen_push(seen: &mut StrList, v: &str) -> bool {
    for i in 0..seen.len() {
        if seen.get_str(i) == v {
            return false;
        }
    }
    seen.push(arena_copy(v.as_bytes()));
    true
}

pub(crate) fn parse_manga_cards(doc: i32) -> Cards {
    // Builtin per card: link = a.card-link-wrap[href*='/manga/'] else
    // a[href*='/manga/']. The wrap anchor also matches the wider selector,
    // so the wider list is the aligned primary (see README).
    let links = select_attr(doc, "div.manga-card a[href*='/manga/']", "href");
    let titles_a = select_text(doc, "div.manga-card h3.manga-title a");
    let titles_b = select_text(doc, "div.manga-card h3.manga-title");
    let alts = select_attr(doc, "div.manga-card img", "alt");
    let img_ds = select_attr(doc, "div.manga-card img", "data-src");
    let img_lz = select_attr(doc, "div.manga-card img", "data-lazy-src");
    let img_srcs = select_attr(doc, "div.manga-card img", "src");
    let types = select_text(doc, "div.manga-card .manga-meta span:first-child");

    let mut cards = Cards {
        slugs: StrList::new(links.len()),
        titles: StrList::new(links.len()),
        covers: StrList::new(links.len()),
        urls: StrList::new(links.len()),
        types: StrList::new(links.len()),
    };
    let mut seen_ids = StrList::new(links.len());
    for i in 0..links.len() {
        let href = links.get_str(i);
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        // distinctBy{id} where id == "<sourceId>_<slug>".
        if !seen_push(&mut seen_ids, slug) {
            continue;
        }
        // Title: h3.manga-title a, else h3.manga-title, else img alt,
        // else the slug (builtin chain; alt present-but-blank yields ""
        // there — the aligned lists cannot distinguish "element absent"
        // from "empty" once indexes shift, see README).
        let title: &'static str = if i < titles_a.len() {
            clean_text(titles_a.get_str(i))
        } else if i < titles_b.len() {
            clean_text(titles_b.get_str(i))
        } else if i < alts.len() {
            clean_text(alts.get_str(i))
        } else {
            slug
        };
        let cover = preferred_at(i, (&img_ds, &img_lz, &img_srcs));
        let type_raw: &'static str = if i < types.len() {
            clean_text(types.get_str(i))
        } else {
            ""
        };
        cards.slugs.push(arena_copy(slug.as_bytes()));
        cards.titles.push(arena_copy(title.as_bytes()));
        cards.covers.push(arena_copy(cover.as_bytes()));
        cards.urls.push(arena_copy(href.as_bytes()));
        cards.types.push(arena_copy(type_raw.as_bytes()));
    }
    cards
}

/// Writes one MangaItem JSON object for a card (id `<source>_<slug>`).
pub(crate) fn write_card(
    w: &mut Writer,
    first: bool,
    slug: &str,
    title: &str,
    cover: &str,
    type_raw: &str,
    url: &str,
) {
    if !first {
        w.push(b',');
    }
    let id = arena_concat(&["areascans_", slug]);
    w.s("{\"id\":");
    w.quoted(id);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    if !type_raw.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_raw);
    }
    w.s(",\"url\":");
    w.quoted(url);
    w.push(b'}');
}
