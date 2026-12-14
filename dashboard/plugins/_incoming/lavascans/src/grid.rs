// Card parsing shared by home/latest/popular/search/browse — ported from
// MangaReaderBaseScraper.parseMangaCards / parseLatestChapters /
// parsePopularManga. Primary path re-parses each card fragment and selects
// card-scoped (the areascans grid.rs approach: the builtin reads each card
// with card-scoped selects whose fallback chains cannot be reproduced by
// doc-wide parallel lists when cards are non-uniform). Fragment documents
// count against the per-call 100-document quota (MAX_DOCS_PER_CALL), so a
// `Budget` gates fragment mode; oversized pages fall back to doc-wide
// parallel lists with cursor consumption (alignment limits documented in
// README.md), never to a quota trap.

use crate::helpers::{
    clean_text, find_sub, first_num, fix_cover, parse_full_num, preferred_at, slug_from_href,
};
use crate::host::{parse_doc, select_attr, select_html, select_text};
use crate::json::{StrList, Writer};
use crate::mr::slug_latest;
use crate::parallel::{parse_p1_parallel, parse_p2_parallel, parse_p3_parallel};
use crate::{arena_concat, arena_copy};

// ─── Selector vocabularies (verbatim from MangaReaderBaseScraper) ───────────

pub(crate) const P1_PARTS: &[&str] = &[
    ".listupd .bs .bsx",
    ".bs .bsx",
    ".bsx",
    ".bixbox .bsx",
    ".listupd .bs",
];
pub(crate) const LATEST_PARTS: &[&str] = &[
    ".listupd .bs .bsx",
    ".bixbox.hothome .bs .bsx",
    ".big-slider .swiper-slide",
];
pub(crate) const SIDEBAR_PARTS: &[&str] = &[
    ".popular-item-wrap",
    ".widget_manga_popular .popular-item-wrap",
    ".sidebar .popular-item-wrap",
    ".serieslist.pop li",
];
pub(crate) const P3_PARTS: &[&str] = &[".listupd li", ".serieslist li"];

const P1_TITLE_SEL: &str = ".tt, .bigor .tt, h3 a, .entry-title, .post-title a, .card__title";
const LATEST_TITLE_SEL: &str = ".tt, .bigor .adds .epxs";
const SIDEBAR_TITLE_SEL: &str = ".post-title a, .popular-title, h3 a, h2 a";
const LEGEND_TITLE_SEL: &str = ".legend-info h3, .legend-title";
const CHAPTER_LINK_SEL: &str = "a[href*='chapter'], .chapter-item a[href], .eplast a[href]";
const NUM_ELEM_SEL: &str = ".epxs, .chapternum, .ch-num";

/// Joins selector parts with a suffix appended to EACH part (a suffix on a
/// comma-union binds only to the last alternative in CSS, so per-part
/// suffixing is required — the areascans detail.rs `suffixed` shape).
pub(crate) fn suffixed(parts: &[&str], suffix: &str) -> &'static str {
    let mut s: &'static str = "";
    for (i, p) in parts.iter().enumerate() {
        let piece = arena_concat(&[p, suffix]);
        s = if i == 0 {
            piece
        } else {
            arena_concat(&[s, ", ", piece])
        };
    }
    s
}

/// Union of `part+suffix` for every (part, suffix) pair, comma-joined.
/// Jsoup returns matched elements in document order, de-duplicated.
pub(crate) fn suffixed_union(parts: &[&str], suffixes: &[&str]) -> &'static str {
    let mut s: &'static str = "";
    let mut first = true;
    for p in parts {
        for suf in suffixes {
            let piece = arena_concat(&[p, suf]);
            s = if first {
                first = false;
                piece
            } else {
                arena_concat(&[s, ", ", piece])
            };
        }
    }
    s
}

pub(crate) fn union_sel(parts: &[&str]) -> &'static str {
    let mut s: &'static str = "";
    for (i, p) in parts.iter().enumerate() {
        s = if i == 0 {
            arena_concat(&[p])
        } else {
            arena_concat(&[s, ", ", p])
        };
    }
    s
}

// ─── Columnar results ───────────────────────────────────────────────────────

