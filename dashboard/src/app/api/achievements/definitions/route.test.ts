import { beforeEach, describe, expect, it, vi } from "vitest";
import { GET, POST } from "./route";
import { PUT, DELETE } from "./[id]/route";
import { POST as SEED } from "./seed/route";
import { getAdminDb } from "@/lib/firebase-admin";
import { consumeRateLimit } from "@/lib/security";
import {
  req,
  mockRoleOk,
  mockRoleUnauthorized,
  mockRoleForbidden,
  mockRoleMfaRequired,
} from "@/app/api/__tests__/route-harness";

function idParams(id: string) {
  return { params: Promise.resolve({ id }) };
}
import { createFakeDb } from "@/app/api/__tests__/fake-firestore";

// Admin CRUD for achievementDefinitions (super-admin + MFA via requireRole):
// GET list (moderator, quota-guarded; legacy defaults before seeding),
// POST create (201/409/400), PUT update keeping createdAt, DELETE, and the
// idempotent one-click seed of the six legacy definitions.

vi.mock("@/lib/auth", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/auth")>();
  return { ...actual, requireRole: vi.fn() };
});
vi.mock("@/lib/firebase-admin", () => ({
  getAdminDb: vi.fn(),
}));
vi.mock("@/lib/security", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/security")>();
  return {
    ...actual,
    consumeRateLimit: vi.fn().mockResolvedValue({ allowed: true }),
    logSecurityEvent: vi.fn().mockResolvedValue(undefined),
  };
});

let fake = createFakeDb();

const VALID = {
  id: "night_owl",
  title: "بومة ليلية",
  description: "اقرأ فصلاً بعد منتصف الليل",
  icon: "🦉",
  metric: "TOTAL_CHAPTERS",
  threshold: 5,
  order: 7,
};

beforeEach(() => {
  vi.clearAllMocks();
  fake = createFakeDb();
  vi.mocked(getAdminDb).mockReturnValue(fake.db as never);
  mockRoleOk();
  vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: true });
});

describe("GET /api/achievements/definitions", () => {
  it("returns the legacy defaults flagged unseeded before any admin seed", async () => {
    const body = await (await GET()).json();
    expect(body.seeded).toBe(false);
    expect(body.definitions.map((d: { id: string }) => d.id)).toEqual([
      "first_chapter", "bookworm", "speed_reader", "streak_7", "streak_30", "manga_master",
    ]);
  });

  it("returns stored definitions once seeded/created", async () => {
    fake.put("achievementDefinitions", "night_owl", { ...VALID, isActive: true, createdAt: 3, updatedAt: 4 });
    const body = await (await GET()).json();
    expect(body.seeded).toBe(true);
    expect(body.definitions).toHaveLength(1);
    expect(body.definitions[0].id).toBe("night_owl");
  });

  it("enforces moderator + MFA + quota guards", async () => {
    mockRoleUnauthorized();
    expect((await GET()).status).toBe(401);
    mockRoleMfaRequired();
    expect((await GET()).status).toBe(403);
    mockRoleOk();
    vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: false });
    expect((await GET()).status).toBe(429);
  });
});

describe("POST /api/achievements/definitions", () => {
  it("creates a definition and persists it", async () => {
    const res = await POST(req(VALID));
    expect(res.status).toBe(201);
    const body = await res.json();
    expect(body.definition).toMatchObject({ id: "night_owl", metric: "TOTAL_CHAPTERS", threshold: 5 });
    expect(fake.read("achievementDefinitions", "night_owl")).toMatchObject({ title: "بومة ليلية" });
  });

  it("refuses a duplicate id with 409", async () => {
    fake.put("achievementDefinitions", "night_owl", { ...VALID, isActive: true });
    expect((await POST(req(VALID))).status).toBe(409);
  });

  it("rejects invalid bodies with 400 and writes nothing", async () => {
    for (const body of [
      { ...VALID, id: "Bad-Id" },
      { ...VALID, id: "ab" },
      { ...VALID, metric: "PAGES_PER_HOUR" },
      { ...VALID, threshold: 0 },
      { ...VALID, threshold: 1.5 },
      { ...VALID, threshold: 2_000_000 },
      { ...VALID, title: "" },
      { ...VALID, icon: "x".repeat(40) },
    ]) {
      expect((await POST(req(body))).status).toBe(400);
    }
    expect(fake.read("achievementDefinitions", "night_owl")).toBeUndefined();
  });

  it("requires super-admin + MFA (403 without)", async () => {
    mockRoleForbidden();
    expect((await POST(req(VALID))).status).toBe(403);
  });
});

describe("PUT/DELETE /api/achievements/definitions/[id]", () => {
  it("updates a definition keeping the original createdAt", async () => {
    fake.put("achievementDefinitions", "night_owl", { ...VALID, threshold: 5, isActive: true, createdAt: 42, updatedAt: 42 });
    const res = await PUT(req({ ...VALID, threshold: 9 }), idParams("night_owl"));
    expect(res.status).toBe(200);
    const doc = fake.read("achievementDefinitions", "night_owl");
    expect(doc).toMatchObject({ threshold: 9, createdAt: 42 });
    expect(doc?.updatedAt as number).toBeGreaterThan(42);
  });

  it("returns 404 when updating or deleting a missing definition", async () => {
    expect((await PUT(req(VALID), idParams("ghost"))).status).toBe(404);
    expect((await DELETE(req({}), idParams("ghost"))).status).toBe(404);
  });

  it("deletes a definition", async () => {
    fake.put("achievementDefinitions", "night_owl", { ...VALID, isActive: true });
    expect((await DELETE(req({}), idParams("night_owl"))).status).toBe(200);
    expect(fake.read("achievementDefinitions", "night_owl")).toBeUndefined();
  });
});

describe("POST /api/achievements/definitions/seed", () => {
  it("seeds the six legacy definitions exactly once", async () => {
    const first = await (await SEED()).json();
    expect(first.created).toHaveLength(6);
    expect(fake.read("achievementDefinitions", "bookworm")).toMatchObject({ metric: "TOTAL_PAGES", threshold: 100 });

    const second = await (await SEED()).json();
    expect(second.created).toEqual([]);
  });
});
