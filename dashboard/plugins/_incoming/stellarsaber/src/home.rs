// Home assembly: latest + popular over one shared fragment set (see
// grid.rs for the extraction machinery and README.md for the budget
// rules). Popular mirrors parsePopularManga -> parseMangaCards:
// sidebar cards when built non-empty, else Patterns 1 -> 2 -> 3 (each
// take(10) at the parse layer, as in the base).

use crate::arena_copy;
use crate::grid::{
    build_latest, build_p1, build_p2, build_p3, build_sidebar, collect_cards, containing_pruned,
    extract_fragments, normalised_str, seen_push, union_sel, Budget, Cards, Latest, Rows,
    LATEST_PARTS, P1_PARTS, P3_PARTS, SIDEBAR_PARTS,
};
use crate::host::select_html;
use crate::json::StrList;
use crate::parallel::{
    parse_latest_parallel, parse_p1_parallel, parse_p2_parallel, parse_p3_parallel,
    parse_sidebar_parallel, pattern23_parallel,
};

/// Patterns 2 -> 3 for the home popular fallback (parseMangaCards tail),
/// fragment-scoped while the document budget allows.
fn pattern23_cards(doc: i32, base: &str, page_url: &str, budget: &mut Budget) -> Cards {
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
                return take_cards(&cards, 10);
            }
        } else {
            let cards = parse_p2_parallel(doc, base, htmls2.len());
            if !cards.slugs.is_empty() {
                return take_cards(&cards, 10);
            }
        }
    }
    let htmls3 = select_html(doc, union_sel(P3_PARTS));
    if !htmls3.is_empty() {
        if budget.can(htmls3.len()) {
            let rows = extract_fragments(
                &htmls3,
                page_url,
                "a.series[href*='/manga/'], a[href*='/manga/']",
                "img.ts-post-image, img",
                budget,
            );
            let cards = collect_cards(&rows, base, build_p3);
            if !cards.slugs.is_empty() {
                return take_cards(&cards, 10);
            }
        } else {
            let cards = parse_p3_parallel(doc, base, htmls3.len());
            if !cards.slugs.is_empty() {
                return take_cards(&cards, 10);
            }
        }
    }
    // Pattern 4 — FlavoUr `a.card` home cards (featured/trending source
    // on stellarsaber live home; see grid.rs Pattern 4).
    let htmls4 = select_html(doc, "a.card[href*='/manga/']");
    if !htmls4.is_empty() {
        if budget.can(htmls4.len()) {
            let rows = extract_fragments(&htmls4, page_url, "a[href*='/manga/']", "img", budget);
            let cards = collect_cards(&rows, base, build_p1);
            return take_cards(&cards, 10);
        }
        let cards = crate::parallel::parse_p4_parallel(doc, base, htmls4.len());
        return take_cards(&cards, 10);
    }
    Cards::new(0)
}

// ─── Home: latest + popular over one shared fragment set ───────────────────

pub(crate) struct HomeRows {
    pub(crate) latest: Latest,
    pub(crate) popular: Cards,
}

fn latest_from_rows(rows: &Rows, idxs: &StrList, base: &str) -> Latest {
    let mut latest = Latest::new(idxs.len());
    let mut seen = StrList::new(idxs.len());
    for k in 0..idxs.len() {
        let raw = idxs.get_str(k);
        if raw == "X" {
            continue;
        }
        let i: usize = raw
            .bytes()
            .fold(0usize, |a, b| a * 10 + (b - b'0') as usize);
        if let Some(row) = build_latest(rows, i, base, "") {
            if seen_push(&mut seen, row.0) {
                latest.push(row.0, row.1, row.2, row.3, row.4, row.5, row.6);
            }
        }
    }
    latest
}

fn cards_from_rows<F>(rows: &Rows, idxs: &StrList, base: &str, mut build: F) -> Cards
where
    F: FnMut(
        &Rows,
        usize,
        &str,
    ) -> Option<(&'static str, &'static str, &'static str, &'static str)>,
{
    let mut cards = Cards::new(idxs.len());
    let mut seen = StrList::new(idxs.len());
    for k in 0..idxs.len() {
        let raw = idxs.get_str(k);
        if raw == "X" {
            continue;
        }
        let i: usize = raw
            .bytes()
            .fold(0usize, |a, b| a * 10 + (b - b'0') as usize);
        if let Some(item) = build(rows, i, base) {
            if seen_push(&mut seen, item.0) {
                cards.push(item.0, item.1, item.2, item.3);
            }
        }
    }
    cards
}

