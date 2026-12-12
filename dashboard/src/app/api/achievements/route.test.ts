import { beforeEach, describe, expect, it, vi } from "vitest";
import { GET } from "./route";
import { getAdminDb } from "@/lib/firebase-admin";
import { consumeRateLimit } from "@/lib/security";
import { mockRoleOk, mockRoleUnauthorized, mockRoleForbidden } from "@/app/api/__tests__/route-harness";
import { createFakeDb } from "@/app/api/__tests__/fake-firestore";

// GET /api/achievements — fleet aggregate over the SERVER-OWNED progress tree:
//   • definitions from `achievementDefinitions` (legacy defaults pre-seed)
//   • counters from `users/{uid}/achievements/_metrics`
//   • award counts from `users/{uid}/achievements/{id}` (awarded === true)
// The legacy client-written documents (`user_achievements/{uid}`,
// `users/{uid}/preferences/achievements`) are never read — a forged doc must
// not move any number (the U-31 forgery class, now closed at the source).

vi.mock("@/lib/auth", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/auth")>();
  return { ...actual, requireRole: vi.fn() };
});
vi.mock("@/lib/firebase-admin", () => ({
  getAdminDb: vi.fn(),
}));
vi.mock("@/lib/security", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/security")>();
  return { ...actual, consumeRateLimit: vi.fn().mockResolvedValue({ allowed: true }) };
});

let fake = createFakeDb();

function seedDefinition(id: string, metric = "TOTAL_PAGES", threshold = 100) {
  fake.put("achievementDefinitions", id, {
    title: `T-${id}`, description: "d", icon: "🏆", metric, threshold,
    order: 1, isActive: true, createdAt: 1, updatedAt: 1,
  });
}

function seedProgress(uid: string, metrics: Record<string, unknown>, awards: Array<{ id: string; awardedAt: number }>) {
  fake.putGroupAt("achievements", "_metrics", metrics, `users/${uid}/achievements/_metrics`);
  for (const award of awards) {
    fake.putGroupAt(
      "achievements",
      award.id,
      { achievementId: award.id, value: 100, awarded: true, awardedAt: award.awardedAt, updatedAt: award.awardedAt },
      `users/${uid}/achievements/${award.id}`,
    );
  }
}

beforeEach(() => {
  vi.clearAllMocks();
  fake = createFakeDb();
  vi.mocked(getAdminDb).mockReturnValue(fake.db as never);
  mockRoleOk();
  vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: true });
});

describe("GET /api/achievements", () => {
  it("aggregates server metrics and awards", async () => {
    seedDefinition("bookworm");
    seedDefinition("first_chapter", "TOTAL_CHAPTERS", 1);
    seedProgress("uid-1", { totalPagesRead: 150, totalChaptersRead: 12 }, [
      { id: "bookworm", awardedAt: 111 },
      { id: "first_chapter", awardedAt: 100 },
    ]);
    seedProgress("uid-2", { totalPagesRead: 40, totalChaptersRead: 3 }, [
      { id: "first_chapter", awardedAt: 222 },
    ]);

    const res = await GET();
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.totalPagesRead).toBe(190);
    expect(body.totalChapters).toBe(15);
    expect(body.verifiedUsers).toBe(2);
    expect(body.definitionsSeeded).toBe(true);
    expect(body.goals).toEqual([]);
    const byId = Object.fromEntries(body.achievements.map((a: { id: string }) => [a.id, a]));
    expect(byId.bookworm.count).toBe(1);
    expect(byId.first_chapter.count).toBe(2);
    expect(byId.first_chapter.unlockedAt).toBe(222);
    expect(body.unlockedAchievements).toBe(2);
  });

  it("a forged legacy client document changes nothing", async () => {
    seedDefinition("manga_master", "TOTAL_CHAPTERS", 100);
    seedProgress("uid-1", { totalPagesRead: 10, totalChaptersRead: 1 }, []);
    const baseline = await (await GET()).json();

    fake.put("user_achievements", "uid-1", {
      totalPagesRead: 999_999_999,
      totalChaptersRead: 999_999_999,
      achievements: JSON.stringify([{ id: "manga_master", title: "x", isUnlocked: true }]),
      goals: JSON.stringify([{ id: "goal_1", type: "PAGES_READ", targetValue: 100, currentValue: 999_999, period: "DAILY", isActive: true }]),
    });
    fake.putGroupAt(
      "preferences",
      "achievements",
      { totalPagesRead: 999_999_999, totalChaptersRead: 999_999_999, achievements: "[]", goals: "[]" },
      "users/uid-9/preferences/achievements",
    );

    const forged = await (await GET()).json();
    expect(forged.totalPagesRead).toBe(baseline.totalPagesRead);
    expect(forged.totalChapters).toBe(baseline.totalChapters);
    expect(forged.verifiedUsers).toBe(baseline.verifiedUsers);
    expect(forged.achievements.map((a: { count: number }) => a.count)).toEqual(
      baseline.achievements.map((a: { count: number }) => a.count),
    );
  });

  it("falls back to the six legacy definitions before seeding", async () => {
    const body = await (await GET()).json();
    expect(body.definitionsSeeded).toBe(false);
    expect(body.achievements.map((a: { id: string }) => a.id)).toEqual([
      "first_chapter", "bookworm", "speed_reader", "streak_7", "streak_30", "manga_master",
    ]);
    expect(body.achievements.every((a: { count: number }) => a.count === 0)).toBe(true);
  });

  it("skips un-awarded progress docs in the award counts", async () => {
    seedDefinition("bookworm");
    fake.putGroupAt("achievements", "bookworm", { achievementId: "bookworm", value: 40, awarded: false, awardedAt: null }, "users/uid-1/achievements/bookworm");
    const body = await (await GET()).json();
    expect(body.achievements[0].count).toBe(0);
    expect(body.achievements[0].isUnlocked).toBe(false);
  });

  it("returns 429 when the admin-read quota is exhausted", async () => {
    vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: false });
    expect((await GET()).status).toBe(429);
  });

  it("returns 401/403 without the moderator role", async () => {
    mockRoleUnauthorized();
    expect((await GET()).status).toBe(401);
    mockRoleForbidden();
    expect((await GET()).status).toBe(403);
  });
});
