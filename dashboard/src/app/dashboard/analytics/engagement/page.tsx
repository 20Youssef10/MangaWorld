"use client";

import { useEffect, useState } from "react";
import { formatAr } from "@/lib/utils";

interface DailyActive {
  date: string;
  users: number;
}

interface TopManga {
  name: string;
  reads: number;
}

interface ReadingDistribution {
  time: string;
  pct: number;
}

interface EngagementData {
  // FE-13: profile updates per day (primary name); dailyActive is legacy.
  profileUpdatesPerDay: DailyActive[];
  dailyActive?: DailyActive[];
  topManga: TopManga[];
  readingDistribution: ReadingDistribution[];
}

type Period = "7d" | "30d" | "90d";

export default function EngagementPage() {
  // Data stays tagged with the period it was fetched for; `loading` is
  // derived from a tag mismatch, so a period switch shows the loading
  // placeholder during render instead of via a setState in the effect.
  const [fetched, setFetched] = useState<{ period: Period; data: EngagementData | null } | null>(null);
  const [period, setPeriod] = useState<Period>("7d");
  const loading = !fetched || fetched.period !== period;
  const data = fetched?.data ?? null;

  useEffect(() => {
    const days = period === "7d" ? 7 : period === "30d" ? 30 : 90;
    const controller = new AbortController();
    // Abort stale requests so rapid period switches can't resolve out of order.
    fetch(`/api/analytics/engagement?days=${days}`, { signal: controller.signal })
      .then((r) => { if (!r.ok) throw new Error("failed"); return r.json(); })
      .then((d) => { setFetched({ period, data: d }); })
      .catch((e: Error) => {
        if (e.name !== "AbortError") {
          // A failed (re)fetch stops loading: keep any previous data on
          // screen (re-tagged), exactly as the old setLoading(false) did.
          setFetched((prev) => ({ period, data: prev?.data ?? null }));
        }
      });
    return () => controller.abort();
  }, [period]);

  if (loading || !data) {
    return (
      <div className="flex items-center justify-center h-64">
        <div className="text-[var(--muted-foreground)]">جاري التحميل...</div>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <div className="flex items-center justify-between">
        <h3 className="text-lg font-semibold">التفاعل والاحتفاظ</h3>
        <div className="flex gap-1 bg-[var(--card)] p-1 rounded-lg border border-[var(--border)]">
          {(["7d", "30d", "90d"] as const).map((p) => (
            <button
              key={p}
              onClick={() => setPeriod(p)}
              className={`px-3 py-1 rounded-md text-xs font-medium transition ${
                period === p ? "bg-[var(--primary)] text-[var(--primary-foreground)]" : "text-[var(--muted-foreground)]"
              }`}
            >
              {p === "7d" ? "7 أيام" : p === "30d" ? "30 يوم" : "90 يوم"}
            </button>
          ))}
        </div>
      </div>

      {/* FE-13: profile updates per day (was mislabelled daily-active users) */}
      <div className="bg-[var(--card)] rounded-xl border border-[var(--border)] p-6">
        <h4 className="font-medium mb-4">تعديلات الملفات الشخصية يومياً</h4>
        {(data.profileUpdatesPerDay ?? data.dailyActive ?? []).length > 0 ? (
          <div className="flex items-end gap-2 h-48">
            {(data.profileUpdatesPerDay ?? data.dailyActive ?? []).map((d, i) => {
              const maxUsers = Math.max(...(data.profileUpdatesPerDay ?? data.dailyActive ?? []).map((x) => x.users), 1);
              const pct = Math.round((d.users / maxUsers) * 100);
              return (
                <div key={`${d.date}-${i}`} className="flex-1 flex flex-col items-center gap-1">
                  <span className="text-xs text-[var(--muted-foreground)]">{formatAr(d.users)}</span>
                  <div
                    className={`w-full rounded-t-md transition-all duration-500 ${
                      pct >= 80 ? "bg-green-500/50" : pct >= 60 ? "bg-yellow-500/50" : "bg-red-500/50"
                    }`}
                    style={{ height: `${pct}%` }}
                  />
                  <span className="text-[10px] text-[var(--muted-foreground)]">{d.date}</span>
                </div>
              );
            })}
          </div>
        ) : (
          <p className="text-sm text-[var(--muted-foreground)]">لا توجد بيانات متاحة</p>
        )}
      </div>

      {/* FE-17: users by hour of most recent activity (one timestamp per user) */}
      <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        <div className="bg-[var(--card)] rounded-xl border border-[var(--border)] p-6">
          <h4 className="font-medium mb-4">المستخدمون حسب ساعة أحدث نشاط</h4>
          <p className="text-xs text-[var(--muted-foreground)] mb-4">لكل مستخدم وقت أحدث نشاط واحد — ليست توزيعاً لأوقات القراءة</p>
          <div className="space-y-3">
            {data.readingDistribution.map((t) => (
              <div key={t.time}>
                <div className="flex items-center justify-between text-sm mb-1">
                  <span>{t.time}</span>
                  <span className="text-[var(--muted-foreground)]">{t.pct}%</span>
                </div>
                <div className="h-2 bg-[var(--accent)] rounded-full overflow-hidden">
                  <div
                    className="h-full bg-[var(--primary)] rounded-full transition-all duration-700"
                    style={{ width: `${t.pct}%` }}
                  />
                </div>
              </div>
            ))}
          </div>
        </div>

        <div className="bg-[var(--card)] rounded-xl border border-[var(--border)] p-6">
          <h4 className="font-medium mb-4">أكثر المانجا تفاعلاً</h4>
          {data.topManga.length > 0 ? (
            <div className="space-y-3">
              {data.topManga.map((m, i) => (
                <div key={`${m.name}-${i}`} className="flex items-center gap-3">
                  <span className="text-sm font-bold text-[var(--muted-foreground)] w-5">{formatAr(i + 1)}</span>
                  <div className="flex-1">
                    <div className="flex items-center justify-between text-sm mb-1">
                      <span>{m.name}</span>
                      <span className="text-[var(--muted-foreground)]">{formatAr(m.reads)}</span>
                    </div>
                    <div className="h-1.5 bg-[var(--accent)] rounded-full overflow-hidden">
                      <div
                        className="h-full bg-[var(--primary)]/50 rounded-full"
                        style={{ width: `${data.topManga[0]?.reads ? (m.reads / data.topManga[0].reads) * 100 : 0}%` }}
                      />
                    </div>
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <p className="text-sm text-[var(--muted-foreground)]">لا توجد بيانات متاحة</p>
          )}
        </div>
      </div>
    </div>
  );
}
