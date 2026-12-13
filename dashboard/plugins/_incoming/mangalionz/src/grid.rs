// Card parsing shared by home/browse/search (parseMangaGrid), the home
// popular rail (parseMadaraPopularManga) and latest-chapter cards
// (parseMadaraLatestChapters) — each ported entry-for-entry from the
// Kotlin base, scope-faithful via fragment re-parse (areascans grid
// precedent). Pages with >80 cards fall back to doc-wide parallel lists
// (alignment best-effort; see README.md). Ids are bare slugs: ctx carries
// no sourceId (freeze §1.5), so the "<sourceId>_" prefix the Kotlin DTOs
// bear cannot be minted guest-side (README divergence).

use crate::helpers::{clean_text, preferred_at, to_static};
use crate::helpers::{first_num, parse_full_num};
use crate::host::{parse_doc, select_attr, select_html, select_text};
use crate::json::{StrList, Writer};
use crate::text::{upgrade_confined, upgrade_pass};
use crate::{arena_concat, arena_copy};

const GRID_SEL_PARTS: &[&str] = &[
    "div.page-item-detail.manga",
    "div.c-tabs-item__content",
    "div.row.c-tabs-item__content",
    "div.c-image-hover",
    ".c-blog-listing .page-item-detail",
    ".page-item-detail",
];
const GRID_IMG_SEL: &str = "img.img-responsive, .item-thumb img, img[src], img[data-src]";
const GRID_LINK_SEL: &str =
    ".post-title a[href], .item-thumb a[href], a[href*=\"/manga/\"], a[href*=\"manga/\"]";
const GRID_TITLE_SEL: &str = ".post-title a, h3 a, .post-title h3 a, .item-summary .post-title a";

const POPULAR_SEL_PARTS: &[&str] = &[
    ".widget-manga-recent .popular-item-wrap",
    ".sidebar .popular-item-wrap",
];
const POPULAR_IMG_SEL: &str = ".popular-img img, img";
const POPULAR_LINK_SEL: &str = "a[href*='/manga/'], a[href*='/comics/'], a[href*='/manhwa/']";
const POPULAR_TITLE_SEL: &str = ".post-title a, .popular-title";

const LATEST_SEL_PARTS: &[&str] = &[
    "div.page-item-detail.manga",
    ".c-blog-listing .page-item-detail",
];
const LATEST_IMG_SEL: &str = ".item-thumb img.img-responsive, .item-thumb img";
const LATEST_LINK_SEL: &str = ".item-thumb a";
const LATEST_TITLE_SEL: &str = ".post-title a, .post-title h3 a, .item-summary .post-title a";
const LATEST_CH_LINK_SEL: &str = "a.btn-link[href*='/manga/'], .chapter-item a, a.btn-link";
const TIME_SEL: &str = ".post-on, .chapter-release-date";

// Fragment budget: host allows 100 parsed documents per call; the entry's
// main document is already counted, so scoped parsing stops at 80 cards.
const FRAGMENT_CARD_LIMIT: usize = 80;

/// Columnar MangaItem fields (index-aligned lists).
pub(crate) struct Cards {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
}

impl Cards {
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
    fn new(cap: usize) -> Cards {
        Cards {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            urls: StrList::new(cap),
        }
    }
    fn push(&mut self, slug: &str, title: &str, cover: &str, url: &str) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.urls.push(arena_copy(url.as_bytes()));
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

/// `s` after the last `delim`, or `s` itself when absent (Kotlin
/// `substringAfterLast` semantics).
fn after_last_delim(s: &str, delim: &str) -> &'static str {
    match s.rfind(delim) {
        Some(i) => to_static(&s[i + delim.len()..]),
        None => to_static(s),
    }
}

/// parseMangaGrid slug rule: last segment wins unless blank/`page*`,
/// then the `/manga/`→`/comics/` substring chain (Kotlin, verbatim).
fn grid_slug(href: &str) -> &'static str {
    let clean = href.split('?').next().unwrap_or("");
    let url = clean.trim_end_matches('/');
    let last = match url.rfind('/') {
        Some(i) => &url[i + 1..],
        None => url,
    };
    let slug: &'static str = if !last.is_empty() && !last.starts_with("page") {
        to_static(last)
    } else {
        let a = after_last_delim(url, "/manga/");
        after_last_delim(a, "/comics/")
    };
    to_static(slug.trim_end_matches('/'))
}

