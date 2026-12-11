//! manonga.online — WASM guest port of the `source.js` script canary
//! (dashboard/public/plugins/manonga/v11/source.js, bridge API v1).
//!
//! Guest ABI per `tmp/plan/wasm-contract-freeze.md` §1 (the same contract
//! `core/source/wasm/WasmRunner.kt` enforces):
//!   exports: `memory`, `mw_alloc(len:i32)->i32` (0 on failure, non-zero for
//!            len 0), `mw_invoke(entry:i32, ptr:i32, len:i32)->i64` packed
//!            FREEZE order (bits 0..31 = ptr, bits 32..63 = len) pointing at
//!            a UTF-8 JSON result document.
//!   imports (module "mw", freeze §1.3): `mw_fetch`, `mw_parse`,
//!            `mw_select_text`, `mw_select_attr`, `mw_resolve_url`,
//!            `mw_log`. (`mw_select_html` is unused by manonga and is not
//!            imported.) The host does ALL HTML parsing; this guest only
//!            orchestrates strings/arrays and builds result JSON by hand —
//!            `no_std`, core only, no allocator beyond the bump arena below.
//!
//! Entry ids (freeze §1.2): 0=home, 1=detail, 2=pages, 3=search, 4=browse,
//! 5=genres. The LOGIC is ported from v11 `source.js` entry-for-entry
//! (same routes, selectors, field names and skip rules) — see
//! `tmp/plan/manonga-wasm-port-report.md` for the parity table and the JS
//! defects deliberately not carried over (the per-card `pickSrc` re-query,
//! and the featured-indexed `coverBySlug` rebuild in `home`).
//!
//! One instance serves exactly one call (freeze §1.1): the bump arena is
//! never reset or freed inside `mw_invoke` (the host's `mw_alloc` writes
//! land in the same arena, interleaved with guest allocations, and the
//! instance is discarded afterwards). Resetting at invoke entry would
//! clobber the host-laid-out ctx buffer, so it must never happen.

#![no_std]

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

#[link(wasm_import_module = "mw")]
extern "C" {
    fn mw_fetch(
        method_ptr: i32,
        method_len: i32,
        url_ptr: i32,
        url_len: i32,
        body_ptr: i32,
        body_len: i32,
        headers_ptr: i32,
        headers_len: i32,
    ) -> i64;
    fn mw_parse(html_ptr: i32, html_len: i32, base_ptr: i32, base_len: i32) -> i32;
    fn mw_select_text(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    fn mw_select_attr(handle: i32, sel_ptr: i32, sel_len: i32, attr_ptr: i32, attr_len: i32)
        -> i64;
    fn mw_resolve_url(handle: i32, href_ptr: i32, href_len: i32) -> i64;
    fn mw_log(level_ptr: i32, level_len: i32, msg_ptr: i32, msg_len: i32) -> i32;
}

// ─── Bump arena (guest allocations + host `mw_alloc` share it) ──────────────
//
// 16 MiB: comfortably admits the manifest's 10 MiB per-fetch cap plus the
// select-result JSON and a growable result writer on top, while the module's
// declared initial memory stays far below the freeze Q15 ceiling (2,048
// pages). The zero-initialised static is BSS — it does not inflate the file.
const HEAP_SIZE: usize = 16 * 1024 * 1024;
static mut HEAP: [u8; HEAP_SIZE] = [0; HEAP_SIZE];
static mut NEXT: usize = 4096; // leave the low memory region to Rust data/stack
static EMPTY: u8 = 0;

fn trap() -> ! {
    // Real Wasm `unreachable` (cf. wasm-contract-guest-lib.rs): Chicory
    // surfaces it as a trap; the runner then maps any recorded import error
    // code, else ScriptResultException (freeze §1.4). Used where the JS
    // oracle throws (bridge refusal, "no title", bad search shape).
    core::arch::wasm32::unreachable()
}

fn arena_alloc_raw(need: usize) -> *mut u8 {
    let need = (need + 7) & !7usize;
    unsafe {
        let start = NEXT;
        let end = match start.checked_add(need) {
            Some(e) => e,
            None => return core::ptr::null_mut(),
        };
        if end > HEAP_SIZE {
            return core::ptr::null_mut();
        }
        NEXT = end;
        (core::ptr::addr_of_mut!(HEAP) as *mut u8).add(start)
    }
}

fn arena_alloc(n: usize) -> *mut u8 {
    let p = arena_alloc_raw(n);
    if p.is_null() {
        trap();
    }
    p
}

#[no_mangle]
pub extern "C" fn mw_alloc(size: i32) -> i32 {
    if size < 0 {
        return 0;
    }
    // Freeze §1.2: len == 0 must still return a non-zero pointer (the host's
    // success signal for legitimately empty results).
    let want = if size == 0 { 8usize } else { size as usize };
    let p = arena_alloc_raw(want);
    if p.is_null() {
        0
    } else {
        p as usize as i32
    }
}

/// Slice of arena/host memory. Sound here because the bump arena never
/// moves, is never freed, and the instance lives for exactly one call.
fn slice_static(ptr: i32, len: i32) -> &'static [u8] {
    if ptr <= 0 || len <= 0 {
        return &[];
    }
    unsafe { core::slice::from_raw_parts(ptr as *const u8, len as usize) }
}

