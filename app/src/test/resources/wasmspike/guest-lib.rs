//! Chicory spike guest (Phase 0, NOT production). Implements the proposed
//! guest contract shape:
//!   mw_alloc(size:i32) -> ptr:i32
//!   mw_invoke(entry_id:i32, ptr:i32, len:i32) -> i64 packed (ptr<<32)|len
//!     pointing at UTF-8 JSON output in guest memory.
//! Host imports (module "mw", counters on the host for the spike):
//!   mw_log(ptr,len), mw_fetch(ptr,len)->i32, mw_select(ptr,len)->i32
//! Entries:
//!   1 = echo/hash transform (FNV-1a over input + host stub calls)
//!   2 = manonga-shaped home parse: scan .manga-item cards -> slug/title JSON
//!   3 = search-JSON transform: extract "value" strings -> JSON array
//!   90 = infinite loop (interrupt probe)
//!   91 = memory.grow probe: returns pages before/after in JSON
#![no_std]

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

#[link(wasm_import_module = "mw")]
extern "C" {
    fn mw_log(ptr: i32, len: i32);
    fn mw_fetch(ptr: i32, len: i32) -> i32;
    fn mw_select(ptr: i32, len: i32) -> i32;
}

const HEAP_SIZE: usize = 4 * 1024 * 1024;
static mut HEAP: [u8; HEAP_SIZE] = [0; HEAP_SIZE];
static mut NEXT: usize = 4096; // leave low pages to Rust data/stack area
static mut SPIN_SINK: u32 = 0;

#[no_mangle]
pub extern "C" fn mw_alloc(size: i32) -> i32 {
    if size <= 0 {
        return 0;
    }
    let need = (size as usize + 7) & !7usize;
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
        (HEAP.as_mut_ptr() as usize + start) as i32
    }
}

