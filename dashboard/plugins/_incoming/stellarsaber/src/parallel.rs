// Doc-wide parallel-list fallbacks for card parsing (see grid.rs header
// and README.md alignment limits). Used only when a page's card count
// would exceed the per-call document quota for fragment re-parses.

use crate::grid::{
    seen_push, suffixed, suffixed_union, union_sel, Cards, Latest, LATEST_PARTS, P1_PARTS,
    P3_PARTS, SIDEBAR_PARTS,
};
use crate::helpers::{
    clean_text, first_num, fix_cover, parse_full_num, preferred_at, slug_from_href,
};
use crate::host::{select_attr, select_html, select_text};
use crate::json::StrList;
use crate::mr::slug_latest;

// ─── Parallel fallbacks (doc-wide lists; see README alignment limits) ──────

pub(crate) fn parse_p1_parallel(doc: i32, base: &str, count: usize) -> Cards {
    let link_sel = suffixed_union(P1_PARTS, &[" a[href]"]);
    let links = select_attr(doc, link_sel, "href");
    let link_titles = select_attr(doc, link_sel, "title");
    let img_sel = suffixed(P1_PARTS, " img");
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    let img_alts = select_attr(doc, img_sel, "alt");
    // NB: the base's `.bigor .tt` alternative is dropped here — its matches
    // are a subset of the `.tt` suffix's (Jsoup de-duplicates union
    // members), and keeping it pushed this selector past the bridge's
    // 500-char cap (548 chars), which refuses the whole select.
    let tsel = suffixed_union(
        P1_PARTS,
        &[" .tt", " h3 a", " .entry-title", " .post-title a"],
    );
    let t_elems = select_text(doc, tsel);
    let mut cards = Cards::new(count);
    let mut seen = StrList::new(count);
    let (mut lc, mut ic, mut tc) = (0usize, 0usize, 0usize);
    for _ in 0..count {
        if lc >= links.len() {
            break;
        }
        let href = links.get_str(lc);
        let link_title = link_titles.get_str(lc);
        lc += 1;
        let slug = slug_latest(href);
        let img_ok = ic < img_alts.len();
        // Consume one img slot per card (uniform-card assumption).
        let cover = fix_cover(base, preferred_at(ic, (&img_ds, &img_lz, &img_srcs)));
        let alt = img_alts.get_str(ic);
        ic += 1;
        if slug.is_empty() || slug == "manga" {
            continue;
        }
        let title: &'static str = if tc < t_elems.len() {
            let t = clean_text(t_elems.get_str(tc));
            tc += 1;
            t
        } else if img_ok {
            clean_text(alt)
        } else {
            let t = clean_text(link_title);
            if t.is_empty() {
                slug
            } else {
                t
            }
        };
        if title.is_empty() {
            continue;
        }
        if seen_push(&mut seen, slug) {
            cards.push(slug, title, cover, href);
        }
    }
    cards
}

pub(crate) fn parse_p2_parallel(doc: i32, base: &str, count: usize) -> Cards {
    let link_sel = "article.legend-card a.legend-poster[href*='/manga/']";
    let links = select_attr(doc, link_sel, "href");
    let img_sel = "article.legend-card img.legend-img, article.legend-card img";
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    let img_alts = select_attr(doc, img_sel, "alt");
    let gt = select_text(
        doc,
        "article.legend-card .legend-info h3, article.legend-card .legend-title",
    );
    let mut cards = Cards::new(count);
    let mut seen = StrList::new(count);
    let (mut lc, mut ic, mut gc) = (0usize, 0usize, 0usize);
    for _ in 0..count {
        if lc >= links.len() {
            break;
        }
        let href = links.get_str(lc);
        lc += 1;
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => {
                ic += 1;
                continue;
            }
        };
        let cover = fix_cover(base, preferred_at(ic, (&img_ds, &img_lz, &img_srcs)));
        let title: &'static str = if ic < img_alts.len() {
            clean_text(img_alts.get_str(ic))
        } else if gc < gt.len() {
            let t = clean_text(gt.get_str(gc));
            gc += 1;
            t
        } else {
            slug
        };
        ic += 1;
        let title = if title.is_empty() { slug } else { title };
        if seen_push(&mut seen, slug) {
            cards.push(slug, title, cover, href);
        }
    }
    cards
}

