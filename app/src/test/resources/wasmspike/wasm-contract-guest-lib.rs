//! Train A slice-1 contract guest (TEST FIXTURE ONLY — not a production plugin).
//!
//! Implements the frozen guest ABI of tmp/plan/wasm-contract-freeze.md §1:
//!   exports: memory, mw_alloc(len:i32)->i32 (0 on failure, non-zero for len 0),
//!            mw_invoke(entry:i32, ptr:i32, len:i32)->i64 packed FREEZE order
//!            (bits 0..31 = ptr, bits 32..63 = len) — NOTE this reverses the
//!            Phase 0 spike guest's packing; the freeze governs.
//!   imports (module "mw", freeze §1.3 signatures):
//!            mw_fetch(method,url,body,headers)->i64 packed / ptr0=error+code in len,
//!            mw_parse(html,base)->i32 handle / negative error code,
//!            mw_select_text(handle,sel)->i64 packed JSON array,
//!            mw_select_attr(handle,sel,attr)->i64 packed JSON array,
//!            mw_select_html(handle,sel)->i64 packed JSON array (declared, unused),
//!            mw_resolve_url(handle,href)->i64 packed raw string,
//!            mw_log(level,msg)->i32 (0 ok / negative code).
//! Entries (freeze §1.2 ids): 0=home scan (spike entry 2 logic over ctx),
//!   1=detail: fetch ctx "slug" value *treated as the fetch URL* (fixture
//!     simplification, documented: real guests build URLs from baseUrl+slug),
//!     parse, select_text("h1") spliced into the result JSON;
//!   2=pages: fetch ctx "chapterUrl", parse, select_attr("img","src") spliced,
//!     plus resolve_url(handle, "/next-chapter") escaped into "next";
//!   3=search: extract "value" strings from ctx (spike entry 3 logic);
//!   4=browse: FNV-1a over ctx (isolation + memory-cap tests use this entry);
//!   5=genres: ctx containing "\"spin\"" spins forever (interrupt fixture);
//!     ctx containing "\"absent\"" traps via wasm unreachable (the freeze's
//!     "optional entry absent" case); otherwise a constant genre list.
//! String slices pointing into the ctx buffer are passed to host imports
//! directly (no copying); values are raw UTF-8 bytes, never unescaped — the
//! fixture inputs are chosen accordingly (Arabic appears in host-returned
//! HTML, which passes through untouched).
#![no_std]

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

