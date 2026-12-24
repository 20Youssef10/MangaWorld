// JSON reading/writing helpers — guest-common superset (Phase 0b spike).
// Base = Madara/MangaReader shared body (asq3 copy verbatim, incl. the
// fixed 1,000-item StrList header in parse_string_array and the
// trap-on-overflow StrList::push), plus the azora-line additive blocks
// (Writer::num_token/num_i64/num_f64, StrList::set) which asq3 never
// calls. See guest-common README.md for the per-function audit.

// JSON reading/writing helpers (moved verbatim from the former
// single-file guest; see README.md module map).

use crate::arena::{arena_alloc, str_of, trap, EMPTY};

// ─── Growable JSON writer (arena-backed, never silently truncates) ──────────

pub struct Writer {
    pub ptr: *mut u8,
    pub len: usize,
    pub cap: usize,
}

impl Writer {
    pub fn new(cap: usize) -> Self {
        let p = arena_alloc(cap);
        Writer {
            ptr: p,
            len: 0,
            cap,
        }
    }

    fn ensure(&mut self, extra: usize) {
        if self.len + extra <= self.cap {
            return;
        }
        let mut new_cap = self.cap * 2;
        if new_cap < self.len + extra {
            new_cap = self.len + extra;
        }
        let p = arena_alloc(new_cap);
        unsafe {
            core::ptr::copy_nonoverlapping(self.ptr, p, self.len);
        }
        self.ptr = p;
        self.cap = new_cap;
    }

    pub fn push(&mut self, b: u8) {
        self.ensure(1);
        unsafe {
            *self.ptr.add(self.len) = b;
        }
        self.len += 1;
    }

    pub fn bytes(&mut self, bs: &[u8]) {
        self.ensure(bs.len());
        unsafe {
            core::ptr::copy_nonoverlapping(bs.as_ptr(), self.ptr.add(self.len), bs.len());
        }
        self.len += bs.len();
    }

    pub fn s(&mut self, s: &str) {
        self.bytes(s.as_bytes());
    }

    pub fn escaped(&mut self, bs: &[u8]) {
        for &b in bs {
            match b {
                b'"' => self.bytes(b"\\\""),
                b'\\' => self.bytes(b"\\\\"),
                0x00..=0x1f => {
                    const HEX: &[u8; 16] = b"0123456789abcdef";
                    self.bytes(b"\\u00");
                    self.push(HEX[(b >> 4) as usize]);
                    self.push(HEX[(b & 15) as usize]);
                }
                _ => self.push(b),
            }
        }
    }

    pub fn quoted(&mut self, s: &str) {
        self.push(b'"');
        self.escaped(s.as_bytes());
        self.push(b'"');
    }

    pub fn num_u64(&mut self, mut v: u64) {
        if v == 0 {
            self.push(b'0');
            return;
        }
        let mut tmp = [0u8; 20];
        let mut i = 20;
        while v > 0 {
            i -= 1;
            tmp[i] = b'0' + (v % 10) as u8;
            v /= 10;
        }
        self.bytes(&tmp[i..]);
    }

    /// Normalised JSON number from digit parts (JS `Number` semantics for the
    /// magnitudes chapter/page numbers take: no leading zeros, no trailing
    /// fraction zeros, no exponent — the host only needs the finite value).
    pub fn number_parts(&mut self, neg: bool, int_part: &str, frac_part: Option<&str>) {
        let int_trim = int_part.trim_start_matches('0');
        let int_out = if int_trim.is_empty() { "0" } else { int_trim };
        let frac_out = match frac_part {
            Some(f) => f.trim_end_matches('0'),
            None => "",
        };
        let is_zero = int_out == "0" && frac_out.is_empty();
        if neg && !is_zero {
            self.push(b'-');
        }
        self.s(int_out);
        if !frac_out.is_empty() {
            self.push(b'.');
            self.s(frac_out);
        }
    }