fn idx_list(htmls: &StrList, distinct: &StrList, needles: &StrList) -> StrList {
    // Normalised needles once (arena-leak note in grid.rs normalised_str).
    let mut norm_needles = StrList::new(needles.len());
    for j in 0..needles.len() {
        norm_needles.push(normalised_str(needles.get_str(j)).as_bytes());
    }
    let mut out = StrList::new(htmls.len());
    for i in 0..htmls.len() {
        let h = htmls.get_str(i);
        let mut pos: Option<usize> = None;
        for d in 0..distinct.len() {
            if distinct.get_str(d) == h {
                pos = Some(d);
                break;
            }
        }
        if pos.is_none() {
            // Pruned wrapper (e.g. a swiper slide / .bs parent): reuse the
            // row of the contained `.bsx` needle fragment. Normalised
            // needles are precomputed once in idx_list (see grid.rs
            // normalised_str arena note); hn is computed once per html.
            let hn = normalised_str(h);
            for j in 0..needles.len() {
                let n = needles.get_str(j);
                if crate::helpers::find_sub(hn, norm_needles.get_str(j)).is_some() {
                    for d in 0..distinct.len() {
                        if distinct.get_str(d) == n {
                            pos = Some(d);
                            break;
                        }
                    }
                    break;
                }
            }
        }
        let pos = match pos {
            Some(p) => p,
            None => {
                out.push(arena_copy(b"X"));
                continue;
            }
        };
        // Decimal row index as bytes (small counts; arena-copied).
        let mut buf = [0u8; 8];
        let mut n = pos;
        let mut w = 8usize;
        if n == 0 {
            w = 7;
            buf[w] = b'0';
        }
        while n > 0 {
            w -= 1;
            buf[w] = b'0' + (n % 10) as u8;
            n /= 10;
        }
        out.push(arena_copy(&buf[w..]));
    }
    out
}

pub(crate) fn parse_home(doc: i32, base: &str, page_url: &str, budget: &mut Budget) -> HomeRows {
    let latest_htmls = select_html(doc, union_sel(LATEST_PARTS));
    let p1_htmls = select_html(doc, union_sel(P1_PARTS));
    let side_htmls = select_html(doc, union_sel(SIDEBAR_PARTS));
    let side_present = !side_htmls.is_empty();

    // Distinct fragment set across latest + Pattern 1 (+ sidebar when the
    // sidebar selector matched anything — otherwise popular reuses cards).
    // Wrapper fragments containing a `.bsx` needle are pruned (grid.rs
    // containing_pruned) so the exact fragment path fits the document
    // budget on wrapper-heavy pages; idx_list maps pruned wrappers back
    // to their contained needle row.
    let needles = select_html(doc, ".bsx");
    let mut distinct = StrList::new(latest_htmls.len() + p1_htmls.len() + side_htmls.len());
    let latest_kept = containing_pruned(&latest_htmls, &needles);
    for i in 0..latest_kept.len() {
        seen_push(&mut distinct, latest_kept.get_str(i));
    }
    let p1_kept = containing_pruned(&p1_htmls, &needles);
    for i in 0..p1_kept.len() {
        seen_push(&mut distinct, p1_kept.get_str(i));
    }
    if side_present {
        let side_kept = containing_pruned(&side_htmls, &needles);
        for i in 0..side_kept.len() {
            seen_push(&mut distinct, side_kept.get_str(i));
        }
    }

    crate::host::log_line("info", "home: distinct built");
    if budget.can(distinct.len()) {
        let rows = extract_fragments(&distinct, page_url, "a[href]", "img", budget);
        crate::host::log_line("info", "home: fragments extracted");
        let latest_idx = idx_list(&latest_htmls, &distinct, &needles);
        let latest = latest_from_rows(&rows, &latest_idx, base);
        let p1_idx = idx_list(&p1_htmls, &distinct, &needles);
        let p1_cards = cards_from_rows(&rows, &p1_idx, base, build_p1);
        // Popular fallback chain mirrors parsePopularManga -> parseMangaCards:
        // sidebar (when built non-empty) else Patterns 1 -> 2 -> 3.
        let mut popular: Option<Cards> = None;
        if side_present {
            let side_idx = idx_list(&side_htmls, &distinct, &needles);
            let side_cards = cards_from_rows(&rows, &side_idx, base, build_sidebar);
            if !side_cards.slugs.is_empty() {
                popular = Some(take_cards(&side_cards, 10));
            }
        }
        if popular.is_none() {
            if !p1_cards.slugs.is_empty() {
                popular = Some(take_cards(&p1_cards, 10));
            } else {
                popular = Some(pattern23_cards(doc, base, page_url, budget));
            }
        }
        return HomeRows {
            latest,
            popular: popular.unwrap_or_else(|| Cards::new(0)),
        };
    }

    // Parallel fallback (oversized home page — see README).
    let latest = parse_latest_parallel(doc, base, latest_htmls.len());
    let p1_cards = parse_p1_parallel(doc, base, p1_htmls.len());
    let mut popular: Option<Cards> = None;
    if side_present {
        let side_cards = parse_sidebar_parallel(doc, base, side_htmls.len());
        if !side_cards.slugs.is_empty() {
            popular = Some(take_cards(&side_cards, 10));
        }
    }
    if popular.is_none() {
        popular = Some(if p1_cards.slugs.is_empty() {
            pattern23_parallel(doc, base)
        } else {
            take_cards(&p1_cards, 10)
        });
    }
    HomeRows {
        latest,
        popular: popular.unwrap_or_else(|| Cards::new(0)),
    }
}

pub(crate) fn take_cards(cards: &Cards, n: usize) -> Cards {
    let m = core::cmp::min(cards.len(), n);
    let mut out = Cards::new(m);
    for i in 0..m {
        out.push(
            cards.slugs.get_str(i),
            cards.titles.get_str(i),
            cards.covers.get_str(i),
            cards.urls.get_str(i),
        );
    }
    out
}
