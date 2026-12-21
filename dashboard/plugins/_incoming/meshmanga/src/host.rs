// Host import wrappers (mw_*) — meshmanga-local thin variant (Phase 3).
//
// The fetch wrappers (and resolve/log where this guest lines used them)
// are re-exported from `guest_common::host` (bodies identical to the
// former local ones). JSON-only guest: no parse/select wrappers (as before); the fetch wrappers are guest-common's, whose bodies are identical to the former local ones.


pub(crate) use guest_common::host::{fetch_get_h, fetch_opt_h, json_headers, log_line};