    pub fn num_token(&mut self, tok: &str) {
        // Emits a raw JSON-number token verbatim when it is number-shaped,
        // else 0 (the host finite check would reject anything else anyway).
        let b = tok.as_bytes();
        let ok = !b.is_empty()
            && b.iter()
                .all(|c| matches!(c, b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E'));
        if ok {
            self.s(tok);
        } else {
            self.push(b'0');
        }
    }

    pub fn num_i64(&mut self, v: i64) {
        if v < 0 {
            self.push(b'-');
            self.num_u64((v as i128).unsigned_abs() as u64);
        } else {
            self.num_u64(v as u64);
        }
    }

    /// Minimal decimal for in-range f64 values (ratings/dates are small):
    /// integer part plus up to 10 fraction digits, no exponent.
    pub fn num_f64(&mut self, v: f64) {
        if !v.is_finite() || v == 0.0 {
            self.push(b'0');
            return;
        }
        if v < 0.0 {
            self.push(b'-');
        }
        let a = v.abs();
        // Core float->int casts truncate toward zero (f64::trunc is
        // std-only and unavailable in this no_std guest).
        let int_part = a as u64;
        if int_part > 9_000_000_000_000_000 {
            self.num_u64(u64::MAX);
            return;
        }
        self.num_u64(int_part);
        let mut frac = a - int_part as f64;
        if frac > 0.0 {
            self.push(b'.');
            let mut digits = 0;
            while frac > 1e-12 && digits < 10 {
                frac *= 10.0;
                let db = frac as u32; // trunc toward zero (core cast)
                let d = db as f64;
                if db > 9 {
                    break;
                }
                self.push(b'0' + db as u8);
                frac -= d;
                digits += 1;
            }
        }
    }

    pub fn packed(&self) -> i64 {
        ((self.len as i64) << 32) | (self.ptr as usize as i64 & 0xffff_ffff)
    }
}

// ─── String lists (arena-backed; host caps select results at 1,000) ─────────

#[derive(Clone, Copy)]
pub struct Item {
    pub ptr: *mut u8,
    pub len: u32,
}

pub struct StrList {
    pub items: *mut Item,
    pub count: usize,
    pub cap: usize,
}

impl StrList {
    pub fn new(cap: usize) -> Self {
        let cap = if cap == 0 { 1 } else { cap };
        let p = arena_alloc(cap * core::mem::size_of::<Item>()) as *mut Item;
        // Bump memory is zero-initialised today, but never rely on it.
        for i in 0..cap {
            unsafe {
                core::ptr::write(
                    p.add(i),
                    Item {
                        ptr: core::ptr::null_mut(),
                        len: 0,
                    },
                );
            }
        }
        StrList {
            items: p,
            count: 0,
            cap,
        }
    }

    pub fn push(&mut self, bytes: &'static [u8]) {
        if self.count >= self.cap {
            trap();
        }
        let (ptr, len) = if bytes.is_empty() {
            (core::ptr::addr_of!(EMPTY) as *mut u8, 0u32)
        } else {
            (bytes.as_ptr() as *mut u8, bytes.len() as u32)
        };
        unsafe {
            core::ptr::write(self.items.add(self.count), Item { ptr, len });
        }
        self.count += 1;
    }

    /// Overwrites item `i` (insertion-sort support); grows count if needed.
    pub fn set(&mut self, i: usize, bytes: &'static [u8]) {
        if i >= self.cap {
            trap();
        }
        let (ptr, len) = if bytes.is_empty() {
            (core::ptr::addr_of!(EMPTY) as *mut u8, 0u32)
        } else {
            (bytes.as_ptr() as *mut u8, bytes.len() as u32)
        };
        unsafe {
            core::ptr::write(self.items.add(i), Item { ptr, len });
        }
        if i >= self.count {
            self.count = i + 1;
        }
    }

    pub fn len(&self) -> usize {
        self.count
    }

    pub fn is_empty(&self) -> bool {
        self.count == 0
    }

    pub fn get_bytes(&self, i: usize) -> &'static [u8] {
        if i >= self.count {
            return &[];
        }
        let it = unsafe { core::ptr::read(self.items.add(i)) };
        if it.ptr.is_null() || it.len == 0 {
            return &[];
        }
        unsafe { core::slice::from_raw_parts(it.ptr, it.len as usize) }
    }

    pub fn get_str(&self, i: usize) -> &'static str {
        str_of(self.get_bytes(i))
    }
}

// ─── Minimal JSON reading (host JSON is valid; decode escapes properly) ─────

pub fn skip_ws(input: &[u8], mut pos: usize) -> usize {
    while pos < input.len() && matches!(input[pos], b' ' | b'\t' | b'\n' | b'\r') {
        pos += 1;
    }
    pos
}

/// End position (just past the closing quote) of the string token at `start`.
fn scan_string_end(input: &[u8], start: usize) -> Option<usize> {
    if start >= input.len() || input[start] != b'"' {
        return None;
    }
    let mut i = start + 1;
    while i < input.len() {
        match input[i] {
            b'\\' => {
                i += 2;
            }
            b'"' => return Some(i + 1),
            _ => {
                i += 1;
            }
        }
    }
    None
}

