import { NextRequest, NextResponse } from "next/server";
import { getAdminAuth, getAdminDb } from "@/lib/firebase-admin";
import { rejectAnonymousUser, verifyAppIdToken } from "@/lib/app-auth";
import { consumeRateLimit, genericErrorResponse, logSecurityEvent } from "@/lib/security";
import { logPurgeStepFailure, purgeUserSubtree } from "@/lib/user-purge";

export const dynamic = 'force-dynamic';

/**
 * POST /api/users/anon-cleanup — server-side purge of an abandoned
 * anonymous account (ACC-10 residual, audit-25 bundle Item 2).
 *
 * Flow: an anonymous guest links a credential that collides with an
 * EXISTING account; the app falls back to signing into that account
 * (the anon uid is abandoned). The old client-side flow wiped the anon
 * subtree BEFORE the retry sign-in — a non-collision retry failure at
 * that point destroyed guest data for a sign-in that never landed. The
 * retry now runs FIRST; only on success does the app call this route
 * with the NEW session's ID token and the former anon uid, and the
 * purge runs here with the Admin SDK (identity is already established,
 * so the ordering window is gone).
 *
 * Authorisation (all refuse before any purge step):
 *  - caller presents a valid app ID token (verifyAppIdToken → 401);
 *  - caller is a NAMED user (rejectAnonymousUser → 403);
 *  - target != caller (no self-purge through this route → 403);
 *  - target really is an anonymous account (Auth providerData empty,
 *    the D-7 guest definition) — a named caller must never be able to
 *    aim this endpoint at someone else's named account (403). A target
 *    Auth row that cannot be read also refuses: anonymity unprovable.
 *
 * The purge itself is the shared DELETE /api/users sequence
 * (lib/user-purge.ts, verbatim extraction) — Auth row first (after the
 * username/email captures), then profile/subtree/cross-surface sweeps.
 */
export async function POST(request: NextRequest) {
  try {
    const user = await verifyAppIdToken(request);
    rejectAnonymousUser(user);

    const payload = (await request.json().catch(() => null)) as Record<string, unknown> | null;
    const anonUid = payload?.anonUid;
    if (
      !payload || typeof payload !== "object" || Array.isArray(payload) ||
      typeof anonUid !== "string" || anonUid.length < 1 || anonUid.length > 128
    ) {
      return NextResponse.json({ error: "طلب غير صالح" }, { status: 400 });
    }
    if (anonUid === user.uid) {
      return NextResponse.json({ error: "طلب مرفوض" }, { status: 403 });
    }
    const rl = await consumeRateLimit("anon-cleanup", user.uid, 5, 60 * 1000);
    if (!rl.allowed) {
      return NextResponse.json({ error: "تم إرسال عدد كبير من المحاولات. حاول مرة أخرى لاحقاً." }, { status: 429 });
    }

    // Capture identifiers BEFORE deleting Auth (mirrors DELETE /api/users):
    // the username claim to release, and the email whose email_registry
    // doc id is unrecoverable afterwards.
    let claimedUsername: string | null = null;
    try {
      const profileSnap = await getAdminDb().collection("publicProfiles").doc(anonUid).get();
      const raw = profileSnap.data()?.username;
      if (typeof raw === "string" && raw) claimedUsername = raw;
    } catch {
      /* best-effort capture — logged, never blocks the cleanup */
      logPurgeStepFailure("publicProfiles username capture");
    }

    let capturedEmail: string | null = null;
    let targetIsAnonymous = false;
    try {
      const authUser = await getAdminAuth().getUser(anonUid);
      const rawEmail = (authUser as { email?: unknown }).email;
      if (typeof rawEmail === "string" && rawEmail.trim()) {
        capturedEmail = rawEmail.trim().toLowerCase();
      }
      // Anonymous accounts carry NO providerData (D-7 guest definition).
      targetIsAnonymous = ((authUser as { providerData?: unknown[] }).providerData?.length ?? 0) === 0;
    } catch {
      /* unreadable target Auth row — anonymity unprovable, refuse below */
      logPurgeStepFailure("auth user capture");
    }
    if (!targetIsAnonymous) {
      return NextResponse.json({ error: "طلب مرفوض" }, { status: 403 });
    }

    // Delete the anonymous Auth row, then the shared purge sequence.
    await getAdminAuth().deleteUser(anonUid);
    await purgeUserSubtree(anonUid, { capturedEmail, claimedUsername });

    await logSecurityEvent("anon_cleanup", { by: user.uid, target: anonUid });

    return NextResponse.json({ success: true });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
