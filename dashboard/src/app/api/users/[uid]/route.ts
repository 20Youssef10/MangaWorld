import { NextRequest, NextResponse } from "next/server";
import { getAdminAuth, getAdminDb } from "@/lib/firebase-admin";
import { DASHBOARD_ROLES, indexDashboardRole, requireRole, wouldStrandLastSuperAdmin, type DashboardRole } from "@/lib/auth";
import { genericErrorResponse, logSecurityEvent } from "@/lib/security";
import { isValidEmail } from "@/lib/validate";
import { isValidDocId } from "@/lib/firestore-whitelist";
import {
  isValidUsername,
  normalizeUsername,
  releaseUsernameIfOwned,
  tryClaimUsername,
} from "@/lib/username";

export const dynamic = 'force-dynamic';

/**
 * PII surface (p3-next item 2.3 / U-31).
 *
 * This moderator endpoint used to return `email` + `phoneNumber` +
 * `customClaims` to ANY moderator, while the shipped UI renders ONLY the
 * email — the phone number and the full claims bag were pure exposure.
 *
 * Policy now:
 *  - `email` (and the rest of the operational profile) → moderator.
 *  - `phoneNumber` + `customClaims` → super-admin ONLY, and the keys are
 *    ABSENT (not null) for anyone below that rank.
 *
 * The target user's `role` stays visible to moderators (it is the badge the
 * UI shows); it is a single derived field, not the claims bag.
 */

