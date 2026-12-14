// Detail entry (MadaraBaseScraper.getMangaDetail): progressive path
// probing (/manga/ → /comics/ → /manhwa/ → bare), sequential cover and
// title priority (never the header logo or the badge-carrying title
// container — the 2026-12-12 fixes), .post-content_item metadata,
// genres, type, views, and the chapter ladder (chapters.rs).

use crate::cfg::Cfg;
use crate::chapters::{collect_chapters, write_chapters};
use crate::ctx::Ctx;
use crate::grid::seen_push;
use crate::helpers::{
    absolute_url_base, clean_text, contains_ci_ascii, parse_full_num, preferred_at, to_static,
};
use crate::host::{parse_doc, select_attr, select_html, select_text, try_fetch_get_h};
use crate::json::{StrList, Writer};
use crate::text::{extract_views, i64_to_string, split_alt_titles, upgrade_confined};
use crate::{arena_concat, arena_copy, trap};

const COVER_SELECTORS: &[&str] = &[
    ".summary_image img",
    ".profile-manga img",
    "img.wp-post-image",
    ".thumb img",
    "img.img-responsive",
];
const TITLE_SELECTORS: &[&str] = &[".post-title h1", "h1.entry-title", "h1"];
const NOT_FOUND_SEL: &str = "body.error-404, body.page-not-found, .page-404, .error-page";

fn present(doc: i32, sel: &str) -> bool {
    !select_html(doc, sel).is_empty()
}

fn first_text(doc: i32, sel: &str) -> Option<&'static str> {
    let list = select_text(doc, sel);
    if list.is_empty() {
        None
    } else {
        Some(list.get_str(0))
    }
}

fn first_attr(doc: i32, sel: &str, attr: &str) -> &'static str {
    let list = select_attr(doc, sel, attr);
    if list.is_empty() {
        ""
    } else {
        list.get_str(0)
    }
}

/// `isMangaDetailPage`: CF interstitial titles rejected; needs the
/// summary image, or an entry-title h1 plus a chapter-list container.
fn is_detail_page(doc: i32) -> bool {
    if let Some(t) = first_text(doc, "title") {
        let lower = t;
        if contains_ci_ascii(lower, "just a moment")
            || contains_ci_ascii(lower, "attention required")
            || contains_ci_ascii(lower, "access denied")
        {
            return false;
        }
    }
    present(doc, ".summary_image, .profile-manga .summary_image")
        || (present(doc, "h1.entry-title")
            && present(doc, ".listing-chapters_wrap, .eplister, #chapterlist"))
}

/// `usableCoverUrl` predicate: non-blank, non-`data:`, not a lazy/reader
/// placeholder file (case-insensitive, as in the base).
fn usable_cover(u: &str) -> Option<&'static str> {
    let t = u.trim();
    if t.is_empty() || t.starts_with("data:") {
        return None;
    }
    if contains_ci_ascii(t, "dflazy") || contains_ci_ascii(t, "readerarea") {
        return None;
    }
    Some(to_static(t))
}

/// First srcset candidate (base `srcsetImageUrl`): data-srcset first,
/// leading `data:` poisons the value outright.
fn srcset_candidate(doc: i32, sel: &str) -> Option<&'static str> {
    let raw_list = select_attr(doc, sel, "data-srcset");
    let mut raw: &'static str = if raw_list.is_empty() {
        ""
    } else {
        raw_list.get_str(0)
    };
    if raw.trim().is_empty() {
        let fb = select_attr(doc, sel, "srcset");
        raw = if fb.is_empty() { "" } else { fb.get_str(0) };
    }
    let raw = raw.trim();
    if raw.is_empty() || raw.starts_with("data:") {
        return None;
    }
    for part in raw.split(',') {
        let tok = part.trim().split_whitespace().next().unwrap_or("");
        if !tok.is_empty() && !tok.starts_with("data:") {
            return Some(to_static(tok));
        }
    }
    None
}

fn usable_title_text(t: &str) -> Option<&'static str> {
    let c = clean_text(t);
    if c.is_empty() || c.eq_ignore_ascii_case("Access Denied") {
        None
    } else {
        Some(c)
    }
}

struct MetaRows {
    headings: StrList,
    contents: StrList,
    has_content: StrList,
    row_htmls: StrList,
}

