import { createHmac, randomUUID } from "crypto";
import { cookies } from "next/headers";
import { getAdminAuth, getAdminDb } from "./firebase-admin";

export const DASHBOARD_ROLES = ["viewer", "moderator", "super-admin"] as const;
export type DashboardRole = (typeof DASHBOARD_ROLES)[number];
export interface AuthUser { uid: string; email: string; role: DashboardRole; mfaVerified: boolean; /** ms epoch of the session's original authentication — used for fresh-auth checks */ authTime?: number; }

const ROLE_RANK: Record<DashboardRole, number> = {
  viewer: 0,
  moderator: 1,
  "super-admin": 2,
};
const MFA_GRANT_COOKIE = "mfa_grant";
const MFA_GRANT_TTL_SECONDS = 8 * 60 * 60;

export class MfaRequiredError extends Error {}

export async function getCurrentUser(options: { requireMfa?: boolean } = {}): Promise<AuthUser> {
  const { session, uid, email, role, authTime } = await sessionContext();
  const mfaVerified = await hasValidMfaGrant(uid, session);
  if (options.requireMfa && !mfaVerified) throw new MfaRequiredError("MFA verification required");
  return { uid, email, role, mfaVerified, authTime };
}

export async function requireRole(minRole: DashboardRole): Promise<AuthUser> {
  const user = await getCurrentUser({ requireMfa: true });
  if (ROLE_RANK[user.role] < ROLE_RANK[minRole]) throw new Error("Forbidden");
  return user;
}

/**
 * True when demoting/disabling `uid` would strand the fleet with zero
 * super-admins (Console break-glass territory). Callers refuse the change.
 */
export async function wouldStrandLastSuperAdmin(
  uid: string,
  role: unknown,
  disabled: unknown
): Promise<boolean> {
  const demoting = role !== undefined && role !== "super-admin";
  const disabling = disabled === true;
  if (!demoting && !disabling) return false;
  const { getAdminAuth } = await import("@/lib/firebase-admin");
  const counts = await getDashboardRoleCounts(true);
  if ((counts["super-admin"] ?? 0) > 1) return false;
  try {
    const target = await getAdminAuth().getUser(uid);
    const targetRole = (target.customClaims as Record<string, unknown> | undefined)?.role;
    return (counts["super-admin"] ?? 0) === 1 && targetRole === "super-admin";
  } catch {
    return true;
  }
}

let roleCountsCache: { counts: Record<DashboardRole, number>; at: number } | null = null;
const ROLE_COUNTS_TTL_MS = 5 * 60 * 1000;

/** FE-16: a reconciled `adminRoles` index may serve non-fresh counts for 24h. */
const ROLE_INDEX_TTL_MS = 24 * 60 * 60 * 1000;
const ROLE_INDEX_LIMIT = 1000;
const ROLE_INDEX_META_ID = "_meta";

/** Drops the in-memory counts so the next read re-derives them (FE-16). */
export function invalidateDashboardRoleCounts(): void {
  roleCountsCache = null;
}

/**
 * FE-16: persisted `adminRoles/{uid}` index, maintained at every claim-set
 * site (both user PATCH routes, Google auto-promotion). Best-effort by
 * design: the Auth scan remains the reconciler/fallback, so an index write
 * failure must never fail a role change that already committed in Auth.
 * Also invalidates the in-memory counts cache.
 */
export async function indexDashboardRole(uid: string, role: DashboardRole): Promise<void> {
  invalidateDashboardRoleCounts();
  try {
    await getAdminDb()
      .collection("adminRoles")
      .doc(uid)
      .set({ role, updatedAt: Date.now() }, { merge: true });
  } catch {
    /* best-effort — the scan reconciles */
  }
}

/** FE-16: drops a deleted user's index row (best-effort, see above). */
export async function removeDashboardRoleIndex(uid: string): Promise<void> {
  invalidateDashboardRoleCounts();
  try {
    await getAdminDb().collection("adminRoles").doc(uid).delete();
  } catch {
    /* best-effort — the scan reconciles */
  }
}

