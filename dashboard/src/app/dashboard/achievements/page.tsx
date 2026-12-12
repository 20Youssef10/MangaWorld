"use client";

import { useEffect, useState } from "react";
import {
  Trophy, FileText, BookOpen, Target, Star, CheckCircle2,
  Flame, Zap, Crown, Award, Plus, Trash2, Pencil, Database,
} from "lucide-react";
import { PageHeader, SkeletonCard, EmptyState } from "@/components/ui";
import { formatAr } from "@/lib/utils";
import { api, isAbortError } from "@/lib/api-client";

interface Achievement {
  id:          string;
  title:       string;
  description: string;
  icon?:       string;
  metric?:     string;
  threshold?:  number;
  order?:      number;
  type:        string;
  isUnlocked:  boolean;
  unlockedAt?: string;
  count?:      number;
}

interface AchievementsData {
  totalPagesRead:      number;
  totalChapters:       number;
  unlockedAchievements:number;
  achievements:        Achievement[];
  definitionsSeeded?:  boolean;
}

interface Definition {
  id:          string;
  title:       string;
  description: string;
  icon:        string;
  metric:      string;
  threshold:   number;
  order:       number;
  isActive:    boolean;
}

interface DefinitionsData {
  seeded:      boolean;
  definitions: Definition[];
}

const ACHIEVEMENT_ICONS: Record<string, React.ComponentType<any>> = {
  reading: BookOpen,
  streak:  Flame,
  speed:   Zap,
  crown:   Crown,
  star:    Star,
  award:   Award,
  default: Trophy,
};

const METRICS = ["TOTAL_PAGES", "TOTAL_CHAPTERS", "PAGES_IN_DAY", "STREAK_DAYS"];

const emptyForm = { id: "", title: "", description: "", icon: "", metric: "TOTAL_PAGES", threshold: "100", order: "0" };

