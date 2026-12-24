import { NextRequest, NextResponse } from "next/server";
import { getAdminAuth, getAdminDb } from "@/lib/firebase-admin";
import { DASHBOARD_ROLES, indexDashboardRole, requireRole, wouldStrandLastSuperAdmin, type DashboardRole } from "@/lib/auth";
import { logPurgeStepFailure, purgeUserSubtree } from "@/lib/user-purge";
import { genericErrorResponse, logSecurityEvent, consumeRateLimit} from "@/lib/security";
import { rejectAnonymousUser, verifyAppIdToken } from "@/lib/app-auth";
import {
  isValidUsername,
  normalizeUsername,
  releaseUsernameIfOwned,
  tryClaimUsername,
} from "@/lib/username";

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

    // FB-13 purge sequence — extracted verbatim to lib/user-purge.ts
    // (audit-25 bundle Item 2) so anon-cleanup shares it; order and
    // semantics unchanged (Auth already deleted above).
    await purgeUserSubtree(uid, { capturedEmail, claimedUsername });

    await logSecurityEvent(selfDelete ? "user_self_delete" : "admin_user_delete", { by: actorUid, target: uid });

    return NextResponse.json({ success: true });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