/// Latest/popular slug rule: query-stripped last segment, slashes trimmed.
fn last_segment_slug(href: &str) -> &'static str {
    let clean = href.split('?').next().unwrap_or("");
    let trimmed = clean.trim_end_matches('/');
    let last = match trimmed.rfind('/') {
        Some(i) => &trimmed[i + 1..],
        None => trimmed,
    };
    to_static(last.trim_end_matches('/'))
}

/// Comma-joined union of selector parts (arena-built; no alloc join).
fn join_parts(parts: &[&str]) -> &'static str {
    let mut out = to_static(parts[0]);
    for part in &parts[1..] {
        out = arena_concat(&[out, ", ", part]);
    }
    out
}

/// Comma-joined `part + " " + suffix` over union parts (parallel-path
/// selector prefixing; a trailing suffix on a union would bind only to
/// the last alternative).
fn prefixed(parts: &[&str], suffix: &str) -> &'static str {
    let mut out = arena_concat(&[parts[0], " ", suffix]);
    for p in &parts[1..] {
        out = arena_concat(&[out, ", ", p, " ", suffix]);
    }
    out
}

fn preferred_cover(frag: i32, img_sel: &str, base: &str) -> &'static str {
    let ds = select_attr(frag, img_sel, "data-src");
    let lz = select_attr(frag, img_sel, "data-lazy-src");
    let srcs = select_attr(frag, img_sel, "src");
    if srcs.is_empty() && ds.is_empty() && lz.is_empty() {
        return "";
    }
    upgrade_confined(base, preferred_at(0, (&ds, &lz, &srcs)))
}

/// First element of an attribute list ("" when absent) — the fragment
/// index-0 read the Kotlin `selectFirst` calls do.
fn first_attr(frag: i32, sel: &str, attr: &str) -> &'static str {
    let list = select_attr(frag, sel, attr);
    if list.is_empty() {
        ""
    } else {
        list.get_str(0)
    }
}

fn first_text(frag: i32, sel: &str) -> Option<&'static str> {
    let list = select_text(frag, sel);
    if list.is_empty() {
        None
    } else {
        Some(list.get_str(0))
    }
}

// ─── parseMangaGrid ──────────────────────────────────────────────────────────

pub(crate) fn parse_manga_grid(doc: i32, page_url: &str, base: &str) -> Cards {
    let sel = join_parts(GRID_SEL_PARTS);
    let card_htmls = select_html(doc, &sel);
    if card_htmls.len() > FRAGMENT_CARD_LIMIT {
        return parse_manga_grid_parallel(doc, page_url, base);
    }
    let mut cards = Cards::new(card_htmls.len());
    let mut seen = StrList::new(card_htmls.len());
    for i in 0..card_htmls.len() {
        let frag = parse_doc(card_htmls.get_str(i).as_bytes(), Some(page_url));
        // Image element required (any of the union, document order).
        let img_probe = select_attr(frag, GRID_IMG_SEL, "src");
        let img_ds_probe = select_attr(frag, GRID_IMG_SEL, "data-src");
        if img_probe.is_empty() && img_ds_probe.is_empty() {
            continue;
        }
        let href = first_attr(frag, GRID_LINK_SEL, "href");
        if href.trim().is_empty() {
            continue;
        }
        let slug = grid_slug(href);
        if slug.is_empty() || !seen_push(&mut seen, slug) {
            continue;
        }
        let title: &'static str = match first_text(frag, GRID_TITLE_SEL) {
            Some(t) => {
                let c = clean_text(t);
                if c.is_empty() {
                    continue; // base: blank title drops the card
                }
                c
            }
            None => {
                let lt = clean_text(first_attr(frag, GRID_LINK_SEL, "title"));
                if lt.is_empty() {
                    slug
                } else {
                    lt
                }
            }
        };
        let cover = preferred_cover(frag, GRID_IMG_SEL, base);
        cards.push(slug, title, cover, upgrade_pass(base, href));
    }
    cards
}

/// Parallel-path card parts with the two alternatives subsumed by
/// `.page-item-detail` dropped (`div.page-item-detail.manga` and
/// `.c-blog-listing .page-item-detail` match subsets of it; Jsoup union
/// dedupes elements, so the prefixed unions are identical) — this keeps
/// every generated selector ≤412 chars, under the bridge's 500-char cap
/// (the full 6-part prefixing measured 521–635, CI run 49111325253).
const GRID_PARALLEL_PARTS: &[&str] = &[
    "div.c-tabs-item__content",
    "div.row.c-tabs-item__content",
    "div.c-image-hover",
    ".page-item-detail",
];

