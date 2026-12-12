// Shared MangaItem result writer (ScriptResultMapping.mapManga shape) and
// the island-post rating token helper. Source-agnostic: callers pass the
// id/title/url strings the builtin built.

use crate::json::{StrList, Writer};
use crate::str_of;
use crate::wire::{dec_f64, Dec};

// ─── Shared item writer (ScriptResultMapping.mapManga field shape) ──────────

pub(crate) struct ItemFields<'a> {
    pub(crate) id: &'a str,
    pub(crate) slug: &'a str,
    pub(crate) title: &'a str,
    pub(crate) cover: &'a str,
    pub(crate) genres: Option<&'a StrList>,
    pub(crate) status: Option<&'a str>,
    pub(crate) type_: Option<&'a str>,
    pub(crate) rating_tok: Option<&'a str>,
    pub(crate) latest: Option<i64>,
    pub(crate) url: &'a str,
}

pub(crate) fn write_item(w: &mut Writer, first: &mut bool, f: &ItemFields, base: &str) {
    if !*first {
        w.push(b',');
    }
    *first = false;
    w.s("{\"id\":");
    w.quoted(f.id);
    w.s(",\"slug\":");
    w.quoted(f.slug);
    w.s(",\"title\":");
    w.quoted(f.title);
    w.s(",\"coverUrl\":");
    w.quoted(crate::helpers::fix_cover(base, f.cover));
    if let Some(g) = f.genres {
        w.s(",\"genres\":[");
        for i in 0..g.len() {
            if i > 0 {
                w.push(b',');
            }
            w.quoted(g.get_str(i));
        }
        w.push(b']');
    }
    if let Some(s) = f.status {
        w.s(",\"status\":");
        w.quoted(s);
    }
    if let Some(t) = f.type_ {
        w.s(",\"type\":");
        w.quoted(t);
    }
    if let Some(r) = f.rating_tok {
        w.s(",\"rating\":");
        w.num_token(r);
    }
    if let Some(n) = f.latest {
        w.s(",\"latestChapter\":");
        w.num_i64(n);
    }
    w.s(",\"url\":");
    w.quoted(f.url);
    w.push(b'}');
}

/// f64 -> shortest arena token (via the JSON writer's decimal formatter).
pub(crate) fn f64_token(v: f64) -> &'static str {
    let mut w = Writer::new(32);
    w.num_f64(v);
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

pub(crate) fn rating_tok(doc: &'static [u8], d: &Dec) -> Option<&'static str> {
    // decodeFloat(obj["averageRating"]).takeIf { it > 0f }
    let v = dec_f64(doc, d)?;
    if v > 0.0 {
        match d {
            Dec::Num(r) => Some(str_of(&doc[r.start..r.end])),
            _ => Some(f64_token(v)),
        }
    } else {
        None
    }
}
