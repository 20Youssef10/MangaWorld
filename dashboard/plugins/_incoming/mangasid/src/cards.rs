// .manga-card parsing for the list entries (home/search/browse).
//
// The builtin scopes every field query to one card element
// (card.selectFirst(...)). The host select surface cannot scope, so —
// deliberately — each field is read from the card's own host-returned
// outerHTML fragment (mw_select_html on ".manga-card"), which is exactly
// the subtree Jsoup scoped over. Field rules mirror parseCards branch
// for branch; see README for the residual text-extraction caveats.
use crate::frag::{attr_value, decode_entities, elem_text, find_tag_start, open_tag_end};
use crate::helpers::{
    absolutize, byte_find, clean_text, encode_for_url, first_num, list_contains, slug_from_href,
    trim,
};
use crate::host::select_html;
use crate::items::{write_item, ItemFields};
use crate::json::{StrList, Writer};
use crate::{arena_concat, arena_copy};

/// Parallel card lists ("" == absent). Genres are stored newline-joined
/// (genre names pass through clean_text, which collapses newlines, so the
/// separator cannot occur inside a value).
pub(crate) struct Cards {
    pub(crate) slugs: StrList,
    pub(crate) titles: StrList,
    pub(crate) covers: StrList,
    pub(crate) statuses: StrList,
    pub(crate) rating_toks: StrList,
    pub(crate) genres_joined: StrList,
    pub(crate) latest_num_toks: StrList,
    pub(crate) latest_urls: StrList,
    pub(crate) latest_texts: StrList,
}

impl Cards {
    pub(crate) fn len(&self) -> usize {
        self.slugs.len()
    }
    pub(crate) fn has_latest(&self, i: usize) -> bool {
        !self.latest_urls.get_str(i).is_empty()
    }
}

fn decoded_attr(tag: &str, name: &str) -> Option<&'static str> {
    attr_value(tag, name).map(decode_entities)
}

/// Inner text of the element whose opening tag ends at `tag_end` in frag.
fn text_after(frag: &str, tag_end: usize, tag: &str) -> &'static str {
    elem_text(frag, tag_end + 1, tag)
}

struct ARef {
    href: &'static str,
    text: &'static str,
    in_h3: bool,
    is_block_auto: bool,
}

fn collect_anchors(frag: &str, prefix: &str) -> VecArena {
    // Anchor opening tags with href starting with prefix, in doc order.
    let mut out: VecArena = VecArena::new();
    let mut pos = 0usize;
    let h3_open = find_tag_start(frag, 0, "h3");
    let h3_close = byte_find(frag.as_bytes(), b"</h3", 0).unwrap_or(usize::MAX);
    while let Some(start) = find_tag_start(frag, pos, "a") {
        let Some(end) = open_tag_end(frag, start) else {
            break;
        };
        let tag = &frag[start..=end];
        if let Some(href) = decoded_attr(tag, "href") {
            if href.starts_with(prefix) {
                let in_h3 = match h3_open {
                    Some(h) => start > h && start < h3_close,
                    None => false,
                };
                let class = decoded_attr(tag, "class").unwrap_or("");
                let dir = decoded_attr(tag, "dir").unwrap_or("");
                let is_block_auto = class.split_whitespace().any(|c| c == "block") && dir == "auto";
                out.push(ARef {
                    href,
                    text: text_after(frag, end, "a"),
                    in_h3,
                    is_block_auto,
                });
            }
        }
        pos = end + 1;
    }
    out
}

// Tiny arena vec for ARef (no alloc in no_std guests).
struct VecArena {
    items: *mut ARef,
    len: usize,
    cap: usize,
}

impl VecArena {
    fn new() -> Self {
        VecArena {
            items: core::ptr::null_mut(),
            len: 0,
            cap: 0,
        }
    }
    fn push(&mut self, v: ARef) {
        if self.len >= self.cap {
            let new_cap = if self.cap == 0 { 4 } else { self.cap * 2 };
            let p = crate::arena_alloc(new_cap * core::mem::size_of::<ARef>()) as *mut ARef;
            if !self.items.is_null() {
                unsafe {
                    core::ptr::copy_nonoverlapping(
                        self.items,
                        p,
                        self.len * core::mem::size_of::<ARef>(),
                    );
                }
            }
            self.items = p;
            self.cap = new_cap;
        }
        unsafe {
            core::ptr::write(self.items.add(self.len), v);
        }
        self.len += 1;
    }
    fn get(&self, i: usize) -> &ARef {
        unsafe { &*self.items.add(i) }
    }
}