export default function AchievementsPage() {
  const [data,    setData]    = useState<AchievementsData | null>(null);
  const [defs,    setDefs]    = useState<DefinitionsData | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy,    setBusy]    = useState(false);
  const [form,    setForm]    = useState(emptyForm);
  const [editingId, setEditingId] = useState<string | null>(null);

  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  async function reload(signal?: AbortSignal) {
    const [fleet, definitions] = await Promise.all([
      api<AchievementsData>("/api/achievements", { signal }),
      api<DefinitionsData>("/api/achievements/definitions", { signal }),
    ]);
    setData(fleet);
    setDefs(definitions);
  }

  useEffect(() => {
    const controller = new AbortController();
    (async () => {
      try {
        await reload(controller.signal);
      } catch (e) {
        if (!isAbortError(e)) setError("فشل تحميل الإنجازات");
      } finally {
        setLoading(false);
      }
    })();
    return () => controller.abort();
  }, []);

  const achievements = data?.achievements ?? [];

  async function runBusy(action: () => Promise<void>, successMsg: string) {
    setBusy(true);
    setError("");
    setNotice("");
    try {
      await action();
      await reload();
      setNotice(successMsg);
    } catch {
      setError("فشل حفظ التغييرات. قد تحتاج صلاحية مدير عام مع التحقق بخطوتين.");
    } finally {
      setBusy(false);
    }
  }

  async function submitDefinition() {
    const payload = {
      id: form.id.trim(),
      title: form.title.trim(),
      description: form.description.trim(),
      icon: form.icon.trim(),
      metric: form.metric,
      threshold: Number(form.threshold),
      order: Number(form.order),
    };
    await runBusy(async () => {
      if (editingId) {
        await api(`/api/achievements/definitions/${encodeURIComponent(editingId)}`, {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload),
        });
      } else {
        await api("/api/achievements/definitions", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload),
        });
      }
      setForm(emptyForm);
      setEditingId(null);
    }, "تم حفظ التعريف");
  }

  async function removeDefinition(id: string) {
    await runBusy(async () => {
      await api(`/api/achievements/definitions/${encodeURIComponent(id)}`, { method: "DELETE" });
      if (editingId === id) { setForm(emptyForm); setEditingId(null); }
    }, "تم حذف التعريف");
  }

  async function seedDefinitions() {
    await runBusy(async () => {
      await api("/api/achievements/definitions/seed", { method: "POST" });
    }, "تمت إضافة التعريفات الافتراضية");
  }

  function startEdit(def: Definition) {
    setEditingId(def.id);
    setForm({
      id: def.id, title: def.title, description: def.description, icon: def.icon,
      metric: def.metric, threshold: String(def.threshold), order: String(def.order),
    });
    setNotice("");
    setError("");
  }

  const inputStyle: React.CSSProperties = {
    background: "var(--card)", border: "1px solid var(--border)",
    borderRadius: "var(--radius-lg)", padding: "8px 12px", fontSize: 14, width: "100%",
  };

  return (
    <div className="space-y-6">
      <PageHeader
        title="الإنجازات"
        subtitle="تتبع إنجازات المستخدمين وإدارة تعريفاتها"
        icon={Trophy}
      />

      {!loading && error !== "" && (
        <div
          className="px-4 py-3 rounded-xl text-sm font-medium"
          style={{ background: "rgba(239,68,68,0.1)", color: "#ef4444", border: "1px solid rgba(239,68,68,0.3)" }}
        >
          {error}
        </div>
      )}
      {notice !== "" && (
        <div
          className="px-4 py-3 rounded-xl text-sm font-medium"
          style={{ background: "rgba(16,185,129,0.1)", color: "#10b981", border: "1px solid rgba(16,185,129,0.3)" }}
        >
          {notice}
        </div>
      )}

      {/* KPI row */}
      <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
        {loading
          ? Array.from({ length: 4 }).map((_, i) => <SkeletonCard key={i} />)
          : [
              { label: "إجمالي الصفحات",  val: data?.totalPagesRead      ?? 0, icon: FileText,  color: "var(--primary)" },
              { label: "إجمالي الفصول",   val: data?.totalChapters       ?? 0, icon: BookOpen,  color: "#10b981" },
              { label: "إنجازات مكتملة",  val: data?.unlockedAchievements ?? 0, icon: Trophy,   color: "#f59e0b" },
              { label: "تعريفات الإنجازات", val: achievements.length,            icon: Target,    color: "#3b82f6" },
            ].map((s) => {
              const Icon = s.icon;
              return (
                <div
                  key={s.label}
                  className="p-5 rounded-[var(--radius-xl)] border"
                  style={{ background: "var(--card)", borderColor: "var(--border)" }}
                >
                  <div
                    className="w-10 h-10 rounded-xl flex items-center justify-center mb-4"
                    style={{ background: `${s.color}15` }}
                  >
                    <Icon size={18} style={{ color: s.color }} />
                  </div>
                  <p className="text-sm mb-1" style={{ color: "var(--muted-foreground)" }}>
                    {s.label}
                  </p>
                  <p className="text-3xl font-bold">{formatAr(s.val)}</p>
                </div>
              );
            })}
      </div>

      {/* Achievements grid */}
      <div
        className="rounded-[var(--radius-lg)] border overflow-hidden"
        style={{ background: "var(--card)", borderColor: "var(--border)" }}
      >
        <div
          className="px-5 py-4 border-b flex items-center gap-2.5"
          style={{ borderColor: "var(--border)" }}
        >
          <div
            className="w-8 h-8 rounded-lg flex items-center justify-center"
            style={{ background: "var(--accent)" }}
          >
            <Trophy size={16} style={{ color: "var(--primary)" }} />
          </div>
          <h3 className="font-semibold text-sm">الإنجازات</h3>
        </div>
        <div className="p-5">
          {loading ? (
            <div className="grid grid-cols-2 md:grid-cols-3 gap-4">
              {Array.from({ length: 6 }).map((_, i) => <SkeletonCard key={i} />)}
            </div>
          ) : achievements.length === 0 ? (
            <EmptyState
              icon={Trophy}
              title="لا توجد إنجازات"
              description="لم يُحقق أي مستخدم إنجازات بعد"
            />
          ) : (
            <div className="grid grid-cols-2 md:grid-cols-3 gap-4">
              {achievements.map((ach) => {
                const Icon = ACHIEVEMENT_ICONS[ach.type] ?? ACHIEVEMENT_ICONS.default;
                return (
                  <div
                    key={ach.id}
                    className="p-4 rounded-[var(--radius-lg)] border transition-all"
                    style={{
                      background:  ach.isUnlocked
                        ? "color-mix(in srgb, var(--primary) 5%, var(--card))"
                        : "var(--card)",
                      borderColor: ach.isUnlocked
                        ? "color-mix(in srgb, var(--primary) 30%, transparent)"
                        : "var(--border)",
                      opacity:    ach.isUnlocked ? 1 : 0.55,
                      filter:     ach.isUnlocked ? "none" : "grayscale(0.6)",
                    }}
                  >
                    <div
                      className="w-12 h-12 rounded-xl mb-3 flex items-center justify-center"
                      style={{ background: "var(--accent)" }}
                    >
                      <Icon
                        size={22}
                        style={{
                          color: ach.isUnlocked ? "var(--primary)" : "var(--muted-foreground)",
                        }}
                      />
                    </div>
                    <p className="font-semibold text-sm">{ach.title}</p>
                    <p
                      className="text-xs mt-1 line-clamp-2"
                      style={{ color: "var(--muted-foreground)" }}
                    >
                      {ach.description}
                    </p>
                    {ach.metric && (
                      <p className="text-xs mt-1 font-mono" dir="ltr" style={{ color: "var(--muted-foreground)" }}>
                        {ach.metric} ≥ {ach.threshold}
                      </p>
                    )}
                    {ach.isUnlocked && (
                      <span
                        className="mt-2 inline-flex items-center gap-1 text-xs"
                        style={{ color: "var(--success)" }}
                      >
                        <CheckCircle2 size={12} />
                        مكتمل
                      </span>
                    )}
                    {ach.count !== undefined && (
                      <p
                        className="text-xs mt-1 font-mono"
                        style={{ color: "var(--muted-foreground)" }}
                      >
                        {formatAr(ach.count)} مستخدم
                      </p>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>

      {/* Definitions admin (super-admin + MFA server-side) */}
      <div
        className="rounded-[var(--radius-lg)] border overflow-hidden"
        style={{ background: "var(--card)", borderColor: "var(--border)" }}
      >
        <div
          className="px-5 py-4 border-b flex items-center justify-between"
          style={{ borderColor: "var(--border)" }}
        >
          <div className="flex items-center gap-2.5">
            <div
              className="w-8 h-8 rounded-lg flex items-center justify-center"
              style={{ background: "var(--accent)" }}
            >
              <Database size={16} style={{ color: "var(--primary)" }} />
            </div>
            <h3 className="font-semibold text-sm">تعريفات الإنجازات</h3>
          </div>
          {defs && !defs.seeded && (
            <button
              onClick={seedDefinitions}
              disabled={busy}
              className="inline-flex items-center gap-1.5 text-xs font-medium px-3 py-1.5 rounded-lg border disabled:opacity-50"
              style={{ borderColor: "var(--border)" }}
            >
              <Plus size={13} />
              إضافة التعريفات الافتراضية
            </button>
          )}
        </div>

        <div className="p-5 space-y-5">
          {/* Create / edit form */}
          <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
            <input style={inputStyle} placeholder="المعرف (id)" value={form.id} disabled={editingId !== null}
              onChange={(e) => setForm({ ...form, id: e.target.value })} />
            <input style={inputStyle} placeholder="العنوان" value={form.title}
              onChange={(e) => setForm({ ...form, title: e.target.value })} />
            <input style={inputStyle} placeholder="الوصف" value={form.description}
              onChange={(e) => setForm({ ...form, description: e.target.value })} />
            <input style={inputStyle} placeholder="الأيقونة (إيموجي)" value={form.icon}
              onChange={(e) => setForm({ ...form, icon: e.target.value })} />
            <select style={inputStyle} value={form.metric}
              onChange={(e) => setForm({ ...form, metric: e.target.value })}>
              {METRICS.map((m) => <option key={m} value={m}>{m}</option>)}
            </select>
            <input style={inputStyle} type="number" placeholder="العتبة" value={form.threshold}
              onChange={(e) => setForm({ ...form, threshold: e.target.value })} />
            <input style={inputStyle} type="number" placeholder="الترتيب" value={form.order}
              onChange={(e) => setForm({ ...form, order: e.target.value })} />
            <button
              onClick={submitDefinition}
              disabled={busy || !form.id.trim() || !form.title.trim() || !form.description.trim() || !form.icon.trim()}
              className="inline-flex items-center justify-center gap-1.5 text-sm font-medium px-4 py-2 rounded-lg disabled:opacity-50"
              style={{ background: "var(--primary)", color: "#fff" }}
            >
              {editingId ? <Pencil size={14} /> : <Plus size={14} />}
              {editingId ? "حفظ التعديل" : "إضافة تعريف"}
            </button>
          </div>
          {editingId && (
            <button
              className="text-xs"
              style={{ color: "var(--muted-foreground)" }}
              onClick={() => { setForm(emptyForm); setEditingId(null); }}
            >
              إلغاء التعديل
            </button>
          )}

          {/* Stored definitions */}
          {loading ? (
            <SkeletonCard />
          ) : !defs || defs.definitions.length === 0 ? (
            <EmptyState icon={Database} title="لا توجد تعريفات" description="أضف تعريفاً أو استورد التعريفات الافتراضية" />
          ) : (
            <div className="divide-y" style={{ borderColor: "var(--border)" }}>
              {defs.definitions.map((def) => (
                <div key={def.id} className="py-3 flex items-center gap-3 flex-wrap">
                  <span className="text-xl w-8 text-center">{def.icon}</span>
                  <div className="flex-1 min-w-0">
                    <p className="font-medium text-sm">{def.title}</p>
                    <p className="text-xs font-mono" dir="ltr" style={{ color: "var(--muted-foreground)" }}>
                      {def.id} · {def.metric} ≥ {def.threshold} · #{def.order}
                      {!def.isActive ? " · inactive" : ""}
                    </p>
                  </div>
                  <button
                    onClick={() => startEdit(def)}
                    disabled={busy}
                    className="p-2 rounded-lg border disabled:opacity-50"
                    style={{ borderColor: "var(--border)" }}
                    aria-label="تعديل"
                  >
                    <Pencil size={14} />
                  </button>
                  <button
                    onClick={() => removeDefinition(def.id)}
                    disabled={busy || !defs.seeded}
                    className="p-2 rounded-lg border disabled:opacity-50"
                    style={{ borderColor: "var(--border)", color: "#ef4444" }}
                    aria-label="حذف"
                  >
                    <Trash2 size={14} />
                  </button>
                </div>
              ))}
            </div>
          )}
          <p className="text-xs" style={{ color: "var(--muted-foreground)" }}>
            الحذف يزيل التعريف فقط ولا يمحو إنجازات المستخدمين؛ إعادة إنشاء نفس المعرف تستعيدها.
          </p>
        </div>
      </div>
    </div>
  );
}