pub(crate) struct Cards {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
}

impl Cards {
    pub(crate) fn new(cap: usize) -> Self {
        Cards {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            urls: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
    pub(crate) fn push(&mut self, slug: &str, title: &str, cover: &str, url: &str) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.urls.push(arena_copy(url.as_bytes()));
    }
}

pub(crate) struct Latest {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) chapter_urls: StrList,
    pub(crate) negs: StrList,
    pub(crate) ints: StrList,
    pub(crate) fracs: StrList,
}

impl Latest {
    pub(crate) fn new(cap: usize) -> Self {
        Latest {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            chapter_urls: StrList::new(cap),
            negs: StrList::new(cap),
            ints: StrList::new(cap),
            fracs: StrList::new(cap),
        }
    }
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
    pub(crate) fn push(
        &mut self,
        slug: &str,
        title: &str,
        cover: &str,
        chapter_url: &str,
        neg: bool,
        int_part: &str,
        frac_part: Option<&str>,
    ) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.chapter_urls.push(arena_copy(chapter_url.as_bytes()));
        self.negs.push(arena_copy(if neg { b"1" } else { b"0" }));
        self.ints.push(arena_copy(int_part.as_bytes()));
        self.fracs
            .push(arena_copy(frac_part.unwrap_or("").as_bytes()));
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

/// Per-call document budget. The host bridge traps past MAX_DOCS_PER_CALL
/// (100); the caller seeds `used` with the main document(s) parsed so far
/// and fragment mode is chosen only when the whole fragment set fits with
/// headroom (98), so a large page degrades to parallel lists instead of
/// trapping mid-entry.
#[derive(Clone, Copy)]
pub(crate) struct Budget {
    pub(crate) used: usize,
}

impl Budget {
    pub(crate) fn can(&self, extra: usize) -> bool {
        self.used + extra <= 98
    }
    pub(crate) fn spend(&mut self, n: usize) {
        self.used += n;
    }
}

// ─── Fragment row extraction (superset for all card shapes) ────────────────

pub(crate) struct Rows {
    link_present: StrList,
    link_href: StrList,
    link_title: StrList,
    link_text: StrList,
    img_present: StrList,
    img_alt: StrList,
    cover_raw: StrList,
    t_card_present: StrList,
    t_card: StrList,
    t_latest_present: StrList,
    t_latest: StrList,
    t_side_present: StrList,
    t_side: StrList,
    t_legend_present: StrList,
    t_legend: StrList,
    cl_present: StrList,
    cl_href: StrList,
    cl_data_num: StrList,
    cl_text: StrList,
    num_present: StrList,
    num_elem: StrList,
}

impl Rows {
    fn new(cap: usize) -> Self {
        let mk = || StrList::new(cap);
        Rows {
            link_present: mk(),
            link_href: mk(),
            link_title: mk(),
            link_text: mk(),
            img_present: mk(),
            img_alt: mk(),
            cover_raw: mk(),
            t_card_present: mk(),
            t_card: mk(),
            t_latest_present: mk(),
            t_latest: mk(),
            t_side_present: mk(),
            t_side: mk(),
            t_legend_present: mk(),
            t_legend: mk(),
            cl_present: mk(),
            cl_href: mk(),
            cl_data_num: mk(),
            cl_text: mk(),
            num_present: mk(),
            num_elem: mk(),
        }
    }
    fn len(&self) -> usize {
        self.link_href.len()
    }
}

fn flag(v: bool) -> &'static [u8] {
    if v {
        b"1"
    } else {
        b"0"
    }
}

fn first_or(list: &StrList) -> &'static str {
    if list.is_empty() {
        ""
    } else {
        list.get_str(0)
    }
}

