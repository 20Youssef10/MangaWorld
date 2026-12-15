import { beforeEach, describe, expect, it, vi } from "vitest";
import { GET, PATCH, DELETE } from "./route";
import { getAdminAuth, getAdminDatabase, getAdminDb } from "@/lib/firebase-admin";
import { v2 as cloudinary } from "cloudinary";
import { requireRole, wouldStrandLastSuperAdmin } from "@/lib/auth";
import { consumeRateLimit, logSecurityEvent } from "@/lib/security";
import { tryClaimUsername } from "@/lib/username";
import {
  req,
  reqUrl,
  mockRoleOk,
  mockRoleUnauthorized,
  mockRoleForbidden,
  mockRoleMfaRequired,
} from "@/app/api/__tests__/route-harness";
import { createFakeDb } from "@/app/api/__tests__/fake-firestore";

// U-32 rung 4 — /api/users (moderator GET, super-admin PATCH/DELETE).
//
// Pinned contracts:
//  - GET: moderator gate, per-admin rate limit (429), guest (anonymous)
//    filtering, pagination clamps, sort-key allow-list
//  - PATCH: super-admin gate, self-modify guard, last-super-admin strand
//    guard, role change → claims + token revocation + audit, username claim
//    conflict → 409, disable → revoke + account_disable_toggle audit
//  - DELETE: super-admin gate, strand guard, full subcollection purge
//    (paginated to completion), 2FA/OTP row removal, username release
//
// genericErrorResponse stays REAL so the 401/403 mapping is under test.
vi.mock("@/lib/auth", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/auth")>();
  return { ...actual, requireRole: vi.fn(), wouldStrandLastSuperAdmin: vi.fn() };
});
vi.mock("@/lib/firebase-admin", () => ({
  getAdminAuth: vi.fn(),
  getAdminDatabase: vi.fn(),
  getAdminDb: vi.fn(),
}));
// FB-13 purge destroys the deleted user's Cloudinary objects — fake the SDK.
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
    tryClaimUsername: vi.fn().mockResolvedValue(true),
    releaseUsernameIfOwned: vi.fn().mockResolvedValue(undefined),
  };
});

const AUTH_USER = {
  uid: "uid-1",
  email: "user@example.com",
  displayName: "User",
  emailVerified: true,
  disabled: false,
  phoneNumber: null,
  customClaims: { role: "moderator" },
  providerData: [{ providerId: "password" }],
  metadata: { lastSignInTime: "2026-01-01T00:00:00Z", creationTime: "2025-01-01T00:00:00Z" },
};

const GUEST_USER = {
  uid: "guest-1",
  email: undefined,
  displayName: undefined,
  emailVerified: false,
  disabled: false,
  providerData: [],
  metadata: { lastSignInTime: "2026-01-01T00:00:00Z", creationTime: "2026-02-01T00:00:00Z" },
};

function mockAuth(users: unknown[] = [AUTH_USER]) {
  const auth = {
    listUsers: vi.fn().mockResolvedValue({ users, pageToken: undefined }),
    getUser: vi.fn().mockResolvedValue(AUTH_USER),
    updateUser: vi.fn().mockResolvedValue(undefined),
    setCustomUserClaims: vi.fn().mockResolvedValue(undefined),
    revokeRefreshTokens: vi.fn().mockResolvedValue(undefined),
    deleteUser: vi.fn().mockResolvedValue(undefined),
    // Wave-2B self-delete: the REAL verifyAppIdToken (lib/app-auth) calls
    // getAdminAuth().verifyIdToken — stubbed per-test with decoded claims.
    verifyIdToken: vi.fn(),
  };
  vi.mocked(getAdminAuth).mockReturnValue(auth as never);
  return auth;
}

let fake = createFakeDb();

/** Minimal RTDB double for the FB-13 chat sweep: rooms -> messages -> {authorUid}. */
function fakeRtdb(rooms: Record<string, Record<string, { authorUid: string; text: string }>>) {
  const makeRef = (parts: string[], filterUid?: string): any => ({
    child: (name: string) => makeRef([...parts, name], filterUid),
    limitToFirst: (_n: number) => makeRef(parts, filterUid),
    orderByChild: (_field: string) => makeRef(parts, filterUid),
    equalTo: (value: string) => makeRef(parts, value),
    get: async () => {
      if (parts.join("/") === "chatRooms") return { val: () => rooms };
      const room = rooms[parts[1]] ?? {};
      const matching: Record<string, unknown> = {};
      for (const [mid, message] of Object.entries(room)) {
        if (!filterUid || message.authorUid === filterUid) matching[mid] = message;
      }
      return { val: () => (Object.keys(matching).length > 0 ? matching : null) };
    },
    remove: async () => {
      const room = rooms[parts[1]];
      if (room) delete room[parts[3]];
    },
  });
  return { ref: (path: string) => makeRef(path.split("/")) };
}

