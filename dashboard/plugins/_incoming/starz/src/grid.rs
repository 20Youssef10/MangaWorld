// Card extraction shared by home/search/browse/popular: the builtin's
// home-card reader (`div.page-item-detail.manga` with img-responsive
// requirement + take-2 btn-link chapters) and `parseStarzGrid` (union
// card containers, no dedupe). Both are card-scoped in the builtin, so
// the guest re-parses each card's outerHTML as a fragment document and
// selects inside that scope (host select surface is document-wide;
// fragment documents count against the per-call 100-doc quota, hence
// the 99-fragment cap — see README "Alignment").

use crate::helpers::{
    absolute_url_base, clean_text, first_img_raw, first_num, fix_cover, parse_full_num,
    preferred_raw, slug_from_href,
};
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
    fn new(cap: usize) -> Self {
        Cards {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            urls: StrList::new(cap),
            types: StrList::new(cap),
        }
    }
    fn push(&mut self, slug: &str, title: &str, cover: &str, url: &str, type_raw: &str) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.urls.push(arena_copy(url.as_bytes()));
        self.types.push(arena_copy(type_raw.as_bytes()));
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

/// Latest-chapter entries collected during home parsing (per entry;
/// manga slug/title/cover repeat per chapter link, as in the builtin).
pub(crate) struct HomeLatest {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
    pub(crate) ints: StrList,
    pub(crate) fracs: StrList,
}

impl HomeLatest {
    pub(crate) fn len(&self) -> usize {
        self.urls.len()
    }
}

/// Home cards + their take(2) btn-link chapters (builtin getHomeData
/// first pass). Cards failing img/link/slug are skipped whole.
pub(crate) fn parse_home(doc: i32, base: &str) -> (Cards, HomeLatest) {
    let frags = select_html(doc, "div.page-item-detail.manga");
    let n = core::cmp::min(frags.len(), 99);
    let mut cards = Cards::new(frags.len());
    let mut latest = HomeLatest {
        slugs: StrList::new(n * 2),
        titles: StrList::new(n * 2),
        covers: StrList::new(n * 2),
        urls: StrList::new(n * 2),
        ints: StrList::new(n * 2),
        fracs: StrList::new(n * 2),
    };
    for i in 0..n {
        let frag_html = frags.get_str(i);
        let frag = parse_doc(frag_html.as_bytes(), Some(base));
        // imgEl required: .item-thumb img.img-responsive (raw attrs —
        // host select_attr absolutises+percent-encodes, Jsoup abs:src
        // stays raw; covers must match the builtin byte-for-byte).
        let (ds, lz, src_raw) = match first_img_raw(frag_html, Some("img-responsive")) {
            Some(v) => v,
            None => continue,
        };
        let links = select_attr(frag, ".item-thumb a", "href");
        if links.is_empty() {
            continue;
        }
        let href = links.get_str(0);
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        let cover = fix_cover(base, absolute_url_base(base, preferred_raw(ds, lz, src_raw)));
        let title_texts = select_text(
            frag,
            ".post-title a, .post-title h3 a, .item-summary .post-title a",
        );
        let title: &'static str = if !title_texts.is_empty() {
            clean_text(title_texts.get_str(0))
        } else {
            slug
        };
        cards.push(slug, title, cover, href, "");
        // Chapters: a.btn-link[href*='/manga/'] take(2).
        let ch_hrefs = select_attr(frag, "a.btn-link[href*='/manga/']", "href");
        let ch_texts = select_text(frag, "a.btn-link[href*='/manga/']");
        let take = core::cmp::min(ch_hrefs.len(), 2);
        for j in 0..take {
            let ch_href = ch_hrefs.get_str(j);
            let tail = ch_href.trim_end_matches('/');
            let seg = match tail.rfind('/') {
                Some(idx) => &tail[idx + 1..],
                None => tail,
            };
            let (int_part, frac_part) = match parse_full_num(seg) {
                Some((_, ip, fp, _)) => (ip, fp),
                None => match first_num(ch_texts.get_str(j)) {
                    Some((ip, fp, _)) => (ip, fp),
                    None => continue,
                },
            };
            latest.slugs.push(arena_copy(slug.as_bytes()));
            latest.titles.push(arena_copy(title.as_bytes()));
            latest.covers.push(arena_copy(cover.as_bytes()));
            latest.urls.push(arena_copy(ch_href.as_bytes()));
            latest.ints.push(arena_copy(int_part.as_bytes()));
            latest
                .fracs
                .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        }
    }
    (cards, latest)
}

/// `parseStarzGrid`: union card containers, NO dedupe (builtin returns
/// duplicates verbatim). Per card: first union img required, first
/// union link required, slug required, title non-empty required.
pub(crate) fn parse_grid(doc: i32, base: &str) -> Cards {
    let frags = select_html(
        doc,
        "div.page-item-detail.manga, div.c-tabs-item__content, div.row.c-tabs-item__content, div.c-image-hover",
    );
    let n = core::cmp::min(frags.len(), 99);
    let mut cards = Cards::new(frags.len());
    let link_sel = ".post-title a[href], .item-thumb a[href], a[href*=\"/manga/\"]";
    for i in 0..n {
        let frag_html = frags.get_str(i);
        let frag = parse_doc(frag_html.as_bytes(), Some(base));
        // imgEl required (raw attrs — see parse_home cover note).
        let (ds, lz, src_raw) = match first_img_raw(frag_html, None) {
            Some(v) => v,
            None => continue,
        };
        let hrefs = select_attr(frag, link_sel, "href");
        if hrefs.is_empty() {
            continue;
        }
        let href = hrefs.get_str(0);
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => continue,
        };
        let title_texts = select_text(frag, ".post-title a, h3 a, [class*=\"post-title\"] a");
        let title: &'static str = if !title_texts.is_empty() {
            clean_text(title_texts.get_str(0))
        } else {
            let link_titles = select_attr(frag, link_sel, "title");
            clean_text(link_titles.get_str(0))
        };
        if title.is_empty() {
            continue;
        }
        let cover = fix_cover(base, absolute_url_base(base, preferred_raw(ds, lz, src_raw)));
        cards.push(slug, title, cover, href, "");
    }
    cards
}

/// Writes one MangaItem JSON object for a card (id `starz_<slug>`).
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
    let id = arena_concat(&["starz_", slug]);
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

pub(crate) fn write_cards(w: &mut Writer, cards: &Cards, start: usize, end: usize) {
    for i in start..end {
        write_card(
            w,
            i == start,
            cards.slugs.get_str(i),
            cards.titles.get_str(i),
            cards.covers.get_str(i),
            cards.types.get_str(i),
            cards.urls.get_str(i),
        );
    }
}
