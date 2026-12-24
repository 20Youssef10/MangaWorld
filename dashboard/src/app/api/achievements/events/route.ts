import { NextRequest, NextResponse } from "next/server";
import { rejectAnonymousUser, verifyAppIdToken } from "@/lib/app-auth";
import { allowAppMutation, allowAppMutationWeighted } from "@/lib/app-rate-limit";
import { getAdminDb } from "@/lib/firebase-admin";
import { genericErrorResponse, logSecurityEvent } from "@/lib/security";
import {
  applyEventToMetrics,
  badgeForMetrics,
  clampClaimToEvidence,
  loadEffectiveDefinitions,
  loadEvidenceTotals,
  loadSeedMetrics,
  metricValue,
  parseMetrics,
  type AchievementMetricsState,
} from "@/lib/achievement-definitions";

export const dynamic = "force-dynamic";

/**
 * POST /api/achievements/events — the ONLY client path into achievement
 * progress. The app fires bounded events fire-and-forget (PAGE_READ batched
 * by the client reporter, CHAPTER_READ at chapter end); this route, running
 * the Admin SDK, is the single writer of `users/{uid}/achievements/**` and
 * the badge on `publicProfiles/{uid}`.
 *
 * Contract:
 *  - named users only (`rejectAnonymousUser`, vote/replies parity) — guests
 *    accrue no server progress (their anon uid churns per install)
 *  - bounded body: { event: "PAGE_READ"|"CHAPTER_READ", count?: 1..100
 *    (PAGE_READ only, default 1), eventId: 8..64 chars (MANDATORY — SEC-03
 *    Phase 1) } — anything else 400
 *  - count-weighted budgets (SEC-03 Phase 1): PAGE_READ is charged by its
 *    claimed `count`, CHAPTER_READ by 1, against per-minute AND per-day
 *    ceilings; a cap hit is audited. Charged on the CLAIMED amount —
 *    a later evidence clamp never refunds budget.
 *  - evidence clamp (SEC-05 Phase 2, audit-25 Slice B): the claimed delta
 *    is cross-checked against server-observed evidence (synced reading
 *    positions — the same derivation seeding uses) recomputed on EVERY
 *    event: cumulative credit may not exceed evidence + slack
 *    (see clampClaimToEvidence in lib/achievement-definitions for the
 *    derivation and slack rationale). A clamped claim is credited
 *    partially (possibly 0 — the dedupe doc is still written, no streak
 *    or counter moves) and audited as `achievement_evidence_clamp`.
 *    Streak/day metrics have no independent evidence derivation; they
 *    only move when a positive amount is credited, so they inherit the
 *    clamp of the underlying page/chapter counters.
 *  - idempotent retries: a replayed eventId is acknowledged without a second
 *    increment (dedupe doc written in the same transaction)
 *  - idempotent awards: crossing a threshold writes awarded/awardedAt once;
 *    later events keep the original awardedAt
 *  - first event for a user with no metrics doc seeds counters from the
 *    server-verified reading positions (see lib/achievement-definitions.ts)
 */

const EVENT_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;
const MAX_PAGE_BATCH = 100;
// SEC-03 Phase-1 ceilings (weighted units, not requests). The honest client
// flushes ~10 pages per PAGE_READ and one CHAPTER_READ per chapter, so these
// sit far above real reading speed while capping scripted farming:
const MINUTE_WEIGHTED_LIMIT = 600;
const DAY_PAGES_LIMIT = 10_000;
const DAY_CHAPTERS_LIMIT = 300;
const DAY_MS = 24 * 60 * 60 * 1000;

