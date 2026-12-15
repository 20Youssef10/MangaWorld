import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  getDashboardRoleCounts,
  indexDashboardRole,
  invalidateDashboardRoleCounts,
  removeDashboardRoleIndex,
} from "./auth";
import { getAdminAuth, getAdminDb } from "./firebase-admin";
import { createFakeDb } from "../app/api/__tests__/fake-firestore";

// FE-16 — persisted adminRoles index:
//  - a cold read scans Auth (two pages), excludes anonymous guests, counts
//    unknown role strings as viewer, and BACKFILLS the index + _meta stamp
//  - a later non-fresh read serves counts from the index WITHOUT scanning
//  - indexDashboardRole invalidates the cache, so a role change is visible
//    on the very next count read
// The suites below are sequential on purpose: they share one fake DB and
// one module-level counts cache, exactly like a long-lived serverless
// instance would.
vi.mock("./firebase-admin", () => ({
  getAdminAuth: vi.fn(),
  getAdminDb: vi.fn(),
}));
vi.mock("next/headers", () => ({
  cookies: vi.fn(async () => ({ get: () => undefined })),
}));

const fake = createFakeDb();
vi.mocked(getAdminDb).mockReturnValue(fake.db as never);

const auth = { listUsers: vi.fn() };
vi.mocked(getAdminAuth).mockReturnValue(auth as never);

function namedUser(uid: string, role?: string) {
  return {
    uid,
    providerData: [{ providerId: "password" }],
    customClaims: role ? { role } : {},
  };
}

function mockTwoPageFleet() {
  auth.listUsers
    .mockResolvedValueOnce({
      users: [
        namedUser("super-1", "super-admin"),
        namedUser("mod-1", "moderator"),
        namedUser("plain-1"),
        { uid: "guest-1", providerData: [], customClaims: {} },
      ],
      pageToken: "page-2",
    })
    .mockResolvedValueOnce({
      users: [namedUser("plain-2"), namedUser("weird-1", "foo")],
      pageToken: undefined,
    });
}

beforeEach(() => {
  vi.clearAllMocks();
});

describe("getDashboardRoleCounts (FE-16)", () => {
  it("scans Auth when no fresh index exists, then backfills it", async () => {
    invalidateDashboardRoleCounts();
    mockTwoPageFleet();

    const counts = await getDashboardRoleCounts();
    expect(counts).toEqual({ viewer: 3, moderator: 1, "super-admin": 1 });
    expect(auth.listUsers).toHaveBeenCalledTimes(2);

    // Reconciler persisted every named user's effective role + the stamp.
    expect(fake.read("adminRoles", "super-1")?.role).toBe("super-admin");
    expect(fake.read("adminRoles", "mod-1")?.role).toBe("moderator");
    expect(fake.read("adminRoles", "plain-1")?.role).toBe("viewer");
    expect(fake.read("adminRoles", "guest-1")).toBeUndefined();
    expect(typeof fake.read("adminRoles", "_meta")?.reconciledAt).toBe("number");
  });

  it("serves non-fresh counts from the persisted index without scanning Auth", async () => {
    invalidateDashboardRoleCounts();
    auth.listUsers.mockRejectedValue(new Error("must not scan"));

    const counts = await getDashboardRoleCounts();
    expect(counts).toEqual({ viewer: 3, moderator: 1, "super-admin": 1 });
    expect(auth.listUsers).not.toHaveBeenCalled();
  });

  it("reflects a role change immediately (index write invalidates the cache)", async () => {
    auth.listUsers.mockRejectedValue(new Error("must not scan"));

    await indexDashboardRole("plain-1", "moderator");
    const counts = await getDashboardRoleCounts();
    expect(counts).toEqual({ viewer: 2, moderator: 2, "super-admin": 1 });
    expect(auth.listUsers).not.toHaveBeenCalled();
  });

  it("fresh reads always scan Auth (the strand-guard path) and re-reconcile", async () => {
    mockTwoPageFleet();

    const counts = await getDashboardRoleCounts(true);
    expect(counts).toEqual({ viewer: 3, moderator: 1, "super-admin": 1 });
    expect(auth.listUsers).toHaveBeenCalledTimes(2);
    // The scan overwrote the interim moderator bump for plain-1.
    expect(fake.read("adminRoles", "plain-1")?.role).toBe("viewer");
  });

  it("removeDashboardRoleIndex drops the row (account deletion)", async () => {
    auth.listUsers.mockRejectedValue(new Error("must not scan"));
    // Reconcile stamp is fresh, so the index path serves; after removal the
    // super-admin count drops by one without any Auth scan.
    await removeDashboardRoleIndex("super-1");
    expect(fake.read("adminRoles", "super-1")).toBeUndefined();
    const counts = await getDashboardRoleCounts();
    expect(counts["super-admin"]).toBe(0);
  });
});