fn str_of(bytes: &'static [u8]) -> &'static str {
    core::str::from_utf8(bytes).unwrap_or("")
}

fn ptr_len(s: &str) -> (i32, i32) {
    (s.as_ptr() as usize as i32, s.len() as i32)
}

fn unpack(v: i64) -> (i32, i32) {
    // Freeze §1.2 packing: bits 0..31 = ptr, bits 32..63 = len.
    (v as i32, (v >> 32) as i32)
}

fn arena_copy(bytes: &[u8]) -> &'static [u8] {
    if bytes.is_empty() {
        return &[];
    }
    let p = arena_alloc(bytes.len());
    unsafe {
        core::ptr::copy_nonoverlapping(bytes.as_ptr(), p, bytes.len());
        core::slice::from_raw_parts(p, bytes.len())
    }
}

fn arena_concat(parts: &[&str]) -> &'static str {
    let mut total = 0usize;
    for p in parts {
        total += p.len();
    }
    if total == 0 {
        return "";
    }
    let buf = arena_alloc(total);
    let mut off = 0usize;
    for p in parts {
        unsafe {
            core::ptr::copy_nonoverlapping(p.as_ptr(), buf.add(off), p.len());
        }
        off += p.len();
    }
    str_of(unsafe { core::slice::from_raw_parts(buf, total) })
}

// ─── Growable JSON writer (arena-backed, never silently truncates) ──────────

struct Writer {
    ptr: *mut u8,
    len: usize,
    cap: usize,
}

