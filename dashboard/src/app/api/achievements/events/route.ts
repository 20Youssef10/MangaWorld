import { NextRequest, NextResponse } from "next/server";
import { rejectAnonymousUser, verifyAppIdToken } from "@/lib/app-auth";
import { allowAppMutation } from "@/lib/app-rate-limit";
import { getAdminDb } from "@/lib/firebase-admin";
import { genericErrorResponse } from "@/lib/security";
import {
  applyEventToMetrics,
  badgeForMetrics,
  loadEffectiveDefinitions,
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
 *    (PAGE_READ only, default 1), eventId?: 8..64 chars } — anything else 400
 *  - idempotent retries: a replayed eventId is acknowledged without a second
 *    increment (dedupe doc written in the same transaction)
 *  - idempotent awards: crossing a threshold writes awarded/awardedAt once;
 *    later events keep the original awardedAt
 *  - first event for a user with no metrics doc seeds counters from the
 *    server-verified reading positions (see lib/achievement-definitions.ts)
 */

const EVENT_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;
const MAX_PAGE_BATCH = 100;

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
    let eventId: string | null = null;
    if (payload.eventId !== undefined) {
      if (typeof payload.eventId !== "string" || !EVENT_ID_RE.test(payload.eventId)) {
        return NextResponse.json({ error: "طلب حدث غير صالح" }, { status: 400 });
      }
      eventId = payload.eventId;
    }

    const db = getAdminDb();
    const now = Date.now();
    const { definitions } = await loadEffectiveDefinitions(db);

    const userRef = db.collection("users").doc(user.uid);
    const metricsRef = userRef.collection("achievements").doc("_metrics");
    const eventRef = eventId ? userRef.collection("achievementEvents").doc(eventId) : null;

    // Seed base is computed outside the transaction (reads only); the
    // transaction re-reads the metrics doc, so a racing first event that
    // already provisioned the doc wins over this stale seed.
    const existingMetrics = await metricsRef.get();
    const seedBase: AchievementMetricsState | null = existingMetrics.exists
      ? null
      : await loadSeedMetrics(db, user.uid, now);

    const result = await db.runTransaction(async (transaction) => {
      if (eventRef) {
        const seen = await transaction.get(eventRef);
        if (seen.exists) {
          return { duplicate: true, newlyAwarded: [] as string[], awarded: [] as string[], metrics: null as AchievementMetricsState | null };
        }
      }
      const metricsSnap = await transaction.get(metricsRef);
      const base = metricsSnap.exists ? parseMetrics(metricsSnap.data()) : (seedBase ?? parseMetrics(undefined));
      const metrics = applyEventToMetrics(base, event, count, now);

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
      if (eventRef) {
        transaction.set(eventRef, { event, count, createdAt: now });
      }

      // Badge follows the server counters/awards. Only an existing profile is
      // updated — provisioning a partial profile here would shadow signup.
      if (profileSnap.exists) {
        const badge = badgeForMetrics(metrics, awarded.length);
        if (profileSnap.data()?.badgeLabel !== badge) {
          transaction.update(profileRef, { badgeLabel: badge, updatedAt: now });
        }
      }

      return { duplicate: false, newlyAwarded, awarded, metrics };
    });

    return NextResponse.json({
      success: true,
      duplicate: result.duplicate,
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
