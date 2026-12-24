/**
 * Shared account purge — extracted verbatim from DELETE /api/users
 * (audit-25 bundle Item 2) so the self-delete/admin-delete handler and
 * POST /api/users/anon-cleanup run the IDENTICAL sequence. Callers keep
 * their own authorisation, identifier captures (username/email, which
 * must happen before the Auth row is deleted) and audit events; this
 * helper owns everything from the profile delete to the root-doc
 * delete, in the original order.
 */
import { v2 as cloudinary } from "cloudinary";
import { getAdminDatabase, getAdminDb } from "@/lib/firebase-admin";
import { removeDashboardRoleIndex } from "@/lib/auth";

// FB-13 purge: destroy this user's Cloudinary objects (docs below in
// purgeCloudinaryAssets). Config mirrors api/cloudinary/app-upload
// (env-sourced, never literals) — moved here from users/route.ts with
// the purge that consumes it.
cloudinary.config({
  cloud_name: process.env.CLOUDINARY_CLOUD_NAME,
  api_key: process.env.CLOUDINARY_API_KEY,
  api_secret: process.env.CLOUDINARY_API_SECRET,
});

export interface PurgeSubtreeOptions {
  /** email_registry doc id, captured by the caller BEFORE Auth deletion. */
  capturedEmail: string | null;
  /** usernames/{name} claim, captured by the caller before profile deletion. */
  claimedUsername: string | null;
}

/**
 * The post-Auth-deletion purge sequence, verbatim from DELETE
 * /api/users: profile + legacy achievements docs, lists/items, every
 * users/{uid} subcollection (paged), the FB-13 cross-surface sweeps,
 * RTDB chat, role index, 2FA/OTP rows, MFA grants, username release,
 * and finally the users/{uid} root doc. Firestore sweeps abort loudly
 * on failure (the caller maps to a generic 500, no success audit);
 * best-effort steps log count-only via logPurgeStepFailure.
 */
export async function purgeUserSubtree(
  uid: string,
  { capturedEmail, claimedUsername }: PurgeSubtreeOptions,
): Promise<void> {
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
export function logPurgeStepFailure(step: string, count?: number): void {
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