fn parse_manga_grid_parallel(doc: i32, _page_url: &str, base: &str) -> Cards {
    let link_sel = prefixed(GRID_PARALLEL_PARTS, GRID_LINK_SEL);
    let img_sel = prefixed(GRID_PARALLEL_PARTS, GRID_IMG_SEL);
    let title_sel = prefixed(GRID_PARALLEL_PARTS, GRID_TITLE_SEL);
    let links = select_attr(doc, &link_sel, "href");
    let link_titles = select_attr(doc, &link_sel, "title");
    let titles = select_text(doc, &title_sel);
    let ds = select_attr(doc, &img_sel, "data-src");
    let lz = select_attr(doc, &img_sel, "data-lazy-src");
    let srcs = select_attr(doc, &img_sel, "src");
    let mut cards = Cards::new(links.len());
    let mut seen = StrList::new(links.len());
    for i in 0..links.len() {
        let href = links.get_str(i);
        if href.trim().is_empty() {
            continue;
        }
        let slug = grid_slug(href);
        if slug.is_empty() || !seen_push(&mut seen, slug) {
            continue;
        }
        let title: &'static str = if i < titles.len() {
            let c = clean_text(titles.get_str(i));
            if c.is_empty() {
                continue;
            }
            c
        } else if i < link_titles.len() {
            let lt = clean_text(link_titles.get_str(i));
            if lt.is_empty() {
                slug
            } else {
                lt
            }
        } else {
            slug
        };
        let cover = upgrade_confined(base, preferred_at(i, (&ds, &lz, &srcs)));
        cards.push(slug, title, cover, upgrade_pass(base, href));
    }
    cards
}

// ─── parseMadaraPopularManga ─────────────────────────────────────────────────

pub(crate) fn parse_popular(doc: i32, page_url: &str, base: &str) -> Cards {
    let sel = join_parts(POPULAR_SEL_PARTS);
    let htmls = select_html(doc, &sel);
    let mut cards = Cards::new(htmls.len());
    if htmls.len() > FRAGMENT_CARD_LIMIT {
        return parse_popular_parallel(doc, base);
    }
    for i in 0..htmls.len() {
        let frag = parse_doc(htmls.get_str(i).as_bytes(), Some(page_url));
        if select_attr(frag, POPULAR_IMG_SEL, "src").is_empty()
            && select_attr(frag, POPULAR_IMG_SEL, "data-src").is_empty()
        {
            continue;
        }
        let href = first_attr(frag, POPULAR_LINK_SEL, "href");
        if href.trim().is_empty() {
            continue;
        }
        let slug = last_segment_slug(href);
        if slug.is_empty() {
            continue;
        }
        // Base keeps a present-but-blank title element as ""; the guest
        // drops the item instead (validator requires non-blank titles —
        // README divergence guard).
        let title: &'static str = match first_text(frag, POPULAR_TITLE_SEL) {
            Some(t) => clean_text(t),
            None => clean_text(first_attr(frag, POPULAR_LINK_SEL, "title")),
        };
        if title.is_empty() {
            continue;
        }
        let cover = preferred_cover(frag, POPULAR_IMG_SEL, base);
        cards.push(slug, title, cover, upgrade_pass(base, href));
    }
    cards
}

fn parse_popular_parallel(doc: i32, base: &str) -> Cards {
    let link_sel = prefixed(POPULAR_SEL_PARTS, POPULAR_LINK_SEL);
    let img_sel = prefixed(POPULAR_SEL_PARTS, POPULAR_IMG_SEL);
    let title_sel = prefixed(POPULAR_SEL_PARTS, POPULAR_TITLE_SEL);
    let links = select_attr(doc, &link_sel, "href");
    let link_titles = select_attr(doc, &link_sel, "title");
    let titles = select_text(doc, &title_sel);
    let ds = select_attr(doc, &img_sel, "data-src");
    let lz = select_attr(doc, &img_sel, "data-lazy-src");
    let srcs = select_attr(doc, &img_sel, "src");
    let mut out = Cards::new(links.len());
    for i in 0..links.len() {
        let href = links.get_str(i);
        if href.trim().is_empty() {
            continue;
        }
        let slug = last_segment_slug(href);
        if slug.is_empty() {
            continue;
        }
        let title: &'static str = if i < titles.len() {
            clean_text(titles.get_str(i))
        } else if i < link_titles.len() {
            clean_text(link_titles.get_str(i))
        } else {
            ""
        };
        if title.is_empty() {
            continue;
        }
        let cover = upgrade_confined(base, preferred_at(i, (&ds, &lz, &srcs)));
        out.push(slug, title, cover, upgrade_pass(base, href));
    }
    out
}

