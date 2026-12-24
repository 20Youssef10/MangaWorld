// Manga-grid parsing shared by search/browse and the home fallback (the builtin's
// `parseMangaGrid`): the `.listupd .bsx` branch first; only when it yields
// nothing, the home-box branch merged with the series-list branch; when
// those also yield nothing, the `.tx-card` search-results branch (live
// fareeqx.com 2026-12-19 — /search renders tx-cards, not bsx/box markup).
// Per-card fields come from doc-wide parallel lists aligned by index
// (see README.md "Alignment" — the host select surface has no scoping).

use crate::helpers::{
    clean_text, encode_for_url, first_num, replace_all, slug_after_series, to_static,
};
use crate::host::{select_attr, select_text};
use crate::json::{StrList, Writer};
use crate::{arena_concat, arena_copy};

pub(crate) const BOX_SEL: &str = ".box:has(.imgu a[href*='/series/']):has(.info h3)";

/// Columnar grid items (all lists index-aligned; `latest_ints == ""` means
/// the builtin left `latestChapter` null).
pub(crate) struct GridItems {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) urls: StrList,
    pub(crate) statuses: StrList,
    pub(crate) types: StrList,
    pub(crate) latest_ints: StrList,
}

impl GridItems {
    fn new(cap: usize) -> Self {
        GridItems {
            slugs: StrList::new(cap),
            titles: StrList::new(cap),
            covers: StrList::new(cap),
            urls: StrList::new(cap),
            statuses: StrList::new(cap),
            types: StrList::new(cap),
            latest_ints: StrList::new(cap),
        }
    }

    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }

    fn push(
        &mut self,
        slug: &str,
        title: &str,
        cover: &str,
        url: &str,
        status: &str,
        type_: &str,
        latest_int: &str,
    ) {
        self.slugs.push(arena_copy(slug.as_bytes()));
        self.titles.push(arena_copy(title.as_bytes()));
        self.covers.push(arena_copy(cover.as_bytes()));
        self.urls.push(arena_copy(url.as_bytes()));
        self.statuses.push(arena_copy(status.as_bytes()));
        self.types.push(arena_copy(type_.as_bytes()));
        self.latest_ints.push(arena_copy(latest_int.as_bytes()));
    }
}

fn dedup_by_url(items: &GridItems) -> GridItems {
    let mut out = GridItems::new(items.len());
    let mut seen = StrList::new(items.len());
    for i in 0..items.len() {
        let url = items.urls.get_str(i);
        if seen_push(&mut seen, url) {
            out.push(
                items.slugs.get_str(i),
                items.titles.get_str(i),
                items.covers.get_str(i),
                url,
                items.statuses.get_str(i),
                items.types.get_str(i),
                items.latest_ints.get_str(i),
            );
        }
    }
    out
}

/// True when `v` was not present (and is now recorded).
pub(crate) fn seen_push(seen: &mut StrList, v: &str) -> bool {
    for i in 0..seen.len() {
        if seen.get_str(i) == v {
            return false;
        }
    }
    seen.push(arena_copy(v.as_bytes()));
    true
}

/// Writes one MangaItem JSON object. `latest_int` empty omits the field
/// (the builtin's null); status/type are emitted raw (the host validator
/// applies `MangaStatus.from`/`MangaType.from`, as the builtin does).
pub(crate) fn write_item(
    w: &mut Writer,
    first: bool,
    slug: &str,
    title: &str,
    cover: &str,
    base: &str,
    status: &str,
    type_: &str,
    latest_int: &str,
    url: &str,
) {
    if !first {
        w.push(b',');
    }
    let id = arena_concat(&["olympus_", slug]);
    w.s("{\"id\":");
    w.quoted(id);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(crate::helpers::fix_cover(base, cover));
    if !status.is_empty() {
        w.s(",\"status\":");
        w.quoted(status);
    }
    if !type_.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_);
    }
    if !latest_int.is_empty() {
        w.s(",\"latestChapter\":");
        w.s(latest_int);
    }
    w.s(",\"url\":");
    w.quoted(url);
    w.push(b'}');
}