/**
 * FE-16: counts from the persisted index, or null when the index cannot be
 * trusted yet (empty, capped, or never reconciled within the TTL) — the
 * caller then falls back to the Auth scan. The `_meta` doc carries the last
 * reconciler timestamp; claim-set writes alone do not set it, so a
 * claim-only index (viewer undercounted) never passes this gate.
 */
async function loadIndexedRoleCounts(): Promise<Record<DashboardRole, number> | null> {
  try {
    const snap = await getAdminDb()
      .collection("adminRoles")
      .limit(ROLE_INDEX_LIMIT + 1)
      .get();
    if (snap.empty || snap.size > ROLE_INDEX_LIMIT) return null;
    let reconciledAt = 0;
    const counts: Record<DashboardRole, number> = { viewer: 0, moderator: 0, "super-admin": 0 };
    for (const doc of snap.docs) {
      if (doc.id === ROLE_INDEX_META_ID) {
        const at = doc.data()?.reconciledAt;
        reconciledAt = typeof at === "number" ? at : 0;
        continue;
      }
      const role = doc.data()?.role;
      counts[isDashboardRole(role) ? role : "viewer"] += 1;
    }
    if (reconciledAt <= 0 || Date.now() - reconciledAt > ROLE_INDEX_TTL_MS) return null;
    return counts;
  } catch {
    return null;
  }
}

/** FE-16 reconciler: persist the scanned roles + the `_meta` timestamp. */
async function backfillRoleIndex(pairs: Array<[string, DashboardRole]>): Promise<void> {
  try {
    const db = getAdminDb();
    const keep = new Set(pairs.map(([uid]) => uid));
    // Drop index rows for users the scan no longer sees (console deletions).
    const existing = await db.collection("adminRoles").limit(ROLE_INDEX_LIMIT + 1).get();
    const stale = existing.docs.filter((doc) => doc.id !== ROLE_INDEX_META_ID && !keep.has(doc.id));
    for (let i = 0; i < pairs.length || i < stale.length; i += 500) {
      const batch = db.batch();
      for (const [uid, role] of pairs.slice(i, i + 500)) {
        batch.set(
          db.collection("adminRoles").doc(uid),
          { role, updatedAt: Date.now() },
          { merge: true }
        );
      }
      for (const doc of stale.slice(i, i + 500)) {
        batch.delete(doc.ref);
      }
      if (i < pairs.length || i < stale.length) await batch.commit();
    }
    await db.collection("adminRoles").doc(ROLE_INDEX_META_ID).set({ reconciledAt: Date.now() });
  } catch {
    /* best-effort — counts were already derived from the scan */
  }
}

export async function getDashboardRoleCounts(fresh = false): Promise<Record<DashboardRole, number>> {
  if (!fresh && roleCountsCache && Date.now() - roleCountsCache.at < ROLE_COUNTS_TTL_MS) {
    return roleCountsCache.counts;
  }
  // FE-16: non-fresh reads prefer the persisted index (survives cold starts);
  // fresh reads (the super-admin strand guard) always scan Auth below.
  if (!fresh) {
    const indexed = await loadIndexedRoleCounts();
    if (indexed) {
      roleCountsCache = { counts: indexed, at: Date.now() };
      return indexed;
    }
  }
  const counts: Record<DashboardRole, number> = { viewer: 0, moderator: 0, "super-admin": 0 };
  const pairs: Array<[string, DashboardRole]> = [];
  let pageToken: string | undefined;
  do {
    const page = await getAdminAuth().listUsers(1000, pageToken);
    page.users.forEach((user) => {
      // D-7: anonymous guest sessions churn per install and must not inflate
      // viewer counts on dashboard KPIs (they have no providers).
      if ((user.providerData?.length ?? 0) === 0) return;
      const role = user.customClaims?.role;
      const effective = isDashboardRole(role) ? role : "viewer";
      counts[effective] += 1;
      pairs.push([user.uid, effective]);
    });
    pageToken = page.pageToken;
  } while (pageToken);
  await backfillRoleIndex(pairs);
  roleCountsCache = { counts, at: Date.now() };
  return counts;
}

