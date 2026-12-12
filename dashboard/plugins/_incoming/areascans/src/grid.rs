// `div.manga-card` parsing shared by home/browse/search/genre/popular
// (the builtin's `parseMangaCards`). Primary path re-parses each card
// fragment and selects card-scoped (builtin-faithful); the doc-wide
// parallel-list variant below is the >99-card fallback (see README).

use crate::helpers::{clean_text, fix_cover, preferred_at, slug_from_href};
use crate::host::{parse_doc, select_attr, select_html, select_text};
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

pub(crate) fn parse_manga_cards(doc: i32, base: &str) -> Cards {
    // Builtin-faithful scoped path: the builtin reads each card with
    // card-scoped selects (parseMangaCards), whose per-card fallback
    // chains (wrap link else any /manga/ link; h3 title else img alt;
    // first .manga-meta span) cannot be reproduced by indexing
    // doc-wide parallel lists when cards are non-uniform (a card with
    // two /manga/ anchors, a missing h3, or a missing meta span shifts
    // every later index). So each card's outerHTML is re-parsed as its
    // own fragment document and selected inside that scope — the host
    // parser does the work, the guest only orchestrates. Fragment
    // documents count against the per-call 100-doc quota (main doc +
    // fragments), so pages with >99 cards fall back to the parallel
    // path below (documented alignment limits apply there).
    let card_htmls = select_html(doc, "div.manga-card");
    if card_htmls.len() > 99 {
        return parse_manga_cards_parallel(doc, base);
    }
    let mut cards = Cards {
        slugs: StrList::new(card_htmls.len()),
        titles: StrList::new(card_htmls.len()),
        covers: StrList::new(card_htmls.len()),
        urls: StrList::new(card_htmls.len()),
        types: StrList::new(card_htmls.len()),
    };
    let mut seen_ids = StrList::new(card_htmls.len());
    for i in 0..card_htmls.len() {
        let frag = parse_doc(card_htmls.get_str(i).as_bytes(), Some(base));
        // Link: a.card-link-wrap[href*='/manga/'] else first a[href*='/manga/'].
        let wrap = select_attr(frag, "a.card-link-wrap[href*='/manga/']", "href");
        let href: &'static str = if !wrap.is_empty() {
            wrap.get_str(0)
        } else {
            let any = select_attr(frag, "a[href*='/manga/']", "href");
            if any.is_empty() {
                continue;
            }
            any.get_str(0)
        };
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        if !seen_push(&mut seen_ids, slug) {
            continue;
        }
        // Title: first h3.manga-title a / h3.manga-title (union, doc
        // order — the builtin's selectFirst), else first img alt, else slug.
        let ht = select_text(frag, "h3.manga-title a, h3.manga-title");
        let title: &'static str = if !ht.is_empty() {
            clean_text(ht.get_str(0))
        } else {
            let alts = select_attr(frag, "img", "alt");
            if !alts.is_empty() {
                clean_text(alts.get_str(0))
            } else {
                slug
            }
        };
        // Cover: first img's preferred slots (host absolutises URL attrs).
        let img_ds = select_attr(frag, "img", "data-src");
        let img_lz = select_attr(frag, "img", "data-lazy-src");
        let img_srcs = select_attr(frag, "img", "src");
        let cover = fix_cover(base, preferred_at(0, (&img_ds, &img_lz, &img_srcs)));
        // Type: first .manga-meta span:first-child text.
        let types = select_text(frag, ".manga-meta span:first-child");
        let type_raw: &'static str = if !types.is_empty() {
            clean_text(types.get_str(0))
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

/// Doc-wide parallel-list variant (fallback for >99-card pages; see the
/// scoped path above for why alignment here is best-effort).
fn parse_manga_cards_parallel(doc: i32, base: &str) -> Cards {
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
        let cover = fix_cover(base, preferred_at(i, (&img_ds, &img_lz, &img_srcs)));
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