/// Spike-only: lets the harness repeat calls on one instance. A production
/// guest allocator would free/reuse instead of a bump arena + reset.
#[no_mangle]
pub extern "C" fn mw_reset() {
    unsafe { NEXT = 4096; }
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
    fn str(&mut self, s: &str) { self.bytes(s.as_bytes()); }
    fn escaped(&mut self, bs: &[u8]) {
        for &b in bs {
            match b {
                b'"' => self.bytes(b"\\\""),
                b'\\' => self.bytes(b"\\\\"),
                0x00..=0x1f => {
                    // \u00XX without formatting machinery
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
    fn packed(&self) -> i64 {
        ((self.ptr as usize as i64) << 32) | (self.len as i64 & 0xffff_ffff)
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
    while a < b && (bs[a] == b' ' || bs[a] == b'\n' || bs[a] == b'\r' || bs[a] == b'\t') { a += 1; }
    while b > a && (bs[b - 1] == b' ' || bs[b - 1] == b'\n' || bs[b - 1] == b'\r' || bs[b - 1] == b'\t') { b -= 1; }
    &bs[a..b]
}

#[no_mangle]
pub extern "C" fn mw_invoke(entry_id: i32, ptr: i32, len: i32) -> i64 {
    if entry_id == 90 {
        // Infinite loop with a volatile load each iteration: a real
        // backward branch the interpreter's interruption check can see.
        loop {
            unsafe {
                let v = core::ptr::read_volatile(core::ptr::addr_of!(SPIN_SINK));
                core::ptr::write_volatile(core::ptr::addr_of_mut!(SPIN_SINK), v.wrapping_add(1));
            }
            core::hint::spin_loop();
        }
    }
    let input: &[u8] = if ptr > 0 && len >= 0 {
        unsafe { core::slice::from_raw_parts(ptr as *const u8, len as usize) }
    } else {
        &[]
    };
    match entry_id {
        1 => entry_echo(input),
        2 => entry_home(input),
        3 => entry_search(input),
        _ => entry_echo(input),
    }
}

fn entry_echo(input: &[u8]) -> i64 {
    // Host stub calls (counters on host): log + fetch + select once each.
    unsafe {
        mw_log(input.as_ptr() as i32, input.len() as i32);
    }
    let fetched = unsafe { mw_fetch(input.as_ptr() as i32, input.len() as i32) };
    let selected = unsafe { mw_select(input.as_ptr() as i32, input.len() as i32) };
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in input {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    let mut w = match Writer::new(512) { Some(w) => w, None => return 0 };
    w.str("{\"entry\":1,\"input_len\":");
    w.num(input.len() as u64);
    w.str(",\"fnv1a64\":");
    w.num(hash);
    w.str(",\"fetch_ret\":");
    w.num(fetched as u64);
    w.str(",\"select_ret\":");
    w.num(selected as u64);
    w.str("}");
    w.packed()
}

/// Manonga-shaped: mirrors source.js home() — .manga-item cards, heading
/// link href -> slug (last path segment), link text -> title. Naive byte
/// scan stands in for the host `select` bridge; that substitution is a
/// stated limitation of the spike workload, not of the runtime.
fn entry_home(input: &[u8]) -> i64 {
    let mut w = match Writer::new(65536) { Some(w) => w, None => return 0 };
    w.str("{\"entry\":2,\"source\":\"manonga-home\",\"items\":[");
    let mut count: u64 = 0;
    let mut pos = 0usize;
    loop {
        let card = match find(input, b"manga-item", pos) { Some(p) => p, None => break };
        // first href="..." within the next 4096 bytes of the card
        let window_end = core::cmp::min(input.len(), card + 4096);
        let href_at = match find(&input[..window_end], b"href=\"", card) {
            Some(p) => p + 6,
            None => { pos = card + 10; continue; }
        };
        let href_end_rel = match find(&input[href_at..window_end], b"\"", 0) {
            Some(p) => href_at + p,
            None => { pos = card + 10; continue; }
        };
        let href = &input[href_at..href_end_rel];
        // slug: last '/' segment, strip query
        let mut seg_start = 0usize;
        for (i, &b) in href.iter().enumerate() {
            if b == b'/' { seg_start = i + 1; }
        }
        let mut slug_end = href.len();
        for (i, &b) in href.iter().enumerate() {
            if b == b'?' { slug_end = i; break; }
        }
        if seg_start >= slug_end { pos = href_end_rel; continue; }
        let slug = &href[seg_start..slug_end];
        if slug.is_empty() { pos = href_end_rel; continue; }
        // title: first href's closing tag, then text up to next '<'.
        // The card's first href wraps the cover image; the heading link is
        // the SECOND href in the card — mirror source.js: search for the
        // heading anchor text after this href.
        let title: &[u8] = match find(input, b"manga-heading", href_end_rel) {
            Some(h) => {
                match find(input, b">", h) {
                    Some(gt) => {
                        // find the <a ...>TEXT</a> inside the heading
                        match find(input, b"<a ", gt) {
                            Some(a) => {
                                match find(input, b">", a) {
                                    Some(at) => {
                                        let tstart = at + 1;
                                        let tend = find(input, b"<", tstart).unwrap_or(input.len());
                                        trim(&input[tstart..tend])
                                    }
                                    None => &[],
                                }
                            }
                            None => &[],
                        }
                    }
                    None => &[],
                }
            }
            None => &[],
        };
        if title.is_empty() { pos = href_end_rel; continue; }
        // de-dupe by slug against what we have emitted so far is skipped:
        // each card contributes its cover href + heading href with same
        // slug; second occurrence is the NEXT card search advancing past
        // 'manga-heading' position, so advance pos beyond this heading.
        if count > 0 { w.push(b','); }
        w.str("{\"slug\":\"");
        w.escaped(slug);
        w.str("\",\"title\":\"");
        w.escaped(title);
        w.str("\"}");
        count += 1;
        if count >= 200 { break; }
        // advance past the heading so the same card is never counted twice
        pos = match find(input, b"manga-heading", href_end_rel) {
            Some(h) => h + 13,
            None => href_end_rel,
        };
        if pos >= input.len() { break; }
    }
    w.str("],\"count\":");
    w.num(count);
    w.str("}");
    w.packed()
}

fn entry_search(input: &[u8]) -> i64 {
    let mut w = match Writer::new(16384) { Some(w) => w, None => return 0 };
    w.str("{\"entry\":3,\"suggestions\":[");
    let mut count = 0u64;
    let mut pos = 0usize;
    loop {
        let key = match find(input, b"\"value\":\"", pos) { Some(p) => p, None => break };
        let start = key + 9;
        let end = match find(input, b"\"", start) { Some(p) => p, None => break };
        if count > 0 { w.push(b','); }
        w.str("\"");
        w.escaped(&input[start..end]);
        w.str("\"");
        count += 1;
        pos = end + 1;
        if pos >= input.len() { break; }
    }
    w.str("],\"count\":");
    w.num(count);
    w.str("}");
    w.packed()
}