impl Writer {
    fn new(cap: usize) -> Self {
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

    fn push(&mut self, b: u8) {
        self.ensure(1);
        unsafe {
            *self.ptr.add(self.len) = b;
        }
        self.len += 1;
    }

    fn bytes(&mut self, bs: &[u8]) {
        self.ensure(bs.len());
        unsafe {
            core::ptr::copy_nonoverlapping(bs.as_ptr(), self.ptr.add(self.len), bs.len());
        }
        self.len += bs.len();
    }

    fn s(&mut self, s: &str) {
        self.bytes(s.as_bytes());
    }

    fn escaped(&mut self, bs: &[u8]) {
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

    fn quoted(&mut self, s: &str) {
        self.push(b'"');
        self.escaped(s.as_bytes());
        self.push(b'"');
    }

    fn num_u64(&mut self, mut v: u64) {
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
    fn number_parts(&mut self, neg: bool, int_part: &str, frac_part: Option<&str>) {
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

    fn packed(&self) -> i64 {
        ((self.len as i64) << 32) | (self.ptr as usize as i64 & 0xffff_ffff)
    }
}

// ─── String lists (arena-backed; host caps select results at 1,000) ─────────

#[derive(Clone, Copy)]
struct Item {
    ptr: *mut u8,
    len: u32,
}

struct StrList {
    items: *mut Item,
    count: usize,
    cap: usize,
}

impl StrList {
    fn new(cap: usize) -> Self {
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

    fn push(&mut self, bytes: &'static [u8]) {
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

    fn len(&self) -> usize {
        self.count
    }

    fn get_bytes(&self, i: usize) -> &'static [u8] {
        if i >= self.count {
            return &[];
        }
        let it = unsafe { core::ptr::read(self.items.add(i)) };
        if it.ptr.is_null() || it.len == 0 {
            return &[];
        }
        unsafe { core::slice::from_raw_parts(it.ptr, it.len as usize) }
    }

    fn get_str(&self, i: usize) -> &'static str {
        str_of(self.get_bytes(i))
    }
}

// ─── Minimal JSON reading (host JSON is valid; decode escapes properly) ─────

fn skip_ws(input: &[u8], mut pos: usize) -> usize {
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
fn decode_string(input: &[u8], start: usize) -> Option<(&'static [u8], usize)> {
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
fn skip_value(input: &[u8], pos: usize) -> usize {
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
fn parse_string_array(input: &'static [u8]) -> StrList {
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

// ─── ctx (freeze §1.5; fields ScriptScraper/WasmScraper build) ──────────────

struct PageNum {
    neg: bool,
    int_part: &'static str,
    frac_part: Option<&'static str>,
    value: f64,
}

struct Ctx {
    base_url: Option<&'static str>,
    slug: Option<&'static str>,
    chapter_url: Option<&'static str>,
    query: Option<&'static str>,
    genre: Option<&'static str>,
    page: Option<PageNum>,
}

impl Ctx {
    fn base(&self) -> &'static str {
        self.base_url.unwrap_or("")
    }
    fn slug(&self) -> &'static str {
        self.slug.unwrap_or("")
    }
    fn chapter_url(&self) -> &'static str {
        self.chapter_url.unwrap_or("")
    }
    /// JS `ctx.page && ctx.page > 0 ? ctx.page : 1` (browse).
    fn page_value(&self) -> (bool, &'static str, Option<&'static str>) {
        match &self.page {
            Some(p) if p.value > 0.0 => (p.neg, p.int_part, p.frac_part),
            _ => (false, "1", None),
        }
    }
}

fn parse_number_token(tok: &'static [u8]) -> PageNum {
    let s = str_of(tok);
    let (neg, rest) = match s.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    let bytes = rest.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let int_part = &rest[..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < bytes.len() && bytes[i] == b'.' {
        let start = i + 1;
        let mut j = start;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > start {
            frac_part = Some(&rest[start..j]);
            for &b in &bytes[start..j] {
                frac_val = frac_val * 10.0 + (b - b'0') as f64;
                frac_scale *= 10.0;
            }
            i = j;
        }
    }
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    let mut value = int_val + frac_val / frac_scale;
    // Exponent (Jackson never emits one for an Int page; handled for safety).
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        let mut j = i + 1;
        let mut eneg = false;
        if j < bytes.len() && (bytes[j] == b'-' || bytes[j] == b'+') {
            eneg = bytes[j] == b'-';
            j += 1;
        }
        let mut exp = 0i32;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            exp = exp * 10 + (bytes[j] - b'0') as i32;
            j += 1;
        }
        let mut m = 1.0f64;
        let mut k = 0;
        while k < exp {
            m *= 10.0;
            k += 1;
        }
        value = if eneg { value / m } else { value * m };
    }
    if neg {
        value = -value;
    }
    PageNum {
        neg,
        int_part,
        frac_part,
        value,
    }
}

fn parse_ctx(ctx: &'static [u8]) -> Ctx {
    let mut out = Ctx {
        base_url: None,
        slug: None,
        chapter_url: None,
        query: None,
        genre: None,
        page: None,
    };
    let mut pos = skip_ws(ctx, 0);
    if pos >= ctx.len() || ctx[pos] != b'{' {
        return out;
    }
    pos += 1;
    loop {
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() || ctx[pos] == b'}' {
            break;
        }
        let (key_bytes, next) = match decode_string(ctx, pos) {
            Some(v) => v,
            None => break,
        };
        let key = str_of(key_bytes);
        pos = skip_ws(ctx, next);
        if pos < ctx.len() && ctx[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(ctx, pos);
        if pos >= ctx.len() {
            break;
        }
        if ctx[pos] == b'"' {
            let (val_bytes, vnext) = match decode_string(ctx, pos) {
                Some(v) => v,
                None => break,
            };
            let val = str_of(val_bytes);
            match key {
                "baseUrl" => out.base_url = Some(val),
                "slug" => out.slug = Some(val),
                "chapterUrl" => out.chapter_url = Some(val),
                "query" => out.query = Some(val),
                "genre" => out.genre = Some(val),
                _ => {}
            }
            pos = vnext;
        } else if ctx[pos] == b'-' || ctx[pos].is_ascii_digit() {
            let start = pos;
            let mut i = pos;
            while i < ctx.len() && matches!(ctx[i], b'0'..=b'9' | b'-' | b'+' | b'.' | b'e' | b'E')
            {
                i += 1;
            }
            if key == "page" {
                out.page = Some(parse_number_token(&ctx[start..i]));
            }
            pos = i;
        } else {
            pos = skip_value(ctx, pos);
        }
        pos = skip_ws(ctx, pos);
        if pos < ctx.len() && ctx[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < ctx.len() && ctx[pos] == b'}' {
            break;
        }
        // Tolerate trailing junk by stopping (host ctx is well-formed).
        if pos >= ctx.len() {
            break;
        }
    }
    out
}

// ─── Host import wrappers (JS throw == trap here; the runner maps the
// recorded import error code back onto the ScriptException hierarchy) ───────

fn fetch_get(url: &str) -> &'static [u8] {
    let (mp, ml) = ptr_len("GET");
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len("{}");
    let body_ptr = core::ptr::addr_of!(EMPTY) as usize as i32;
    let v = unsafe { mw_fetch(mp, ml, up, ul, body_ptr, 0, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    slice_static(p, l)
}

fn parse_doc(html: &'static [u8], base: Option<&str>) -> i32 {
    let (bp, bl) = match base {
        Some(b) => ptr_len(b),
        None => (0, 0),
    };
    let h = unsafe { mw_parse(html.as_ptr() as usize as i32, html.len() as i32, bp, bl) };
    if h <= 0 {
        trap();
    }
    h
}

fn select_text(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_text(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

fn select_attr(handle: i32, selector: &str, attr: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let (ap, al) = ptr_len(attr);
    let v = unsafe { mw_select_attr(handle, sp, sl, ap, al) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

fn resolve_url(handle: i32, href: &str) -> &'static str {
    let (hp, hl) = ptr_len(href);
    let v = unsafe { mw_resolve_url(handle, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    str_of(slice_static(p, l))
}

fn log_line(level: &str, msg: &str) {
    let (lp, ll) = ptr_len(level);
    let (mp, ml) = ptr_len(msg);
    let _ = unsafe { mw_log(lp, ll, mp, ml) };
}

// ─── JS-logic helpers ────────────────────────────────────────────────────────

/// `lastSegment` (source.js): last non-empty `/` segment before any `?`.
fn last_segment(href: &str) -> &'static str {
    // SAFETY of 'static: href is always an arena/ctx slice in this guest.
    let href: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(href) };
    let no_query = href.split('?').next().unwrap_or("");
    let mut last: &'static str = "";
    for seg in no_query.split('/') {
        if !seg.is_empty() {
            last = seg;
        }
    }
    last
}

/// Second-to-last non-empty segment (home `latest` manga slug derivation).
fn second_last_segment(url: &str) -> &'static str {
    let url: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(url) };
    let no_query = url.split('?').next().unwrap_or("");
    let mut prev: &'static str = "";
    let mut last: &'static str = "";
    for seg in no_query.split('/') {
        if !seg.is_empty() {
            prev = last;
            last = seg;
        }
    }
    prev
}

/// `firstNum` (source.js): first `[0-9]+(\.[0-9]+)?` run, as digit parts.
fn first_num(text: &str) -> Option<(&'static str, Option<&'static str>, f64)> {
    // SAFETY of 'static: text is always an arena slice in this guest.
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(text) };
    let bytes = s.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && !bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i >= bytes.len() {
        return None;
    }
    let int_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let int_part = &s[int_start..i];
    let mut frac_part: Option<&'static str> = None;
    let mut frac_val = 0.0f64;
    let mut frac_scale = 1.0f64;
    if i < bytes.len() && bytes[i] == b'.' {
        let fs = i + 1;
        let mut j = fs;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > fs {
            frac_part = Some(&s[fs..j]);
            for &b in &bytes[fs..j] {
                frac_val = frac_val * 10.0 + (b - b'0') as f64;
                frac_scale *= 10.0;
            }
            i = j;
        }
    }
    let _ = i;
    let mut int_val = 0.0f64;
    for &b in int_part.as_bytes() {
        int_val = int_val * 10.0 + (b - b'0') as f64;
    }
    Some((int_part, frac_part, int_val + frac_val / frac_scale))
}

fn starts_with_data_ci(s: &str) -> bool {
    s.len() >= 5 && s[..5].eq_ignore_ascii_case("data:")
}

fn contains_ci_ascii(hay: &str, needle_lower: &str) -> bool {
    let h = hay.as_bytes();
    let n = needle_lower.as_bytes();
    if n.is_empty() {
        return true;
    }
    if h.len() < n.len() {
        return false;
    }
    let mut i = 0usize;
    while i + n.len() <= h.len() {
        let mut ok = true;
        for k in 0..n.len() {
            if h[i + k].to_ascii_lowercase() != n[k] {
                ok = false;
                break;
            }
        }
        if ok {
            return true;
        }
        i += 1;
    }
    false
}

/// JS `pickSrc`, minus its per-card re-query (both attribute lists are
/// selected once by the caller; the selection semantics are identical).
fn pick_src(doc: i32, data_srcs: &StrList, srcs: &StrList, index: usize) -> &'static str {
    let mut raw: &'static str = data_srcs.get_str(index).trim();
    if raw.is_empty() {
        raw = srcs.get_str(index).trim();
    }
    if raw.is_empty() || starts_with_data_ci(raw) {
        return "";
    }
    resolve_url(doc, raw)
}

fn find_index(list: &StrList, needle: &str) -> Option<usize> {
    for i in 0..list.len() {
        if list.get_str(i) == needle {
            return Some(i);
        }
    }
    None
}

/// `encodeURIComponent` (source.js search): JS unreserved set passes through,
/// everything else becomes uppercase `%XX` of the UTF-8 bytes.
fn encode_component(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let out = arena_alloc(bytes.len() * 3 + 1);
    let mut w = 0usize;
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for &b in bytes {
        let unreserved = b.is_ascii_alphanumeric()
            || matches!(
                b,
                b'-' | b'_' | b'.' | b'!' | b'~' | b'*' | b'\'' | b'(' | b')'
            );
        if unreserved {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        } else {
            unsafe {
                *out.add(w) = b'%';
                *out.add(w + 1) = HEX[(b >> 4) as usize];
                *out.add(w + 2) = HEX[(b & 15) as usize];
            }
            w += 3;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

// GENRE_CATS (source.js browse): Arabic genre name -> ?cat= id. Exact-key
// lookup, as in JS; unknown genres fall back to the unfiltered list.
const GENRE_CATS: &[(&str, &str)] = &[
    ("أكشن", "1"),
    ("مغامرة", "2"),
    ("كوميدي", "3"),
    ("شياطين", "4"),
    ("دراما", "5"),
    ("إيتشي", "6"),
    ("خيال", "7"),
    ("انحراف جنسي", "8"),
    ("حريم", "9"),
    ("تاريخي", "10"),
    ("رعب", "11"),
    ("جوسي", "12"),
    ("فنون قتالية", "13"),
    ("ناضج", "14"),
    ("ميكا", "15"),
    ("غموض", "16"),
    ("وان شوت", "17"),
    ("نفسي", "18"),
    ("رومنسي", "19"),
    ("حياة مدرسية", "20"),
    ("خيال علمي", "21"),
    ("سينين", "22"),
    ("شوجو", "23"),
    ("شوجو أي", "24"),
    ("شونين", "25"),
    ("شونين أي", "26"),
    ("شريحة من الحياة", "27"),
    ("رياضة", "28"),
    ("خارق للطبيعة", "29"),
    ("مأساة", "30"),
    ("مصاصي الدماء", "31"),
    ("سحر", "32"),
    ("ويب تون", "35"),
    ("دوجينشي", "36"),
];

fn genre_cat(genre: &str) -> Option<&'static str> {
    for &(name, id) in GENRE_CATS {
        if name == genre {
            return Some(id);
        }
    }
    None
}

// ─── Entries ─────────────────────────────────────────────────────────────────

fn write_manga_item(w: &mut Writer, slug: &str, title: &str, cover: &str, first: bool) {
    if !first {
        w.push(b',');
    }
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.push(b'}');
}

fn entry_home(ctx: &Ctx) -> i64 {
    // JS: log("info", "manonga-canary", "payload v3 home") — the Rhino LogFn
    // reads args[1] as the message, so "manonga-canary" is the observable
    // line; the third argument never reaches a log. Ported observably.
    log_line("info", "manonga-canary");
    let base = ctx.base();
    let url = arena_concat(&[base, "/"]);
    let doc = parse_doc(fetch_get(url), Some(base));

    let titles = select_text(doc, ".manga-item .manga-heading a");
    let hrefs = select_attr(doc, ".manga-item .manga-heading a", "href");
    let ch_texts = select_text(doc, ".manga-item .manga-chapter a");
    let ch_hrefs = select_attr(doc, ".manga-item .manga-chapter a", "href");
    let cover_ds = select_attr(doc, ".manga-item .right-image img", "data-src");
    let cover_ss = select_attr(doc, ".manga-item .right-image img", "src");

    let mut f_slugs = StrList::new(titles.len());
    let mut f_titles = StrList::new(titles.len());
    let mut f_covers = StrList::new(titles.len());
    for i in 0..titles.len() {
        let resolved = resolve_url(doc, hrefs.get_str(i));
        let slug = last_segment(resolved);
        let title: &'static str = titles.get_str(i).trim();
        if slug.is_empty() || title.is_empty() {
            continue;
        }
        let cover = pick_src(doc, &cover_ds, &cover_ss, i);
        f_slugs.push(slug.as_bytes());
        f_titles.push(title.as_bytes());
        f_covers.push(cover.as_bytes());
    }

    // Latest chapter cards. (JS rebuilt its slug->cover map afterwards from
    // `hrefs[featuredIndex]`, misaligning covers whenever a heading was
    // skipped; the maps above are built during the featured pass instead —
    // same result on well-formed pages, correct on skipped cards.)
    let mut w = Writer::new(64 * 1024);
    w.s("{\"featured\":[");
    for i in 0..f_slugs.len() {
        write_manga_item(
            &mut w,
            f_slugs.get_str(i),
            f_titles.get_str(i),
            f_covers.get_str(i),
            i == 0,
        );
    }
    w.s("],\"latest\":[");
    let mut first = true;
    for j in 0..ch_texts.len() {
        let (int_part, frac_part, value) = match first_num(ch_texts.get_str(j)) {
            Some(v) => v,
            None => continue,
        };
        if !value.is_finite() {
            continue;
        }
        let curl = resolve_url(doc, ch_hrefs.get_str(j));
        let mslug = second_last_segment(curl);
        if mslug.is_empty() || curl.is_empty() {
            continue;
        }
        let (m_title, m_cover) = match find_index(&f_slugs, mslug) {
            Some(idx) => (f_titles.get_str(idx), f_covers.get_str(idx)),
            None => (mslug, ""),
        };
        if !first {
            w.push(b',');
        }
        first = false;
        w.s("{\"mangaSlug\":");
        w.quoted(mslug);
        w.s(",\"mangaTitle\":");
        w.quoted(m_title);
        w.s(",\"coverUrl\":");
        w.quoted(m_cover);
        w.s(",\"chapterNumber\":");
        w.number_parts(false, int_part, frac_part);
        w.s(",\"chapterUrl\":");
        w.quoted(curl);
        w.push(b'}');
    }
    w.s("],\"trending\":[");
    let trending = if f_slugs.len() < 8 { f_slugs.len() } else { 8 };
    for i in 0..trending {
        write_manga_item(
            &mut w,
            f_slugs.get_str(i),
            f_titles.get_str(i),
            f_covers.get_str(i),
            i == 0,
        );
    }
    w.s("]}");
    w.packed()
}

fn entry_browse(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let (neg, page_int, page_frac) = ctx.page_value();
    let mut page_w = Writer::new(32);
    page_w.number_parts(neg, page_int, page_frac);
    let page_text = str_of(unsafe { core::slice::from_raw_parts(page_w.ptr, page_w.len) });
    let mut url = arena_concat(&[base, "/manga-list?page=", page_text]);
    if let Some(genre) = ctx.genre {
        if !genre.is_empty() {
            match genre_cat(genre) {
                Some(cat) => {
                    url = arena_concat(&[url, "&cat=", cat]);
                }
                None => {
                    let msg = arena_concat(&["unknown genre, unfiltered: ", genre]);
                    log_line("info", msg);
                }
            }
        }
    }
    let doc = parse_doc(fetch_get(url), Some(base));
    let titles = select_text(doc, ".col-sm-4 .media-heading a");
    let hrefs = select_attr(doc, ".col-sm-4 .media-heading a", "href");
    let cover_ds = select_attr(doc, ".col-sm-4 .chapter-image img", "data-src");
    let cover_ss = select_attr(doc, ".col-sm-4 .chapter-image img", "src");

    let mut w = Writer::new(32 * 1024);
    w.push(b'[');
    let mut first = true;
    for i in 0..titles.len() {
        let resolved = resolve_url(doc, hrefs.get_str(i));
        let slug = last_segment(resolved);
        let title: &'static str = titles.get_str(i).trim();
        if slug.is_empty() || title.is_empty() {
            continue;
        }
        let cover = pick_src(doc, &cover_ds, &cover_ss, i);
        write_manga_item(&mut w, slug, title, cover, first);
        first = false;
    }
    w.push(b']');
    w.packed()
}

/// Parses the search endpoint body: `{"suggestions":[{"value","data"}]}`.
/// Mirrors JS: missing/null `suggestions` (or a non-object body) -> empty;
/// a present non-array, non-null `suggestions` throws ("bad search shape").
fn parse_suggestions(body: &'static [u8]) -> (StrList, StrList) {
    let mut titles = StrList::new(1024);
    let mut slugs = StrList::new(1024);
    let mut pos = skip_ws(body, 0);
    if pos >= body.len() || body[pos] != b'{' {
        return (titles, slugs);
    }
    pos += 1;
    loop {
        pos = skip_ws(body, pos);
        if pos >= body.len() || body[pos] == b'}' {
            break;
        }
        let (key_bytes, next) = match decode_string(body, pos) {
            Some(v) => v,
            None => break,
        };
        let key = str_of(key_bytes);
        pos = skip_ws(body, next);
        if pos < body.len() && body[pos] == b':' {
            pos += 1;
        }
        pos = skip_ws(body, pos);
        if key == "suggestions" {
            if pos < body.len() && body[pos] == b'n' {
                // null -> (res && res.suggestions) || [] -> empty.
                titles = StrList::new(1024);
                slugs = StrList::new(1024);
                pos = skip_value(body, pos);
            } else if pos < body.len() && body[pos] == b'[' {
                titles = StrList::new(1024);
                slugs = StrList::new(1024);
                pos += 1;
                pos = skip_ws(body, pos);
                if pos < body.len() && body[pos] == b']' {
                    pos += 1;
                } else {
                    loop {
                        pos = skip_ws(body, pos);
                        let (mut title, mut slug): (&'static [u8], &'static [u8]) = (&[], &[]);
                        if pos < body.len() && body[pos] == b'{' {
                            pos += 1;
                            loop {
                                pos = skip_ws(body, pos);
                                if pos >= body.len() || body[pos] == b'}' {
                                    pos += 1;
                                    break;
                                }
                                let (k_bytes, k_next) = match decode_string(body, pos) {
                                    Some(v) => v,
                                    None => break,
                                };
                                let k = str_of(k_bytes);
                                pos = skip_ws(body, k_next);
                                if pos < body.len() && body[pos] == b':' {
                                    pos += 1;
                                }
                                pos = skip_ws(body, pos);
                                if pos < body.len() && body[pos] == b'"' {
                                    match decode_string(body, pos) {
                                        Some((vb, vn)) => {
                                            if k == "value" {
                                                title = vb;
                                            } else if k == "data" {
                                                slug = vb;
                                            }
                                            pos = vn;
                                        }
                                        None => break,
                                    }
                                } else {
                                    pos = skip_value(body, pos);
                                }
                                pos = skip_ws(body, pos);
                                if pos < body.len() && body[pos] == b',' {
                                    pos += 1;
                                    continue;
                                }
                                if pos < body.len() && body[pos] == b'}' {
                                    pos += 1;
                                    break;
                                }
                                if pos >= body.len() {
                                    break;
                                }
                            }
                        } else {
                            pos = skip_value(body, pos);
                        }
                        titles.push(title);
                        slugs.push(slug);
                        pos = skip_ws(body, pos);
                        if pos < body.len() && body[pos] == b',' {
                            pos += 1;
                            continue;
                        }
                        if pos < body.len() && body[pos] == b']' {
                            pos += 1;
                            break;
                        }
                        if pos >= body.len() {
                            break;
                        }
                    }
                }
            } else {
                trap(); // JS: throw new Error("bad search shape")
            }
        } else {
            pos = skip_value(body, pos);
        }
        pos = skip_ws(body, pos);
        if pos < body.len() && body[pos] == b',' {
            pos += 1;
            continue;
        }
        if pos < body.len() && body[pos] == b'}' {
            break;
        }
        if pos >= body.len() {
            break;
        }
    }
    (titles, slugs)
}

fn entry_search(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let query = ctx.query.unwrap_or("");
    let url = arena_concat(&[base, "/search?query=", encode_component(query)]);
    let body = fetch_get(url);
    let (titles, slugs) = parse_suggestions(body);
    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    let mut first = true;
    for i in 0..titles.len() {
        let title: &'static str = titles.get_str(i).trim();
        let slug: &'static str = slugs.get_str(i).trim();
        if title.is_empty() || slug.is_empty() {
            continue;
        }
        if !first {
            w.push(b',');
        }
        first = false;
        w.s("{\"id\":");
        w.quoted(slug);
        w.s(",\"slug\":");
        w.quoted(slug);
        w.s(",\"title\":");
        w.quoted(title);
        w.push(b'}');
    }
    w.push(b']');
    w.packed()
}

fn h3_value(lines: &StrList, label: &str) -> &'static str {
    for i in 0..lines.len() {
        let t: &'static str = lines.get_str(i).trim();
        if let Some(rest) = t.strip_prefix(label) {
            return rest.trim();
        }
    }
    ""
}

/// JS detail title cleanup:
/// `trim(raw.replace(/^مانجا\s+/, "").replace(/\s*مترجمة\s*\|\s*مانجا اون لاين\s*$/, ""))`
fn clean_detail_title(raw: &str) -> &'static str {
    let s: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(raw) };
    let after_prefix: &'static str = match s.strip_prefix("مانجا") {
        Some(rest)
            if rest
                .chars()
                .next()
                .map(|c| c.is_whitespace())
                .unwrap_or(false) =>
        {
            rest.trim_start()
        }
        _ => s,
    };
    let trimmed_end = after_prefix.trim_end();
    let after_suffix: &'static str = {
        let suf = "مانجا اون لاين";
        let mut result: &'static str = after_prefix;
        if let Some(u) = trimmed_end.strip_suffix(suf) {
            if let Some(v) = u.trim_end().strip_suffix('|') {
                if let Some(wrec) = v.trim_end().strip_suffix("مترجمة") {
                    result = wrec.trim_end();
                }
            }
        }
        result
    };
    after_suffix.trim()
}

fn extract_views(s: &str) -> &'static str {
    let bytes = s.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() && !bytes[i].is_ascii_digit() && bytes[i] != b',' {
        i += 1;
    }
    if i >= bytes.len() {
        return "";
    }
    let start = i;
    while i < bytes.len() && (bytes[i].is_ascii_digit() || bytes[i] == b',') {
        i += 1;
    }
    let run = &bytes[start..i];
    let out = arena_alloc(run.len().max(1));
    let mut w = 0usize;
    for &b in run {
        if b != b',' {
            unsafe {
                *out.add(w) = b;
            }
            w += 1;
        }
    }
    str_of(unsafe { core::slice::from_raw_parts(out, w) })
}

fn entry_detail(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let slug = ctx.slug();
    let url = arena_concat(&[base, "/manga/", slug, "/"]);
    let doc = parse_doc(fetch_get(url), Some(base));

    let title_lines = select_text(doc, "title");
    let raw_title = title_lines.get_str(0);
    let title = clean_detail_title(raw_title);
    if title.is_empty() {
        trap(); // JS: throw new Error("no title")
    }

    let cover_imgs = select_attr(doc, "img.img-responsive", "src");
    let mut cover: &'static str = "";
    for i in 0..cover_imgs.len() {
        let u = resolve_url(doc, cover_imgs.get_str(i));
        if u.contains("/uploads/manga/") {
            cover = u;
            break;
        }
    }

    let h3s = select_text(doc, "h3");
    let author = h3_value(&h3s, "المؤلف :");
    let artist = h3_value(&h3s, "الرسام :");
    let status = h3_value(&h3s, "الحالة :");
    let genres_raw = h3_value(&h3s, "التصنيفات :");
    let type_raw = h3_value(&h3s, "النوع :");
    let type_val: &'static str =
        if type_raw.contains("صينية") || contains_ci_ascii(type_raw, "manhua") {
            "manhua"
        } else if type_raw.contains("كورية") || contains_ci_ascii(type_raw, "manhwa") {
            "manhwa"
        } else if type_raw.contains("مانجا") || contains_ci_ascii(type_raw, "manga") {
            "manga"
        } else {
            type_raw
        };
    let views = extract_views(h3_value(&h3s, "الزيارة :"));

    // Genres: JS `value.split(",").map(trim).filter(Boolean)`.
    let mut genres = StrList::new(16);
    for part in genres_raw.split(',') {
        let t: &'static str = part.trim();
        // SAFETY of 'static: part is a subslice of the arena h3 string.
        let t: &'static str = unsafe { core::mem::transmute::<&str, &'static str>(t) };
        if !t.is_empty() {
            genres.push(arena_copy(t.as_bytes()));
        }
    }

    let ch_texts = select_text(doc, "ul.chapters li h5 a");
    let ch_hrefs = select_attr(doc, "ul.chapters li h5 a", "href");
    let mut c_ints = StrList::new(ch_texts.len());
    let mut c_fracs = StrList::new(ch_texts.len());
    let mut c_titles = StrList::new(ch_texts.len());
    let mut c_urls = StrList::new(ch_texts.len());
    for i in 0..ch_texts.len() {
        let (int_part, frac_part, value) = match first_num(ch_texts.get_str(i)) {
            Some(v) => v,
            None => continue,
        };
        if !value.is_finite() {
            continue;
        }
        let ch_url = resolve_url(doc, ch_hrefs.get_str(i));
        if ch_url.is_empty() {
            continue;
        }
        c_ints.push(arena_copy(int_part.as_bytes()));
        c_fracs.push(arena_copy(frac_part.unwrap_or("").as_bytes()));
        c_titles.push(arena_copy(ch_texts.get_str(i).trim().as_bytes()));
        c_urls.push(arena_copy(ch_url.as_bytes()));
    }

    let mut w = Writer::new(32 * 1024);
    w.s("{\"id\":");
    w.quoted(slug);
    w.s(",\"slug\":");
    w.quoted(slug);
    w.s(",\"title\":");
    w.quoted(title);
    w.s(",\"coverUrl\":");
    w.quoted(cover);
    w.s(",\"authorName\":");
    w.quoted(author);
    w.s(",\"artistName\":");
    w.quoted(artist);
    w.s(",\"status\":");
    w.quoted(status);
    w.s(",\"type\":");
    w.quoted(type_val);
    w.s(",\"genres\":[");
    for i in 0..genres.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(genres.get_str(i));
    }
    w.s("],\"views\":");
    w.quoted(views);
    w.s(",\"totalChapters\":");
    w.num_u64(c_ints.len() as u64);
    w.s(",\"chapters\":[");
    for i in 0..c_ints.len() {
        if i > 0 {
            w.push(b',');
        }
        let frac = c_fracs.get_str(i);
        w.s("{\"number\":");
        w.number_parts(
            false,
            c_ints.get_str(i),
            if frac.is_empty() { None } else { Some(frac) },
        );
        w.s(",\"title\":");
        w.quoted(c_titles.get_str(i));
        w.s(",\"url\":");
        w.quoted(c_urls.get_str(i));
        w.push(b'}');
    }
    w.s("]}");
    w.packed()
}

