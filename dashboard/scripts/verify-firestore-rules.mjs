/**
 * Emulator verification for the public-library Firestore rules surface.
 *
 * Codifies Appendix A of tmp/review/MangaWorldApp_PublicLibrary_Votes_Data_Audit.md:
 * seeds an owner profile (public + private variants), favorites with and
 * without readingStatus, and a legacy profile-less owner — then asserts the
 * app's EXACT visitor query (`whereIn(readingStatus) + orderBy(addedAt desc)
 * + limit(200)`) behaves as intended.
 *
 * Run:  firebase emulators:exec --only firestore "node scripts/verify-firestore-rules.mjs"
 * Requires @firebase/rules-unit-testing (devDependency).
 * Exits non-zero on the first failed assertion (CI gate).
 */
import { initializeTestEnvironment, assertSucceeds, assertFails } from "@firebase/rules-unit-testing";import { readFileSync } from "node:fs";
import { doc, setDoc, getDoc, deleteDoc, collection, query, where, orderBy, limit, getDocs, writeBatch, FieldPath } from "firebase/firestore";

const PROJECT_ID = process.env.FIRESTORE_EMULATOR_PROJECT_ID ?? "mangaworld-live-260519";
const STATUSES = ["reading", "completed", "plan_to_read", "on_hold", "dropped"];

const RULES_PATH = new URL("../../firestore.rules", import.meta.url);

function visitorQuery(db, ownerUid) {
  return query(
    collection(doc(db, "users", ownerUid), "favorites"),
    where("readingStatus", "in", STATUSES),
    orderBy("addedAt", "desc"),
    limit(200)
  );
}

