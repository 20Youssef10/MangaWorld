import { beforeEach, describe, expect, it, vi } from "vitest";
import { POST } from "./route";
import { getAdminDb } from "@/lib/firebase-admin";
import { allowAppMutation, allowAppMutationWeighted } from "@/lib/app-rate-limit";
import { req, mockAppAuthed, mockAppAnon, mockAppUnauthorized } from "@/app/api/__tests__/route-harness";
import { createFakeDb } from "@/app/api/__tests__/fake-firestore";

// POST /api/achievements/events — the single client path into progress:
//   app-token auth (401/403 anon) → rate limit (429) → bounded body (400) →
//   transactional metrics increment + threshold evaluation + idempotent
//   award + dedupe by eventId + server badge update. First-event seeding
//   derives counters from the synced reading positions (server evidence),
//   never from client counters.

vi.mock("@/lib/app-auth", () => ({
  verifyAppIdToken: vi.fn(),
  rejectAnonymousUser: vi.fn(),
}));
vi.mock("@/lib/app-rate-limit", () => ({
  allowAppMutation: vi.fn(),
  allowAppMutationWeighted: vi.fn(),
}));
vi.mock("@/lib/firebase-admin", () => ({
  getAdminDb: vi.fn(),
}));

let fake = createFakeDb();

function seedDefinition(id: string, metric: string, threshold: number) {
  fake.put("achievementDefinitions", id, {
    title: `T-${id}`,
    description: "d",
    icon: "🏆",
    metric,
    threshold,
    order: 1,
    isActive: true,
    createdAt: 1,
    updatedAt: 1,
  });
}

function seedPositions(pages: number[]) {
  const map: Record<string, unknown> = {};
  pages.forEach((page, i) => {
    map[`m1_${i + 1}`] = {
      mangaId: "m1",
      chapterNumber: i + 1,
      currentPage: page,
      totalPages: page + 5,
      updatedAt: Date.now(),
    };
  });
  fake.put("users/uid-1/preferences", "reading_positions_0", map);
}

function metricsDoc() {
  return fake.read("users/uid-1/achievements", "_metrics");
}

beforeEach(() => {
  vi.clearAllMocks();
  fake = createFakeDb();
  vi.mocked(getAdminDb).mockReturnValue(fake.db as never);
  mockAppAuthed();
  vi.mocked(allowAppMutation).mockResolvedValue(true);
  vi.mocked(allowAppMutationWeighted).mockResolvedValue(true);
});