fn first_img(frag: &str) -> Option<(usize, usize)> {
    // (tag_start, tag_end) of the first img carrying src or data-src.
    let mut pos = 0usize;
    while let Some(start) = find_tag_start(frag, pos, "img") {
        let end = open_tag_end(frag, start)?;
        let tag = &frag[start..=end];
        if attr_value(tag, "src").is_some() || attr_value(tag, "data-src").is_some() {
            return Some((start, end));
        }
        pos = end + 1;
    }
    None
}

fn span_text_after_marker(frag: &str, marker: &str) -> &'static str {
    let Some(m) = byte_find(frag.as_bytes(), marker.as_bytes(), 0) else {
        return "";
    };
    let Some(start) = find_tag_start(frag, m, "span") else {
        return "";
    };
    let Some(end) = open_tag_end(frag, start) else {
        return "";
    };
    text_after(frag, end, "span")
}

pub(crate) fn parse_cards(doc: i32, base: &str) -> Cards {
    let frags = select_html(doc, ".manga-card");
    let mut cards = Cards {
        slugs: StrList::new(frags.len().max(1)),
        titles: StrList::new(frags.len().max(1)),
        covers: StrList::new(frags.len().max(1)),
        statuses: StrList::new(frags.len().max(1)),
        rating_toks: StrList::new(frags.len().max(1)),
        genres_joined: StrList::new(frags.len().max(1)),
        latest_num_toks: StrList::new(frags.len().max(1)),
        latest_urls: StrList::new(frags.len().max(1)),
        latest_texts: StrList::new(frags.len().max(1)),
    };
    let mut seen = StrList::new(frags.len().max(1));
    for fi in 0..frags.len() {
        let frag = frags.get_str(fi);
        // Title link: h3 a[/manga/], else a.block[dir=auto], else last a[/manga/].
        let anchors = collect_anchors(frag, "/manga/");
        if anchors.len == 0 {
            continue;
        }
        let mut pick: Option<usize> = None;
        for i in 0..anchors.len {
            if anchors.get(i).in_h3 {
                pick = Some(i);
                break;
            }
        }
        if pick.is_none() {
            for i in 0..anchors.len {
                if anchors.get(i).is_block_auto {
                    pick = Some(i);
                    break;
                }
            }
        }
        let pick = pick.unwrap_or(anchors.len - 1);
        let href_abs = absolutize(base, anchors.get(pick).href);
        let slug = match slug_from_href(href_abs) {
            Some(s) => s,
            None => continue,
        };
        let id = arena_concat(&["mangasid_", slug]);
        if list_contains(&seen, id) {
            continue;
        }
        seen.push(arena_copy(id.as_bytes()));

        // Cover image + alt (title fallback).
        let mut cover = "";
        let mut alt = "";
        if let Some((is, ie)) = first_img(frag) {
            let _ = is;
            let tag = &frag[is..=ie];
            let src_abs = match decoded_attr(tag, "src") {
                Some(s) if !trim(s).is_empty() => absolutize(base, trim(s)),
                _ => "",
            };
            cover = if !src_abs.is_empty() {
                src_abs
            } else {
                let ds = decoded_attr(tag, "data-src").unwrap_or("");
                let raw = if !trim(ds).is_empty() {
                    ds
                } else {
                    decoded_attr(tag, "src").unwrap_or("")
                };
                absolutize(base, trim(raw))
            };
            cover = encode_for_url(cover);
            alt = decoded_attr(tag, "alt").unwrap_or("");
        }

        let mut title = clean_text(anchors.get(pick).text);
        if title.is_empty() {
            title = clean_text(alt);
        }
        if title.is_empty() {
            title = slug;
        }

        let status_text = clean_text(span_text_after_marker(frag, "absolute bottom-0"));

        let rating_tok: &'static str = {
            let mut tok = "";
            if let Some(star) = byte_find(frag.as_bytes(), b"fa-star", 0) {
                if let Some(start) = find_tag_start(frag, star, "span") {
                    if let Some(end) = open_tag_end(frag, start) {
                        let t = clean_text(text_after(frag, end, "span"));
                        if crate::helpers::parse_f64_full(t).is_some() {
                            tok = t;
                        }
                    }
                }
            }
            tok
        };

        // Genre chips: spans inside the flex-wrap container, to its </div>.
        let mut genres = StrList::new(8);
        if let Some(m) = byte_find(
            frag.as_bytes(),
            b"flex flex-wrap gap-1 justify-center mb-2",
            0,
        ) {
            let mut pos = m;
            loop {
                let next_span = find_tag_start(frag, pos, "span");
                let close_div = byte_find(frag.as_bytes(), b"</div", pos);
                let Some(start) = next_span else { break };
                if let Some(cd) = close_div {
                    if cd < start {
                        break;
                    }
                }
                let Some(end) = open_tag_end(frag, start) else {
                    break;
                };
                let t = clean_text(text_after(frag, end, "span"));
                if !t.is_empty() {
                    genres.push(arena_copy(t.as_bytes()));
                }
                pos = end + 1;
            }
        }
        let joined = join_genres(&genres);

        // Latest chapter link: first a[/reader/] in the card.
        let mut latest_num_tok: &'static str = "";
        let mut latest_url: &'static str = "";
        let mut latest_text: &'static str = "";
        let readers = collect_anchors(frag, "/reader/");
        if readers.len > 0 {
            let r = readers.get(0);
            let rhref = absolutize(base, r.href);
            let seg = rhref.rsplit('/').next().unwrap_or("");
            let seg = seg.split('?').next().unwrap_or(seg);
            let rtext = clean_text(r.text);
            let num = first_num(seg).or_else(|| first_num(rtext));
            if let Some((ip, fp, _v)) = num {
                let mut tw = Writer::new(24);
                tw.number_parts(false, ip, fp);
                latest_num_tok =
                    crate::str_of(unsafe { core::slice::from_raw_parts(tw.ptr, tw.len) });
                latest_url = rhref;
                latest_text = rtext;
            }
        }

        cards.slugs.push(arena_copy(slug.as_bytes()));
        cards.titles.push(arena_copy(title.as_bytes()));
        cards.covers.push(arena_copy(cover.as_bytes()));
        cards.statuses.push(arena_copy(status_text.as_bytes()));
        cards.rating_toks.push(arena_copy(rating_tok.as_bytes()));
        cards.genres_joined.push(arena_copy(joined.as_bytes()));
        cards
            .latest_num_toks
            .push(arena_copy(latest_num_tok.as_bytes()));
        cards.latest_urls.push(arena_copy(latest_url.as_bytes()));
        cards.latest_texts.push(arena_copy(latest_text.as_bytes()));
    }
    cards
}