fn extract_row(rows: &mut Rows, frag: i32, link_sel: &str, img_sel: &str) {
    let hrefs = select_attr(frag, link_sel, "href");
    let titles = select_attr(frag, link_sel, "title");
    let link_texts = select_text(frag, link_sel);
    rows.link_present.push(flag(!hrefs.is_empty()));
    rows.link_href.push(arena_copy(first_or(&hrefs).as_bytes()));
    rows.link_title
        .push(arena_copy(first_or(&titles).as_bytes()));
    rows.link_text
        .push(arena_copy(first_or(&link_texts).as_bytes()));

    let alts = select_attr(frag, img_sel, "alt");
    let ds = select_attr(frag, img_sel, "data-src");
    let lz = select_attr(frag, img_sel, "data-lazy-src");
    let srcs = select_attr(frag, img_sel, "src");
    rows.img_present.push(flag(!alts.is_empty()));
    rows.img_alt.push(arena_copy(first_or(&alts).as_bytes()));
    let cover = preferred_at(0, (&ds, &lz, &srcs));
    rows.cover_raw.push(arena_copy(cover.as_bytes()));

    let tc = select_text(frag, P1_TITLE_SEL);
    rows.t_card_present.push(flag(!tc.is_empty()));
    rows.t_card.push(arena_copy(first_or(&tc).as_bytes()));
    let tl = select_text(frag, LATEST_TITLE_SEL);
    rows.t_latest_present.push(flag(!tl.is_empty()));
    rows.t_latest.push(arena_copy(first_or(&tl).as_bytes()));
    let ts = select_text(frag, SIDEBAR_TITLE_SEL);
    rows.t_side_present.push(flag(!ts.is_empty()));
    rows.t_side.push(arena_copy(first_or(&ts).as_bytes()));
    let tg = select_text(frag, LEGEND_TITLE_SEL);
    rows.t_legend_present.push(flag(!tg.is_empty()));
    rows.t_legend.push(arena_copy(first_or(&tg).as_bytes()));

    let cl_hrefs = select_attr(frag, CHAPTER_LINK_SEL, "href");
    let cl_nums = select_attr(frag, CHAPTER_LINK_SEL, "data-num");
    let cl_texts = select_text(frag, CHAPTER_LINK_SEL);
    rows.cl_present.push(flag(!cl_hrefs.is_empty()));
    rows.cl_href
        .push(arena_copy(first_or(&cl_hrefs).as_bytes()));
    rows.cl_data_num
        .push(arena_copy(first_or(&cl_nums).as_bytes()));
    rows.cl_text
        .push(arena_copy(first_or(&cl_texts).as_bytes()));

    let ne = select_text(frag, NUM_ELEM_SEL);
    rows.num_present.push(flag(!ne.is_empty()));
    rows.num_elem.push(arena_copy(first_or(&ne).as_bytes()));
}

pub(crate) fn extract_fragments(
    htmls: &StrList,
    page_url: &str,
    link_sel: &str,
    img_sel: &str,
    budget: &mut Budget,
) -> Rows {
    let mut rows = Rows::new(htmls.len());
    for i in 0..htmls.len() {
        let frag = parse_doc(htmls.get_str(i).as_bytes(), Some(page_url));
        budget.spend(1);
        extract_row(&mut rows, frag, link_sel, img_sel);
    }
    rows
}

// ─── Row -> DTO field builders (base chains verbatim) ───────────────────────

fn has(list: &StrList, i: usize) -> bool {
    list.get_str(i) == "1"
}

/// Pattern 1 card (parseMangaCards): slug via the inline rule; blank title
/// (present-but-blank element) SKIPS the row, exactly as the base.
pub(crate) fn build_p1(
    rows: &Rows,
    i: usize,
    base: &str,
) -> Option<(&'static str, &'static str, &'static str, &'static str)> {
    if !has(&rows.link_present, i) {
        return None;
    }
    let href = rows.link_href.get_str(i);
    let slug = slug_latest(href);
    if slug.is_empty() || slug == "manga" {
        return None;
    }
    let title: &'static str = if has(&rows.t_card_present, i) {
        clean_text(rows.t_card.get_str(i))
    } else if has(&rows.img_present, i) {
        clean_text(rows.img_alt.get_str(i))
    } else {
        let t = clean_text(rows.link_title.get_str(i));
        if t.is_empty() {
            slug
        } else {
            t
        }
    };
    if title.is_empty() {
        return None;
    }
    Some((
        slug,
        title,
        fix_cover(base, rows.cover_raw.get_str(i)),
        href,
    ))
}

