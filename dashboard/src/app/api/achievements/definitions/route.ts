import { NextRequest, NextResponse } from "next/server";
import { requireRole } from "@/lib/auth";
import { consumeRateLimit, genericErrorResponse, logSecurityEvent } from "@/lib/security";
import { getAdminDb } from "@/lib/firebase-admin";
import {
  loadStoredDefinitions,
  validateDefinitionInput,
  DEFAULT_DEFINITIONS,
} from "@/lib/achievement-definitions";

export const dynamic = "force-dynamic";

/**
 * Admin CRUD for `achievementDefinitions/{id}` — the definitions are
 * dashboard-admin managed (super-admin + MFA via requireRole). Clients read
 * them directly from Firestore (signed-in read, writes denied in rules);
 * the Admin SDK is the only writer.
 *
 * GET    (moderator) — stored definitions, or the legacy defaults flagged
 *                      `seeded: false` before the one-click seed runs.
 * POST   (super-admin) — create one definition; 409 when the id exists
 *                      (same-version bytes are implicit: edit, never clash).
 */

export async function GET() {
  try {
    const admin = await requireRole("moderator");
    const rl = await consumeRateLimit("admin-read", admin.uid, 60, 60 * 1000);
    if (!rl.allowed) {
      return NextResponse.json({ error: "Too many requests" }, { status: 429 });
    }
    const stored = await loadStoredDefinitions(getAdminDb());
    const seeded = stored.length > 0;
    return NextResponse.json({
      seeded,
      definitions: seeded ? stored : DEFAULT_DEFINITIONS.map((d) => ({ ...d })),
    });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

export async function POST(request: NextRequest) {
  try {
    const admin = await requireRole("super-admin");
    const payload = (await request.json().catch(() => null)) as unknown;
    const validation = validateDefinitionInput(payload);
    if (!validation.ok || !validation.definition) {
      return NextResponse.json({ error: validation.error ?? "طلب تعريف غير صالح" }, { status: 400 });
    }
    const definition = validation.definition;
    const db = getAdminDb();
    const ref = db.collection("achievementDefinitions").doc(definition.id);
    const existing = await ref.get();
    if (existing.exists) {
      return NextResponse.json({ error: "معرف الإنجاز مستخدم" }, { status: 409 });
    }
    const now = Date.now();
    const doc = { ...definition, createdAt: now, updatedAt: now };
    await ref.set(doc);
    await logSecurityEvent("achievement_definition_create", { by: admin.uid, id: definition.id });
    return NextResponse.json({ success: true, definition: doc }, { status: 201 });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