pub(crate) fn parse_p3_parallel(doc: i32, base: &str, count: usize) -> Cards {
    let link_sel = suffixed_union(
        P3_PARTS,
        &[" a.series[href*='/manga/']", " a[href*='/manga/']"],
    );
    let links = select_attr(doc, link_sel, "href");
    let link_texts = select_text(doc, link_sel);
    let img_sel = suffixed_union(P3_PARTS, &[" img.ts-post-image", " img"]);
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    let img_alts = select_attr(doc, img_sel, "alt");
    let mut cards = Cards::new(count);
    let mut seen = StrList::new(count);
    let (mut lc, mut ic) = (0usize, 0usize);
    for _ in 0..count {
        if lc >= links.len() {
            break;
        }
        let href = links.get_str(lc);
        let ltext = link_texts.get_str(lc);
        lc += 1;
        let slug = match slug_from_href(href) {
            Some(s) => s,
            None => {
                ic += 1;
                continue;
            }
        };
        let cover = fix_cover(base, preferred_at(ic, (&img_ds, &img_lz, &img_srcs)));
        let alt = img_alts.get_str(ic);
        ic += 1;
        let lt = clean_text(ltext);
        let title: &'static str = if !lt.is_empty() {
            lt
        } else {
            let a = clean_text(alt);
            if a.is_empty() {
                slug
            } else {
                a
            }
        };
        if seen_push(&mut seen, slug) {
            cards.push(slug, title, cover, href);
        }
    }
    cards
}

/// FlavoUr `a.card` anchors: the card IS the anchor, so href/title/img
/// lists are index-aligned by construction (one title + one img per
/// card on the live home page); the Pattern-1 title chain applies.
pub(crate) fn parse_p4_parallel(doc: i32, base: &str, count: usize) -> Cards {
    let card_sel = "a.card[href*='/manga/']";
    let links = select_attr(doc, card_sel, "href");
    let link_titles = select_attr(doc, card_sel, "title");
    let img_sel = "a.card[href*='/manga/'] img";
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    let img_alts = select_attr(doc, img_sel, "alt");
    let titles = select_text(doc, "a.card[href*='/manga/'] .card__title");
    let mut cards = Cards::new(count);
    let mut seen = StrList::new(count);
    for i in 0..links.len() {
        let href = links.get_str(i);
        let slug = crate::mr::slug_latest(href);
        if slug.is_empty() || slug == "manga" {
            continue;
        }
        let cover = fix_cover(base, preferred_at(i, (&img_ds, &img_lz, &img_srcs)));
        let title: &'static str = if i < titles.len() {
            clean_text(titles.get_str(i))
        } else if i < img_alts.len() {
            clean_text(img_alts.get_str(i))
        } else {
            let t = clean_text(link_titles.get_str(i));
            if t.is_empty() {
                slug
            } else {
                t
            }
        };
        if title.is_empty() {
            continue;
        }
        if seen_push(&mut seen, slug) {
            cards.push(slug, title, cover, href);
        }
    }
    cards
}

pub(crate) fn parse_latest_parallel(doc: i32, base: &str, count: usize) -> Latest {
    let link_sel = suffixed_union(LATEST_PARTS, &[" a[href]"]);
    let links = select_attr(doc, link_sel, "href");
    let link_titles = select_attr(doc, link_sel, "title");
    let img_sel = suffixed(LATEST_PARTS, " img");
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    let tsel = suffixed_union(LATEST_PARTS, &[" .tt", " .bigor .adds .epxs"]);
    let t_elems = select_text(doc, tsel);
    let cl_sel = suffixed_union(
        LATEST_PARTS,
        &[
            " a[href*='chapter']",
            " .chapter-item a[href]",
            " .eplast a[href]",
        ],
    );
    let cl_hrefs = select_attr(doc, cl_sel, "href");
    let cl_nums = select_attr(doc, cl_sel, "data-num");
    let cl_texts = select_text(doc, cl_sel);
    let nsel = suffixed_union(LATEST_PARTS, &[" .epxs", " .chapternum", " .ch-num"]);
    let num_elems = select_text(doc, nsel);

    let mut latest = Latest::new(count);
    let mut seen = StrList::new(count);
    let (mut lc, mut ic, mut tc, mut cc, mut nc) = (0usize, 0usize, 0usize, 0usize, 0usize);
    for _ in 0..count {
        if lc >= links.len() {
            break;
        }
        let href = links.get_str(lc);
        let link_title = link_titles.get_str(lc);
        lc += 1;
        let slug = slug_latest(href);
        let cover = fix_cover(base, preferred_at(ic, (&img_ds, &img_lz, &img_srcs)));
        ic += 1;
        if slug.is_empty() {
            continue;
        }
        let title0: &'static str = if tc < t_elems.len() {
            // Title element consumption is per-card in the uniform case;
            // cards without one shift later titles (documented).
            let t = clean_text(t_elems.get_str(tc));
            tc += 1;
            t
        } else {
            clean_text(link_title)
        };
        let title = if title0.is_empty() { slug } else { title0 };
        // Chapter link: consumed only when this card's cursor slots remain;
        // presence is assumed when the chapter-link lists are non-empty.
        let chapter_url: &'static str = if cc < cl_hrefs.len() {
            let (u, dnum, txt) = (
                cl_hrefs.get_str(cc),
                cl_nums.get_str(cc),
                cl_texts.get_str(cc),
            );
            cc += 1;
            nc += 1;
            let num = match parse_full_num(dnum) {
                Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
                None => match first_num(txt) {
                    Some((ip, fp, _)) => Some((false, ip, fp)),
                    None => match first_num(num_elems.get_str(nc - 1)) {
                        Some((ip, fp, _)) => Some((false, ip, fp)),
                        None => match crate::mr::last_segment_number_exact(u) {
                            Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
                            None => None,
                        },
                    },
                },
            };
            match num {
                Some((neg, ip, fp)) => {
                    if seen_push(&mut seen, slug) {
                        latest.push(slug, title, cover, u, neg, ip, fp);
                    }
                    continue;
                }
                None => continue,
            }
        } else {
            let num = match first_num(num_elems.get_str(nc)) {
                Some((ip, fp, _)) => {
                    nc += 1;
                    Some((false, ip, fp))
                }
                None => match crate::mr::last_segment_number_exact(href) {
                    Some((neg, ip, fp, _)) => Some((neg, ip, fp)),
                    None => None,
                },
            };
            match num {
                Some((neg, ip, fp)) => {
                    if seen_push(&mut seen, slug) {
                        latest.push(slug, title, cover, href, neg, ip, fp);
                    }
                    continue;
                }
                None => continue,
            }
        };
        #[allow(unreachable_code)]
        {
            let _ = chapter_url;
        }
    }
    latest
}