export async function GET(_request: NextRequest, { params }: { params: Promise<{ uid: string }> }) {
  try {
    const admin = await requireRole("moderator");
    const isSuperAdmin = admin.role === "super-admin";
    const { uid } = await params;
    if (!isValidDocId(uid)) {
      return NextResponse.json({ error: "Invalid uid" }, { status: 400 });
    }

    // Get Firebase Auth user
    let authUser: any = null;
    try {
      authUser = await getAdminAuth().getUser(uid);
    } catch {}

    // Get Firestore profile
    const profileDoc = await getAdminDb().collection("publicProfiles").doc(uid).get();
    const profile = profileDoc.data() || {};

    // Get user data counts
    const [favSnap, histSnap, annotSnap, deviceSnap, commentsSnap, reviewsSnap] = await Promise.all([
      getAdminDb().collection("users").doc(uid).collection("favorites").count().get(),
      getAdminDb().collection("users").doc(uid).collection("readingHistory").count().get(),
      getAdminDb().collection("users").doc(uid).collection("readerAnnotations").count().get(),
      getAdminDb().collection("users").doc(uid).collection("devices").count().get(),
      getAdminDb().collectionGroup("comments").where("authorUid", "==", uid).count().get(),
      getAdminDb().collectionGroup("reviews").where("authorUid", "==", uid).count().get(),
    ]);

    // Get recent activity
    const recentHistory = await getAdminDb()
      .collection("users").doc(uid).collection("readingHistory")
      .orderBy("lastReadAt", "desc").limit(10).get();

    const history = recentHistory.docs.map((doc: any) => ({ id: doc.id, ...doc.data() }));

    // Get user's custom lists
    const listsSnap = await getAdminDb().collection("users").doc(uid).collection("lists").limit(10).get();
    const lists = listsSnap.docs.map((doc: any) => ({ id: doc.id, ...doc.data() }));

    return NextResponse.json({
      // Auth info
      uid,
      email: authUser?.email || null,
      displayName: authUser?.displayName || null,
      emailVerified: authUser?.emailVerified || false,
      disabled: authUser?.disabled || false,
      lastSignIn: authUser?.metadata?.lastSignInTime || null,
      createdAt: authUser?.metadata?.creationTime || null,
      providers: authUser?.providerData?.map((p: any) => ({
        providerId: p.providerId,
        email: p.email,
        displayName: p.displayName,
      })) || [],

      // Profile info
      username: profile.username || "",
      avatarUrl: profile.avatarUrl || "",
      role: authUser?.customClaims?.role || "viewer",
      bio: profile.bio || "",
      isPublic: profile.isPublic || false,

      // Stats
      favoriteCount: favSnap.data().count,
      historyCount: histSnap.data().count,
      annotationCount: annotSnap.data().count,
      deviceCount: deviceSnap.data().count,
      commentsCount: commentsSnap.data().count,
      reviewsCount: reviewsSnap.data().count,

      // Activity
      recentHistory: history,
      lists,

      // Super-admin-only PII. The keys are ABSENT for a moderator — a
      // `null` value would still advertise that the field exists.
      ...(isSuperAdmin
        ? {
            customClaims: authUser?.customClaims || {},
            phoneNumber: authUser?.phoneNumber || null,
          }
        : {}),
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

export async function PATCH(request: NextRequest, { params }: { params: Promise<{ uid: string }> }) {
  try {
    const admin = await requireRole("super-admin");
    const { uid } = await params;
    if (!isValidDocId(uid)) {
      return NextResponse.json({ error: "Invalid uid" }, { status: 400 });
    }
    const body = await request.json().catch(() => null);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return NextResponse.json({ error: "Invalid body" }, { status: 400 });
    }
    if (uid === admin.uid && (body.role !== undefined || body.disabled === true)) {
      return NextResponse.json({ error: "You cannot change your own role or disable your account" }, { status: 400 });
    }

    // FE-14 phase 1 — validate EVERYTHING (including both strand checks)
    // before any write or username claim, so a 400/409 below can never
    // leave a partially applied PATCH behind.
    if (body.role !== undefined && (typeof body.role !== "string" || !DASHBOARD_ROLES.includes(body.role as DashboardRole))) {
      return NextResponse.json({ error: "Invalid role" }, { status: 400 });
    }
    let nextUsername: string | null = null;
    if (body.username !== undefined) {
      // D-4: enforce the app's UsernameRules (3–20, charset) — the old
      // 1..64 check let admins plant names the app rejects or that collide
      // with the usernames/{name} claim system. Length-capped before trim.
      if (typeof body.username !== "string" || body.username.length > 128 || !isValidUsername(body.username.trim())) {
        return NextResponse.json({ error: "Invalid username" }, { status: 400 });
      }
      nextUsername = body.username.trim();
    }
    if (body.bio !== undefined) {
      if (typeof body.bio !== "string" || body.bio.length > 1_000) {
        return NextResponse.json({ error: "Invalid bio" }, { status: 400 });
      }
    }
    if (body.isPublic !== undefined && typeof body.isPublic !== "boolean") {
      return NextResponse.json({ error: "Invalid isPublic" }, { status: 400 });
    }
    if (body.disabled !== undefined && typeof body.disabled !== "boolean") {
      return NextResponse.json({ error: "Invalid disabled flag" }, { status: 400 });
    }
    const wantsEmail = Boolean(body.email);
    if (wantsEmail) {
      // Email format check before hitting the Auth API (M-6).
      if (typeof body.email !== "string" || body.email.length > 320 || !isValidEmail(body.email)) {
        return NextResponse.json({ error: "Invalid email" }, { status: 400 });
      }
    }
    if (body.role !== undefined && (await wouldStrandLastSuperAdmin(uid, body.role, undefined))) {
      return NextResponse.json({ error: "Cannot remove the last super-admin" }, { status: 400 });
    }
    if (body.disabled === true && (await wouldStrandLastSuperAdmin(uid, undefined, true))) {
      return NextResponse.json({ error: "Cannot disable the last super-admin" }, { status: 400 });
    }

    // Prior state for compensation (reads only — still no writes).
    const profileSnap = await getAdminDb().collection("publicProfiles").doc(uid).get();
    const prevUsername =
      typeof profileSnap.data()?.username === "string"
        ? (profileSnap.data()?.username as string)
        : "";
    const needsAuth = body.role !== undefined || body.disabled !== undefined || wantsEmail;
    const prevAuth: any = needsAuth ? await getAdminAuth().getUser(uid) : null;

    // FE-14 phase 2 — claim the new username (first write; a 409 here still
    // leaves Auth and profile untouched). The old claim is released only
    // after the profile update lands.
    const usernameChanged =
      nextUsername !== null && normalizeUsername(prevUsername) !== normalizeUsername(nextUsername);
    let claimedNewUsername = false;
    if (usernameChanged) {
      const claimed = await tryClaimUsername(uid, nextUsername as string);
      if (!claimed) {
        return NextResponse.json({ error: "Username already taken" }, { status: 409 });
      }
      claimedNewUsername = true;
    }

    // FE-14 phase 3 — Auth mutations BEFORE the profile update, with
    // best-effort compensation restoring prior Auth state + the username
    // claim if a later step fails. Token revocation is caught so its
    // failure can never skip the audit events (emitted in phase 5).
    let appliedRole = false;
    let appliedEmail = false;
    let appliedDisabled = false;
    const compensate = async () => {
      if (appliedRole) {
        await getAdminAuth().setCustomUserClaims(uid, prevAuth.customClaims ?? {}).catch(() => {});
        if (typeof prevAuth.customClaims?.role === "string") {
          await indexDashboardRole(uid, prevAuth.customClaims.role as DashboardRole);
        }
      }
      if (appliedEmail) {
        await getAdminAuth()
          .updateUser(uid, { email: prevAuth.email, emailVerified: prevAuth.emailVerified === true })
          .catch(() => {});
      }
      if (appliedDisabled) {
        await getAdminAuth().updateUser(uid, { disabled: prevAuth.disabled === true }).catch(() => {});
      }
      if (claimedNewUsername && nextUsername) {
        await releaseUsernameIfOwned(uid, nextUsername);
      }
    };
    try {
      if (body.disabled !== undefined) {
        await getAdminAuth().updateUser(uid, { disabled: body.disabled });
        appliedDisabled = true;
        if (body.disabled === true) {
          await getAdminAuth().revokeRefreshTokens(uid).catch(() => {});
        }
      }
      if (wantsEmail) {
        // D-4: a changed address must not inherit the old verification —
        // reset the flag and revoke sessions so the previous owner is signed
        // out everywhere until the new address is verified.
        await getAdminAuth().updateUser(uid, { email: body.email, emailVerified: false });
        appliedEmail = true;
        await getAdminAuth().revokeRefreshTokens(uid).catch(() => {});
      }
      if (body.role !== undefined) {
        await getAdminAuth().setCustomUserClaims(uid, { ...prevAuth.customClaims, role: body.role });
        appliedRole = true;
        // FE-16: keep the persisted role index in step with the claim change.
        await indexDashboardRole(uid, body.role as DashboardRole);
        await getAdminAuth().revokeRefreshTokens(uid).catch(() => {});
      }
    } catch (error) {
      await compensate();
      throw error;
    }

    // FE-14 phase 4 — profile update last; on failure, roll Auth back.
    const profileUpdates: Record<string, unknown> = { updatedAt: Date.now() };
    if (nextUsername !== null) profileUpdates.username = nextUsername;
    if (body.bio !== undefined) profileUpdates.bio = body.bio;
    if (body.isPublic !== undefined) profileUpdates.isPublic = body.isPublic;
    try {
      await getAdminDb().collection("publicProfiles").doc(uid).update(profileUpdates);
    } catch (error) {
      await compensate();
      throw error;
    }

    // FE-14 phase 5 — release the old claim and write every audit event
    // only now that the whole PATCH landed (revoke failures above are
    // already absorbed, so audits are always reached on the success path).
    if (usernameChanged) {
      await releaseUsernameIfOwned(uid, prevUsername);
      await logSecurityEvent("admin_username_change", {
        by: admin.uid,
        target: uid,
        from: prevUsername || null,
        to: nextUsername,
      });
    }
    if (appliedDisabled) {
      // U-31 audit parity: this route and users/route.ts PATCH and
      // users/[uid]/ban must all write the SAME event name, otherwise the
      // account_disable_toggle log filter silently misses one of the three
      // disable paths (a disabled account with no audit trail).
      await logSecurityEvent("account_disable_toggle", {
        by: admin.uid,
        target: uid,
        disabled: body.disabled,
      });
    }
    if (appliedEmail) {
      await logSecurityEvent("admin_email_change", { by: admin.uid, target: uid });
    }
    if (appliedRole) {
      await logSecurityEvent("role_change", { by: admin.uid, target: uid, role: body.role });
    }

    return NextResponse.json({ success: true });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