/// Pattern 2 card (Lavascans legend-card): slugFromHref; title = img alt
/// (present-but-blank yields "" in the base — the WASM result validator
/// rejects blank titles, so the guest falls back to the slug; documented).
pub(crate) fn build_p2(
    rows: &Rows,
    i: usize,
    base: &str,
) -> Option<(&'static str, &'static str, &'static str, &'static str)> {
    if !has(&rows.link_present, i) {
        return None;
    }
    let href = rows.link_href.get_str(i);
    let slug = slug_from_href(href)?;
    let title: &'static str = if has(&rows.img_present, i) {
        clean_text(rows.img_alt.get_str(i))
    } else if has(&rows.t_legend_present, i) {
        clean_text(rows.t_legend.get_str(i))
    } else {
        slug
    };
    let title = if title.is_empty() { slug } else { title };
    Some((
        slug,
        title,
        fix_cover(base, rows.cover_raw.get_str(i)),
        href,
    ))
}

/// Pattern 3 card (StellarSaber sidebar `.listupd li`): slugFromHref;
/// title = link text, else img alt, else slug (blank results fall back to
/// the slug guest-side; see build_p2 note).
pub(crate) fn build_p3(
    rows: &Rows,
    i: usize,
    base: &str,
) -> Option<(&'static str, &'static str, &'static str, &'static str)> {
    if !has(&rows.link_present, i) {
        return None;
    }
    let href = rows.link_href.get_str(i);
    let slug = slug_from_href(href)?;
    let lt = clean_text(rows.link_text.get_str(i));
    let title: &'static str = if !lt.is_empty() {
        lt
    } else if has(&rows.img_present, i) {
        let a = clean_text(rows.img_alt.get_str(i));
        if a.is_empty() {
            slug
        } else {
            a
        }
    } else {
        slug
    };
    Some((
        slug,
        title,
        fix_cover(base, rows.cover_raw.get_str(i)),
        href,
    ))
}

/// Sidebar popular item (parsePopularManga): img AND link required; title
/// chain ends at the link title attribute (blank falls back to slug here —
/// validator-forced, see build_p2 note).
pub(crate) fn build_sidebar(
    rows: &Rows,
    i: usize,
    base: &str,
) -> Option<(&'static str, &'static str, &'static str, &'static str)> {
    if !has(&rows.link_present, i) || !has(&rows.img_present, i) {
        return None;
    }
    let href = rows.link_href.get_str(i);
    let slug = slug_latest(href);
    if slug.is_empty() {
        return None;
    }
    let title: &'static str = if has(&rows.t_side_present, i) {
        clean_text(rows.t_side.get_str(i))
    } else {
        clean_text(rows.link_title.get_str(i))
    };
    let title = if title.is_empty() { slug } else { title };
    Some((
        slug,
        title,
        fix_cover(base, rows.cover_raw.get_str(i)),
        href,
    ))
}

type LatestRow = (
    &'static str,
    &'static str,
    &'static str,
    &'static str,
    bool,
    &'static str,
    Option<&'static str>,
);

/// Latest-chapters row (parseLatestChapters): chapter number chain
/// chapterLink[data-num] -> chapterLink text -> card num element ->
/// last URL segment; rows with neither are skipped, as in the base.
pub(crate) fn build_latest(
    rows: &Rows,
    i: usize,
    base: &str,
    default_href: &'static str,
) -> Option<LatestRow> {
    if !has(&rows.link_present, i) {
        return None;
    }
    let href = if has(&rows.link_present, i) {
        rows.link_href.get_str(i)
    } else {
        default_href
    };
    let slug = slug_latest(href);
    if slug.is_empty() {
        return None;
    }
    let cover = fix_cover(base, rows.cover_raw.get_str(i));
    let title0: &'static str = if has(&rows.t_latest_present, i) {
        clean_text(rows.t_latest.get_str(i))
    } else {
        clean_text(rows.link_title.get_str(i))
    };
    let title = if title0.is_empty() { slug } else { title0 };

    let chapter_url: &'static str = if has(&rows.cl_present, i) {
        rows.cl_href.get_str(i)
    } else {
        href
    };
    if chapter_url.is_empty() {
        return None;
    }

    let num: Option<(bool, &'static str, Option<&'static str>)> = if has(&rows.cl_present, i) {
        match parse_full_num(rows.cl_data_num.get_str(i)) {
            Some((neg, int_part, frac_part, _)) => Some((neg, int_part, frac_part)),
            None => match first_num(rows.cl_text.get_str(i)) {
                Some((int_part, frac_part, _)) => Some((false, int_part, frac_part)),
                None => num_fallback(rows, i, chapter_url),
            },
        }
    } else {
        num_fallback(rows, i, chapter_url)
    };
    let (neg, int_part, frac_part) = num?;
    Some((slug, title, cover, chapter_url, neg, int_part, frac_part))
}