export async function POST(request: NextRequest) {
  try {
    const user = await verifyAppIdToken(request);
    rejectAnonymousUser(user);
    if (!(await allowAppMutation(`achievement-event:${user.uid}`, 120, 60 * 1000))) {
      return NextResponse.json({ error: "تم إرسال عدد كبير من المحاولات. حاول مرة أخرى لاحقاً." }, { status: 429 });
    }

    const payload = (await request.json().catch(() => null)) as Record<string, unknown> | null;
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return NextResponse.json({ error: "طلب حدث غير صالح" }, { status: 400 });
    }
    const event = payload.event;
    if (event !== "PAGE_READ" && event !== "CHAPTER_READ") {
      return NextResponse.json({ error: "طلب حدث غير صالح" }, { status: 400 });
    }
    let count = 1;
    if (payload.count !== undefined) {
      if (
        typeof payload.count !== "number" ||
        !Number.isInteger(payload.count) ||
        payload.count < 1 ||
        payload.count > MAX_PAGE_BATCH ||
        (event === "CHAPTER_READ" && payload.count !== 1)
      ) {
        return NextResponse.json({ error: "طلب حدث غير صالح" }, { status: 400 });
      }
      count = payload.count;
    }
    // SEC-03 Phase 1: eventId is MANDATORY — without it a replayed request
    // double-counts (the dedupe doc can only engage when an id is supplied).
    // The honest reporter always sends one per attempt.
    if (typeof payload.eventId !== "string" || !EVENT_ID_RE.test(payload.eventId)) {
      return NextResponse.json({ error: "طلب حدث غير صالح" }, { status: 400 });
    }
    const eventId = payload.eventId;

    // SEC-03 Phase 1: count-weighted budgets (per-minute + per-day). Charged
    // on the validated body, before any metrics write; cap hits are audited.
    const weight = event === "PAGE_READ" ? count : 1;
    const minuteOk = await allowAppMutationWeighted(
      `achievement-event-min:${user.uid}`,
      weight,
      MINUTE_WEIGHTED_LIMIT,
      60 * 1000
    );
    const dayOk = minuteOk
      ? event === "PAGE_READ"
        ? await allowAppMutationWeighted(`achievement-pages-day:${user.uid}`, count, DAY_PAGES_LIMIT, DAY_MS)
        : await allowAppMutationWeighted(`achievement-chapters-day:${user.uid}`, 1, DAY_CHAPTERS_LIMIT, DAY_MS)
      : false;
    if (!minuteOk || !dayOk) {
      await logSecurityEvent("achievement_cap_hit", {
        uid: user.uid,
        event,
        count,
        minuteOk,
        dayOk,
      });
      return NextResponse.json({ error: "تم إرسال عدد كبير من المحاولات. حاول مرة أخرى لاحقاً." }, { status: 429 });
    }

    const db = getAdminDb();
    const now = Date.now();
    const { definitions } = await loadEffectiveDefinitions(db);

    const userRef = db.collection("users").doc(user.uid);
    const metricsRef = userRef.collection("achievements").doc("_metrics");
    const eventRef = userRef.collection("achievementEvents").doc(eventId);

    // Seed base is computed outside the transaction (reads only); the
    // transaction re-reads the metrics doc, so a racing first event that
    // already provisioned the doc wins over this stale seed.
    const existingMetrics = await metricsRef.get();
    const seedBase: AchievementMetricsState | null = existingMetrics.exists
      ? null
      : await loadSeedMetrics(db, user.uid, now);

    // SEC-05 Phase 2: server-observed evidence, recomputed on every event
    // (reads only, outside the transaction — same staleness posture as
    // the seed). Concurrent events sharing one evidence snapshot cannot
    // collectively exceed the ceiling: the transaction re-reads the
    // lifetime total, so headroom shrinks as each grant lands. A read
    // failure inside loadSeedMetrics degrades to zero evidence, leaving
    // only the cumulative slack floor — fail-bounded, never fail-open
    // to the full claim. Note the evidence itself is the owner-synced
    // reading positions (the seeding precedent): a determined farmer
    // must fabricate position evidence too, which the per-day claimed
    // budgets still bound — the clamp raises the cost, it is not proof.
    const evidence = await loadEvidenceTotals(db, user.uid, now);

    const result = await db.runTransaction(async (transaction) => {
      const seen = await transaction.get(eventRef);
      if (seen.exists) {
        return { duplicate: true, newlyAwarded: [] as string[], awarded: [] as string[], metrics: null as AchievementMetricsState | null, granted: 0, allowedTotal: 0 };
      }
      const metricsSnap = await transaction.get(metricsRef);
      const base = metricsSnap.exists ? parseMetrics(metricsSnap.data()) : (seedBase ?? parseMetrics(undefined));
      // SEC-05 Phase 2: credit at most the evidence headroom. A fully
      // clamped claim still writes its dedupe doc (below) so a retry is
      // idempotent, but moves no counter and no streak day.
      const clamp = clampClaimToEvidence(base, event, count, evidence);
      const granted = clamp.granted;
      const metrics: AchievementMetricsState = granted > 0
        ? applyEventToMetrics(base, event, granted, now)
        : { ...base, updatedAt: now };
      metrics.evidencePagesBaseline = evidence.pages;
      metrics.evidenceChaptersBaseline = evidence.chapters;

      const awarded: string[] = [];
      const newlyAwarded: string[] = [];
      const progressWrites: Array<{ id: string; doc: Record<string, unknown> }> = [];

      // Firestore transactions reject reads after writes — the badge profile
      // is read up front with the progress docs, writes are queued after.
      const profileRef = db.collection("publicProfiles").doc(user.uid);
      const profileSnap = await transaction.get(profileRef);

      for (const definition of definitions) {
        const progressRef = userRef.collection("achievements").doc(definition.id);
        const progressSnap = await transaction.get(progressRef);
        const prior = progressSnap.data();
        const wasAwarded = prior?.awarded === true;
        const value = metricValue(definition.metric, metrics);
        const isAwarded = wasAwarded || value >= definition.threshold;
        if (isAwarded) {
          awarded.push(definition.id);
          if (!wasAwarded) newlyAwarded.push(definition.id);
        }
        progressWrites.push({
          id: definition.id,
          doc: {
            achievementId: definition.id,
            value,
            awarded: isAwarded,
            awardedAt: wasAwarded
              ? (typeof prior?.awardedAt === "number" ? prior.awardedAt : now)
              : isAwarded
                ? now
                : null,
            updatedAt: now,
          },
        });
      }

      transaction.set(metricsRef, { ...metrics });
      for (const write of progressWrites) {
        transaction.set(userRef.collection("achievements").doc(write.id), write.doc);
      }
      transaction.set(eventRef, {
        event,
        count,
        granted,
        evidencePages: evidence.pages,
        evidenceChapters: evidence.chapters,
        createdAt: now,
      });

      // Badge follows the server counters/awards. Only an existing profile is
      // updated — provisioning a partial profile here would shadow signup.
      if (profileSnap.exists) {
        const badge = badgeForMetrics(metrics, awarded.length);
        if (profileSnap.data()?.badgeLabel !== badge) {
          transaction.update(profileRef, { badgeLabel: badge, updatedAt: now });
        }
      }

      return { duplicate: false, newlyAwarded, awarded, metrics, granted, allowedTotal: clamp.allowedTotal };
    });

    // SEC-05 Phase 2: audit every clamp (partial or total), mirroring the
    // Phase-1 cap-hit pattern. Duplicates credited nothing by design and
    // are not clamp events.
    if (!result.duplicate && result.granted < count) {
      await logSecurityEvent("achievement_evidence_clamp", {
        uid: user.uid,
        event,
        claimed: count,
        granted: result.granted,
        allowedTotal: result.allowedTotal,
        evidencePages: evidence.pages,
        evidenceChapters: evidence.chapters,
      });
    }

    return NextResponse.json({
      success: true,
      duplicate: result.duplicate,
      granted: result.granted,
      newlyAwarded: result.newlyAwarded,
      awarded: result.awarded,
      metrics: result.metrics
        ? {
            totalPagesRead: result.metrics.totalPagesRead,
            totalChaptersRead: result.metrics.totalChaptersRead,
            pagesOnBestDay: result.metrics.pagesOnBestDay,
            longestStreakDays: result.metrics.longestStreakDays,
          }
        : null,
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