impl MetaRows {
    /// First row whose heading contains `needle` (Kotlin case-sensitive
    /// `contains`), cleaned content; blank reads as absent (metaValue's
    /// `ifBlank { null }`).
    fn value(&self, needle: &str) -> Option<&'static str> {
        for i in 0..self.headings.len() {
            if self.headings.get_str(i).contains(needle) {
                if self.has_content.get_str(i) == "1" {
                    let v = self.contents.get_str(i);
                    if !v.is_empty() {
                        return Some(v);
                    }
                }
                return None;
            }
        }
        None
    }
    fn row_index(&self, needles: &[&str]) -> Option<usize> {
        for i in 0..self.headings.len() {
            if needles.iter().any(|n| self.headings.get_str(i).contains(n)) {
                return Some(i);
            }
        }
        None
    }
}

fn collect_meta_rows(doc: i32, page_url: &str) -> (MetaRows, usize) {
    let row_htmls = select_html(doc, ".post-content_item");
    let mut rows = MetaRows {
        headings: StrList::new(row_htmls.len()),
        contents: StrList::new(row_htmls.len()),
        has_content: StrList::new(row_htmls.len()),
        row_htmls: StrList::new(row_htmls.len()),
    };
    if row_htmls.len() > 20 {
        // Parallel fallback (quota): doc-wide heading/content lists,
        // index-aligned best-effort (rows are near-always uniform).
        let heads = select_text(doc, ".post-content_item .summary-heading");
        let conts = select_text(doc, ".post-content_item .summary-content");
        for i in 0..row_htmls.len() {
            rows.row_htmls.push(row_htmls.get_bytes(i));
            rows.headings.push(arena_copy(
                if i < heads.len() {
                    heads.get_str(i)
                } else {
                    ""
                }
                .as_bytes(),
            ));
            let has = i < conts.len();
            rows.contents.push(arena_copy(
                if has {
                    clean_text(conts.get_str(i))
                } else {
                    ""
                }
                .as_bytes(),
            ));
            rows.has_content
                .push(arena_copy(if has { b"1" } else { b"0" }));
        }
        return (rows, 0);
    }
    for i in 0..row_htmls.len() {
        rows.row_htmls.push(row_htmls.get_bytes(i));
        let frag = parse_doc(row_htmls.get_str(i).as_bytes(), Some(page_url));
        let heading = first_text(frag, ".summary-heading").unwrap_or("");
        rows.headings.push(arena_copy(heading.as_bytes()));
        match first_text(frag, ".summary-content") {
            Some(c) => {
                rows.contents.push(arena_copy(clean_text(c).as_bytes()));
                rows.has_content.push(arena_copy(b"1"));
            }
            None => {
                rows.contents.push(arena_copy(b""));
                rows.has_content.push(arena_copy(b"0"));
            }
        }
    }
    let frags = row_htmls.len();
    (rows, frags)
}