pub(crate) fn parse_sidebar_parallel(doc: i32, base: &str, count: usize) -> Cards {
    let link_sel = suffixed(SIDEBAR_PARTS, " a[href]");
    let links = select_attr(doc, link_sel, "href");
    let link_titles = select_attr(doc, link_sel, "title");
    let img_sel = suffixed(SIDEBAR_PARTS, " img");
    let img_ds = select_attr(doc, img_sel, "data-src");
    let img_lz = select_attr(doc, img_sel, "data-lazy-src");
    let img_srcs = select_attr(doc, img_sel, "src");
    // Reduced part set (the full SIDEBAR_PARTS union × 4 title suffixes
    // exceeds the bridge 500-char selector cap; `.popular-item-wrap` alone
    // covers the widget/sidebar-nested alternatives, Jsoup de-duplicates).
    let tsel = suffixed_union(
        &[".popular-item-wrap", ".serieslist.pop li"],
        &[" .post-title a", " .popular-title", " h3 a", " h2 a"],
    );
    let t_elems = select_text(doc, tsel);
    let mut cards = Cards::new(count);
    let mut seen = StrList::new(count);
    let (mut lc, mut ic, mut tc) = (0usize, 0usize, 0usize);
    for _ in 0..count {
        if lc >= links.len() {
            break;
        }
        let href = links.get_str(lc);
        let link_title = link_titles.get_str(lc);
        lc += 1;
        let slug = slug_latest(href);
        let has_img = ic < img_ds.len() || ic < img_lz.len() || ic < img_srcs.len();
        let cover = fix_cover(base, preferred_at(ic, (&img_ds, &img_lz, &img_srcs)));
        ic += 1;
        if slug.is_empty() || !has_img {
            continue;
        }
        let title0: &'static str = if tc < t_elems.len() {
            let t = clean_text(t_elems.get_str(tc));
            tc += 1;
            t
        } else {
            clean_text(link_title)
        };
        let title = if title0.is_empty() { slug } else { title0 };
        if seen_push(&mut seen, slug) {
            cards.push(slug, title, cover, href);
        }
    }
    cards
}

pub(crate) fn pattern23_parallel(doc: i32, base: &str) -> Cards {
    let htmls2 = select_html(doc, "article.legend-card");
    if !htmls2.is_empty() {
        let cards = parse_p2_parallel(doc, base, htmls2.len());
        if !cards.slugs.is_empty() {
            return crate::home::take_cards(&cards, 10);
        }
    }
    let htmls3 = select_html(doc, union_sel(P3_PARTS));
    if !htmls3.is_empty() {
        let cards = parse_p3_parallel(doc, base, htmls3.len());
        if !cards.slugs.is_empty() {
            return crate::home::take_cards(&cards, 10);
        }
    }
    let htmls4 = select_html(doc, "a.card[href*='/manga/']");
    if !htmls4.is_empty() {
        let cards = parse_p4_parallel(doc, base, htmls4.len());
        return crate::home::take_cards(&cards, 10);
    }
    Cards::new(0)
}
