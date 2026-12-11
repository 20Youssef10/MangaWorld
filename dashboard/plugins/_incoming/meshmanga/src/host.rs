// Host import wrappers (mw_*). Adapted from the manonga guest's host.rs:
// meshmanga is JSON-only, so only mw_fetch/mw_log are imported, and the
// fetch wrapper carries the builtin's Accept/Referer headers. A non-trapping
// variant exists because several builtin call sites swallow API failures
// (home latest chapters, paged chapter crawl, genre resolution) while
// others propagate them.

use crate::json::Writer;
use crate::{mw_fetch, mw_log, ptr_len, slice_static, trap, unpack, EMPTY};

/// Builds the `headers_json` object for `mw_fetch` from name/value pairs.
pub(crate) fn json_headers(pairs: &[(&str, &str)]) -> &'static str {
    let mut w = Writer::new(256);
    w.push(b'{');
    for (i, (k, v)) in pairs.iter().enumerate() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(k);
        w.push(b':');
        w.quoted(v);
    }
    w.push(b'}');
    crate::str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

/// Non-trapping GET: `None` exactly when the host reports an error sentinel
/// (non-2xx, transport failure, off-allowlist host, quota) — the guest-side
/// equivalent of the builtin's caught `Exception` at its swallow sites.
pub(crate) fn fetch_opt_h(url: &str, headers_json: &str) -> Option<&'static [u8]> {
    let (mp, ml) = ptr_len("GET");
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len(headers_json);
    let body_ptr = core::ptr::addr_of!(EMPTY) as usize as i32;
    let v = unsafe { mw_fetch(mp, ml, up, ul, body_ptr, 0, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        None
    } else {
        Some(slice_static(p, l))
    }
}

/// Trapping GET: the builtin lets the failure escape the entry.
pub(crate) fn fetch_get_h(url: &str, headers_json: &str) -> &'static [u8] {
    match fetch_opt_h(url, headers_json) {
        Some(b) => b,
        None => trap(),
    }
}

pub(crate) fn log_line(level: &str, msg: &str) {
    let (lp, ll) = ptr_len(level);
    let (mp, ml) = ptr_len(msg);
    let _ = unsafe { mw_log(lp, ll, mp, ml) };
}
