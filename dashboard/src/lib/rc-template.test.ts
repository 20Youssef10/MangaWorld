import { describe, expect, it } from "vitest";
import { existsSync, readFileSync } from "fs";
import { fileURLToPath } from "url";
import path from "path";

// The shipped Remote Config template carries no per-source or
// scraper-runtime keys: per-source enablement/base-URL/API-host overrides,
// scraper timeouts/retry and selector overrides were removed from the app
// (timeouts and API hosts are now compile-time constants, base URLs come
// from descriptors/signed manifests, enabled sources are local). The live
// template may still carry those legacy parameters until a later deletion
// slice — they are inert — but the repo template must never reintroduce
// them. Retained: the update-gate trio (app-facing) plus
// `community_banned_keywords`, which the app no longer reads but the
// SERVER reads from the live template (lib/moderation.ts) — keeping its
// inert "" entry here documents it and stops a template-based restore
// from silently deleting server-side moderation. The dead UI/engagement
// keys (home layout variant, remote alert, engagement tier thresholds)
// were removed with their app consumers and must not return.

const here = path.dirname(fileURLToPath(import.meta.url));
const templatePath = path.resolve(here, "../../../remoteconfig.template.json");

interface RcTemplate {
  parameters?: Record<string, { defaultValue?: { value?: string } }>;
}

function loadTemplate(): RcTemplate | null {
  if (!existsSync(templatePath)) return null;
  return JSON.parse(readFileSync(templatePath, "utf8")) as RcTemplate;
}

describe("remoteconfig.template.json", () => {
  it("carries no source_* or scraper_* parameters", () => {
    const template = loadTemplate();
    if (!template) return; // standalone dashboard checkout — no template
    const keys = Object.keys(template.parameters ?? {});
    expect(keys.filter((k) => k.startsWith("source_"))).toEqual([]);
    expect(keys.filter((k) => k.startsWith("scraper_"))).toEqual([]);
    expect(keys.filter((k) => /_(enabled|base_url|api_host)$/.test(k) && k.startsWith("source_"))).toEqual([]);
  });

  it("keeps the retained update-gate parameters inert by default", () => {
    const template = loadTemplate();
    if (!template) return;
    expect(template.parameters?.min_supported_version?.defaultValue?.value).toBe("");
    expect(template.parameters?.latest_version?.defaultValue?.value).toBe("");
    expect(template.parameters?.update_url?.defaultValue?.value).toBe(
      "https://github.com/20Youssef10/MangaWorld/releases/latest",
    );
  });

  it("keeps the server-side moderation parameter, inert by default", () => {
    const template = loadTemplate();
    if (!template) return;
    expect(template.parameters?.community_banned_keywords?.defaultValue?.value).toBe("");
  });

  it("keeps the signed-distribution transports inert by default", () => {
    const template = loadTemplate();
    if (!template) return;
    expect(template.parameters?.plugin_key_rotation?.defaultValue?.value).toBe("");
    expect(template.parameters?.plugin_kill_switch?.defaultValue?.value).toBe("");
  });

  it("carries no removed UI or engagement parameters", () => {
    const template = loadTemplate();
    if (!template) return;
    const keys = Object.keys(template.parameters ?? {});
    for (const key of [
      "remote_alert_message",
      "home_layout_variant",
      "engagement_tier_warming_ms",
      "engagement_tier_active_ms",
      "engagement_tier_avid_ms",
    ]) {
      expect(keys).not.toContain(key);
    }
    // Exactly the retained set: update-gate trio + server moderation + the
    // two signed-distribution transports (documented inert "" here, mirroring
    // the app's staticDefaults — RC-01; the live values are published only
    // through rc-gate.mjs, never from this template).
    expect(keys.sort()).toEqual([
      "community_banned_keywords",
      "latest_version",
      "min_supported_version",
      "plugin_key_revocation_signed",
      "plugin_key_rotation",
      "plugin_kill_switch",
      "plugin_kill_switch_signed",
      "update_url",
    ]);
  });

  it("carries no key for a removed source", () => {
    const template = loadTemplate();
    if (!template) return;
    const keys = Object.keys(template.parameters ?? {});
    // rockmanga died upstream and was deleted from the app.
    expect(keys.filter((k) => k.includes("rockmanga"))).toEqual([]);
  });
});