async function main() {
  const results = [];
  const check = (name, ok) => {
    results.push({ name, ok });
    console.log(`${ok ? "PASS" : "FAIL"}  ${name}`);
    if (!ok) {
      console.error(JSON.stringify({ failed: name }));
      process.exitCode = 1;
    }
  };

  const testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: { rules: readFileSync(RULES_PATH, "utf8") },
  });

  try {
    // ---- seed as the owner (rules allow owner writes) ----
    // NOTE: capture each context's firestore handle ONCE — every
    // context.firestore() call re-runs useEmulator(), which throws
    // "already been started" once the instance has served requests.
    const owner = testEnv.authenticatedContext("owner-uid");
    const ownerDb = owner.firestore();
    await setDoc(doc(ownerDb, "publicProfiles", "owner-uid"), {
      username: "owner", displayName: "Owner", isPublic: true,
      showListsPublic: true, showActivityPublic: true, showLibraryPublic: true,
    });
    await setDoc(doc(ownerDb, "users", "owner-uid", "favorites", "m1"), {
      mangaId: "m1", slug: "s", title: "T", coverUrl: "", sourceId: "azora",
      addedAt: 2, readChapters: 0, totalChapters: 0, readingStatus: "reading", isFavorite: true,
    });
    await setDoc(doc(ownerDb, "users", "owner-uid", "favorites", "m2"), {
      mangaId: "m2", slug: "s", title: "T", coverUrl: "", sourceId: "azora",
      addedAt: 1, readChapters: 0, totalChapters: 0, readingStatus: null, isFavorite: true,
    });

    // 1. Visitor runs the app's exact query against a public library.
    const visitor = testEnv.authenticatedContext("visitor-uid");
    const visitorDb = visitor.firestore();
    const snap = await assertSucceeds(getDocs(visitorQuery(visitorDb, "owner-uid")));
    check("visitor exact query succeeds", true);
    check("visitor sees only the reading-status doc", snap.docs.length === 1 && snap.docs[0].id === "m1");

    // 2. Owner runs the same query on their own library.
    const ownSnap = await assertSucceeds(getDocs(visitorQuery(ownerDb, "owner-uid")));
    check("owner exact query succeeds with same row", ownSnap.docs.length === 1 && ownSnap.docs[0].id === "m1");

    // 3. Unfiltered list fails closed (cannot prove the status constraint).
    await assertFails(getDocs(query(collection(doc(visitorDb, "users", "owner-uid"), "favorites"), limit(5))));
    check("unfiltered favorites read is denied", true);

    // 4. showLibraryPublic=false denies the visitor.
    await setDoc(doc(ownerDb, "publicProfiles", "owner-uid"), { showLibraryPublic: false }, { merge: true });
    await assertFails(getDocs(visitorQuery(visitorDb, "owner-uid")));
    check("private library denies the visitor", true);
    await setDoc(doc(ownerDb, "publicProfiles", "owner-uid"), { showLibraryPublic: true }, { merge: true });

    // 5. Legacy owner with NO publicProfiles doc: fail-open default.
    const legacy = testEnv.authenticatedContext("legacy-uid");
    const legacyDb = legacy.firestore();
    await setDoc(doc(legacyDb, "users", "legacy-uid", "favorites", "m9"), {
      mangaId: "m9", slug: "s", title: "T", coverUrl: "", sourceId: "azora",
      addedAt: 1, readChapters: 0, totalChapters: 0, readingStatus: "completed", isFavorite: true,
    });
    const legacySnap = await assertSucceeds(getDocs(visitorQuery(visitorDb, "legacy-uid")));
    check("legacy profile-less owner fails open", legacySnap.docs.length === 1 && legacySnap.docs[0].id === "m9");

    // 6. Anonymous sessions cannot write profiles (PL-3 server backstop).
    const anon = testEnv.authenticatedContext("anon-uid", { firebase: { sign_in_provider: "anonymous" } });
    const anonDb = anon.firestore();
    await assertFails(
      setDoc(doc(anonDb, "publicProfiles", "anon-uid"), { username: "ghost", showLibraryPublic: true })
    );
    check("anonymous profile write is denied", true);

    // 6b. Anonymous sessions cannot follow or be followed (RA-2 rules).
    await assertFails(
      setDoc(doc(anonDb, "relationships", "anon-uid", "following", "owner-uid"), {
        uid: "owner-uid", username: "owner", followedAt: 1,
      })
    );
    check("anonymous following write is denied", true);
    // Named-user follow writes still pass (control).
    await assertSucceeds(
      setDoc(doc(visitorDb, "relationships", "visitor-uid", "following", "owner-uid"), {
        uid: "owner-uid", username: "owner", followedAt: 1,
      })
    );
    check("named following write succeeds (control)", true);

    // 7. Fully unauthenticated clients are denied everywhere public (RA-1):
    // the app always holds a session (anonymous at minimum) on these screens.
    // (Each case uses a query that an authenticated visitor is allowed, so a
    // denial isolates the signedIn() gate rather than the privacy flags.)
    await setDoc(doc(ownerDb, "users", "owner-uid", "lists", "l1"), {
      id: "l1", name: "Summer", description: "", coverUrl: "", rating: 0,
      genres: [], isPublic: true, itemCount: 0, createdAt: 1, updatedAt: 2,
    });
    const publicListsQuery = (db) => query(
      collection(doc(db, "users", "owner-uid"), "lists"),
      where("isPublic", "==", true),
      orderBy("updatedAt", "desc")
    );
    const authedLists = await assertSucceeds(getDocs(publicListsQuery(visitorDb)));
    check("visitor lists query succeeds (control)", authedLists.docs.length === 1 && authedLists.docs[0].id === "l1");
    const signedOut = testEnv.unauthenticatedContext();
    const signedOutDb = signedOut.firestore();
    await assertFails(getDocs(visitorQuery(signedOutDb, "owner-uid")));
    check("signed-out library query is denied", true);
    await assertFails(getDocs(publicListsQuery(signedOutDb)));
    check("signed-out lists query is denied", true);
    await assertFails(getDoc(doc(signedOutDb, "publicProfiles", "owner-uid")));
    check("signed-out profile read is denied", true);

    // 8. Server-authoritative achievements: definitions are signed-in read /
    // no client writes; progress is owner-read ONLY (the dashboard Admin SDK
    // via POST /api/achievements/events is the sole writer). Legacy
    // client-written docs are frozen: owner read, writes denied — including
    // the preferences twin, which the preferences wildcard must not re-open.
    await testEnv.withSecurityRulesDisabled(async (adminCtx) => {
      const adminDb = adminCtx.firestore();
      await setDoc(doc(adminDb, "achievementDefinitions", "bookworm"), {
        title: "دودة الكتب", description: "اقرأ 100 صفحة", icon: "📚",
        metric: "TOTAL_PAGES", threshold: 100, order: 2, isActive: true,
      });
      await setDoc(doc(adminDb, "users", "owner-uid", "achievements", "_metrics"), {
        totalPagesRead: 120, totalChaptersRead: 3,
      });
      await setDoc(doc(adminDb, "users", "owner-uid", "achievements", "bookworm"), {
        achievementId: "bookworm", value: 120, awarded: true, awardedAt: 7,
      });
      await setDoc(doc(adminDb, "users", "owner-uid", "preferences", "achievements"), {
        totalPagesRead: 999, legacy: true,
      });
      await setDoc(doc(adminDb, "user_achievements", "owner-uid"), { totalPagesRead: 999 });
    });
    await assertSucceeds(getDoc(doc(visitorDb, "achievementDefinitions", "bookworm")));
    check("signed-in visitor reads a definition (control)", true);
    await assertFails(getDoc(doc(signedOutDb, "achievementDefinitions", "bookworm")));
    check("signed-out definition read is denied", true);
    await assertFails(
      setDoc(doc(visitorDb, "achievementDefinitions", "forged"), { title: "x" })
    );
    check("client definition write is denied", true);
    await assertSucceeds(getDoc(doc(ownerDb, "users", "owner-uid", "achievements", "bookworm")));
    check("owner reads own progress (control)", true);
    await assertFails(getDoc(doc(visitorDb, "users", "owner-uid", "achievements", "bookworm")));
    check("non-owner progress read is denied", true);
    await assertFails(
      setDoc(doc(ownerDb, "users", "owner-uid", "achievements", "bookworm"), { awarded: true })
    );
    check("owner progress write is denied (no forgery)", true);
    await assertFails(
      setDoc(doc(ownerDb, "users", "owner-uid", "achievements", "_metrics"), { totalPagesRead: 999999 })
    );
    check("owner metrics write is denied", true);
    await assertFails(
      setDoc(doc(ownerDb, "users", "owner-uid", "preferences", "achievements"), { totalPagesRead: 1 })
    );
    check("legacy preferences/achievements write is denied", true);
    await assertSucceeds(
      setDoc(doc(ownerDb, "users", "owner-uid", "preferences", "reader"), { mode: "WEBTOON" })
    );
    check("other preferences stay owner-writable (control)", true);
    await assertFails(
      setDoc(doc(ownerDb, "user_achievements", "owner-uid"), { totalPagesRead: 1 })
    );
    check("legacy user_achievements write is denied", true);
    await assertSucceeds(getDoc(doc(ownerDb, "user_achievements", "owner-uid")));
    check("legacy user_achievements owner read succeeds (control)", true);

    // 9. FS-7 readMarks: the app syncs these DIRECTLY via the client SDK
    // (FirebaseSyncManager push/pull/merge/preview + KEEP_LOCAL sweep list
    // the whole collection ordered by documentId; writes merge in batches;
    // tombstone/sweep deletes batch-delete). The rules must allow exactly
    // the named owner — and nobody else, including an anonymous session
    // presenting the owner's uid (the app's namedUid() gate, FS-13).
    const markRef = doc(ownerDb, "users", "owner-uid", "readMarks", "m1|10.123");
    await assertSucceeds(setDoc(markRef, { mangaId: "m1", chapterNumber: 10.123, readAt: 123 }));
    check("owner readMark write succeeds", true);
    await assertSucceeds(getDoc(markRef));
    check("owner readMark get succeeds", true);
    const markList = await assertSucceeds(getDocs(query(
      collection(doc(ownerDb, "users", "owner-uid"), "readMarks"),
      orderBy(FieldPath.documentId()), limit(1000)
    )));
    check("owner readMark list succeeds (fetchAllCollection shape)", markList.docs.length === 1);
    const markBatch = writeBatch(ownerDb);
    markBatch.set(doc(ownerDb, "users", "owner-uid", "readMarks", "m1|10.5"),
      { mangaId: "m1", chapterNumber: 10.5, readAt: 200 }, { merge: true });
    await assertSucceeds(markBatch.commit());
    check("owner readMark batched merge write succeeds", true);
    const markDeleteBatch = writeBatch(ownerDb);
    markDeleteBatch.delete(doc(ownerDb, "users", "owner-uid", "readMarks", "m1|10.123"));
    await assertSucceeds(markDeleteBatch.commit());
    check("owner readMark batched delete succeeds", true);
    await assertSucceeds(deleteDoc(doc(ownerDb, "users", "owner-uid", "readMarks", "m1|10.5")));
    check("owner readMark delete succeeds", true);
    // Keep one live mark so the deny-side get/write cases below target an
    // existing document (a missing-doc read would succeed under an allow).
    await assertSucceeds(setDoc(doc(ownerDb, "users", "owner-uid", "readMarks", "m1|9.999"),
      { mangaId: "m1", chapterNumber: 9.999, readAt: 42 }));

    const visitorMarkRef = doc(visitorDb, "users", "owner-uid", "readMarks", "m1|9.999");
    await assertFails(setDoc(visitorMarkRef, { mangaId: "m1", chapterNumber: 10.123, readAt: 999 }));
    check("other user's readMark write is denied", true);
    await assertFails(getDocs(query(
      collection(doc(visitorDb, "users", "owner-uid"), "readMarks"),
      orderBy(FieldPath.documentId()), limit(1000)
    )));
    check("other user's readMark list is denied", true);

    const anonOwner = testEnv.authenticatedContext("owner-uid", { firebase: { sign_in_provider: "anonymous" } });
    const anonOwnerDb = anonOwner.firestore();
    await assertFails(
      setDoc(doc(anonOwnerDb, "users", "owner-uid", "readMarks", "m1|9.999"), { mangaId: "m1", chapterNumber: 9.999, readAt: 999 })
    );
    check("anonymous-provider owner-uid readMark write is denied", true);
    await assertFails(getDoc(doc(anonOwnerDb, "users", "owner-uid", "readMarks", "m1|9.999")));
    check("anonymous-provider owner-uid readMark read is denied", true);

    await assertFails(getDoc(doc(signedOutDb, "users", "owner-uid", "readMarks", "m1|9.999")));
    check("signed-out readMark read is denied", true);
    await assertFails(
      setDoc(doc(signedOutDb, "users", "owner-uid", "readMarks", "m1|9.999"), { mangaId: "m1", chapterNumber: 9.999, readAt: 999 })
    );
    check("signed-out readMark write is denied", true);
    await assertFails(
      setDoc(doc(ownerDb, "users", "owner-uid", "readMarks", "m1|9.999", "forged", "x"), { forged: true })
    );
    check("forged subcollection under a readMark is denied (direct children only)", true);

    await testEnv.clearFirestore();
  } finally {
    await testEnv.cleanup();
  }

  const failed = results.filter((r) => !r.ok);
  console.log(JSON.stringify({ passed: results.length - failed.length, failed: failed.length }));
  if (failed.length > 0) process.exitCode = 1;
}

main().catch((e) => {
  console.error(`verify-firestore-rules crashed: ${e instanceof Error ? e.message : e}`);
  process.exit(1);
});