/// Writes one MangaItem JSON object (id = bare slug; see module doc).
pub(crate) fn write_card(
    w: &mut Writer,
    first: bool,
    slug: &str,
    title: &str,
    cover: &str,
    url: &str,
) {
    if !first {
        w.push(b',');
    }
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.s(",\"url\":");
    w.quoted(url);
    w.push(b'}');
}

// ─── parseMadaraLatestChapters ───────────────────────────────────────────────

pub(crate) struct LatestCards {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) negs: StrList,
    pub(crate) ints: StrList,
    pub(crate) fracs: StrList,
    pub(crate) chapter_urls: StrList,
    pub(crate) times: StrList,
}

impl LatestCards {
    pub(crate) fn len(&self) -> usize {
        self.chapter_urls.len()
    }
}

/// Home latest rail: per card, the first two chapter links (URL-segment
/// number first, link-text number as fallback), distinct by chapter URL.
pub(crate) fn parse_latest(doc: i32, page_url: &str, base: &str) -> LatestCards {
    let sel = join_parts(LATEST_SEL_PARTS);
    let htmls = select_html(doc, &sel);
    let mut out = LatestCards {
        slugs: StrList::new(htmls.len() * 2),
        titles: StrList::new(htmls.len() * 2),
        covers: StrList::new(htmls.len() * 2),
        negs: StrList::new(htmls.len() * 2),
        ints: StrList::new(htmls.len() * 2),
        fracs: StrList::new(htmls.len() * 2),
        chapter_urls: StrList::new(htmls.len() * 2),
        times: StrList::new(htmls.len() * 2),
    };
    let mut seen_urls = StrList::new(htmls.len() * 2);
    for i in 0..htmls.len() {
        let frag = parse_doc(htmls.get_str(i).as_bytes(), Some(page_url));
        if select_attr(frag, LATEST_IMG_SEL, "src").is_empty()
            && select_attr(frag, LATEST_IMG_SEL, "data-src").is_empty()
        {
            continue;
        }
        let href = first_attr(frag, LATEST_LINK_SEL, "href");
        if href.trim().is_empty() {
            continue;
        }
        let slug = last_segment_slug(href);
        if slug.is_empty() {
            continue;
        }
        let cover = preferred_cover(frag, LATEST_IMG_SEL, base);
        // Base keeps a present-but-blank title as ""; guest falls back to
        // the slug (validator guard — README divergence).
        let title: &'static str = match first_text(frag, LATEST_TITLE_SEL) {
            Some(t) => {
                let c = clean_text(t);
                if c.is_empty() {
                    slug
                } else {
                    c
                }
            }
            None => slug,
        };
        let ch_hrefs = select_attr(frag, LATEST_CH_LINK_SEL, "href");
        let ch_texts = select_text(frag, LATEST_CH_LINK_SEL);
        let times = select_text(frag, TIME_SEL);
        let take = core::cmp::min(ch_hrefs.len(), 2);
        for li in 0..take {
            let ch_href = ch_hrefs.get_str(li).trim();
            let no_trail = ch_href.trim_end_matches('/');
            let seg = match no_trail.rfind('/') {
                Some(p) => &no_trail[p + 1..],
                None => no_trail,
            };
            let (neg, int_part, frac_part) = match parse_full_num(seg) {
                Some((n, ip, fp, _)) => (n, ip, fp),
                None => match first_num(&clean_text(ch_texts.get_str(li))) {
                    Some((ip, fp, _)) => (false, ip, fp),
                    None => continue,
                },
            };
            let url = upgrade_confined(base, ch_href);
            if url.is_empty() || !seen_push(&mut seen_urls, url) {
                continue;
            }
            // Base reads the time from the link's closest container; the
            // guest takes the card's li-th time element (documented).
            let time: &'static str = if li < times.len() {
                clean_text(times.get_str(li))
            } else {
                ""
            };
            out.slugs.push(arena_copy(slug.as_bytes()));
            out.titles.push(arena_copy(title.as_bytes()));
            out.covers.push(arena_copy(cover.as_bytes()));
            out.negs.push(arena_copy(if neg { b"1" } else { b"0" }));
            out.ints.push(arena_copy(int_part.as_bytes()));
            out.fracs
                .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
            out.chapter_urls.push(arena_copy(url.as_bytes()));
            out.times.push(arena_copy(time.as_bytes()));
        }
    }
    out
}