fn join_genres(genres: &StrList) -> &'static str {
    // Rebuild with '\n' separators via a temp StrList join in the writer.
    let mut w = Writer::new(64);
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b'\n');
        }
        w.s(genres.get_str(i));
    }
    crate::str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

pub(crate) fn write_card_item(
    w: &mut Writer,
    first: &mut bool,
    cards: &Cards,
    i: usize,
    base: &str,
) {
    let slug = cards.slugs.get_str(i);
    let mut genres = StrList::new(8);
    let joined = cards.genres_joined.get_str(i);
    if !joined.is_empty() {
        for part in joined.split('\n') {
            if !part.is_empty() {
                let p: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(part) };
                genres.push(arena_copy(p.as_bytes()));
            }
        }
    }
    let rating_tok = cards.rating_toks.get_str(i);
    let latest_tok = cards.latest_num_toks.get_str(i);
    let latest_int = if latest_tok.is_empty() {
        None
    } else {
        crate::helpers::parse_f64_full(latest_tok).map(|v| v as i64)
    };
    write_item(
        w,
        first,
        &ItemFields {
            id: arena_concat(&["mangasid_", slug]),
            slug,
            title: cards.titles.get_str(i),
            cover: crate::helpers::fix_cover(base, cards.covers.get_str(i)),
            genres: Some(&genres),
            status: Some(cards.statuses.get_str(i)),
            type_: None,
            rating_tok: if rating_tok.is_empty() {
                None
            } else {
                Some(rating_tok)
            },
            latest: latest_int,
            url: arena_concat(&[base, "/manga/", slug]),
        },
    );
}
