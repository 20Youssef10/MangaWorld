import { NextResponse } from "next/server";
import { requireRole } from "@/lib/auth";
import { consumeRateLimit } from "@/lib/security";
import { getAdminDb } from "@/lib/firebase-admin";
import { genericErrorResponse } from "@/lib/security";
import {
  loadEffectiveDefinitions,
  parseMetrics,
} from "@/lib/achievement-definitions";

export const dynamic = 'force-dynamic';

function achievementType(id: string): string {
  const lower = id.toLowerCase();
  if (lower.includes("streak")) return "streak";
  if (lower.includes("speed")) return "speed";
  if (lower.includes("crown") || lower.includes("master")) return "crown";
  if (lower.includes("star")) return "star";
  if (lower.includes("chapter") || lower.includes("book") || lower.includes("worm") || lower.includes("read")) return "reading";
  return "award";
}

/**
 * The fleet achievement aggregate — now read from the SERVER-OWNED progress
 * tree (the single source of truth):
 *   • `achievementDefinitions/{id}`          — admin-managed definitions
 *   • `users/{uid}/achievements/_metrics`    — server counters (via events)
 *   • `users/{uid}/achievements/{id}`        — server awards (awardedAt)
 *
 * The legacy client-written `user_achievements/{uid}` and
 * `users/{uid}/preferences/achievements` documents are no longer read at
 * all: the app cannot write them any more (firestore.rules) and their
 * counters were forgeable by construction. Reading goals are local-only
 * app intentions now, so `goals` is always empty (field kept for the
 * dashboard page's existing shape).
 */
export async function GET() {
  try {
    const admin = await requireRole("moderator");
    // Quota-burn guard: full fleet scans per request need a per-admin throttle.
    const rl = await consumeRateLimit("admin-read", admin.uid, 60, 60 * 1000);
    if (!rl.allowed) {
      return NextResponse.json({ error: "Too many requests" }, { status: 429 });
    }

    const db = getAdminDb();
    const { definitions, seeded } = await loadEffectiveDefinitions(db);

    let totalPagesRead = 0;
    let totalChapters = 0;
    let verifiedUsers = 0;
    const byAchievement = new Map<string, { count: number; unlockedAt?: number }>();
    for (const definition of definitions) byAchievement.set(definition.id, { count: 0 });

    // Server counters + awards live under users/{uid}/achievements/ — scan
    // that subcollection group and split `_metrics` from per-achievement docs.
    const progressSnap = await db.collectionGroup("achievements").limit(5000).get();
    for (const doc of progressSnap.docs) {
      const data = doc.data() as Record<string, unknown>;
      if (doc.id === "_metrics") {
        const metrics = parseMetrics(data);
        verifiedUsers += 1;
        totalPagesRead += metrics.totalPagesRead;
        totalChapters += metrics.totalChaptersRead;
        continue;
      }
      if (data.awarded !== true) continue;
      const aggregate = byAchievement.get(doc.id);
      if (!aggregate) continue;
      aggregate.count += 1;
      const awardedAt = typeof data.awardedAt === "number" ? data.awardedAt : 0;
      if (awardedAt > (aggregate.unlockedAt ?? 0)) aggregate.unlockedAt = awardedAt;
    }

    const achievements = definitions.map((definition) => {
      const aggregate = byAchievement.get(definition.id) ?? { count: 0 };
      return {
        id: definition.id,
        title: definition.title,
        description: definition.description,
        icon: definition.icon,
        metric: definition.metric,
        threshold: definition.threshold,
        order: definition.order,
        type: achievementType(definition.id),
        isUnlocked: aggregate.count > 0,
        unlockedAt: aggregate.unlockedAt,
        count: aggregate.count,
      };
    });

    return NextResponse.json({
      totalPagesRead,
      totalChapters,
      unlockedAchievements: achievements.filter((a) => a.isUnlocked).length,
      activeGoals: 0,
      achievements,
      goals: [],
      definitionsSeeded: seeded,
      // Users with a server metrics doc (provisioned by their first event).
      verifiedUsers,
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