fn hex4(input: &[u8], pos: usize) -> Option<u32> {
    if pos + 4 > input.len() {
        return None;
    }
    let mut v: u32 = 0;
    for k in 0..4 {
        let b = input[pos + k];
        let d = match b {
            b'0'..=b'9' => (b - b'0') as u32,
            b'a'..=b'f' => (b - b'a' + 10) as u32,
            b'A'..=b'F' => (b - b'A' + 10) as u32,
            _ => return None,
        };
        v = (v << 4) | d;
    }
    Some(v)
}

fn push_utf8(out: *mut u8, mut pos: usize, cp: u32) -> usize {
    // Encodes one scalar value; pos is the write cursor into `out`.
    if cp < 0x80 {
        unsafe {
            *out.add(pos) = cp as u8;
        }
        pos += 1;
    } else if cp < 0x800 {
        unsafe {
            *out.add(pos) = 0xC0 | (cp >> 6) as u8;
            *out.add(pos + 1) = 0x80 | (cp & 0x3F) as u8;
        }
        pos += 2;
    } else if cp < 0x10000 {
        unsafe {
            *out.add(pos) = 0xE0 | (cp >> 12) as u8;
            *out.add(pos + 1) = 0x80 | ((cp >> 6) & 0x3F) as u8;
            *out.add(pos + 2) = 0x80 | (cp & 0x3F) as u8;
        }
        pos += 3;
    } else {
        unsafe {
            *out.add(pos) = 0xF0 | (cp >> 18) as u8;
            *out.add(pos + 1) = 0x80 | ((cp >> 12) & 0x3F) as u8;
            *out.add(pos + 2) = 0x80 | ((cp >> 6) & 0x3F) as u8;
            *out.add(pos + 3) = 0x80 | (cp & 0x3F) as u8;
        }
        pos += 4;
    }
    pos
}

