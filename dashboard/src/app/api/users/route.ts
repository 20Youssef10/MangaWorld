import { NextRequest, NextResponse } from "next/server";
import { getAdminAuth, getAdminDatabase, getAdminDb } from "@/lib/firebase-admin";
import { v2 as cloudinary } from "cloudinary";
import { DASHBOARD_ROLES, indexDashboardRole, removeDashboardRoleIndex, requireRole, wouldStrandLastSuperAdmin, type DashboardRole } from "@/lib/auth";
import { genericErrorResponse, logSecurityEvent, consumeRateLimit} from "@/lib/security";
import { rejectAnonymousUser, verifyAppIdToken } from "@/lib/app-auth";
import {
  isValidUsername,
  normalizeUsername,
  releaseUsernameIfOwned,
  tryClaimUsername,
} from "@/lib/username";

// FB-13 purge: destroy this user's Cloudinary objects (docs are below).
// Config mirrors api/cloudinary/app-upload (env-sourced, never literals).
cloudinary.config({
  cloud_name: process.env.CLOUDINARY_CLOUD_NAME,
  api_key: process.env.CLOUDINARY_API_KEY,
  api_secret: process.env.CLOUDINARY_API_SECRET,
});

export const dynamic = 'force-dynamic';

export async function GET(request: NextRequest) {
  try {
    const admin = await requireRole("moderator");
    // Quota-burn guard: full Auth/fleet scans per request need a per-admin throttle.
    const rl = await consumeRateLimit("admin-read", admin.uid, 60, 60 * 1000);
    if (!rl.allowed) {
      return NextResponse.json({ error: "Too many requests" }, { status: 429 });
    }
    const { searchParams } = new URL(request.url);
    const search = (searchParams.get("search") ?? "").trim().toLowerCase().slice(0, 128);
    const roleFilter = searchParams.get("role") || "";
    const providerFilter = searchParams.get("provider") || "";
    // D-7: anonymous guest sessions (no providers) churn per install and
    // used to dominate the operator's list + viewer counts. Excluded by
    // default; pass includeGuests=1 to audit them explicitly.
    const includeGuests = searchParams.get("includeGuests") === "1";
    // Clamp pagination: unbounded page/limit turns a full listUsers scan into
    // a DoS/cost vector with giant offsets.
    const page = Math.min(10000, Math.max(1, parseInt(searchParams.get("page") || "1") || 1));
    const limit = Math.min(100, Math.max(1, parseInt(searchParams.get("limit") || "20") || 20));
    const SORT_KEYS = ["createdAt", "lastSignIn", "email", "username", "role"] as const;
    const rawSort = searchParams.get("sortBy") || "createdAt";
    const sortBy: string = (SORT_KEYS as readonly string[]).includes(rawSort) ? rawSort : "createdAt";
    const sortDir = searchParams.get("sortDir") === "asc" ? "asc" : "desc";

    // 1. Fetch all users from Auth (since publicProfiles may be incomplete)
    let allAuthUsers: any[] = [];
    let pageToken: string | undefined = undefined;
    do {
      const result = await getAdminAuth().listUsers(1000, pageToken);
      allAuthUsers.push(...result.users);
      pageToken = result.pageToken;
    } while (pageToken);

    // 2. Map to a unified user object. Anonymous guests have empty
    // providerData (no email/password/google) — flag them so the operator
    // can distinguish churn from real accounts.
    let enriched = allAuthUsers.map(authUser => {
      const providers: string[] = authUser.providerData.map((p: { providerId: string }) => p.providerId);
      const isAnonymous = providers.length === 0;
      return {
        id: authUser.uid,
        email: authUser.email || null,
        displayName: authUser.displayName || null,
        username: authUser.displayName || authUser.email?.split('@')[0] || (isAnonymous ? "زائر" : "مستخدم"),
        role: authUser.customClaims?.role || "viewer",
        emailVerified: authUser.emailVerified,
        disabled: authUser.disabled,
        lastSignIn: authUser.metadata.lastSignInTime,
        createdAt: authUser.metadata.creationTime,
        providers,
        isAnonymous,
        phoneNumber: authUser.phoneNumber || null,
      };
    });

    const guestCount = enriched.filter(u => u.isAnonymous).length;
    // D-7 audit switch: provider=anonymous lists only guests; otherwise
    // guests are hidden unless includeGuests=1 is passed explicitly.
    if (providerFilter === "anonymous") {
      enriched = enriched.filter(u => u.isAnonymous);
    } else if (!includeGuests) {
      enriched = enriched.filter(u => !u.isAnonymous);
    }

    // Global role counts over the NAMED fleet (pre-filter) so the UI chips
    // show real totals, not the current page. D-7: guests never inflate
    // viewer — their volume is reported separately as guestCount.
    const roleCounts: Record<string, number> = { "super-admin": 0, moderator: 0, viewer: 0 };
    for (const u of enriched) {
      if (u.isAnonymous) continue;
      const r = typeof u.role === "string" && u.role in roleCounts ? u.role : "viewer";
      roleCounts[r] += 1;
    }
    if (providerFilter === "anonymous") {
      // Guest-audit view: enriched holds only guests, so recount chips from
      // the named fleet instead of showing zeros.
      for (const k of Object.keys(roleCounts)) roleCounts[k] = 0;
      for (const authUser of allAuthUsers) {
        if ((authUser.providerData?.length ?? 0) === 0) continue;
        const r = typeof authUser.customClaims?.role === "string" && authUser.customClaims.role in roleCounts
          ? (authUser.customClaims.role as string)
          : "viewer";
        roleCounts[r] += 1;
      }
    }

    // 3. Apply filters
    if (roleFilter) enriched = enriched.filter(u => u.role === roleFilter);
    // Anonymous guests carry EMPTY providerData (there is no "anonymous"
    // providerId) — the guest-audit view above already isolated them, so the
    // generic includes() check must not wipe that list.
    if (providerFilter && providerFilter !== "anonymous") {
      enriched = enriched.filter(u => u.providers.includes(providerFilter));
    }
    if (search) {
      enriched = enriched.filter(u => 
        u.email?.toLowerCase().includes(search) || 
        u.id.toLowerCase().includes(search) ||
        u.username.toLowerCase().includes(search)
      );
    }

    // 4. Sort
    enriched.sort((a, b) => {
      let valA = a[sortBy as keyof typeof a];
      let valB = b[sortBy as keyof typeof b];
      if (sortBy === "createdAt" || sortBy === "lastSignIn") {
        valA = new Date(valA as string).getTime();
        valB = new Date(valB as string).getTime();
      }
      if (valA! < valB!) return sortDir === "asc" ? -1 : 1;
      if (valA! > valB!) return sortDir === "asc" ? 1 : -1;
      return 0;
    });

    // 5. Paginate
    const total = enriched.length;
    const offset = (page - 1) * limit;
    const users = enriched.slice(offset, offset + limit);
    const hasMore = offset + limit < total;

    return NextResponse.json({
      users,
      total,
      page,
      limit,
      hasMore,
      roleCounts,
      // D-7: guest volume is reported separately so the operator knows how
      // much churn is hidden when includeGuests is off.
      guestCount,
      includeGuests,
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

export async function PATCH(request: NextRequest) {
  try {
    const admin = await requireRole("super-admin");
    const payload = await request.json().catch(() => null);
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return NextResponse.json({ error: "طلب غير صالح" }, { status: 400 });
    }
    const { uid, role, username, bio, disabled } = payload as Record<string, unknown>;

    if (typeof uid !== "string" || uid.length < 1 || uid.length > 128) {
      return NextResponse.json({ error: "معرف المستخدم غير صالح" }, { status: 400 });
    }
    if (uid === admin.uid && (role !== undefined || disabled === true)) {
      return NextResponse.json({ error: "لا يمكنك تغيير دورك أو تعطيل حسابك بنفسك" }, { status: 400 });
    }

    // FE-14 phase 1 — validate EVERYTHING (including both strand checks)
    // before any write or username claim. Previously the role was applied
    // first, so a later 409/invalid-bio returned with the role already
    // changed (and vice versa for the profile update).
    if (role !== undefined && (typeof role !== "string" || !DASHBOARD_ROLES.includes(role as DashboardRole))) {
      return NextResponse.json({ error: "الدور غير صالح" }, { status: 400 });
    }
    let nextUsername: string | null = null;
    if (username !== undefined) {
      // D-4: same UsernameRules + claim enforcement as the [uid] route.
      // Length-capped before trim so a huge string is never copied whole.
      if (typeof username !== "string" || username.length > 128 || !isValidUsername(username.trim())) {
        return NextResponse.json({ error: "اسم المستخدم غير صالح" }, { status: 400 });
      }
      nextUsername = username.trim();
    }
    if (bio !== undefined && (typeof bio !== "string" || bio.length > 1000)) {
      return NextResponse.json({ error: "النبذة غير صالحة" }, { status: 400 });
    }
    if (disabled !== undefined && typeof disabled !== "boolean") {
      return NextResponse.json({ error: "حالة التعطيل غير صالحة" }, { status: 400 });
    }
    if (role !== undefined && (await wouldStrandLastSuperAdmin(uid, role, undefined))) {
      return NextResponse.json({ error: "لا يمكن إزالة آخر مدير عام" }, { status: 400 });
    }
    if (disabled === true && (await wouldStrandLastSuperAdmin(uid, undefined, true))) {
      return NextResponse.json({ error: "لا يمكن تعطيل آخر مدير عام" }, { status: 400 });
    }

    // Prior state for compensation (reads only — still no writes).
    const profileSnap = await getAdminDb().collection("publicProfiles").doc(uid).get();
    const prevUsername =
      typeof profileSnap.data()?.username === "string"
        ? (profileSnap.data()?.username as string)
        : "";
    const needsAuth = role !== undefined || disabled !== undefined;
    const prevAuth: any = needsAuth ? await getAdminAuth().getUser(uid) : null;

    // FE-14 phase 2 — claim the new username; a 409 here still leaves Auth
    // and profile untouched. The old claim is released in phase 5.
    const usernameChanged =
      nextUsername !== null && normalizeUsername(prevUsername) !== normalizeUsername(nextUsername);
    let claimedNewUsername = false;
    if (usernameChanged) {
      const claimed = await tryClaimUsername(uid, nextUsername as string);
      if (!claimed) {
        return NextResponse.json({ error: "اسم المستخدم مستخدم بالفعل" }, { status: 409 });
      }
      claimedNewUsername = true;
    }

    // FE-14 phase 3 — Auth mutations before the profile update, with
    // best-effort compensation. Revocation failures are caught so the
    // audit events in phase 5 are always reached on the success path.
    let appliedRole = false;
    let appliedDisabled = false;
    const compensate = async () => {
      if (appliedRole) {
        await getAdminAuth().setCustomUserClaims(uid, prevAuth.customClaims ?? {}).catch(() => {});
        if (typeof prevAuth.customClaims?.role === "string") {
          await indexDashboardRole(uid, prevAuth.customClaims.role as DashboardRole);
        }
      }
      if (appliedDisabled) {
        await getAdminAuth().updateUser(uid, { disabled: prevAuth.disabled === true }).catch(() => {});
      }
      if (claimedNewUsername && nextUsername) {
        await releaseUsernameIfOwned(uid, nextUsername);
      }
    };
    try {
      if (role !== undefined) {
        await getAdminAuth().setCustomUserClaims(uid, { ...prevAuth.customClaims, role });
        appliedRole = true;
        // FE-16: keep the persisted role index in step with the claim change.
        await indexDashboardRole(uid, role as DashboardRole);
        await getAdminAuth().revokeRefreshTokens(uid).catch(() => {});
      }
      if (disabled !== undefined) {
        await getAdminAuth().updateUser(uid, { disabled: disabled as boolean });
        appliedDisabled = true;
        if (disabled === true) {
          // A disabled account must not keep usable sessions.
          await getAdminAuth().revokeRefreshTokens(uid).catch(() => {});
        }
      }
    } catch (error) {
      await compensate();
      throw error;
    }

    // FE-14 phase 4 — profile update; on failure, roll Auth + claim back.
    const updates: Record<string, unknown> = { updatedAt: Date.now() };
    if (nextUsername !== null) updates.username = nextUsername;
    if (bio !== undefined) updates.bio = bio;
    try {
      await getAdminDb().collection("publicProfiles").doc(uid).update(updates);
    } catch (error) {
      await compensate();
      throw error;
    }

    // FE-14 phase 5 — release the old claim + audit every applied mutation.
    if (usernameChanged) {
      await releaseUsernameIfOwned(uid, prevUsername);
      await logSecurityEvent("admin_username_change", {
        by: admin.uid,
        target: uid,
        from: prevUsername || null,
        to: nextUsername,
      });
    }
    if (appliedRole) {
      await logSecurityEvent("role_change", { by: admin.uid, target: uid, role });
    }
    if (appliedDisabled) {
      await logSecurityEvent("account_disable_toggle", { by: admin.uid, target: uid, disabled });
    }

    return NextResponse.json({ success: true });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

// Wave-2B (ACC-04/05): self-delete freshness window — the app must have
// re-authenticated moments ago, so a stolen long-lived token alone cannot
// purge an account. auth_time is seconds (Admin SDK decoded claims).
const SELF_DELETE_MAX_TOKEN_AGE_SEC = 600;

export async function DELETE(request: NextRequest) {
  try {
    // Two authorised callers share the ONE purge below:
    //  - admin path (unchanged): dashboard session, super-admin role.
    //  - self path (Wave-2B): app user with a FRESH Firebase ID token
    //    (verifyIdToken pattern from the app-facing routes, e.g.
    //    community/vote) deleting ONLY their own uid. Anonymous tokens
    //    are refused; a stale (auth_time older than the window) token is
    //    refused before any purge step runs.
    const hasBearer = /^Bearer\s+/i.test(request.headers.get("authorization") ?? "");
    let actorUid: string;
    let selfDelete = false;
    if (hasBearer) {
      const user = await verifyAppIdToken(request);
      rejectAnonymousUser(user);
      const authTime = user.auth_time;
      const nowSec = Math.floor(Date.now() / 1000);
      if (
        typeof authTime !== "number" ||
        !Number.isFinite(authTime) ||
        authTime > nowSec + 60 ||
        nowSec - authTime > SELF_DELETE_MAX_TOKEN_AGE_SEC
      ) {
        return NextResponse.json({ error: "طلب مرفوض" }, { status: 403 });
      }
      const rl = await consumeRateLimit("account-delete", user.uid, 5, 60 * 1000);
      if (!rl.allowed) {
        return NextResponse.json({ error: "تم إرسال عدد كبير من المحاولات. حاول مرة أخرى لاحقاً." }, { status: 429 });
      }
      actorUid = user.uid;
      selfDelete = true;
    } else {
      const admin = await requireRole("super-admin");
      actorUid = admin.uid;
    }
    const { uid } = await request.json();
    if (typeof uid !== "string" || uid.length < 1 || uid.length > 128) {
      return NextResponse.json({ error: "Missing uid" }, { status: 400 });
    }
    if (selfDelete && uid !== actorUid) {
      return NextResponse.json({ error: "طلب مرفوض" }, { status: 403 });
    }
    if (await wouldStrandLastSuperAdmin(uid, "viewer", undefined)) {
      return NextResponse.json({ error: "لا يمكن حذف آخر مدير عام" }, { status: 400 });
    }

    // D-5: capture the username BEFORE deleting the profile so the
    // usernames/{name} claim can be released — otherwise the name stays
    // permanently reserved against a dead uid.
    let claimedUsername: string | null = null;
    try {
      const profileSnap = await getAdminDb().collection("publicProfiles").doc(uid).get();
      const raw = profileSnap.data()?.username;
      if (typeof raw === "string" && raw) claimedUsername = raw;
    } catch {
      /* best-effort capture — logged (FB-13 Slice B), never blocks the purge */
      logPurgeStepFailure("publicProfiles username capture");
    }

    // FB-13: capture the email BEFORE deleting Auth — it is the doc id of
    // email_registry/{email}, and after deleteUser the address is
    // unrecoverable (historical registry rows would be unfindable by uid).
    let capturedEmail: string | null = null;
    try {
      const authUser = await getAdminAuth().getUser(uid);
      const rawEmail = (authUser as { email?: unknown }).email;
      if (typeof rawEmail === "string" && rawEmail.trim()) {
        capturedEmail = rawEmail.trim().toLowerCase();
      }
    } catch {
      /* best-effort capture — a missing Auth row must not block the purge;
         logged (FB-13 Slice B) so a real read failure is not silent */
      logPurgeStepFailure("auth user capture");
    }

    // Delete user from Auth.
    // FB-13 residual note (audit-25 Slice B, accepted — order unchanged):
    // Auth goes FIRST, after the username/email captures above, because
    // those identifiers are unrecoverable afterwards. The Firestore
    // sweeps below abort loudly on failure (500, no success audit), so a
    // mid-purge failure never reports success even though Auth is already
    // gone. The RTDB chat sweep and Cloudinary object destroys stay
    // best-effort and bounded (see purgeRtdbChatMessages /
    // purgeCloudinaryAssets) — documented accepted residuals, now logged.
    await getAdminAuth().deleteUser(uid);

    // Delete profile
    await getAdminDb().collection("publicProfiles").doc(uid).delete()
      .catch(() => { logPurgeStepFailure("publicProfiles delete"); });
    // Legacy achievements doc (user_achievements/{uid}, frozen pre-cutover
    // history): root-keyed by uid like publicProfiles — purge if present
    // (a delete of an absent doc is a no-op).
    await getAdminDb().collection("user_achievements").doc(uid).delete()
      .catch(() => { logPurgeStepFailure("user_achievements delete"); });

    // Delete user subcollections — paginate to completion so residual PII
    // doesn't survive when a subcollection exceeds the first page.
    // devices/lists/notifications leave push tokens + PII behind otherwise.
    // D-5: loginLogs/sessions/preferences/syncTombstones were missing —
    // without them a "deleted" account's sign-in history, session registry,
    // settings, and deletion markers survive. 2026-12-15 parity pass: the
    // list now matches the firestore.rules users/{uid} block exactly —
    // readMarks (FS-7 client sync), achievements + achievementEvents
    // (server-owned tree written by POST /api/achievements/events) and
    // achievementMetrics (rules-only legacy surface, no current writer)
    // were all missing and would have orphaned on delete.
    //
    // lists/items is handled first: deleting a list doc does NOT delete
    // its items subcollection, so each list's items are purged (same
    // 500-page/batch discipline — re-query after each committed batch
    // until empty) before the list docs themselves.
    const listsRef = getAdminDb().collection("users").doc(uid).collection("lists");
    for (;;) {
      const listsSnap = await listsRef.limit(500).get();
      if (listsSnap.empty) break;
      for (const listDoc of listsSnap.docs) {
        for (;;) {
          const itemsSnap = await listsRef.doc(listDoc.id).collection("items").limit(500).get();
          if (itemsSnap.empty) break;
          const batch = getAdminDb().batch();
          itemsSnap.docs.forEach((doc: any) => batch.delete(doc.ref));
          await batch.commit();
        }
      }
      const batch = getAdminDb().batch();
      listsSnap.docs.forEach((doc: any) => batch.delete(doc.ref));
      await batch.commit();
    }

    const subcols = [
      "favorites",
      "readingHistory",
      "readerAnnotations",
      "readMarks",
      "devices",
      "notifications",
      "loginLogs",
      "sessions",
      "preferences",
      "achievements",
      "achievementEvents",
      "achievementMetrics",
      "syncTombstones",
    ];
    for (const subcol of subcols) {
      for (;;) {
        const snap = await getAdminDb().collection("users").doc(uid).collection(subcol).limit(500).get();
        if (snap.empty) break;
        const batch = getAdminDb().batch();
        snap.docs.forEach((doc: any) => batch.delete(doc.ref));
        await batch.commit();
      }
    }

    // FB-13 purge completeness (audit §7 matrix): every remaining surface
    // outside users/{uid}. Firestore sweeps here deliberately share the
    // subcollection loop's abort-on-failure behaviour (generic 500, no
    // audit event) — a half-purged account must never report success.
    const db = getAdminDb();
    // relationships: own subtree + reverse edges on both sides.
    await purgeRelationships(db, uid);
    // Own comments/reviews: unanchored deleted, anchored anonymised.
    await purgeAuthoredContent(db, uid);
    // Reader reactions authored by this user.
    await purgeCollectionGroupWhere(db, "reactions", "authorUid", uid);
    // Presence members (doc id AND uid field are the user).
    await purgeCollectionGroupWhere(db, "members", "uid", uid);
    // Moderation reports filed by, or naming, this user.
    await purgeCollectionWhere(db, "moderationReports", "reporterUid", uid);
    await purgeCollectionWhere(db, "moderationReports", "reportedUid", uid);
    // cloudinaryAssets tracking docs + the objects they point at.
    await purgeCloudinaryAssets(db, uid);
    // email_registry/{email} (captured above, before Auth deletion).
    if (capturedEmail) {
      await db.collection("email_registry").doc(capturedEmail).delete()
        .catch(() => { logPurgeStepFailure("email_registry delete"); });
    }
    // RTDB chat history (best-effort inside — may be unconfigured).
    await purgeRtdbChatMessages(uid);
    // FE-16: persisted dashboard-role index row.
    await removeDashboardRoleIndex(uid);

    // 2FA/OTP rows are keyed by uid outside users/ — remove them too.
    await getAdminDb().collection("admin2fa").doc(uid).delete()
      .catch(() => { logPurgeStepFailure("admin2fa delete"); });
    await getAdminDb().collection("adminOtpAttempts").doc(uid).delete()
      .catch(() => { logPurgeStepFailure("adminOtpAttempts delete"); });
    // Stale MFA grants for this uid must not stay replayable after delete.
    try {
      const grants = await getAdminDb()
        .collection("adminMfaSessions")
        .where("uid", "==", uid)
        .limit(50)
        .get();
      if (!grants.empty) {
        const batch = getAdminDb().batch();
        grants.docs.forEach((doc: any) => batch.delete(doc.ref));
        await batch.commit();
      }
    } catch {
      /* best-effort sweep — logged (FB-13 Slice B), purge continues */
      logPurgeStepFailure("adminMfaSessions purge");
    }

    // D-5: release the username claim iff owned by this uid.
    if (claimedUsername) {
      const { releaseUsernameIfOwned } = await import("@/lib/username");
      await releaseUsernameIfOwned(uid, claimedUsername);
    }

    // Delete user doc (FB-13 Slice B: failure is logged count-only —
    // step name only, no uid/error detail — instead of silent; the
    // best-effort semantics are unchanged, the purge still succeeds).
    await getAdminDb().collection("users").doc(uid).delete()
      .catch(() => { logPurgeStepFailure("users root-doc delete"); });

    await logSecurityEvent(selfDelete ? "user_self_delete" : "admin_user_delete", { by: actorUid, target: uid });

    return NextResponse.json({ success: true });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

// ─── FB-13 purge helpers ────────────────────────────────────────────────────
// Every sweep re-queries after each committed batch until empty, so a
// collection larger than one page purges to completion (same discipline as
// the users/{uid} subcollection loop above). `db` is typed loosely because
// the Admin SDK surface used here is enumerated per helper.

/**
 * FB-13 residual logging (audit-25 Slice B): best-effort purge steps must
 * not fail silently, but must never leak identifiers (uid/email/error
 * detail) into logs — step name + optional item count only. Semantics
 * unchanged: the step still swallows and the purge continues.
 */
function logPurgeStepFailure(step: string, count?: number): void {
  console.warn(
    `[account-purge] ${step} failed${count !== undefined ? ` (${count} item(s))` : ""}; continuing best-effort purge`,
  );
}

async function purgeCollectionGroupWhere(db: any, group: string, field: string, uid: string): Promise<void> {
  for (;;) {
    const snap = await db.collectionGroup(group).where(field, "==", uid).limit(500).get();
    if (!snap.docs || snap.docs.length === 0) break;
    const batch = db.batch();
    snap.docs.forEach((doc: any) => batch.delete(doc.ref));
    await batch.commit();
  }
}

async function purgeCollectionWhere(db: any, collection: string, field: string, uid: string): Promise<void> {
  for (;;) {
    const snap = await db.collection(collection).where(field, "==", uid).limit(500).get();
    if (!snap.docs || snap.docs.length === 0) break;
    const batch = db.batch();
    snap.docs.forEach((doc: any) => batch.delete(doc.ref));
    await batch.commit();
  }
}

/**
 * relationships both directions: the user's own following/followers lists
 * name the OTHER users whose subtrees hold the reverse edge
 * (relationships/{other}/followers/{uid} resp. .../following/{uid}).
 * Enumerate own lists first, delete reverse edges, then own docs; finish
 * with collectionGroup sweeps for reverse edges whose own-side row is
 * already gone (an earlier purge died mid-way).
 */
async function purgeRelationships(db: any, uid: string): Promise<void> {
  const rel = (other: string) => db.collection("relationships").doc(other);
  const sides = [
    { side: "following", reverseSide: "followers" },
    { side: "followers", reverseSide: "following" },
  ] as const;
  for (const { side, reverseSide } of sides) {
    for (;;) {
      const snap = await rel(uid).collection(side).limit(500).get();
      if (!snap.docs || snap.docs.length === 0) break;
      const batch = db.batch();
      for (const doc of snap.docs) {
        batch.delete(rel(doc.id).collection(reverseSide).doc(uid));
        batch.delete(doc.ref);
      }
      await batch.commit();
    }
  }
  for (const { side } of sides) {
    await purgeCollectionGroupWhere(db, side, "uid", uid);
  }
}

/**
 * Own comments/reviews: unanchored docs are deleted outright; anchored
 * roots (replyCount > 0) are retained as thread anchors with content
 * blanked and the author snapshot anonymised (authorUid cleared, generic
 * name, no avatar/username, Beginner badge) so the deleted identity does
 * not persist in other users' threads. Deleted replies do NOT decrement
 * root replyCounts — over-retention fails safe (the root stays
 * soft-delete-only) whereas a decrement could orphan live replies.
 */
async function purgeAuthoredContent(db: any, uid: string): Promise<void> {
  const now = Date.now();
  for (const group of ["comments", "reviews"] as const) {
    for (;;) {
      const snap = await db.collectionGroup(group).where("authorUid", "==", uid).limit(500).get();
      if (!snap.docs || snap.docs.length === 0) break;
      const batch = db.batch();
      for (const doc of snap.docs) {
        const data = doc.data() ?? {};
        const replyCount = typeof data.replyCount === "number" ? data.replyCount : 0;
        const isRoot =
          !(typeof data.parentId === "string" && data.parentId) &&
          !(typeof data.reviewId === "string" && data.reviewId);
        if (isRoot && replyCount > 0) {
          const anonymised: Record<string, unknown> = {
            authorUid: "",
            authorName: "مجهول",
            authorUsername: "",
            authorAvatarUrl: null,
            authorBadge: "Beginner",
            isDeleted: true,
            mentions: [],
          };
          if (group === "comments") {
            anonymised.text = "";
            anonymised.editedAt = now;
          } else {
            anonymised.title = "";
            anonymised.body = "";
            anonymised.updatedAt = now;
          }
          batch.update(doc.ref, anonymised);
        } else {
          batch.delete(doc.ref);
        }
      }
      await batch.commit();
    }
  }
}

/**
 * cloudinaryAssets docs (where uid == the deleted user) plus the objects
 * themselves. Only publicIds under the user's own `app/{uid}/` folder are
 * destroyed — a tracking doc must never widen the blast radius — and the
 * doc is deleted regardless of the destroy outcome so the sweep always
 * makes progress.
 */
async function purgeCloudinaryAssets(db: any, uid: string): Promise<void> {
  const prefix = `app/${uid}/`;
  let destroyFailures = 0;
  for (;;) {
    const snap = await db.collection("cloudinaryAssets").where("uid", "==", uid).limit(500).get();
    if (!snap.docs || snap.docs.length === 0) break;
    const batch = db.batch();
    for (const doc of snap.docs) {
      const publicId = doc.data()?.publicId;
      if (
        typeof publicId === "string" &&
        publicId.length >= prefix.length &&
        publicId.length <= 512 &&
        publicId.startsWith(prefix)
      ) {
        try {
          await cloudinary.uploader.destroy(publicId);
        } catch {
          /* object destruction is best-effort; the tracking doc still goes.
             Counted and logged once below (FB-13 Slice B) — the object may
             orphan, and that must at least be visible in server logs. */
          destroyFailures += 1;
        }
      }
      batch.delete(doc.ref);
    }
    await batch.commit();
  }
  if (destroyFailures > 0) logPurgeStepFailure("cloudinary destroy", destroyFailures);
}

const MAX_RTDB_ROOMS = 500;
const MAX_RTDB_MESSAGES_PER_ROOM = 500;

/** RTDB child keys cannot contain `. $ # [ ] /` — anything else is refused. */
function isRtdbKeySegment(value: string): boolean {
  return value.length >= 1 && value.length <= 256 && !/[.$#\[\]/]/.test(value);
}

/**
 * RTDB chat sweep (FB-13): RTDB has no secondary index, so enumerate the
 * room set (bounded), then query each room's messages by authorUid and
 * remove the hits (bounded per room). Best-effort as a whole — an
 * unconfigured RTDB must not fail an otherwise complete purge.
 */
async function purgeRtdbChatMessages(uid: string): Promise<void> {
  // Caps (MAX_RTDB_ROOMS / MAX_RTDB_MESSAGES_PER_ROOM) are the accepted
  // bounded-sweep residuals from the audit-25 verification — unchanged
  // here; failures are now logged count-only instead of silent.
  let removeFailures = 0;
  try {
    const rtdb = getAdminDatabase();
    const roomsSnap = await rtdb.ref("chatRooms").limitToFirst(MAX_RTDB_ROOMS + 1).get();
    const rooms = (roomsSnap.val() ?? {}) as Record<string, unknown>;
    for (const roomId of Object.keys(rooms).slice(0, MAX_RTDB_ROOMS)) {
      if (!isRtdbKeySegment(roomId)) continue;
      const messagesRef = rtdb.ref("chatRooms").child(roomId).child("messages");
      const snap = await messagesRef
        .orderByChild("authorUid")
        .equalTo(uid)
        .limitToFirst(MAX_RTDB_MESSAGES_PER_ROOM)
        .get();
      const messages = (snap.val() ?? {}) as Record<string, unknown>;
      for (const messageId of Object.keys(messages)) {
        if (!isRtdbKeySegment(messageId)) continue;
        try {
          await messagesRef.child(messageId).remove();
        } catch {
          /* per-message isolation: one bad node must not stop the sweep */
          removeFailures += 1;
        }
      }
    }
  } catch {
    /* best-effort — RTDB may be unconfigured in this environment */
    logPurgeStepFailure("rtdb chat sweep");
    return;
  }
  if (removeFailures > 0) logPurgeStepFailure("rtdb chat message remove", removeFailures);
}