fn entry_pages(ctx: &Ctx) -> i64 {
    let chapter_url = ctx.chapter_url();
    let doc = parse_doc(fetch_get(chapter_url), Some(chapter_url));
    let data_srcs = select_attr(doc, "img", "data-src");
    let srcs = select_attr(doc, "img", "src");
    let n = core::cmp::max(data_srcs.len(), srcs.len());

    let mut seen = StrList::new(n);
    let mut urls = StrList::new(n);
    for i in 0..n {
        let mut raw: &'static str = data_srcs.get_str(i).trim();
        if raw.is_empty() {
            raw = srcs.get_str(i).trim();
        }
        if raw.is_empty() || starts_with_data_ci(raw) {
            continue;
        }
        let u = resolve_url(doc, raw);
        if !u.contains("/uploads/manga/") {
            continue;
        }
        if find_index(&seen, u).is_some() {
            continue;
        }
        seen.push(arena_copy(u.as_bytes()));
        urls.push(arena_copy(u.as_bytes()));
    }

    let mut w = Writer::new(16 * 1024);
    w.push(b'[');
    for i in 0..urls.len() {
        if i > 0 {
            w.push(b',');
        }
        w.s("{\"url\":");
        w.quoted(urls.get_str(i));
        w.s(",\"headers\":{\"Referer\":");
        w.quoted(chapter_url);
        w.s("}}");
    }
    w.push(b']');
    w.packed()
}

