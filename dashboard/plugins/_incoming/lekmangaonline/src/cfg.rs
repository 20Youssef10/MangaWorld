// Descriptor config axes (DescriptorScraper companion validators + the
// MadaraBase defaults they thread). Every validator below is the Kotlin
// rule restated exactly: absent/invalid values fall back to today's
// behaviour, never to a guessed value. Keys are the `PluginConfigKeys`
// literals; `searchAction` is deliberately NOT read (the theme bases
// never issue an admin-ajax search — verified-dead axis, slice 3).

use crate::ctx::Ctx;
use crate::helpers::to_static;
use crate::text::contains_ws;

pub(crate) struct Cfg {
    pub(crate) list_path: &'static str,
    /// Validated strategy, or None (= today's full ladder). Only
    /// "embedded" changes guest behaviour (inline rows are complete).
    pub(crate) strategy_embedded: bool,
    pub(crate) chapter_ajax_path: &'static str,
    /// Preferred numeric admin-ajax action, tried first.
    pub(crate) chapter_action: Option<&'static str>,
    /// Reader-image Referer policy: "chapter" | "site" | "none".
    pub(crate) referer_policy: &'static str,
    /// Manifest chapter-row selector override (bounded, non-blank).
    pub(crate) chapter_list_selector: &'static str,
}

const MAX_SELECTOR_CHARS: usize = 500;

impl Cfg {
    pub(crate) fn from_ctx(ctx: &Ctx) -> Cfg {
        Cfg {
            list_path: list_path(ctx),
            strategy_embedded: ctx.cfg_get("chapterListStrategy") == Some("embedded"),
            chapter_ajax_path: chapter_ajax_path(ctx),
            chapter_action: chapter_action(ctx),
            referer_policy: referer_policy(ctx),
            chapter_list_selector: selector(ctx, "chapterListSelector")
                .unwrap_or(".listing-chapters_wrap li, .wp-manga-chapter, li.wp-manga-chapter"),
        }
    }
}

/// `PluginManifest.listPath()`: strict `/…/` shape, ≤64, no whitespace,
/// else the theme default `/manga/`.
fn list_path(ctx: &Ctx) -> &'static str {
    match ctx.cfg_get("listPath") {
        None => "/manga/",
        Some(raw) => {
            if raw.starts_with('/') && raw.ends_with('/') && raw.len() <= 64 && !contains_ws(raw) {
                raw
            } else {
                "/manga/"
            }
        }
    }
}

/// `PluginManifest.chapterAjaxPath()`: strict leading-slash shape, ≤64,
/// no whitespace (trailing slash NOT required), else `/ajax/chapters/`.
fn chapter_ajax_path(ctx: &Ctx) -> &'static str {
    match ctx.cfg_get("chapterAjaxPath") {
        None => "/ajax/chapters/",
        Some(raw) => {
            if raw.starts_with('/') && raw.len() <= 64 && !contains_ws(raw) {
                raw
            } else {
                "/ajax/chapters/"
            }
        }
    }
}

/// `PluginManifest.chapterAction()`: non-blank, ≤64, no whitespace, else
/// absent (the numeric ladder's default order applies).
fn chapter_action(ctx: &Ctx) -> Option<&'static str> {
    ctx.cfg_get("chapterAction")
        .filter(|v| !v.trim().is_empty() && v.len() <= 64 && !contains_ws(v))
}

/// `PluginManifest.imageRefererPolicy()`: validated vocabulary, else
/// `chapter` (today's `buildImageHeaders` exactly). Note the specific
/// order: the Kotlin `takeIf` chain accepts only the three literals, so
/// `"chapter"` itself is accepted explicitly, everything else -> chapter.
fn referer_policy(ctx: &Ctx) -> &'static str {
    match ctx.cfg_get("imageRefererPolicy") {
        Some("site") => "site",
        Some("none") => "none",
        _ => "chapter",
    }
}

/// `PluginManifest.selector(key)`: non-blank and ≤500 chars, else null
/// (falls through to the compiled theme default — the RC override store
/// no longer exists, so the manifest is the only override source).
fn selector(ctx: &Ctx, key: &str) -> Option<&'static str> {
    ctx.cfg_get(key)
        .filter(|v| !v.trim().is_empty() && v.len() <= MAX_SELECTOR_CHARS)
}

/// DescriptorScraper's `applyRefererPolicy` referer choice (before the
/// base class's `encodeForHeader`, applied by the caller):
/// `chapter` = the exact chapter URL (today), `site` = origin root
/// (`baseUrl.trimEnd('/') + "/"`), `none` = no Referer header at all.
pub(crate) fn policy_referer(policy: &str, base: &str, chapter_url: &str) -> &'static str {
    match policy {
        "site" => crate::arena_concat(&[base.trim_end_matches('/'), "/"]),
        "none" => "",
        _ => to_static(chapter_url),
    }
}