beforeEach(() => {
  vi.clearAllMocks();
  fake = createFakeDb();
  vi.mocked(getAdminDb).mockReturnValue(fake.db as never);
  vi.mocked(getAdminDatabase).mockReturnValue(fakeRtdb({}) as never);
  vi.mocked(cloudinary.uploader.destroy).mockResolvedValue({ result: "ok" } as never);
  mockRoleOk();
  vi.mocked(wouldStrandLastSuperAdmin).mockResolvedValue(false);
  vi.mocked(tryClaimUsername).mockResolvedValue(true);
  vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: true });
});

describe("GET /api/users", () => {
  it("lists named users, hides guests by default and reports the guest count", async () => {
    mockAuth([AUTH_USER, GUEST_USER]);

    const res = await GET(reqUrl("http://localhost/api/users"));
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.users).toHaveLength(1);
    expect(body.users[0].id).toBe("uid-1");
    expect(body.users[0].role).toBe("moderator");
    expect(body.guestCount).toBe(1);
    expect(body.includeGuests).toBe(false);
    expect(body.roleCounts.moderator).toBe(1);
  });

  it("includes guests on request and lists only guests for provider=anonymous", async () => {
    mockAuth([AUTH_USER, GUEST_USER]);

    const withGuests = await GET(reqUrl("http://localhost/api/users?includeGuests=1"));
    expect((await withGuests.json()).users).toHaveLength(2);

    const onlyGuests = await GET(reqUrl("http://localhost/api/users?provider=anonymous"));
    const body = await onlyGuests.json();
    expect(body.users).toHaveLength(1);
    expect(body.users[0].id).toBe("guest-1");
    // Role chips count the NAMED fleet even in the guest-audit view.
    expect(body.roleCounts.moderator).toBe(1);
  });

  it("clamps pagination and ignores an unknown sort key", async () => {
    mockAuth([AUTH_USER]);

    const res = await GET(reqUrl("http://localhost/api/users?page=99999&limit=9999&sortBy=drop%20table"));
    const body = await res.json();
    expect(body.page).toBe(10000);
    expect(body.limit).toBe(100);
    expect(body.total).toBe(1);
    expect(body.hasMore).toBe(false);
    // An unknown sort key falls back to createdAt — the row is still there.
    expect(body.users).toHaveLength(0); // offset past the end of a 1-row list
    const first = await GET(reqUrl("http://localhost/api/users?page=1&limit=1"));
    expect((await first.json()).users).toHaveLength(1);
  });

  it("returns 429 when the admin-read quota is exhausted", async () => {
    mockAuth([AUTH_USER]);
    vi.mocked(consumeRateLimit).mockResolvedValue({ allowed: false });

    const res = await GET(reqUrl("http://localhost/api/users"));
    expect(res.status).toBe(429);
  });

  it("returns 401/403 without the moderator role", async () => {
    mockAuth([AUTH_USER]);
    mockRoleUnauthorized();
    expect((await GET(reqUrl("http://localhost/api/users"))).status).toBe(401);
    mockRoleForbidden();
    expect((await GET(reqUrl("http://localhost/api/users"))).status).toBe(403);
  });
});