#[link(wasm_import_module = "mw")]
extern "C" {
    fn mw_fetch(
        method_ptr: i32, method_len: i32,
        url_ptr: i32, url_len: i32,
        body_ptr: i32, body_len: i32,
        headers_ptr: i32, headers_len: i32,
    ) -> i64;
    fn mw_parse(html_ptr: i32, html_len: i32, base_ptr: i32, base_len: i32) -> i32;
    fn mw_select_text(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    fn mw_select_attr(handle: i32, sel_ptr: i32, sel_len: i32, attr_ptr: i32, attr_len: i32) -> i64;
    fn mw_select_html(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    fn mw_resolve_url(handle: i32, href_ptr: i32, href_len: i32) -> i64;
    fn mw_log(level_ptr: i32, level_len: i32, msg_ptr: i32, msg_len: i32) -> i32;
}

const HEAP_SIZE: usize = 4 * 1024 * 1024;
static mut HEAP: [u8; HEAP_SIZE] = [0; HEAP_SIZE];
static mut NEXT: usize = 4096;
static mut SPIN_SINK: u32 = 0;
static EMPTY: u8 = 0;

#[no_mangle]
pub extern "C" fn mw_alloc(size: i32) -> i32 {
    if size < 0 {
        return 0;
    }
    // Freeze §1.2: len == 0 must still return a non-zero pointer.
    let want = if size == 0 { 8 } else { size as usize };
    let need = (want + 7) & !7usize;
    unsafe {
        let start = NEXT;
        let end = match start.checked_add(need) {
            Some(e) => e,
            None => return 0,
        };
        if end > HEAP_SIZE {
            return 0;
        }
        NEXT = end;
        (core::ptr::addr_of_mut!(HEAP) as usize + start) as i32
    }
}

struct Writer {
    ptr: *mut u8,
    len: usize,
    cap: usize,
}

impl Writer {
    fn new(cap: usize) -> Option<Self> {
        let p = mw_alloc(cap as i32);
        if p == 0 {
            return None;
        }
        Some(Self { ptr: p as *mut u8, len: 0, cap })
    }
    fn push(&mut self, b: u8) {
        if self.len < self.cap {
            unsafe { *self.ptr.add(self.len) = b; }
            self.len += 1;
        }
    }
    fn bytes(&mut self, bs: &[u8]) {
        for &b in bs { self.push(b); }
    }
    fn s(&mut self, s: &str) { self.bytes(s.as_bytes()); }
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
    fn num(&mut self, mut v: u64) {
        if v == 0 { self.push(b'0'); return; }
        let mut tmp = [0u8; 20];
        let mut i = 20;
        while v > 0 {
            i -= 1;
            tmp[i] = b'0' + (v % 10) as u8;
            v /= 10;
        }
        self.bytes(&tmp[i..]);
    }
    /// Freeze §1.2 packing: bits 0..31 = ptr, bits 32..63 = len.
    fn packed(&self) -> i64 {
        ((self.len as i64) << 32) | (self.ptr as usize as i64 & 0xffff_ffff)
    }
}

fn find(hay: &[u8], needle: &[u8], from: usize) -> Option<usize> {
    if needle.is_empty() || hay.len() < needle.len() || from >= hay.len() {
        return None;
    }
    let last = hay.len() - needle.len();
    let mut i = from;
    while i <= last {
        if &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn trim(bs: &[u8]) -> &[u8] {
    let mut a = 0;
    let mut b = bs.len();
    while a < b && matches!(bs[a], b' ' | b'\n' | b'\r' | b'\t') { a += 1; }
    while b > a && matches!(bs[b - 1], b' ' | b'\n' | b'\r' | b'\t') { b -= 1; }
    &bs[a..b]
}

/// Extracts `"key":"value"` from ctx naming the value as a (ptr,len) slice
/// of the ORIGINAL ctx buffer, so it can be handed straight to an import.
fn extract(ctx_ptr: i32, ctx: &[u8], key: &[u8]) -> Option<(i32, i32)> {
    let mut pat = [0u8; 80];
    pat[0] = b'"';
    pat[1..1 + key.len()].copy_from_slice(key);
    pat[1 + key.len()] = b'"';
    pat[2 + key.len()] = b':';
    pat[3 + key.len()] = b'"';
    let pat = &pat[..4 + key.len()];
    let at = find(ctx, pat, 0)? + pat.len();
    let end_rel = find(ctx, b"\"", at)?;
    Some((ctx_ptr + at as i32, (end_rel - at) as i32))
}

fn unpack(v: i64) -> (i32, i32) {
    (v as i32, (v >> 32) as i32)
}

fn slice<'a>(ptr: i32, len: i32) -> &'a [u8] {
    if ptr <= 0 || len < 0 {
        return &[];
    }
    unsafe { core::slice::from_raw_parts(ptr as *const u8, len as usize) }
}

#[no_mangle]
pub extern "C" fn mw_invoke(entry_id: i32, ptr: i32, len: i32) -> i64 {
    let ctx: &[u8] = slice(ptr, len);
    match entry_id {
        0 => entry_home(ctx),
        1 => entry_detail(ptr, ctx),
        2 => entry_pages(ptr, ctx),
        3 => entry_search(ctx),
        4 => entry_browse(ctx),
        5 => entry_genres(ctx),
        _ => {
            // Freeze §1.2: out-of-range ids trap, never guess.
            trap()
        }
    }
}

fn trap() -> ! {
    // The real Wasm `unreachable` instruction (stable in core::arch::wasm32
    // since rustc 1.37): Chicory surfaces it as a TrapException. Neither a
    // null volatile load nor division by a volatile zero is used — LLVM
    // treats both as UB/poison and optimises them into non-trapping loops
    // (observed in the slice-1 harness: the "absent" genres case hung
    // until the runner timeout).
    core::arch::wasm32::unreachable()
}

fn spin() -> ! {
    loop {
        unsafe {
            let v = core::ptr::read_volatile(core::ptr::addr_of!(SPIN_SINK));
            core::ptr::write_volatile(core::ptr::addr_of_mut!(SPIN_SINK), v.wrapping_add(1));
        }
        core::hint::spin_loop();
    }
}

fn entry_home(input: &[u8]) -> i64 {
    let mut w = match Writer::new(65536) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":0,\"items\":[");
    let mut count: u64 = 0;
    let mut pos = 0usize;
    loop {
        let card = match find(input, b"manga-item", pos) { Some(p) => p, None => break };
        let window_end = core::cmp::min(input.len(), card + 4096);
        let href_at = match find(&input[..window_end], b"href=\"", card) {
            Some(p) => p + 6,
            None => { pos = card + 10; continue; }
        };
        let href_end = match find(&input[href_at..window_end], b"\"", 0) {
            Some(p) => href_at + p,
            None => { pos = card + 10; continue; }
        };
        let href = &input[href_at..href_end];
        let mut seg = 0usize;
        for (i, &b) in href.iter().enumerate() {
            if b == b'/' { seg = i + 1; }
        }
        let mut slug_end = href.len();
        for (i, &b) in href.iter().enumerate() {
            if b == b'?' { slug_end = i; break; }
        }
        if seg >= slug_end { pos = href_end; continue; }
        let slug = &href[seg..slug_end];
        let title: &[u8] = match find(input, b"manga-heading", href_end) {
            Some(h) => match find(input, b"<a ", h) {
                Some(a) => match find(input, b">", a) {
                    Some(at) => {
                        let ts = at + 1;
                        let te = find(input, b"<", ts).unwrap_or(input.len());
                        trim(&input[ts..te])
                    }
                    None => &[],
                },
                None => &[],
            },
            None => &[],
        };
        if title.is_empty() || slug.is_empty() { pos = href_end; continue; }
        if count > 0 { w.push(b','); }
        w.s("{\"slug\":\"");
        w.escaped(slug);
        w.s("\",\"title\":\"");
        w.escaped(title);
        w.s("\"}");
        count += 1;
        if count >= 200 { break; }
        pos = match find(input, b"manga-heading", href_end) {
            Some(h) => h + 13,
            None => href_end,
        };
        if pos >= input.len() { break; }
    }
    w.s("],\"count\":");
    w.num(count);
    w.s("}");
    w.packed()
}

/// Shared fixture flow for detail/pages: fetch(urlSlice) -> parse(body,url)
/// -> handle. On any host error the guest returns a diagnostic JSON naming
/// the code (the freeze's "guest may catch and recover" case) instead of
/// trapping, so tests can assert the import error code round-trip.
fn fetch_and_parse(url_ptr: i32, url_len: i32, tag: &str) -> Result<i32, (i32, i32)> {
    let (get_ptr, get_len) = (b"GET".as_ptr() as i32, 3i32);
    let (hdr_ptr, hdr_len) = (b"{}".as_ptr() as i32, 2i32);
    let v = unsafe {
        mw_fetch(get_ptr, get_len, url_ptr, url_len,
                 core::ptr::addr_of!(EMPTY) as i32, 0, hdr_ptr, hdr_len)
    };
    let (bptr, blen) = unpack(v);
    if bptr == 0 {
        return Err((2, blen)); // fetch failed; blen carries the error code
    }
    let h = unsafe { mw_parse(bptr, blen, url_ptr, url_len) };
    if h <= 0 {
        return Err((3, -h));
    }
    let _ = tag;
    Ok(h)
}

fn err_result(entry: i64, stage: i32, code: i32) -> i64 {
    let mut w = match Writer::new(256) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":");
    w.num(entry as u64);
    w.s(",\"error_stage\":");
    w.num(stage as u64);
    w.s(",\"error_code\":");
    w.num(code as u64);
    w.s("}");
    w.packed()
}

fn entry_detail(ctx_ptr: i32, ctx: &[u8]) -> i64 {
    let (url_ptr, url_len) = match extract(ctx_ptr, ctx, b"slug") {
        Some(v) => v,
        None => return err_result(1, 0, 1),
    };
    let _ = slice(url_ptr, url_len);
    let _ = unsafe { mw_log(b"info".as_ptr() as i32, 4, url_ptr, url_len) };
    let handle = match fetch_and_parse(url_ptr, url_len, "detail") {
        Ok(h) => h,
        Err((stage, code)) => return err_result(1, stage, code),
    };
    let v = unsafe { mw_select_text(handle, b"h1".as_ptr() as i32, 2) };
    let (tptr, tlen) = unpack(v);
    let mut w = match Writer::new(16384) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":1,\"titles\":");
    if tptr == 0 {
        w.s("[]");
        w.s(",\"select_error\":");
        w.num(tlen as u64);
    } else {
        w.bytes(slice(tptr, tlen));
    }
    w.s("}");
    w.packed()
}

fn entry_pages(ctx_ptr: i32, ctx: &[u8]) -> i64 {
    let (url_ptr, url_len) = match extract(ctx_ptr, ctx, b"chapterUrl") {
        Some(v) => v,
        None => return err_result(2, 0, 1),
    };
    let handle = match fetch_and_parse(url_ptr, url_len, "pages") {
        Ok(h) => h,
        Err((stage, code)) => return err_result(2, stage, code),
    };
    let v = unsafe {
        mw_select_attr(handle, b"img".as_ptr() as i32, 3, b"src".as_ptr() as i32, 3)
    };
    let (aptr, alen) = unpack(v);
    let rv = unsafe { mw_resolve_url(handle, b"/next-chapter".as_ptr() as i32, 13) };
    let (rptr, rlen) = unpack(rv);
    let mut w = match Writer::new(32768) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":2,\"pages\":");
    if aptr == 0 {
        w.s("[]");
    } else {
        w.bytes(slice(aptr, alen));
    }
    w.s(",\"next\":\"");
    if rptr != 0 {
        w.escaped(slice(rptr, rlen));
    }
    w.s("\"}");
    w.packed()
}