fn entry_genres(ctx: &Ctx) -> i64 {
    let base = ctx.base();
    let url = arena_concat(&[base, "/manga-list"]);
    let doc = parse_doc(fetch_get(url), Some(base));
    let names = select_text(doc, "a[href*=\"cat=\"]");
    let mut seen = StrList::new(names.len());
    let mut out = StrList::new(names.len());
    for i in 0..names.len() {
        let t: &'static str = names.get_str(i).trim();
        if t.is_empty() || find_index(&seen, t).is_some() {
            continue;
        }
        seen.push(arena_copy(t.as_bytes()));
        out.push(arena_copy(t.as_bytes()));
    }
    let mut w = Writer::new(8 * 1024);
    w.push(b'[');
    for i in 0..out.len() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(out.get_str(i));
    }
    w.push(b']');
    w.packed()
}

#[no_mangle]
pub extern "C" fn mw_invoke(entry_id: i32, ptr: i32, len: i32) -> i64 {
    let ctx_bytes: &'static [u8] = slice_static(ptr, len);
    let ctx = parse_ctx(ctx_bytes);
    match entry_id {
        0 => entry_home(&ctx),
        1 => entry_detail(&ctx),
        2 => entry_pages(&ctx),
        3 => entry_search(&ctx),
        4 => entry_browse(&ctx),
        5 => entry_genres(&ctx),
        _ => trap(), // freeze §1.2: out-of-range ids trap, never guess
    }
}