describe("PATCH /api/users", () => {
  it("changes a role, revokes tokens and audits", async () => {
    const auth = mockAuth();

    const res = await PATCH(req({ uid: "uid-1", role: "super-admin" }));
    expect(res.status).toBe(200);
    expect(auth.setCustomUserClaims).toHaveBeenCalledWith("uid-1", { role: "super-admin" });
    expect(auth.revokeRefreshTokens).toHaveBeenCalledWith("uid-1");
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("role_change", {
      by: "admin-1",
      target: "uid-1",
      role: "super-admin",
    });
  });

  it("refuses to change the caller's own role or disable their own account", async () => {
    const auth = mockAuth();
    expect((await PATCH(req({ uid: "admin-1", role: "viewer" }))).status).toBe(400);
    expect((await PATCH(req({ uid: "admin-1", disabled: true }))).status).toBe(400);
    expect(auth.setCustomUserClaims).not.toHaveBeenCalled();
  });

  it("refuses to strand the last super-admin", async () => {
    const auth = mockAuth();
    vi.mocked(wouldStrandLastSuperAdmin).mockResolvedValue(true);
    expect((await PATCH(req({ uid: "uid-1", role: "viewer" }))).status).toBe(400);
    expect((await PATCH(req({ uid: "uid-1", disabled: true }))).status).toBe(400);
    expect(auth.setCustomUserClaims).not.toHaveBeenCalled();
  });

  it("rejects an invalid uid and an invalid role with 400", async () => {
    const auth = mockAuth();
    expect((await PATCH(req({ uid: "", role: "viewer" }))).status).toBe(400);
    expect((await PATCH(req({ uid: "uid-1", role: "root" }))).status).toBe(400);
    expect((await PATCH(req({ uid: "uid-1", bio: "x".repeat(1001) }))).status).toBe(400);
    expect(auth.setCustomUserClaims).not.toHaveBeenCalled();
  });

  it("disables an account, revokes its tokens and writes the disable audit event", async () => {
    const auth = mockAuth();

    const res = await PATCH(req({ uid: "uid-1", disabled: true }));
    expect(res.status).toBe(200);
    expect(auth.updateUser).toHaveBeenCalledWith("uid-1", { disabled: true });
    expect(auth.revokeRefreshTokens).toHaveBeenCalledWith("uid-1");
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("account_disable_toggle", {
      by: "admin-1",
      target: "uid-1",
      disabled: true,
    });
  });

  it("rejects a taken username with 409", async () => {
    mockAuth();
    vi.mocked(tryClaimUsername).mockResolvedValue(false);
    expect((await PATCH(req({ uid: "uid-1", username: "taken" }))).status).toBe(409);
  });

  it("returns 401/403 without the super-admin role", async () => {
    mockAuth();
    mockRoleUnauthorized();
    expect((await PATCH(req({ uid: "uid-1", role: "viewer" }))).status).toBe(401);
    mockRoleForbidden();
    expect((await PATCH(req({ uid: "uid-1", role: "viewer" }))).status).toBe(403);
    mockRoleMfaRequired();
    expect((await PATCH(req({ uid: "uid-1", role: "viewer" }))).status).toBe(403);
  });

  // ─── FE-14: validate-all-first (role previously applied before checks) ──

  it("applies no role change when a later field fails validation", async () => {
    const auth = mockAuth();
    fake.put("publicProfiles", "uid-1", { username: "oldname", bio: "hello" });
    const res = await PATCH(req({ uid: "uid-1", role: "super-admin", bio: "x".repeat(1001) }));
    expect(res.status).toBe(400);
    expect(auth.setCustomUserClaims).not.toHaveBeenCalled();
    expect(fake.read("publicProfiles", "uid-1")).toMatchObject({ username: "oldname", bio: "hello" });
    expect(fake.writesFor("publicProfiles")).toHaveLength(0);
  });

  it("does not change the role when the username claim conflicts (409)", async () => {
    const auth = mockAuth();
    fake.put("publicProfiles", "uid-1", { username: "oldname" });
    vi.mocked(tryClaimUsername).mockResolvedValue(false);
    const res = await PATCH(req({ uid: "uid-1", role: "super-admin", username: "taken" }));
    expect(res.status).toBe(409);
    expect(auth.setCustomUserClaims).not.toHaveBeenCalled();
  });

  it("leaves the profile unchanged when the claims write rejects", async () => {
    const auth = mockAuth();
    fake.put("publicProfiles", "uid-1", { username: "oldname", bio: "hello" });
    auth.setCustomUserClaims.mockRejectedValue(new Error("claims down hunter2"));
    const res = await PATCH(req({ uid: "uid-1", role: "moderator", bio: "changed" }));
    expect(res.status).toBe(500);
    expect(JSON.stringify(await res.json())).not.toContain("hunter2");
    expect(fake.read("publicProfiles", "uid-1")).toMatchObject({ username: "oldname", bio: "hello" });
    expect(fake.writesFor("publicProfiles")).toHaveLength(0);
  });

  it("still audits a role change when token revocation rejects, and indexes the role", async () => {
    const auth = mockAuth();
    auth.revokeRefreshTokens.mockRejectedValue(new Error("revoke hiccup"));
    const res = await PATCH(req({ uid: "uid-1", role: "super-admin" }));
    expect(res.status).toBe(200);
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("role_change", {
      by: "admin-1",
      target: "uid-1",
      role: "super-admin",
    });
    // FE-16: persisted index follows the claim change.
    expect(fake.read("adminRoles", "uid-1")?.role).toBe("super-admin");
  });
});