export async function createMfaGrant(user: AuthUser): Promise<string> {
  const { session, uid } = await sessionContext();
  if (uid !== user.uid) throw new Error("Session mismatch");
  const grantId = randomUUID();
  await getAdminDb().collection("adminMfaSessions").doc(grantId).set({
    uid,
    sessionFingerprint: sessionFingerprint(session),
    expiresAt: Date.now() + MFA_GRANT_TTL_SECONDS * 1000,
    verifiedAt: Date.now(),
  });
  // Opportunistic hygiene: purge up to 20 expired grants so revoked logouts and
  // rotated sessions don't leave replayable rows behind until their TTL lapses.
  try {
    const expired = await getAdminDb()
      .collection("adminMfaSessions")
      .where("expiresAt", "<", Date.now())
      .limit(20)
      .get();
    if (!expired.empty) {
      const batch = getAdminDb().batch();
      expired.docs.forEach((doc) => batch.delete(doc.ref));
      await batch.commit();
    }
  } catch {
    /* non-fatal */
  }
  return grantId;
}

/** Deletes the caller's current MFA grant document — used on logout (L-3). */
export async function deleteCurrentMfaGrant(): Promise<void> {
  try {
    const grantId = (await cookies()).get(MFA_GRANT_COOKIE)?.value;
    if (!grantId) return;
    await getAdminDb().collection("adminMfaSessions").doc(grantId).delete();
  } catch {
    /* non-fatal */
  }
}

export function setMfaGrantCookie(response: Response, grantId: string) {
  // NextResponse extends Response and exposes the cookie API at runtime.
  const nextResponse = response as Response & { cookies: { set: (name: string, value: string, options: object) => void } };
  const isProd = process.env.NODE_ENV === "production";
  nextResponse.cookies.set(MFA_GRANT_COOKIE, grantId, {
    httpOnly: true,
    secure: isProd,
    sameSite: "lax",
    maxAge: MFA_GRANT_TTL_SECONDS,
    path: "/",
  });
}

export function clearMfaGrantCookie(response: Response) {
  const nextResponse = response as Response & { cookies: { set: (name: string, value: string, options: object) => void } };
  const isProd = process.env.NODE_ENV === "production";
  nextResponse.cookies.set(MFA_GRANT_COOKIE, "", { httpOnly: true, secure: isProd, maxAge: 0, path: "/" });
}

async function sessionContext(): Promise<{ session: string; uid: string; email: string; role: DashboardRole; authTime?: number }> {
  const store = await cookies();
  const session = store.get("session")?.value;
  if (!session) throw new Error("Unauthorized");

  let decoded;
  try {
    decoded = await getAdminAuth().verifySessionCookie(session, true);
  } catch {
    throw new Error("Session expired or invalid");
  }
  const role = decoded.role;
  if (role !== undefined && !isDashboardRole(role)) throw new Error("Invalid dashboard role");
  // auth_time (seconds) marks the original credential authentication — enables
  // "fresh re-auth" checks for sensitive flows such as 2FA enrollment.
  const authTime = typeof decoded.auth_time === "number" ? decoded.auth_time * 1000 : undefined;
  return { session, uid: decoded.uid, email: decoded.email ?? "", role: role ?? "viewer", authTime };
}

async function hasValidMfaGrant(uid: string, session: string): Promise<boolean> {
  const mfaConfig = await getAdminDb().collection("admin2fa").doc(uid).get();
  if (!mfaConfig.exists || mfaConfig.data()?.enabled !== true) return false;

  const grantId = (await cookies()).get(MFA_GRANT_COOKIE)?.value;
  if (!grantId) return false;
  const grant = await getAdminDb().collection("adminMfaSessions").doc(grantId).get();
  const data = grant.data();
  return data?.uid === uid
    && data.sessionFingerprint === sessionFingerprint(session)
    && typeof data.expiresAt === "number"
    && data.expiresAt > Date.now();
}

function sessionFingerprint(session: string): string {
  const secret = process.env.MFA_SESSION_SECRET;
  if (!secret) throw new Error("MFA_SESSION_SECRET is not configured");
  return createHmac("sha256", secret).update(session).digest("hex");
}

function isDashboardRole(value: unknown): value is DashboardRole {
  return typeof value === "string" && DASHBOARD_ROLES.includes(value as DashboardRole);
}
