import { beforeEach, describe, expect, it, vi } from "vitest";
import { POST } from "./route";
import { getAdminAuth, getAdminDatabase, getAdminDb } from "@/lib/firebase-admin";
import { logSecurityEvent } from "@/lib/security";
import { releaseUsernameIfOwned } from "@/lib/username";
import { createFakeDb } from "@/app/api/__tests__/fake-firestore";

// POST /api/users/anon-cleanup (ACC-10 residual, audit-25 bundle Item 2).
//
// Pinned contracts:
//  - 401 without a valid app ID token; 403 for anonymous callers
//    (rejectAnonymousUser, REAL — only verifyIdToken is stubbed, via the
//    mocked Admin Auth, mirroring the users-route self-delete tests)
//  - 403 when anonUid == caller uid (no self-purge through this route)
//  - 403 when the target Auth row is not anonymous (providerData
//    non-empty) or unreadable — anonymity must be provable server-side
//    before any named user can aim a purge at a uid
//  - happy path: Auth row deleted, then the SHARED purge sequence
//    (lib/user-purge.ts, extracted from DELETE /api/users) removes the
//    profile, subtree and email_registry row; audit event written
//
// genericErrorResponse stays REAL so the 401/403 mapping is under test.
vi.mock("@/lib/auth", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/auth")>();
  return { ...actual };
});
vi.mock("@/lib/firebase-admin", () => ({
  getAdminAuth: vi.fn(),
  getAdminDatabase: vi.fn(),
  getAdminDb: vi.fn(),
}));
// The shared purge destroys the deleted user's Cloudinary objects.
vi.mock("cloudinary", () => ({
  v2: {
    config: vi.fn(),
    uploader: { destroy: vi.fn().mockResolvedValue({ result: "ok" }) },
  },
}));
vi.mock("@/lib/security", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/security")>();
  return {
    ...actual,
    logSecurityEvent: vi.fn().mockResolvedValue(undefined),
    consumeRateLimit: vi.fn().mockResolvedValue({ allowed: true }),
  };
});
vi.mock("@/lib/username", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/username")>();
  return {
    ...actual,
    releaseUsernameIfOwned: vi.fn().mockResolvedValue(undefined),
  };
});

function mockAuth() {
  const auth = {
    verifyIdToken: vi.fn(),
    getUser: vi.fn(),
    deleteUser: vi.fn().mockResolvedValue(undefined),
  };
  vi.mocked(getAdminAuth).mockReturnValue(auth as never);
  return auth;
}

const decoded = (uid: string, provider = "password") => ({
  uid,
  firebase: { sign_in_provider: provider },
});

const bearerReq = (payload: unknown) =>
  ({
    json: async () => payload,
    headers: new Headers({ authorization: "Bearer caller-token" }),
  }) as unknown as Parameters<typeof POST>[0];

let fake = createFakeDb();

beforeEach(() => {
  vi.clearAllMocks();
  fake = createFakeDb();
  vi.mocked(getAdminDb).mockReturnValue(fake.db as never);
  // RTDB unconfigured in tests: the sweep catches + logs (best-effort).
  vi.mocked(getAdminDatabase).mockImplementation(() => {
    throw new Error("rtdb unavailable");
  });
});

describe("POST /api/users/anon-cleanup", () => {
  it("refuses an unauthenticated caller with 401", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockRejectedValue(new Error("Unauthorized"));

    const res = await POST(bearerReq({ anonUid: "anon-9" }));
    expect(res.status).toBe(401);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("refuses an anonymous caller with 403", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("anon-1", "anonymous"));

    const res = await POST(bearerReq({ anonUid: "anon-9" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("refuses to purge the caller's own uid through this route", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1"));

    const res = await POST(bearerReq({ anonUid: "uid-1" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("refuses a target that is not an anonymous account", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1"));
    auth.getUser.mockResolvedValue({
      email: "someone@example.com",
      providerData: [{ providerId: "password" }],
    });

    const res = await POST(bearerReq({ anonUid: "uid-2" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("rejects a malformed body with 400", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1"));

    const res = await POST(bearerReq({ anonUid: 123 }));
    expect(res.status).toBe(400);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("purges the anon subtree, profile and email_registry row, and deletes the Auth user", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1"));
    auth.getUser.mockResolvedValue({
      email: "gone@example.com",
      providerData: [],
    });
    fake.put("publicProfiles", "anon-9", { username: "guestname" });
    fake.put("users/anon-9/favorites", "f1", { mangaId: "m1" });
    fake.put("users/anon-9/preferences", "reading_positions_0", { k: { mangaId: "m1" } });
    fake.put("email_registry", "gone@example.com", { uid: "anon-9" });

    const res = await POST(bearerReq({ anonUid: "anon-9" }));
    expect(res.status).toBe(200);
    expect(auth.deleteUser).toHaveBeenCalledWith("anon-9");
    expect(fake.read("users/anon-9/favorites", "f1")).toBeUndefined();
    expect(fake.read("users/anon-9/preferences", "reading_positions_0")).toBeUndefined();
    expect(fake.read("publicProfiles", "anon-9")).toBeUndefined();
    expect(fake.read("email_registry", "gone@example.com")).toBeUndefined();
    expect(vi.mocked(releaseUsernameIfOwned)).toHaveBeenCalledWith("anon-9", "guestname");
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("anon_cleanup", {
      by: "uid-1",
      target: "anon-9",
    });
  });
});