fn num_fallback(
    rows: &Rows,
    i: usize,
    chapter_url: &str,
) -> Option<(bool, &'static str, Option<&'static str>)> {
    if has(&rows.num_present, i) {
        if let Some((int_part, frac_part, _)) = first_num(rows.num_elem.get_str(i)) {
            return Some((false, int_part, frac_part));
        }
    }
    match crate::mr::last_segment_number_exact(chapter_url) {
        Some((neg, int_part, frac_part, _)) => Some((neg, int_part, frac_part)),
        None => None,
    }
}

pub(crate) fn collect_cards<F>(rows: &Rows, base: &str, mut build: F) -> Cards
where
    F: FnMut(
        &Rows,
        usize,
        &str,
    ) -> Option<(&'static str, &'static str, &'static str, &'static str)>,
{
    let mut cards = Cards::new(rows.len());
    let mut seen = StrList::new(rows.len());
    for i in 0..rows.len() {
        if let Some(item) = build(rows, i, base) {
            if seen_push(&mut seen, item.0) {
                cards.push(item.0, item.1, item.2, item.3);
            }
        }
    }
    cards
}

// ─── parseMangaCards (search/browse/genre/popular-fallback) ────────────────

/// Drops wrapper fragments that strictly contain a needle fragment
/// (e.g. a `.listupd .bs` parent whose only card content is its `.bsx`
/// child): the base's card-scoped reads on the parent and the child
/// coincide, and output de-duplicates by slug either way, so parsing the
/// child fragment alone yields the same DTOs — while fitting the
/// per-call document quota on pages whose union matches both wrappers
/// and children (hijala home: 112 union elements, 56 after pruning).
/// Fragments equal to a needle are kept; order is preserved.
/// Whitespace-insensitive containment: Jsoup's pretty-printed outerHTML
/// indents by nesting depth, so a child fragment's verbatim text differs
/// from its embedded form inside a parent (verified on hijala home:
/// verbatim containment prunes 0 of 112, normalised prunes 56). Stripping
/// all ASCII whitespace from both sides makes the embedded form match.
/// Whitespace-stripped copy of `s` in the bump arena. Callers comparing
/// many pairs must normalise each side ONCE and reuse (see
/// containing_pruned): re-normalising per comparison leaked ~2.6 KiB of
/// never-freed arena per pair (≈28 MiB over hijala home's 191×56 pairs)
/// and trapped the guest before distinct-set construction finished.
pub(crate) fn normalised_str(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = crate::arena_alloc(bytes.len() + 1);
    let mut w = 0usize;
    for &b in bytes {
        if !matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0B | 0x0C) {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
    }
    crate::str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

pub(crate) fn contains_normalised(hay: &str, needle: &str) -> bool {
    find_sub(normalised_str(hay), normalised_str(needle)).is_some()
}

pub(crate) fn containing_pruned(htmls: &StrList, needles: &StrList) -> StrList {
    // Normalise each needle once and each haystack once (see
    // normalised_str): per-pair normalisation leaked arena ~2.6 KiB/pair.
    let mut norm_needles = StrList::new(needles.len());
    for j in 0..needles.len() {
        norm_needles.push(normalised_str(needles.get_str(j)).as_bytes());
    }
    let mut out = StrList::new(htmls.len());
    for i in 0..htmls.len() {
        let h = htmls.get_str(i);
        let hn = normalised_str(h);
        let mut skip = false;
        for j in 0..needles.len() {
            let n = needles.get_str(j);
            if h != n && find_sub(hn, norm_needles.get_str(j)).is_some() {
                skip = true;
                break;
            }
        }
        if !skip {
            out.push(arena_copy(h.as_bytes()));
        }
    }
    out
}

pub(crate) fn parse_manga_cards(
    doc: i32,
    base: &str,
    page_url: &str,
    budget: &mut Budget,
) -> Cards {
    // Pattern 1 — standard MangaReader `.bsx` cards. Wrapper elements
    // (`.listupd .bs` parents wrapping a `.bsx` child) are pruned before
    // fragment extraction so the exact scoped path fits the document
    // budget; see containing_pruned.
    let union_htmls = select_html(doc, union_sel(P1_PARTS));
    let bsx_htmls = select_html(doc, ".bsx");
    let htmls1 = containing_pruned(&union_htmls, &bsx_htmls);
    if !htmls1.is_empty() {
        if budget.can(htmls1.len()) {
            let rows = extract_fragments(&htmls1, page_url, "a[href]", "img", budget);
            let cards = collect_cards(&rows, base, build_p1);
            if !cards.slugs.is_empty() {
                return cards;
            }
        } else {
            let cards = parse_p1_parallel(doc, base, htmls1.len());
            if !cards.slugs.is_empty() {
                return cards;
            }
        }
    }
    // Pattern 2 — Lavascans legend cards (only when Pattern 1 yielded none).
    let htmls2 = select_html(doc, "article.legend-card");
    if !htmls2.is_empty() {
        if budget.can(htmls2.len()) {
            let rows = extract_fragments(
                &htmls2,
                page_url,
                "a.legend-poster[href*='/manga/']",
                "img.legend-img, img",
                budget,
            );
            let cards = collect_cards(&rows, base, build_p2);
            if !cards.slugs.is_empty() {
                return cards;
            }
        } else {
            let cards = parse_p2_parallel(doc, base, htmls2.len());
            if !cards.slugs.is_empty() {
                return cards;
            }
        }
    }
    // Pattern 3 — StellarSaber sidebar list items.
    let htmls3 = select_html(doc, union_sel(P3_PARTS));
    if !htmls3.is_empty() {
        let cards3 = if budget.can(htmls3.len()) {
            let rows = extract_fragments(
                &htmls3,
                page_url,
                "a.series[href*='/manga/'], a[href*='/manga/']",
                "img.ts-post-image, img",
                budget,
            );
            collect_cards(&rows, base, build_p3)
        } else {
            parse_p3_parallel(doc, base, htmls3.len())
        };
        if !cards3.slugs.is_empty() {
            return cards3;
        }
    }
    // Pattern 4 — FlavoUr home/archive cards (`a.card`, live-verified
    // 2026-12-14 on stellarsaber home: anchor cards in scroll rows with
    // `.card__title` + CDN covers). Fragment-scoped extraction with the
    // Pattern-1 builder chain (title now includes `.card__title`).
    let htmls4 = select_html(doc, "a.card[href*='/manga/']");
    if !htmls4.is_empty() {
        if budget.can(htmls4.len()) {
            let rows = extract_fragments(&htmls4, page_url, "a[href*='/manga/']", "img", budget);
            return collect_cards(&rows, base, build_p1);
        }
        return crate::parallel::parse_p4_parallel(doc, base, htmls4.len());
    }
    Cards::new(0)
}

// ─── Writers ────────────────────────────────────────────────────────────────

pub(crate) fn write_card(
    w: &mut Writer,
    first: bool,
    prefix: &str,
    slug: &str,
    title: &str,
    cover: &str,
    url: &str,
) {
    if !first {
        w.push(b',');
    }
    let id = arena_concat(&[prefix, "_", slug]);
    w.s("{\"id\":");
    w.quoted(id);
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

pub(crate) fn write_cards_range(
    w: &mut Writer,
    cards: &Cards,
    prefix: &str,
    start: usize,
    end: usize,
) {
    for i in start..end {
        write_card(
            w,
            i == start,
            prefix,
            cards.slugs.get_str(i),
            cards.titles.get_str(i),
            cards.covers.get_str(i),
            cards.urls.get_str(i),
        );
    }
}
