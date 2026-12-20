// Bump arena + memory helpers, moved verbatim from the Madara guest
// lib.rs for the guest-common spike (Phase 0b). One instance serves
// exactly one call: the arena is never reset (see the guest lib.rs
// rationale) — this module is the single allocation authority shared by
// guest code and host `mw_alloc` writes.

// ─── Bump arena (guest allocations + host `mw_alloc` share it) ──────────────
//
// 16 MiB (manonga shape): admits the manifest's 10 MiB per-fetch cap plus the
// select-result JSON and a growable result writer on top, while the module's
// declared initial memory stays far below the freeze Q15 ceiling (2,048
// pages). The zero-initialised static is BSS — it does not inflate the file.
const HEAP_SIZE: usize = 16 * 1024 * 1024;
static mut HEAP: [u8; HEAP_SIZE] = [0; HEAP_SIZE];
static mut NEXT: usize = 4096; // leave the low memory region to Rust data/stack
pub static EMPTY: u8 = 0;

pub fn trap() -> ! {
    // Real Wasm `unreachable` (cf. wasm-contract-guest-lib.rs): Chicory
    // surfaces it as a trap; the runner then maps any recorded import error
    // code, else ScriptResultException (freeze §1.4). Used where the Kotlin
    // base throws, and for host-import refusals on mandatory fetches.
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

pub fn arena_alloc(n: usize) -> *mut u8 {
    let p = arena_alloc_raw(n);
    if p.is_null() {
        trap();
    }
    p
}

pub fn host_alloc(size: i32) -> i32 {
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
pub fn slice_static(ptr: i32, len: i32) -> &'static [u8] {
    if ptr <= 0 || len <= 0 {
        return &[];
    }
    unsafe { core::slice::from_raw_parts(ptr as *const u8, len as usize) }
}

pub fn str_of(bytes: &'static [u8]) -> &'static str {
    core::str::from_utf8(bytes).unwrap_or("")
}

pub fn ptr_len(s: &str) -> (i32, i32) {
    (s.as_ptr() as usize as i32, s.len() as i32)
}

pub fn unpack(v: i64) -> (i32, i32) {
    // Freeze §1.2 packing: bits 0..31 = ptr, bits 32..63 = len.
    (v as i32, (v >> 32) as i32)
}

pub fn arena_copy(bytes: &[u8]) -> &'static [u8] {
    if bytes.is_empty() {
        return &[];
    }
    let p = arena_alloc(bytes.len());
    unsafe {
        core::ptr::copy_nonoverlapping(bytes.as_ptr(), p, bytes.len());
        core::slice::from_raw_parts(p, bytes.len())
    }
}

pub fn arena_concat(parts: &[&str]) -> &'static str {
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