describe("DELETE /api/users", () => {
  it("deletes the account, purges every subcollection and releases the username", async () => {
    const auth = mockAuth();
    fake.put("publicProfiles", "uid-1", { username: "oldname" });
    fake.put("users/uid-1/favorites", "f1", { mangaId: "m1" });
    fake.put("users/uid-1/devices", "d1", { token: "tok" });
    fake.put("users/uid-1/loginLogs", "l1", { at: 1 });

    const res = await DELETE(req({ uid: "uid-1" }));
    expect(res.status).toBe(200);
    expect(auth.deleteUser).toHaveBeenCalledWith("uid-1");
    // The subcollection purge must reach EVERY subcollection (PII left behind
    // is the whole point of the D-5 fix) — each seeded doc is gone.
    expect(fake.read("users/uid-1/favorites", "f1")).toBeUndefined();
    expect(fake.read("users/uid-1/devices", "d1")).toBeUndefined();
    expect(fake.read("users/uid-1/loginLogs", "l1")).toBeUndefined();
    expect(fake.writesFor("users/uid-1/favorites")).toHaveLength(1);
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("admin_user_delete", {
      by: "admin-1",
      target: "uid-1",
    });
  });

  it("purges readMarks, the server-owned achievements tree, list items and the legacy user_achievements doc", async () => {
    const auth = mockAuth();
    fake.put("users/uid-1/readMarks", "m1|10.5", { mangaId: "m1", chapterNumber: 10.5, readAt: 123 });
    fake.put("users/uid-1/achievements", "_metrics", { totalPagesRead: 42 });
    fake.put("users/uid-1/achievements", "bookworm", { achievementId: "bookworm", awarded: true });
    fake.put("users/uid-1/achievementEvents", "evt-12345678", { event: "PAGE_READ", count: 1, createdAt: 1 });
    fake.put("users/uid-1/lists", "list-1", { name: "Favourites" });
    fake.put("users/uid-1/lists/list-1/items", "m1", { mangaId: "m1" });
    fake.put("user_achievements", "uid-1", { points: 10 });

    const res = await DELETE(req({ uid: "uid-1" }));
    expect(res.status).toBe(200);
    expect(auth.deleteUser).toHaveBeenCalledWith("uid-1");
    expect(fake.read("users/uid-1/readMarks", "m1|10.5")).toBeUndefined();
    expect(fake.read("users/uid-1/achievements", "_metrics")).toBeUndefined();
    expect(fake.read("users/uid-1/achievements", "bookworm")).toBeUndefined();
    expect(fake.read("users/uid-1/achievementEvents", "evt-12345678")).toBeUndefined();
    expect(fake.read("users/uid-1/lists", "list-1")).toBeUndefined();
    // Deleting the list doc alone would orphan its items — both must go.
    expect(fake.read("users/uid-1/lists/list-1/items", "m1")).toBeUndefined();
    expect(fake.read("user_achievements", "uid-1")).toBeUndefined();
    expect(fake.writesFor("users/uid-1/readMarks")).toHaveLength(1);
    expect(fake.writesFor("users/uid-1/lists/list-1/items")).toHaveLength(1);
  });

  it("aborts the purge when a subcollection read fails, matching the existing collections' behaviour", async () => {
    const auth = mockAuth();
    fake.put("users/uid-1/favorites", "f1", { mangaId: "m1" });
    fake.put("users/uid-1/readMarks", "m1|10.5", { mangaId: "m1", chapterNumber: 10.5, readAt: 123 });
    fake.put("users/uid-1/syncTombstones", "t1", { collection: "favorites", documentId: "f1" });

    // Fail ONLY the readMarks listing; every other collection delegates to
    // the shared fake so the rest of the route runs for real.
    const realDb = fake.db as any;
    vi.mocked(getAdminDb).mockReturnValue({
      ...realDb,
      collection: (name: string) =>
        name !== "users"
          ? realDb.collection(name)
          : {
              doc: (docId: string) => ({
                collection: (sub: string) =>
                  sub === "readMarks"
                    ? {
                        limit: () => ({
                          get: async () => {
                            throw new Error("readMarks unavailable");
                          },
                        }),
                      }
                    : realDb.collection("users").doc(docId).collection(sub),
              }),
            },
    } as never);

    const res = await DELETE(req({ uid: "uid-1" }));
    // Generic error mapping: plain Error -> 500, no internals leaked.
    expect(res.status).toBe(500);
    // Auth is deleted FIRST (pre-existing order), so it has happened even
    // though the purge then aborted.
    expect(auth.deleteUser).toHaveBeenCalledWith("uid-1");
    // Collections before readMarks in the loop were purged; readMarks and
    // everything after it survive — the unwind is identical to any other
    // subcollection failing in this loop (no per-collection isolation).
    expect(fake.read("users/uid-1/favorites", "f1")).toBeUndefined();
    expect(fake.read("users/uid-1/readMarks", "m1|10.5")).toBeDefined();
    expect(fake.read("users/uid-1/syncTombstones", "t1")).toBeDefined();
    expect(vi.mocked(logSecurityEvent)).not.toHaveBeenCalledWith(
      "admin_user_delete",
      expect.anything(),
    );
  });

  it("refuses to delete the last super-admin", async () => {
    const auth = mockAuth();
    vi.mocked(wouldStrandLastSuperAdmin).mockResolvedValue(true);
    expect((await DELETE(req({ uid: "uid-1" }))).status).toBe(400);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("rejects a missing uid with 400", async () => {
    const auth = mockAuth();
    expect((await DELETE(req({}))).status).toBe(400);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("returns 401/403 without the super-admin role", async () => {
    mockAuth();
    mockRoleUnauthorized();
    expect((await DELETE(req({ uid: "uid-1" }))).status).toBe(401);
    mockRoleForbidden();
    expect((await DELETE(req({ uid: "uid-1" }))).status).toBe(403);
  });

  // ─── Wave-2B self-delete (fresh app ID token, own uid only) ─────────────

  const bearerReq = (payload: unknown) =>
    ({
      json: async () => payload,
      headers: new Headers({ authorization: "Bearer fresh-token" }),
    }) as unknown as Parameters<typeof DELETE>[0];

  const decoded = (uid: string, authAgeSec: number, provider = "password") => ({
    uid,
    auth_time: Math.floor(Date.now() / 1000) - authAgeSec,
    firebase: { sign_in_provider: provider },
  });

  it("self-delete with a fresh token purges the token owner's account without the admin gate", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1", 60));
    fake.put("users/uid-1/favorites", "f1", { mangaId: "m1" });

    const res = await DELETE(bearerReq({ uid: "uid-1" }));
    expect(res.status).toBe(200);
    expect(auth.deleteUser).toHaveBeenCalledWith("uid-1");
    expect(fake.read("users/uid-1/favorites", "f1")).toBeUndefined();
    expect(vi.mocked(requireRole)).not.toHaveBeenCalled();
    expect(vi.mocked(logSecurityEvent)).toHaveBeenCalledWith("user_self_delete", {
      by: "uid-1",
      target: "uid-1",
    });
  });

  it("self-delete rejects a stale token (auth_time outside the freshness window)", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1", 3600));

    const res = await DELETE(bearerReq({ uid: "uid-1" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("self-delete rejects a body uid that differs from the token uid", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1", 30));

    const res = await DELETE(bearerReq({ uid: "uid-2" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  it("self-delete rejects an anonymous token", async () => {
    const auth = mockAuth();
    auth.verifyIdToken.mockResolvedValue(decoded("uid-1", 30, "anonymous"));

    const res = await DELETE(bearerReq({ uid: "uid-1" }));
    expect(res.status).toBe(403);
    expect(auth.deleteUser).not.toHaveBeenCalled();
  });

  // ─── FB-13: surfaces outside users/{uid} (audit §7 matrix) ───────────────

  it("purges relationships both ways, anonymises anchored content, and sweeps presence/reports/Cloudinary/email_registry/RTDB", async () => {
    const auth = mockAuth();
    const rooms = {
      room1: {
        m1: { authorUid: "uid-1", text: "mine" },
        m2: { authorUid: "other-1", text: "theirs" },
      },
      room2: {
        m3: { authorUid: "uid-1", text: "mine too" },
      },
    };
    vi.mocked(getAdminDatabase).mockReturnValue(fakeRtdb(rooms) as never);

    // relationships: own lists + reverse edges under the other users.
    fake.put("relationships/uid-1/following", "other-a", { uid: "other-a", username: "a" });
    fake.put("relationships/other-a/followers", "uid-1", { uid: "uid-1", username: "oldname" });
    fake.put("relationships/uid-1/followers", "other-b", { uid: "other-b", username: "b" });
    fake.put("relationships/other-b/following", "uid-1", { uid: "uid-1", username: "oldname" });
    fake.putGroupAt("followers", "uid-1", { uid: "uid-1" }, "relationships/other-a/followers/uid-1");
    fake.putGroupAt("following", "uid-1", { uid: "uid-1" }, "relationships/other-b/following/uid-1");

    // Anchored root (kept, anonymised) vs unanchored reply (deleted).
    const anchoredComment = {
      authorUid: "uid-1", authorName: "Old Name", authorUsername: "oldname",
      authorAvatarUrl: "https://cdn.example/old.png", authorBadge: "Avid Reader",
      text: "hello", parentId: null, reviewId: null, replyCount: 2, isDeleted: false,
    };
    fake.put("community_manga/m1/comments", "c-anchor", { ...anchoredComment });
    fake.putGroupAt("comments", "c-anchor", { ...anchoredComment }, "community_manga/m1/comments/c-anchor");
    const ownReply = { authorUid: "uid-1", parentId: "c-other", replyCount: 0, text: "reply" };
    fake.put("community_manga/m1/comments", "c-reply", { ...ownReply });
    fake.putGroupAt("comments", "c-reply", { ...ownReply }, "community_manga/m1/comments/c-reply");
    const foreignComment = { authorUid: "other-1", parentId: null, replyCount: 1, text: "not mine" };
    fake.put("community_manga/m1/comments", "c-other", { ...foreignComment });
    fake.putGroupAt("comments", "c-other", { ...foreignComment }, "community_manga/m1/comments/c-other");

    // Anchored review (anonymised) vs unanchored review (deleted).
    const anchoredReview = {
      authorUid: "uid-1", authorName: "Old Name", title: "Great", body: "body", replyCount: 1,
    };
    fake.put("community_manga/m1/reviews", "rev-anchor", { ...anchoredReview });
    fake.putGroupAt("reviews", "rev-anchor", { ...anchoredReview }, "community_manga/m1/reviews/rev-anchor");
    const freeReview = { authorUid: "uid-1", title: "Meh", body: "body", replyCount: 0 };
    fake.put("community_manga/m1/reviews", "rev-free", { ...freeReview });
    fake.putGroupAt("reviews", "rev-free", { ...freeReview }, "community_manga/m1/reviews/rev-free");

    // Presence: own member + reaction go, other users' stay.
    fake.put("community_presence/thread-1/members", "uid-1", { uid: "uid-1", username: "oldname", updatedAt: 1 });
    fake.putGroupAt("members", "uid-1", { uid: "uid-1", username: "oldname" }, "community_presence/thread-1/members/uid-1");
    fake.put("community_presence/thread-1/members", "other-1", { uid: "other-1", username: "other", updatedAt: 1 });
    fake.put("community_presence/thread-1/reactions", "r1", { authorUid: "uid-1", emoji: "🔥" });
    fake.putGroupAt("reactions", "r1", { authorUid: "uid-1", emoji: "🔥" }, "community_presence/thread-1/reactions/r1");
    fake.put("community_presence/thread-1/reactions", "r2", { authorUid: "other-1", emoji: "👍" });
    fake.putGroupAt("reactions", "r2", { authorUid: "other-1", emoji: "👍" }, "community_presence/thread-1/reactions/r2");

    // Moderation reports in both roles; a foreign report survives.
    fake.put("moderationReports", "rep-by", { reporterUid: "uid-1", reportedUid: "other-1", status: "open" });
    fake.put("moderationReports", "rep-about", { reporterUid: "other-1", reportedUid: "uid-1", status: "open" });
    fake.put("moderationReports", "rep-other", { reporterUid: "other-1", reportedUid: "other-2", status: "open" });

    // Cloudinary: own-folder object destroyed + doc deleted; out-of-folder
    // publicId doc deleted WITHOUT a destroy; other users' assets survive.
    fake.put("cloudinaryAssets", "a1", { uid: "uid-1", publicId: "app/uid-1/avatars/x1", url: "https://cdn.example/x1" });
    fake.put("cloudinaryAssets", "a2", { uid: "uid-1", publicId: "avatars/shared", url: "https://cdn.example/shared" });
    fake.put("cloudinaryAssets", "a3", { uid: "other-1", publicId: "app/other-1/avatars/z", url: "https://cdn.example/z" });

    // email_registry is keyed by the Auth email captured BEFORE deleteUser.
    fake.put("email_registry", "user@example.com", { uid: "uid-1" });
    // FE-16 index row.
    fake.put("adminRoles", "uid-1", { role: "moderator" });

    const res = await DELETE(req({ uid: "uid-1" }));
    expect(res.status).toBe(200);
    expect(auth.deleteUser).toHaveBeenCalledWith("uid-1");
    // Captured before Auth deletion (getUser precedes deleteUser).
    expect(auth.getUser.mock.invocationCallOrder[0]).toBeLessThan(auth.deleteUser.mock.invocationCallOrder[0]);

    // relationships: own subtree AND both reverse edges gone.
    expect(fake.read("relationships/uid-1/following", "other-a")).toBeUndefined();
    expect(fake.read("relationships/other-a/followers", "uid-1")).toBeUndefined();
    expect(fake.read("relationships/uid-1/followers", "other-b")).toBeUndefined();
    expect(fake.read("relationships/other-b/following", "uid-1")).toBeUndefined();

    // Anchored comment retained but anonymised + blanked; own reply and
    // unanchored review deleted; foreign content untouched.
    const anchored = fake.read("community_manga/m1/comments", "c-anchor");
    expect(anchored).toMatchObject({
      authorUid: "",
      authorUsername: "",
      authorAvatarUrl: null,
      authorBadge: "Beginner",
      text: "",
      isDeleted: true,
    });
    expect(anchored?.authorName).not.toBe("Old Name");
    expect(fake.read("community_manga/m1/comments", "c-reply")).toBeUndefined();
    expect(fake.read("community_manga/m1/comments", "c-other")).toMatchObject({ authorUid: "other-1", text: "not mine" });
    expect(fake.read("community_manga/m1/reviews", "rev-anchor")).toMatchObject({
      authorUid: "",
      authorBadge: "Beginner",
      title: "",
      body: "",
      isDeleted: true,
    });
    expect(fake.read("community_manga/m1/reviews", "rev-free")).toBeUndefined();

    // Presence reactions/members.
    expect(fake.read("community_presence/thread-1/reactions", "r1")).toBeUndefined();
    expect(fake.read("community_presence/thread-1/reactions", "r2")).toBeDefined();
    expect(fake.read("community_presence/thread-1/members", "uid-1")).toBeUndefined();
    expect(fake.read("community_presence/thread-1/members", "other-1")).toBeDefined();

    // Moderation reports.
    expect(fake.read("moderationReports", "rep-by")).toBeUndefined();
    expect(fake.read("moderationReports", "rep-about")).toBeUndefined();
    expect(fake.read("moderationReports", "rep-other")).toBeDefined();

    // Cloudinary docs + objects (only own-folder publicIds destroyed).
    expect(fake.read("cloudinaryAssets", "a1")).toBeUndefined();
    expect(fake.read("cloudinaryAssets", "a2")).toBeUndefined();
    expect(fake.read("cloudinaryAssets", "a3")).toBeDefined();
    expect(vi.mocked(cloudinary.uploader.destroy)).toHaveBeenCalledWith("app/uid-1/avatars/x1");
    expect(vi.mocked(cloudinary.uploader.destroy)).not.toHaveBeenCalledWith("avatars/shared");

    // email_registry + FE-16 index row.
    expect(fake.read("email_registry", "user@example.com")).toBeUndefined();
    expect(fake.read("adminRoles", "uid-1")).toBeUndefined();

    // RTDB chat: own messages swept from every room, others' remain.
    expect(rooms.room1.m1).toBeUndefined();
    expect(rooms.room1.m2.text).toBe("theirs");
    expect(rooms.room2.m3).toBeUndefined();
  });
});