describe("POST /api/achievements/events", () => {
  it("increments page counters and awards at the threshold, keeping awardedAt stable", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 100);
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);

    const res = await POST(req({ event: "PAGE_READ", count: 100, eventId: "evt-00000001" }));
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.newlyAwarded).toEqual(["bookworm"]);
    expect(body.metrics.totalPagesRead).toBe(100);
    const awarded = fake.read("users/uid-1/achievements", "bookworm");
    expect(awarded).toMatchObject({ awarded: true, value: 100 });
    const firstAwardedAt = awarded?.awardedAt as number;
    expect(typeof firstAwardedAt).toBe("number");

    // SEC-05 Phase 2: the second claim needs evidence headroom — the
    // zero-evidence slack floor (100 pages) was consumed by the first
    // claim, so sync positions (10 chapters × 20 pages = 200 evidence
    // pages → ceiling 300) before claiming more.
    seedPositions([20, 20, 20, 20, 20, 20, 20, 20, 20, 20]);

    // A later event must not re-award or move awardedAt (idempotent award).
    const res2 = await POST(req({ event: "PAGE_READ", count: 5, eventId: "evt-00000002" }));
    const body2 = await res2.json();
    expect(body2.newlyAwarded).toEqual([]);
    expect(body2.metrics.totalPagesRead).toBe(105);
    expect(fake.read("users/uid-1/achievements", "bookworm")?.awardedAt).toBe(firstAwardedAt);
  });

  it("dedupes a replayed eventId without a second increment", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 1000);
    const payload = { event: "PAGE_READ", count: 10, eventId: "evt-retry-1" };
    expect((await (await POST(req(payload))).json()).duplicate).toBe(false);
    const second = await (await POST(req(payload))).json();
    expect(second.duplicate).toBe(true);
    expect(metricsDoc()?.totalPagesRead).toBe(10);
  });

  it("awards chapter achievements on CHAPTER_READ", async () => {
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);
    const body = await (await POST(req({ event: "CHAPTER_READ", eventId: "evt-chap-001" }))).json();
    expect(body.newlyAwarded).toEqual(["first_chapter"]);
    expect(metricsDoc()?.totalChaptersRead).toBe(1);
    expect(fake.read("users/uid-1/achievements", "first_chapter")).toMatchObject({ awarded: true, value: 1 });
  });

  it("seeds first-event counters from the synced reading positions", async () => {
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);
    seedDefinition("bookworm", "TOTAL_PAGES", 100);
    // 2 chapters reached, 30 + 40 pages — server evidence only.
    seedPositions([30, 40]);

    const body = await (await POST(req({ event: "PAGE_READ", count: 1, eventId: "evt-seed-001" }))).json();
    // Seeded floor (70 pages / 2 chapters) + this event's 1 page.
    expect(body.metrics.totalPagesRead).toBe(71);
    expect(body.metrics.totalChaptersRead).toBe(2);
    expect(body.newlyAwarded).toContain("first_chapter");
    expect(body.newlyAwarded).not.toContain("bookworm");
  });

  it("updates the public badge from server counters only", async () => {
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);
    fake.put("publicProfiles", "uid-1", { username: "u", badgeLabel: "Beginner" });
    seedPositions([5, 5, 5, 5, 5, 5, 5, 5, 5, 5]); // 10 chapters → Chapter Hunter tier

    await POST(req({ event: "CHAPTER_READ", eventId: "evt-badge-01" }));
    expect(fake.read("publicProfiles", "uid-1")?.badgeLabel).toBe("Chapter Hunter");
  });

  it("does not create a partial profile when updating the badge", async () => {
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);
    await POST(req({ event: "CHAPTER_READ", eventId: "evt-noprof1" }));
    expect(fake.read("publicProfiles", "uid-1")).toBeUndefined();
  });

  it("rejects malformed bodies with 400 and writes nothing", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 100);
    for (const payload of [
      { event: "PAGE_READ_TWICE" },
      { event: "PAGE_READ", count: 0 },
      { event: "PAGE_READ", count: 101 },
      { event: "PAGE_READ", count: 1.5 },
      { event: "PAGE_READ", count: "10" },
      { event: "CHAPTER_READ", count: 2 },
      { event: "PAGE_READ", eventId: "short" },
      { eventId: "evt-00000001" },
    ]) {
      expect((await POST(req(payload))).status).toBe(400);
    }
    expect(metricsDoc()).toBeUndefined();
  });

  it("returns 401 without a token and 403 for anonymous users", async () => {
    mockAppUnauthorized();
    expect((await POST(req({ event: "PAGE_READ" }))).status).toBe(401);
    mockAppAnon();
    expect((await POST(req({ event: "PAGE_READ" }))).status).toBe(403);
  });

  it("rate-limits with 429", async () => {
    vi.mocked(allowAppMutation).mockResolvedValue(false);
    expect((await POST(req({ event: "PAGE_READ" }))).status).toBe(429);
  });

  // SEC-03 Phase 1: eventId is mandatory — without it a replay double-counts.
  it("rejects events without a valid eventId with 400 and writes nothing", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 100);
    expect((await POST(req({ event: "PAGE_READ", count: 10 }))).status).toBe(400);
    expect((await POST(req({ event: "PAGE_READ", count: 10, eventId: "short" }))).status).toBe(400);
    expect((await POST(req({ event: "CHAPTER_READ" }))).status).toBe(400);
    expect(metricsDoc()).toBeUndefined();
  });

  // SEC-03 Phase 1: PAGE_READ is charged by its claimed count (weighted),
  // CHAPTER_READ by 1 — against minute and day ceilings.
  it("charges weighted budgets by count for PAGE_READ", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 1000);
    const res = await POST(req({ event: "PAGE_READ", count: 37, eventId: "evt-weight-1" }));
    expect(res.status).toBe(200);
    const calls = vi.mocked(allowAppMutationWeighted).mock.calls;
    expect(calls).toHaveLength(2);
    expect(calls[0][0]).toContain("achievement-event-min:");
    expect(calls[0][1]).toBe(37);
    expect(calls[1][0]).toContain("achievement-pages-day:");
    expect(calls[1][1]).toBe(37);
  });

  // SEC-03 Phase 1: a weighted cap hit returns 429, writes no metrics, and
  // leaves an audit trail.
  it("caps at the weighted ceiling with 429, no metrics write, and an audit event", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 100);
    vi.mocked(allowAppMutationWeighted)
      .mockResolvedValueOnce(true) // per-minute budget passes
      .mockResolvedValueOnce(false); // per-day budget exhausted

    const res = await POST(req({ event: "PAGE_READ", count: 100, eventId: "evt-capped-1" }));
    expect(res.status).toBe(429);
    expect(metricsDoc()).toBeUndefined();
    const audit = fake.writesFor("adminSecurityLog");
    expect(audit).toHaveLength(1);
    expect(audit[0].data).toMatchObject({
      event: "achievement_cap_hit",
      detail: { uid: "uid-1", event: "PAGE_READ", count: 100, dayOk: false },
    });
  });

  // SEC-05 Phase 2 (audit-25 Slice B): claims are clamped to cumulative
  // server-observed evidence + slack (pages: max(100, evidence/2)).
  // With zero evidence the first 100 pages ride the slack floor; a
  // second inflated claim grants 0, moves no counter, and is audited.
  it("clamps an inflated claim beyond evidence+slack and audits it", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 1000);

    const first = await (await POST(req({ event: "PAGE_READ", count: 100, eventId: "evt-farm-001" }))).json();
    expect(first.granted).toBe(100);
    expect(first.metrics.totalPagesRead).toBe(100);

    const second = await (await POST(req({ event: "PAGE_READ", count: 100, eventId: "evt-farm-002" }))).json();
    expect(second.granted).toBe(0);
    expect(second.metrics.totalPagesRead).toBe(100);
    expect(metricsDoc()?.totalPagesRead).toBe(100);
    // The fully-clamped claim is still dedupe-recorded (retry-safe).
    expect(fake.read("users/uid-1/achievementEvents", "evt-farm-002")).toMatchObject({
      event: "PAGE_READ", count: 100, granted: 0, evidencePages: 0,
    });
    const audit = fake.writesFor("adminSecurityLog");
    expect(audit).toHaveLength(1);
    expect(audit[0].data).toMatchObject({
      event: "achievement_evidence_clamp",
      detail: { uid: "uid-1", event: "PAGE_READ", claimed: 100, granted: 0, evidencePages: 0 },
    });
  });

  // SEC-05 Phase 2 sanity (audit-25 bundle Item 3): a single forged
  // position entry with an absurd currentPage must not saturate the
  // evidence — per-chapter contribution clamps at 2000 pages, so the
  // seeded floor is 2000 (not 999999) and sane totals are unchanged
  // (covered by the seed/legit tests above).
  it("clamps an absurd forged position entry's evidence contribution", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 100000);
    seedPositions([999999]);

    const body = await (await POST(req({ event: "PAGE_READ", count: 1, eventId: "evt-absurd-1" }))).json();
    expect(body.metrics.totalPagesRead).toBe(2001);
    expect(body.metrics.totalChaptersRead).toBe(1);
  });

  it("credits a legit claim in full when the evidence covers it", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 1000);
    seedPositions([100, 100]); // 200 evidence pages → ceiling 300

    const body = await (await POST(req({ event: "PAGE_READ", count: 10, eventId: "evt-legit-01" }))).json();
    // Seeded floor (200) + the credited claim (10); nothing clamped.
    expect(body.granted).toBe(10);
    expect(body.metrics.totalPagesRead).toBe(210);
    expect(fake.writesFor("adminSecurityLog")).toHaveLength(0);
  });

  it("keeps a clamped claim's replay idempotent (no second credit, no second audit)", async () => {
    seedDefinition("bookworm", "TOTAL_PAGES", 1000);
    const payload = { event: "PAGE_READ", count: 100, eventId: "evt-replay-1" };
    await POST(req(payload));
    const replay = await (await POST(req(payload))).json();
    expect(replay.duplicate).toBe(true);
    expect(metricsDoc()?.totalPagesRead).toBe(100);
    expect(fake.writesFor("adminSecurityLog")).toHaveLength(0);
  });

  it("clamps CHAPTER_READ at the zero-evidence chapter floor (10)", async () => {
    seedDefinition("manga_master", "TOTAL_CHAPTERS", 100);
    let lastBody;
    for (let i = 1; i <= 11; i++) {
      lastBody = await (await POST(req({
        event: "CHAPTER_READ",
        eventId: `evt-chap-${String(i).padStart(3, "0")}`,
      }))).json();
    }
    expect(lastBody.granted).toBe(0);
    expect(metricsDoc()?.totalChaptersRead).toBe(10);
  });
});
