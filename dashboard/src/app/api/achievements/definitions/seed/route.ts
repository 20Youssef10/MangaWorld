import { NextResponse } from "next/server";
import { requireRole } from "@/lib/auth";
import { genericErrorResponse, logSecurityEvent } from "@/lib/security";
import { getAdminDb } from "@/lib/firebase-admin";
import { DEFAULT_DEFINITIONS, loadStoredDefinitions } from "@/lib/achievement-definitions";

export const dynamic = "force-dynamic";

/**
 * POST — one-click seed of the six legacy definitions into
 * `achievementDefinitions`. Idempotent: ids that already exist are left
 * untouched (admin edits are never overwritten by a re-seed).
 */
export async function POST() {
  try {
    const admin = await requireRole("super-admin");
    const db = getAdminDb();
    const stored = await loadStoredDefinitions(db);
    const existing = new Set(stored.map((d) => d.id));
    const now = Date.now();
    const created: string[] = [];
    const batch = db.batch();
    for (const definition of DEFAULT_DEFINITIONS) {
      if (existing.has(definition.id)) continue;
      batch.set(db.collection("achievementDefinitions").doc(definition.id), {
        ...definition,
        createdAt: now,
        updatedAt: now,
      });
      created.push(definition.id);
    }
    if (created.length > 0) {
      await batch.commit();
      await logSecurityEvent("achievement_definition_seed", { by: admin.uid, created });
    }
    return NextResponse.json({ success: true, created });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