pub(crate) fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let root = base.trim_end_matches('/');
    let cfg = Cfg::from_ctx(ctx);
    let slug_raw = ctx.slug();
    // Tapped-URL tolerance (documented divergence): a full URL slug probes
    // itself first and derives the effective slug from its last segment.
    let (slug, tapped_url): (&'static str, Option<&'static str>) =
        if slug_raw.starts_with("https://") || slug_raw.starts_with("http://") {
            let clean = slug_raw.split('?').next().unwrap_or(slug_raw);
            let trimmed = clean.trim_end_matches('/');
            let seg = match trimmed.rfind('/') {
                Some(i) => &trimmed[i + 1..],
                None => trimmed,
            };
            (to_static(seg), Some(slug_raw.trim()))
        } else {
            (slug_raw, None)
        };

    // ── Progressive probing (mandatory: no winner traps, base throws) ──
    let mut probes: StrList = StrList::new(6);
    if let Some(u) = tapped_url {
        probes.push(arena_copy(u.as_bytes()));
    }
    for path in ["/manga/", "/comics/", "/manhwa/"] {
        probes.push(arena_copy(
            arena_concat(&[root, path, slug, "/"]).as_bytes(),
        ));
    }
    probes.push(arena_copy(arena_concat(&[root, "/", slug, "/"]).as_bytes()));
    let mut winner: Option<(i32, &'static str)> = None;
    // Document-budget accounting for the chapter ladder (host quota is
    // 100 parsed documents per call): every successful probe parse counts.
    let mut used_docs = 0usize;
    for pi in 0..probes.len() {
        let url = probes.get_str(pi);
        let Some(body) = try_fetch_get_h(url, "{}") else {
            continue;
        };
        let doc = parse_doc(body, Some(url));
        used_docs += 1;
        if present(doc, NOT_FOUND_SEL) {
            continue;
        }
        if is_detail_page(doc) {
            winner = Some((doc, url));
            break;
        }
    }
    let (doc, url) = match winner {
        Some(w) => w,
        None => trap(),
    };

    // ── Cover: sequential priority, meta only when no img yields ──
    let mut cover: &'static str = "";
    for sel in COVER_SELECTORS {
        let ds = select_attr(doc, sel, "data-src");
        let lz = select_attr(doc, sel, "data-lazy-src");
        let srcs = select_attr(doc, sel, "src");
        let mut chosen: Option<&'static str> = None;
        if !srcs.is_empty() || !ds.is_empty() || !lz.is_empty() {
            chosen = usable_cover(preferred_at(0, (&ds, &lz, &srcs)));
        }
        if chosen.is_none() {
            chosen = srcset_candidate(doc, sel).and_then(usable_cover);
        }
        if let Some(u) = chosen {
            let upgraded = upgrade_confined(base, u);
            if !upgraded.is_empty() {
                cover = upgraded;
                break;
            }
            // Foreign http that cannot upgrade: keep scanning selectors
            // (base would have kept the URL; the confined validator
            // cannot — README divergence).
        }
    }
    if cover.is_empty() {
        for sel in ["meta[property=og:image]", "meta[name=twitter:image]"] {
            let raw = first_attr(doc, sel, "content").trim();
            if raw.is_empty() || raw.starts_with("data:") {
                continue;
            }
            let abs = absolute_url_base(url, raw);
            let upgraded = upgrade_confined(base, abs);
            if !upgraded.is_empty() {
                cover = upgraded;
                break;
            }
        }
    }

    // ── Title: sequential h1 priority, container last, og:title final ──
    // (The base also rejects h1s inside <noscript>; the document-wide
    // host select cannot express parentage — README divergence. The
    // "Access Denied" equality filter still catches the CF block.)
    let mut title: Option<&'static str> = None;
    for sel in TITLE_SELECTORS {
        let texts = select_text(doc, sel);
        for i in 0..texts.len() {
            if let Some(t) = usable_title_text(texts.get_str(i)) {
                title = Some(t);
                break;
            }
        }
        if title.is_some() {
            break;
        }
    }
    if title.is_none() {
        let htmls = select_html(doc, ".post-title");
        if !htmls.is_empty() {
            let frag = parse_doc(htmls.get_str(0).as_bytes(), Some(url));
            used_docs += 1;
            // Badge spans stripped by child selection (base removes
            // .manga-title-badges/.badge subtrees; deeper nesting than a
            // direct child is a documented approximation).
            let parts = select_text(frag, ".post-title > *:not(.manga-title-badges):not(.badge)");
            let mut joined: &'static str = "";
            for i in 0..parts.len() {
                let p = clean_text(parts.get_str(i));
                if !p.is_empty() {
                    joined = if joined.is_empty() {
                        p
                    } else {
                        arena_concat(&[joined, " ", p])
                    };
                }
            }
            if joined.is_empty() {
                joined = first_text(frag, ".post-title").unwrap_or("");
            }
            title = usable_title_text(joined);
        }
    }
    if title.is_none() {
        let og = clean_text(first_attr(doc, "meta[property=og:title]", "content"));
        if !og.is_empty() {
            title = Some(og);
        }
    }
    let title: &'static str = title.unwrap_or(slug);

    // ── Description (present-but-blank wins over the fallback, as base) ──
    let description: &'static str = match first_text(
        doc,
        ".description-summary p, .summary__content p, .manga-excerpt, .summary__content h4",
    ) {
        Some(t) => clean_text(t),
        None => first_text(
            doc,
            ".description-summary, .summary__content, .manga-excerpt",
        )
        .map(clean_text)
        .unwrap_or(""),
    };

    // ── Metadata rows ──
    let (rows, meta_frags) = collect_meta_rows(doc, url);
    used_docs += meta_frags;
    let status_raw: &'static str = match rows.row_index(&["الحالة", "Status"]) {
        Some(i) if rows.has_content.get_str(i) == "1" => rows.contents.get_str(i),
        _ => "",
    };
    let mut alt_titles = StrList::new(16);
    if let Some(alt) = rows.value("Alternative") {
        let pieces = split_alt_titles(alt);
        let mut seen = StrList::new(pieces.len());
        for i in 0..pieces.len() {
            let c = clean_text(pieces.get_str(i));
            if !c.is_empty() && seen_push(&mut seen, c) {
                alt_titles.push(arena_copy(c.as_bytes()));
            }
        }
    }
    let author = rows.value("الكاتب").or_else(|| {
        rows.value("Author")
            .filter(|v| !v.eq_ignore_ascii_case("Updating") && !v.is_empty())
    });
    let artist = rows.value("الرسام").or_else(|| {
        rows.value("Artist")
            .filter(|v| !v.eq_ignore_ascii_case("Updating") && !v.is_empty())
    });

    // ── Genres (present-but-all-blank wins over fallback, as base) ──
    let genre_texts = select_text(doc, ".genres-content a, .c-cat-list a");
    let mut genres = StrList::new(genre_texts.len());
    if !genre_texts.is_empty() {
        for i in 0..genre_texts.len() {
            let g = clean_text(genre_texts.get_str(i));
            if !g.is_empty() {
                genres.push(arena_copy(g.as_bytes()));
            }
        }
    } else if let Some(ri) = rows.row_index(&["التصنيف", "Genre"]) {
        let frag = parse_doc(rows.row_htmls.get_bytes(ri), Some(url));
        used_docs += 1;
        let links = select_text(frag, ".summary-content a");
        for i in 0..links.len() {
            let g = clean_text(links.get_str(i));
            if !g.is_empty() {
                genres.push(arena_copy(g.as_bytes()));
            }
        }
    }

    let body_text: &'static str = first_text(doc, "body").unwrap_or("");
    let type_: &'static str =
        if body_text.contains("مانهوا كورية") || contains_ci_ascii(body_text, "manhwa") {
            "manhwa"
        } else if body_text.contains("مانهوا صينية") || contains_ci_ascii(body_text, "manhua")
        {
            "manhua"
        } else if body_text.contains("مانجا") || contains_ci_ascii(body_text, "manga") {
            "manga"
        } else {
            ""
        };

    let chapters = collect_chapters(&cfg, doc, url, base, used_docs);
    let views = extract_views(body_text);
    // Series rating: the `.post-total-rating .score` average, emitted only
    // when positive — an unrated widget (score 0, no votes) stays absent
    // (null), never a false 0.0. The descriptor-era base emitted no
    // rating at all; live detail pages for asq3/linkmanga/mangaleko/
    // mangalionz carry real scores (browser-analysis reports).
    let rating: Option<(bool, &'static str, Option<&'static str>)> = {
        let texts = select_text(doc, ".post-total-rating .score");
        let mut found = None;
        if !texts.is_empty() {
            if let Some((neg, int_part, frac_part, value)) = parse_full_num(texts.get_str(0).trim())
            {
                if value > 0.0 {
                    found = Some((neg, int_part, frac_part));
                }
            }
        }
        found
    };

    // ── JSON (validator-owned: source/tags defaulting stays host-side;
    // id is the bare slug — ctx carries no sourceId, README divergence) ──
    let mut w = Writer::new(64 * 1024);
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.s(",\"description\":");
    w.quoted(description);
    if alt_titles.len() > 0 {
        w.s(",\"alternativeTitles\":[");
        for i in 0..alt_titles.len() {
            if i > 0 {
                w.push(b',');
            }
            w.quoted(alt_titles.get_str(i));
        }
        w.push(b']');
    }
    if let Some(v) = author {
        w.s(",\"authorName\":");
        w.quoted(v);
    }
    if let Some(v) = artist {
        w.s(",\"artistName\":");
        w.quoted(v);
    }
    w.s(",\"genres\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"tags\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.push(b']');
    if !type_.is_empty() {
        w.s(",\"type\":");
        w.quoted(type_);
    }
    if !status_raw.is_empty() {
        w.s(",\"status\":");
        w.quoted(status_raw);
    }
    if let Some(v) = views {
        w.s(",\"views\":");
        w.quoted(i64_to_string(v as i64));
    }
    if let Some((neg, int_part, frac_part)) = rating {
        w.s(",\"rating\":");
        w.number_parts(neg, int_part, frac_part);
    }
    w.s(",\"totalChapters\":");
    w.num_u64(chapters.len() as u64);
    w.s(",\"chapters\":[");
    write_chapters(&mut w, &chapters, slug);
    w.s("],\"url\":");
    w.quoted(url);
    w.push(b'}');
    w.packed()
}