/// Sub-selector lists for one card container selector, doc-wide.
struct CardLists {
    links: StrList,
    srcs: StrList,
    alts: StrList,
    tts: StrList,
    h3s: StrList,
    statuses: StrList,
    types: StrList,
}

fn card_lists(doc: i32, sel: &str) -> CardLists {
    CardLists {
        links: select_attr(doc, arena_concat(&[sel, " a[href*='/series/']"]), "href"),
        srcs: select_attr(doc, arena_concat(&[sel, " img"]), "src"),
        alts: select_attr(doc, arena_concat(&[sel, " img"]), "alt"),
        tts: select_text(doc, arena_concat(&[sel, " .tt"])),
        h3s: select_text(doc, arena_concat(&[sel, " h3"])),
        statuses: select_text(doc, arena_concat(&[sel, " .status"])),
        types: select_text(doc, arena_concat(&[sel, " .type"])),
    }
}

pub(crate) fn parse_grid(doc: i32) -> GridItems {
    // ── Branch A: .listupd cards (builtin selector
    // ".listupd .bsx, .listupd .bs"; the .bs wrapper duplicates each
    // .bsx card in the union and is removed by distinctBy{url} there, so
    // the guest reads .bsx when present and falls back to a lone .bs).
    let bsx_count = select_attr(doc, ".listupd .bsx", "class").len();
    let sel: &'static str = if bsx_count > 0 {
        ".listupd .bsx"
    } else {
        ".listupd .bs"
    };
    let lists = card_lists(doc, sel);
    let mut items = GridItems::new(lists.links.len());
    for i in 0..lists.links.len() {
        let href = lists.links.get_str(i);
        let slug = slug_after_series(href);
        if slug.is_empty() {
            continue;
        }
        // Title: .tt, else h3, else img alt (builtin chain).
        let (title_raw, from_alt) = if i < lists.tts.len() {
            (lists.tts.get_str(i), false)
        } else if i < lists.h3s.len() {
            (lists.h3s.get_str(i), false)
        } else if i < lists.alts.len() {
            (lists.alts.get_str(i), true)
        } else {
            continue;
        };
        let title = clean_text(title_raw);
        if from_alt && title.is_empty() {
            continue;
        }
        let cover = if i < lists.srcs.len() {
            encode_for_url(replace_all(lists.srcs.get_str(i), "thumbnail_", ""))
        } else {
            ""
        };
        let status = if i < lists.statuses.len() {
            clean_text(lists.statuses.get_str(i))
        } else {
            ""
        };
        let type_ = if i < lists.types.len() {
            clean_text(lists.types.get_str(i))
        } else {
            ""
        };
        items.push(slug, title, cover, href, status, type_, "");
    }
    if items.len() > 0 {
        return dedup_by_url(&items);
    }

    // ── Branch B1: home-style boxes (builtin fallback, merged with B2).
    let mut merged = GridItems::new(64);
    let box_count = select_attr(doc, BOX_SEL, "class").len();
    let titles = select_text(doc, arena_concat(&[BOX_SEL, " .info h3"]));
    let links = select_attr(
        doc,
        arena_concat(&[BOX_SEL, " .imgu a[href*='/series/']"]),
        "href",
    );
    let srcs = select_attr(doc, arena_concat(&[BOX_SEL, " .imgu img"]), "src");
    let ch_hrefs = select_attr(
        doc,
        arena_concat(&[BOX_SEL, " .info a[href*='/series/']"]),
        "href",
    );
    let ch_texts = select_text(doc, arena_concat(&[BOX_SEL, " .info a[href*='/series/']"]));
    let mut cursor = 0usize;
    for i in 0..box_count {
        if i >= srcs.len() || i >= links.len() || i >= titles.len() {
            continue;
        }
        let href = links.get_str(i);
        let slug = slug_after_series(href);
        if slug.is_empty() {
            continue;
        }
        // First chapter anchor for this slug at/after the cursor (the
        // builtin's per-box firstOrNull over .info anchors).
        let needle = arena_concat(&["/series/", slug, "/"]);
        let mut latest_int: &'static str = "";
        let mut j = cursor;
        while j < ch_hrefs.len() {
            if ch_hrefs.get_str(j).contains(needle) {
                if let Some((int_part, _, _)) = first_num(ch_texts.get_str(j)) {
                    let t = int_part.trim_start_matches('0');
                    latest_int = if t.is_empty() { "0" } else { to_static(t) };
                }
                cursor = j + 1;
                break;
            }
            j += 1;
        }
        merged.push(
            slug,
            clean_text(titles.get_str(i)),
            encode_for_url(srcs.get_str(i)),
            href,
            "",
            "",
            latest_int,
        );
    }

    // ── Branch B2: series-list cards (.listupd .bsx, img required,
    // title .tt else alt; blank alt skips — builtin seriesListStyle).
    let lists2 = card_lists(doc, ".listupd .bsx");
    for i in 0..lists2.links.len() {
        if i >= lists2.srcs.len() {
            continue;
        }
        let href = lists2.links.get_str(i);
        let slug = slug_after_series(href);
        if slug.is_empty() {
            continue;
        }
        let (title_raw, from_alt) = if i < lists2.tts.len() {
            (lists2.tts.get_str(i), false)
        } else if i < lists2.alts.len() {
            (lists2.alts.get_str(i), true)
        } else {
            continue;
        };
        let title = clean_text(title_raw);
        if from_alt && title.is_empty() {
            continue;
        }
        let status = if i < lists2.statuses.len() {
            clean_text(lists2.statuses.get_str(i))
        } else {
            ""
        };
        let type_ = if i < lists2.types.len() {
            clean_text(lists2.types.get_str(i))
        } else {
            ""
        };
        merged.push(
            slug,
            title,
            encode_for_url(lists2.srcs.get_str(i)),
            href,
            status,
            type_,
            "",
        );
    }
    let merged = dedup_by_url(&merged);
    if merged.len() > 0 {
        return merged;
    }

    // ── Branch C: tx-card search results (live fareeqx.com 2026-12-19,
    // keyword=one: 24 cards, server-rendered). /search now renders
    // `.tx-grid` cards — the anchor ITSELF is the card (href="#{series}",
    // .tx-card-poster img, .tx-card-title h3, .tx-type span, .tx-badge
    // chapter-count) — so branches A/B find nothing and search returned
    // [] while browse (/series, still .listupd .bsx) kept working. The
    // .tx-badge count is deliberately not mapped (branch A leaves
    // latestChapter empty too); status is absent from the card.
    let tx_links = select_attr(doc, "a.tx-card[href*='/series/']", "href");
    let tx_titles = select_text(doc, "a.tx-card .tx-card-title");
    let tx_srcs = select_attr(doc, "a.tx-card .tx-card-poster img", "src");
    let tx_alts = select_attr(doc, "a.tx-card .tx-card-poster img", "alt");
    let tx_types = select_text(doc, "a.tx-card .tx-type");
    let mut tx = GridItems::new(tx_links.len());
    for i in 0..tx_links.len() {
        let href = tx_links.get_str(i);
        let slug = slug_after_series(href);
        if slug.is_empty() {
            continue;
        }
        let (title_raw, from_alt) = if i < tx_titles.len() {
            (tx_titles.get_str(i), false)
        } else if i < tx_alts.len() {
            (tx_alts.get_str(i), true)
        } else {
            continue;
        };
        let title = clean_text(title_raw);
        if from_alt && title.is_empty() {
            continue;
        }
        let cover = if i < tx_srcs.len() {
            encode_for_url(replace_all(tx_srcs.get_str(i), "thumbnail_", ""))
        } else {
            ""
        };
        let type_ = if i < tx_types.len() {
            clean_text(tx_types.get_str(i))
        } else {
            ""
        };
        tx.push(slug, title, cover, href, "", type_, "");
    }
    dedup_by_url(&tx)
}