fn entry_search(input: &[u8]) -> i64 {
    let mut w = match Writer::new(16384) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":3,\"suggestions\":[");
    let mut count = 0u64;
    let mut pos = 0usize;
    loop {
        let key = match find(input, b"\"value\":\"", pos) { Some(p) => p, None => break };
        let start = key + 9;
        let end = match find(input, b"\"", start) { Some(p) => p, None => break };
        if count > 0 { w.push(b','); }
        w.s("\"");
        w.escaped(&input[start..end]);
        w.s("\"");
        count += 1;
        pos = end + 1;
        if pos >= input.len() { break; }
    }
    w.s("],\"count\":");
    w.num(count);
    w.s("}");
    w.packed()
}

fn entry_browse(input: &[u8]) -> i64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in input {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    let mut w = match Writer::new(256) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":4,\"input_len\":");
    w.num(input.len() as u64);
    w.s(",\"fnv1a64\":");
    w.num(hash);
    w.s("}");
    w.packed()
}

fn entry_genres(ctx: &[u8]) -> i64 {
    if find(ctx, b"\"spin\"", 0).is_some() {
        spin();
    }
    if find(ctx, b"\"absent\"", 0).is_some() {
        trap();
    }
    let mut w = match Writer::new(256) { Some(w) => w, None => return 0 };
    w.s("{\"entry\":5,\"genres\":[\"Action\",\"Drama\"]}");
    w.packed()
}
