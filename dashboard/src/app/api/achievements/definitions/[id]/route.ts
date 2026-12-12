import { NextRequest, NextResponse } from "next/server";
import { requireRole } from "@/lib/auth";
import { genericErrorResponse, logSecurityEvent } from "@/lib/security";
import { getAdminDb } from "@/lib/firebase-admin";
import { parseDefinitionDoc, validateDefinitionInput } from "@/lib/achievement-definitions";

export const dynamic = "force-dynamic";

/**
 * PUT/DELETE one `achievementDefinitions/{id}` (super-admin + MFA).
 * PUT keeps the original createdAt and the immutable id (the path wins over
 * any body id). DELETE removes the definition only — per-user progress docs
 * are kept, so re-creating the same id revives prior awards unchanged.
 * Changing a threshold never un-awards: awards are sticky (see events route).
 */

function validId(id: unknown): id is string {
  return typeof id === "string" && id.length >= 1 && id.length <= 128 && !id.includes("/");
}

export async function PUT(request: NextRequest, { params }: { params: Promise<{ id: string }> }) {
  try {
    const admin = await requireRole("super-admin");
    const { id } = await params;
    if (!validId(id)) {
      return NextResponse.json({ error: "معرف الإنجاز غير صالح" }, { status: 400 });
    }
    const payload = (await request.json().catch(() => null)) as Record<string, unknown> | null;
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return NextResponse.json({ error: "طلب تعريف غير صالح" }, { status: 400 });
    }
    const validation = validateDefinitionInput({ ...payload, id });
    if (!validation.ok || !validation.definition) {
      return NextResponse.json({ error: validation.error ?? "طلب تعريف غير صالح" }, { status: 400 });
    }
    const db = getAdminDb();
    const ref = db.collection("achievementDefinitions").doc(id);
    const existing = await ref.get();
    if (!existing.exists) {
      return NextResponse.json({ error: "الإنجاز غير موجود" }, { status: 404 });
    }
    const prior = parseDefinitionDoc(id, existing.data() as Record<string, unknown>);
    const now = Date.now();
    const doc = {
      ...validation.definition,
      createdAt: prior?.createdAt && prior.createdAt > 0 ? prior.createdAt : now,
      updatedAt: now,
    };
    await ref.set(doc);
    await logSecurityEvent("achievement_definition_update", { by: admin.uid, id });
    return NextResponse.json({ success: true, definition: doc });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}

export async function DELETE(_request: NextRequest, { params }: { params: Promise<{ id: string }> }) {
  try {
    const admin = await requireRole("super-admin");
    const { id } = await params;
    if (!validId(id)) {
      return NextResponse.json({ error: "معرف الإنجاز غير صالح" }, { status: 400 });
    }
    const db = getAdminDb();
    const ref = db.collection("achievementDefinitions").doc(id);
    const existing = await ref.get();
    if (!existing.exists) {
      return NextResponse.json({ error: "الإنجاز غير موجود" }, { status: 404 });
    }
    await ref.delete();
    await logSecurityEvent("achievement_definition_delete", { by: admin.uid, id });
    return NextResponse.json({ success: true, id });
  } catch (error: unknown) {
    const { body, status } = genericErrorResponse(error);
    return NextResponse.json(body, { status });
  }
}
