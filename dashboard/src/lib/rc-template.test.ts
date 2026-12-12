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
// them, and the retained families (update gate, community, engagement,
// home layout) must stay.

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
      "https://github.com/shinzero-code-test/MangaWorldApp/releases/latest",
    );
  });

  it("keeps the retained community, engagement and UI parameters", () => {
    const template = loadTemplate();
    if (!template) return;
    const keys = Object.keys(template.parameters ?? {});
    for (const key of [
      "community_banned_keywords",
      "remote_alert_message",
      "home_layout_variant",
      "engagement_tier_warming_ms",
      "engagement_tier_active_ms",
      "engagement_tier_avid_ms",
    ]) {
      expect(keys).toContain(key);
    }
  });

  it("carries no key for a removed source", () => {
    const template = loadTemplate();
    if (!template) return;
    const keys = Object.keys(template.parameters ?? {});
    // rockmanga died upstream and was deleted from the app.
    expect(keys.filter((k) => k.includes("rockmanga"))).toEqual([]);
  });
});
