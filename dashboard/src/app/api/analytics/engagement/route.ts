import { NextRequest, NextResponse } from "next/server";
import { requireRole } from "@/lib/auth";
import { consumeRateLimit } from "@/lib/security";
import { getAdminDb } from "@/lib/firebase-admin";
import { genericErrorResponse } from "@/lib/security";
import { loadUserReadingStats } from "@/lib/achievement-kpis";

export const dynamic = "force-dynamic";

export async function GET(request: NextRequest) {
  try {
    // Moderator minimum: "viewer" rank would admit the viewer role itself (M-4).
    const admin = await requireRole("moderator");
    // Quota-burn guard: full Auth/fleet scans per request need a per-admin throttle.
    const rl = await consumeRateLimit("admin-read", admin.uid, 60, 60 * 1000);
    if (!rl.allowed) {
      return NextResponse.json({ error: "Too many requests" }, { status: 429 });
    }
    const { searchParams } = new URL(request.url);
    // Clamp the window: each day costs sequential count queries; an unbounded
    // `days` turns one request into thousands of Firestore reads.
    const days = Math.min(31, Math.max(1, parseInt(searchParams.get("days") || "7", 10) || 7));
    const db = getAdminDb();

    // FE-13: profile updates per day (publicProfiles.updatedAt) — never
    // daily-active users; true DAU needs GA4, which this route does not query.
    const profileUpdatesPerDay = [];
    for (let i = days - 1; i >= 0; i--) {
      const d = new Date();
      d.setDate(d.getDate() - i);
      d.setHours(0, 0, 0, 0);
      const start = d.getTime();
      const end = start + 86400000;
      try {
        const snap = await db.collection("publicProfiles")
          .where("updatedAt", ">=", start).where("updatedAt", "<", end).count().get();
        profileUpdatesPerDay.push({
          date: d.toLocaleDateString("ar-EG", { weekday: "short" }),
          users: snap.data().count,
        });
      } catch {
        profileUpdatesPerDay.push({
          date: d.toLocaleDateString("ar-EG", { weekday: "short" }),
          users: 0,
        });
      }
    }

    // Top manga from community_manga comments/reviews
    const topManga: { name: string; reads: number }[] = [];
    try {
      const mangasSnap = await db.collection("community_manga").limit(200).get();
      const mangaCounts: Record<string, number> = {};
      for (const doc of mangasSnap.docs) {
        const title = doc.data().title || "Unknown";
        const commentsSnap = await doc.ref.collection("comments").count().get();
        const reviewsSnap = await doc.ref.collection("reviews").count().get();
        mangaCounts[title] = (commentsSnap.data().count || 0) + (reviewsSnap.data().count || 0);
      }
      Object.entries(mangaCounts)
        .sort(([, a], [, b]) => b - a)
        .slice(0, 5)
        .forEach(([name, reads]) => topManga.push({ name, reads }));
    } catch {
      // Collection may not exist
    }

    // FE-17: users by hour of MOST RECENT activity — one `lastActivityAt`
    // per user from the SERVER-verified reading evidence (the cloud reading
    // positions), NOT a reading-time distribution and NOT from the
    // client-written `user_achievements.lastUpdated` (forgeable). The field
    // name `readingDistribution` is kept for compatibility; the UI labels
    // it by what it actually is. A true distribution would need per-entry
    // timestamps retained by loadUserReadingStats (deferred).
    const readingDistribution = [
      { time: "6 صباحاً - 12 ظهراً", pct: 0 },
      { time: "12 ظهراً - 6 مساءً", pct: 0 },
      { time: "6 مساءً - 12 ليلاً", pct: 0 },
      { time: "12 ليلاً - 6 صباحاً", pct: 0 },
    ];
    try {
      const stats = await loadUserReadingStats();
      let morning = 0, afternoon = 0, evening = 0, night = 0;
      for (const userStats of stats.values()) {
        if (userStats.lastActivityAt <= 0) continue;
        const hour = new Date(userStats.lastActivityAt).getHours();
        if (hour >= 6 && hour < 12) morning++;
        else if (hour >= 12 && hour < 18) afternoon++;
        else if (hour >= 18 && hour < 24) evening++;
        else night++;
      }
      const total = morning + afternoon + evening + night || 1;
      readingDistribution[0].pct = Math.round((morning / total) * 100);
      readingDistribution[1].pct = Math.round((afternoon / total) * 100);
      readingDistribution[2].pct = Math.round((evening / total) * 100);
      readingDistribution[3].pct = Math.round((night / total) * 100);
    } catch {
      // No reading evidence available
    }

    return NextResponse.json({
      // FE-13 residual (audit-25 Slice B): `dailyActive` alias removed
      // (see summary route) — profile updates only, honestly named.
      profileUpdatesPerDay,
      topManga,
      readingDistribution,
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