/// Decodes the JSON string token at `start` into arena memory.
/// Returns (decoded bytes, position just past the closing quote).
pub fn decode_string(input: &[u8], start: usize) -> Option<(&'static [u8], usize)> {
    let end = scan_string_end(input, start)?;
    // Decoded output never exceeds the raw token length (every escape is
    // shorter than its source spelling; a surrogate pair is 12 -> 4 bytes).
    let cap = end - start;
    let out = arena_alloc(cap.max(1));
    let mut wpos = 0usize;
    let mut i = start + 1;
    let stop = end - 1; // closing quote
    while i < stop {
        match input[i] {
            b'\\' => {
                if i + 1 >= stop {
                    return None;
                }
                match input[i + 1] {
                    b'"' => {
                        unsafe {
                            *out.add(wpos) = b'"';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'\\' => {
                        unsafe {
                            *out.add(wpos) = b'\\';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'/' => {
                        unsafe {
                            *out.add(wpos) = b'/';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'b' => {
                        unsafe {
                            *out.add(wpos) = 0x08;
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'f' => {
                        unsafe {
                            *out.add(wpos) = 0x0C;
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'n' => {
                        unsafe {
                            *out.add(wpos) = b'\n';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'r' => {
                        unsafe {
                            *out.add(wpos) = b'\r';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b't' => {
                        unsafe {
                            *out.add(wpos) = b'\t';
                        }
                        wpos += 1;
                        i += 2;
                    }
                    b'u' => {
                        let cp = hex4(input, i + 2)?;
                        i += 6;
                        if (0xD800..0xDC00).contains(&cp) {
                            // High surrogate: combine with a following low one.
                            if i + 1 < stop && input[i] == b'\\' && input[i + 1] == b'u' {
                                if let Some(lo) = hex4(input, i + 2) {
                                    if (0xDC00..0xE000).contains(&lo) {
                                        let c = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                                        wpos = push_utf8(out, wpos, c);
                                        i += 6;
                                        continue;
                                    }
                                }
                            }
                            wpos = push_utf8(out, wpos, 0xFFFD);
                        } else if (0xDC00..0xE000).contains(&cp) {
                            wpos = push_utf8(out, wpos, 0xFFFD);
                        } else {
                            wpos = push_utf8(out, wpos, cp);
                        }
                    }
                    _ => return None,
                }
            }
            b => {
                unsafe {
                    *out.add(wpos) = b;
                }
                wpos += 1;
                i += 1;
            }
        }
    }
    let bytes: &'static [u8] = unsafe { core::slice::from_raw_parts(out, wpos) };
    Some((bytes, end))
}

/// Skips one JSON value starting at/after `pos` (whitespace tolerant).
pub fn skip_value(input: &[u8], pos: usize) -> usize {
    let mut i = skip_ws(input, pos);
    if i >= input.len() {
        return i;
    }
    match input[i] {
        b'"' => scan_string_end(input, i).unwrap_or(input.len()),
        b'[' | b'{' => {
            let mut depth = 0usize;
            while i < input.len() {
                match input[i] {
                    b'"' => {
                        i = scan_string_end(input, i).unwrap_or(input.len());
                        continue;
                    }
                    b'[' | b'{' => depth += 1,
                    b']' | b'}' => {
                        depth -= 1;
                        if depth == 0 {
                            return i + 1;
                        }
                    }
                    _ => {}
                }
                i += 1;
            }
            i
        }
        _ => {
            while i < input.len()
                && !matches!(input[i], b',' | b'}' | b']' | b' ' | b'\t' | b'\n' | b'\r')
            {
                i += 1;
            }
            i
        }
    }
}

/// Parses a host `mw_select_*` result: JSON array of strings, decoded.
pub fn parse_string_array(input: &'static [u8]) -> StrList {
    let mut list = StrList::new(1000);
    let mut pos = skip_ws(input, 0);
    if pos >= input.len() || input[pos] != b'[' {
        trap();
    }
    pos += 1;
    pos = skip_ws(input, pos);
    if pos < input.len() && input[pos] == b']' {
        return list;
    }
    loop {
        pos = skip_ws(input, pos);
        let (bytes, next) = match decode_string(input, pos) {
            Some(v) => v,
            None => trap(),
        };
        list.push(bytes);
        pos = skip_ws(input, next);
        if pos < input.len() && input[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < input.len() && input[pos] == b']' {
            break;
        }
        trap();
    }
    list
}

/// Exact-count variant (Phase 2, MangaReader line): allocates the result
/// list at the exact element count (counting pre-pass over the valid host
/// JSON) rather than the fixed 1,000-item header above. Kept distinct from
/// `parse_string_array` on purpose: fragment-scoped extraction runs ~15
/// selects per card fragment, and a fixed 1,000-item header (16 KiB) per
/// select exhausts the 16 MiB bump arena on fragment-heavy pages (hijala
/// home: ~79 fragments). The host caps select results at 1,000
/// (`ScriptContract.MAX_SELECT_RESULTS`), so contents are identical for
/// every host-reachable input; only the arena footprint (and the
/// >cap trap boundary membership) differs per family.
pub fn parse_string_array_exact(input: &'static [u8]) -> StrList {
    // Counting pre-pass (no allocation): mirror the decode loop's
    // tokenisation so malformed input traps identically.
    let count = {
        let mut pos = skip_ws(input, 0);
        if pos >= input.len() || input[pos] != b'[' {
            trap();
        }
        pos += 1;
        pos = skip_ws(input, pos);
        let mut n = 0usize;
        loop {
            pos = skip_ws(input, pos);
            if pos < input.len() && input[pos] == b']' {
                break;
            }
            match scan_string_end(input, pos) {
                Some(next) => {
                    n += 1;
                    pos = skip_ws(input, next);
                }
                None => trap(),
            }
            if pos < input.len() && input[pos] == b',' {
                pos += 1;
                continue;
            }
            if pos < input.len() && input[pos] == b']' {
                break;
            }
            trap();
        }
        n
    };
    let mut list = StrList::new(count);
    let mut pos = skip_ws(input, 0);
    if pos >= input.len() || input[pos] != b'[' {
        trap();
    }
    pos += 1;
    pos = skip_ws(input, pos);
    if pos < input.len() && input[pos] == b']' {
        return list;
    }
    loop {
        pos = skip_ws(input, pos);
        let (bytes, next) = match decode_string(input, pos) {
            Some(v) => v,
            None => trap(),
        };
        list.push(bytes);
        pos = skip_ws(input, next);
        if pos < input.len() && input[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < input.len() && input[pos] == b']' {
            break;
        }
        trap();
    }
    list
}

// ─── Grow-on-overflow string list (azora-line variant, Phase 3) ─────────────
//
// DISTINCT type kept alongside `StrList` on purpose (precedent:
// `parse_string_array_exact`): the azora/mangasid/starz line grows its lists
// on overflow (doubling, min 4) instead of trapping, and that difference is
// host-reachable in those guests (fixed-cap lists such as the 16-entry
// alt-titles list and 8/16-entry genre lists overflow on ordinary large
// pages). Unifying the two `push` semantics in either direction would change
// trap->success (or success->trap) outcomes, so the grow line reads this type
// through a guest-local `json` shim (`StrList` alias + `parse_string_array`
// delegating to the grow parser below). `set` keeps the common trap-on-
// out-of-cap semantics (the azora-line `set` body was verified identical).
// Contents are identical to `StrList` for every input that does not overflow.

pub struct GrowStrList {
    pub items: *mut Item,
    pub count: usize,
    pub cap: usize,
}

impl GrowStrList {
    pub fn new(cap: usize) -> Self {
        let cap = if cap == 0 { 1 } else { cap };
        let p = arena_alloc(cap * core::mem::size_of::<Item>()) as *mut Item;
        for i in 0..cap {
            unsafe {
                core::ptr::write(
                    p.add(i),
                    Item {
                        ptr: core::ptr::null_mut(),
                        len: 0,
                    },
                );
            }
        }
        GrowStrList {
            items: p,
            count: 0,
            cap,
        }
    }

    pub fn push(&mut self, bytes: &'static [u8]) {
        if self.count >= self.cap {
            let new_cap = (self.cap * 2).max(4);
            let p = arena_alloc(new_cap * core::mem::size_of::<Item>()) as *mut Item;
            if self.count > 0 {
                unsafe {
                    core::ptr::copy_nonoverlapping(
                        self.items,
                        p,
                        self.count * core::mem::size_of::<Item>(),
                    );
                }
            }
            self.items = p;
            self.cap = new_cap;
        }
        let (ptr, len) = if bytes.is_empty() {
            (core::ptr::addr_of!(EMPTY) as *mut u8, 0u32)
        } else {
            (bytes.as_ptr() as *mut u8, bytes.len() as u32)
        };
        unsafe {
            core::ptr::write(self.items.add(self.count), Item { ptr, len });
        }
        self.count += 1;
    }

    pub fn set(&mut self, i: usize, bytes: &'static [u8]) {
        if i >= self.cap {
            trap();
        }
        let (ptr, len) = if bytes.is_empty() {
            (core::ptr::addr_of!(EMPTY) as *mut u8, 0u32)
        } else {
            (bytes.as_ptr() as *mut u8, bytes.len() as u32)
        };
        unsafe {
            core::ptr::write(self.items.add(i), Item { ptr, len });
        }
        if i >= self.count {
            self.count = i + 1;
        }
    }

    pub fn len(&self) -> usize {
        self.count
    }

    pub fn is_empty(&self) -> bool {
        self.count == 0
    }

    pub fn get_bytes(&self, i: usize) -> &'static [u8] {
        if i >= self.count {
            return &[];
        }
        let it = unsafe { core::ptr::read(self.items.add(i)) };
        if it.ptr.is_null() || it.len == 0 {
            return &[];
        }
        unsafe { core::slice::from_raw_parts(it.ptr, it.len as usize) }
    }

    pub fn get_str(&self, i: usize) -> &'static str {
        str_of(self.get_bytes(i))
    }
}

/// Grow-line `parse_string_array`: identical tokenisation/trap behaviour to
/// `parse_string_array` (fixed 1,000-item header), except the list is a
/// `GrowStrList`, so a >1,000-element host result grows instead of trapping
/// inside the decode loop (host-reachable only via a host select result
/// larger than the documented 1,000 cap; kept for source fidelity).
pub fn parse_string_array_grow(input: &'static [u8]) -> GrowStrList {
    let mut list = GrowStrList::new(1000);
    let mut pos = skip_ws(input, 0);
    if pos >= input.len() || input[pos] != b'[' {
        trap();
    }
    pos += 1;
    pos = skip_ws(input, pos);
    if pos < input.len() && input[pos] == b']' {
        return list;
    }
    loop {
        pos = skip_ws(input, pos);
        let (bytes, next) = match decode_string(input, pos) {
            Some(v) => v,
            None => trap(),
        };
        list.push(bytes);
        pos = skip_ws(input, next);
        if pos < input.len() && input[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < input.len() && input[pos] == b']' {
            break;
        }
        trap();
    }
    list
}
