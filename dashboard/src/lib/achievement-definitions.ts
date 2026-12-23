import {
  computeUserStats,
  toPositionEntry,
  POSITION_CHUNK_PREFIX,
  type UserReadingStats,
} from "./achievement-kpis";
import type { Firestore } from "firebase-admin/firestore";

/**
 * Server-authoritative achievement definitions, metrics and awards.
 *
 * ─── SINGLE SOURCE OF TRUTH ────────────────────────────────────────────────
 * Definitions live in Firestore `achievementDefinitions/{id}` (dashboard-admin
 * managed via /api/achievements/definitions). Per-user counters live in
 * `users/{uid}/achievements/_metrics` and per-achievement awards in
 * `users/{uid}/achievements/{achievementId}`. Clients can only READ both
 * (firestore.rules: owner-read progress, signed-in-read definitions, writes
 * denied) — every write happens here via the Admin SDK:
 *   • POST /api/achievements/events increments counters + evaluates awards
 *   • POST/PUT/DELETE /api/achievements/definitions manages definitions
 *
 * The legacy client-written documents (`user_achievements/{uid}` and
 * `users/{uid}/preferences/achievements`) are frozen read-only history; their
 * counters/unlock flags are never trusted again.
 *
 * ─── METRICS ───────────────────────────────────────────────────────────────
 * The closed metric vocabulary mirrors the six legacy achievements:
 *   TOTAL_PAGES    — lifetime pages reached (PAGE_READ events, batched)
 *   TOTAL_CHAPTERS — lifetime chapters finished (CHAPTER_READ events)
 *   PAGES_IN_DAY   — most pages reached on any single UTC day
 *   STREAK_DAYS    — longest run of consecutive UTC active days
 *
 * Days are UTC buckets (the dashboard's existing evidence model); the old
 * client counted local days, so a streak near midnight can differ by a day.
 */

export const ACHIEVEMENT_METRICS = [
  "TOTAL_PAGES",
  "TOTAL_CHAPTERS",
  "PAGES_IN_DAY",
  "STREAK_DAYS",
] as const;
export type AchievementMetric = (typeof ACHIEVEMENT_METRICS)[number];

export interface AchievementDefinitionDoc {
  id: string;
  title: string;
  description: string;
  icon: string;
  metric: AchievementMetric;
  threshold: number;
  order: number;
  isActive: boolean;
  createdAt: number;
  updatedAt: number;
}

/**
 * The six legacy definitions, used ONLY as the pre-seed fallback (empty
 * `achievementDefinitions` collection) and as the admin page's one-click
 * seed. Titles/descriptions/icons mirror the deleted client catalog so the
 * app renders identically once seeded.
 */
export const DEFAULT_DEFINITIONS: AchievementDefinitionDoc[] = [
  { id: "first_chapter", title: "أول فصل", description: "اقرأ أول فصل", icon: "📖", metric: "TOTAL_CHAPTERS", threshold: 1, order: 1, isActive: true, createdAt: 0, updatedAt: 0 },
  { id: "bookworm", title: "دودة الكتب", description: "اقرأ 100 صفحة", icon: "📚", metric: "TOTAL_PAGES", threshold: 100, order: 2, isActive: true, createdAt: 0, updatedAt: 0 },
  { id: "speed_reader", title: "قارئ سريع", description: "اقرأ 50 صفحة في يوم واحد", icon: "⚡", metric: "PAGES_IN_DAY", threshold: 50, order: 3, isActive: true, createdAt: 0, updatedAt: 0 },
  { id: "streak_7", title: "سلسلة أسبوعية", description: "حافظ على سلسلة قراءة 7 أيام", icon: "🔥", metric: "STREAK_DAYS", threshold: 7, order: 4, isActive: true, createdAt: 0, updatedAt: 0 },
  { id: "streak_30", title: "سلسلة شهرية", description: "حافظ على سلسلة قراءة 30 يوم", icon: "💪", metric: "STREAK_DAYS", threshold: 30, order: 5, isActive: true, createdAt: 0, updatedAt: 0 },
  { id: "manga_master", title: "أسطورة المانجا", description: "اقرأ 100 فصل", icon: "🏆", metric: "TOTAL_CHAPTERS", threshold: 100, order: 6, isActive: true, createdAt: 0, updatedAt: 0 },
];

const DEFINITION_ID_RE = /^[a-z][a-z0-9_]{2,63}$/;
const MS_PER_DAY = 86_400_000;

export function isAchievementMetric(value: unknown): value is AchievementMetric {
  return typeof value === "string" && (ACHIEVEMENT_METRICS as readonly string[]).includes(value);
}

export interface DefinitionValidation {
  ok: boolean;
  error?: string;
  definition?: AchievementDefinitionDoc;
}

function bounded(raw: unknown, max: number): string | null {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  return trimmed.length >= 1 && trimmed.length <= max ? trimmed : null;
}

/**
 * Strict validation for admin CRUD bodies (and, leniently, for stored docs):
 * id charset, bounded localized strings, closed metric vocabulary, bounded
 * integer threshold/order. Anything else is a 400 — never a partial write.
 */
export function validateDefinitionInput(body: unknown): DefinitionValidation {
  if (typeof body !== "object" || body === null || Array.isArray(body)) {
    return { ok: false, error: "طلب تعريف غير صالح" };
  }
  const raw = body as Record<string, unknown>;
  const id = typeof raw.id === "string" ? raw.id.trim() : "";
  if (!DEFINITION_ID_RE.test(id)) return { ok: false, error: "معرف الإنجاز غير صالح" };
  const title = bounded(raw.title, 120);
  const description = bounded(raw.description, 500);
  const icon = bounded(raw.icon, 16);
  if (!title || !description || !icon) return { ok: false, error: "بيانات الإنجاز غير صالحة" };
  if (!isAchievementMetric(raw.metric)) return { ok: false, error: "مقياس الإنجاز غير صالح" };
  const threshold = raw.threshold;
  if (typeof threshold !== "number" || !Number.isInteger(threshold) || threshold < 1 || threshold > 1_000_000) {
    return { ok: false, error: "عتبة الإنجاز غير صالحة" };
  }
  const order = raw.order === undefined ? 0 : raw.order;
  if (typeof order !== "number" || !Number.isInteger(order) || order < 0 || order > 10_000) {
    return { ok: false, error: "ترتيب الإنجاز غير صالح" };
  }
  if (raw.isActive !== undefined && typeof raw.isActive !== "boolean") {
    return { ok: false, error: "حالة الإنجاز غير صالحة" };
  }
  return {
    ok: true,
    definition: {
      id,
      title,
      description,
      icon,
      metric: raw.metric,
      threshold,
      order,
      isActive: raw.isActive !== false,
      createdAt: typeof raw.createdAt === "number" ? raw.createdAt : 0,
      updatedAt: typeof raw.updatedAt === "number" ? raw.updatedAt : 0,
    },
  };
}

/** Lenient parse of one stored definition doc; invalid docs are skipped. */
export function parseDefinitionDoc(id: string, data: Record<string, unknown> | undefined): AchievementDefinitionDoc | null {
  if (!data) return null;
  const result = validateDefinitionInput({ ...data, id });
  return result.ok && result.definition ? result.definition : null;
}

export interface AchievementMetricsState {
  totalPagesRead: number;
  totalChaptersRead: number;
  pagesOnBestDay: number;
  longestStreakDays: number;
  currentStreakDays: number;
  pagesToday: number;
  pagesTodayDay: string;
  lastActiveDay: string;
  updatedAt: number;
  // SEC-05 Phase 2 (audit-25 Slice B): server-evidence totals observed at
  // the last credited event — the consumed baseline the next claim is
  // cross-checked against (see clampClaimToEvidence). Absent on legacy
  // docs; parseMetrics derives 0 and the clamp's cumulative headroom
  // (allowedTotal - lifetime total) still bounds such users correctly.
  evidencePagesBaseline: number;
  evidenceChaptersBaseline: number;
}

export const EMPTY_METRICS: AchievementMetricsState = {
  totalPagesRead: 0,
  totalChaptersRead: 0,
  pagesOnBestDay: 0,
  longestStreakDays: 0,
  currentStreakDays: 0,
  pagesToday: 0,
  pagesTodayDay: "",
  lastActiveDay: "",
  updatedAt: 0,
  evidencePagesBaseline: 0,
  evidenceChaptersBaseline: 0,
};

function num(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) && value > 0 ? Math.floor(value) : 0;
}

export function parseMetrics(data: Record<string, unknown> | undefined): AchievementMetricsState {
  if (!data) return { ...EMPTY_METRICS };
  const str = (v: unknown) => (typeof v === "string" ? v.slice(0, 16) : "");
  return {
    totalPagesRead: num(data.totalPagesRead),
    totalChaptersRead: num(data.totalChaptersRead),
    pagesOnBestDay: num(data.pagesOnBestDay),
    longestStreakDays: num(data.longestStreakDays),
    currentStreakDays: num(data.currentStreakDays),
    pagesToday: num(data.pagesToday),
    pagesTodayDay: str(data.pagesTodayDay),
    lastActiveDay: str(data.lastActiveDay),
    updatedAt: num(data.updatedAt),
    evidencePagesBaseline: num(data.evidencePagesBaseline),
    evidenceChaptersBaseline: num(data.evidenceChaptersBaseline),
  };
}

export function metricValue(metric: AchievementMetric, metrics: AchievementMetricsState): number {
  switch (metric) {
    case "TOTAL_PAGES": return metrics.totalPagesRead;
    case "TOTAL_CHAPTERS": return metrics.totalChaptersRead;
    case "PAGES_IN_DAY": return metrics.pagesOnBestDay;
    case "STREAK_DAYS": return metrics.longestStreakDays;
  }
}

/** UTC calendar day ("yyyy-mm-dd") containing `nowMs`. */
export function isoDay(nowMs: number): string {
  return new Date(nowMs).toISOString().slice(0, 10);
}

function previousIsoDay(day: string): string {
  const ms = Date.parse(`${day}T00:00:00.000Z`);
  return Number.isFinite(ms) ? isoDay(ms - MS_PER_DAY) : "";
}

/**
 * Pure event application: PAGE_READ adds a bounded batch of pages,
 * CHAPTER_READ adds one finished chapter. Both count as activity for the
 * streak run. Day boundaries are evaluated server-side (UTC), never from
 * client-supplied timestamps.
 */
export function applyEventToMetrics(
  base: AchievementMetricsState,
  event: "PAGE_READ" | "CHAPTER_READ",
  count: number,
  nowMs: number,
): AchievementMetricsState {
  const next: AchievementMetricsState = { ...base, updatedAt: nowMs };
  const day = isoDay(nowMs);
  if (event === "PAGE_READ") {
    next.totalPagesRead += count;
    if (next.pagesTodayDay === day) {
      next.pagesToday += count;
    } else {
      next.pagesTodayDay = day;
      next.pagesToday = count;
    }
    if (next.pagesToday > next.pagesOnBestDay) next.pagesOnBestDay = next.pagesToday;
  } else {
    next.totalChaptersRead += 1;
  }
  if (next.lastActiveDay !== day) {
    next.currentStreakDays = next.lastActiveDay === previousIsoDay(day) ? next.currentStreakDays + 1 : 1;
    if (next.currentStreakDays > next.longestStreakDays) next.longestStreakDays = next.currentStreakDays;
    next.lastActiveDay = day;
  }
  return next;
}

/**
 * Badge tiers mirror the deleted client `calculateBadge` exactly (the seven
 * values are allow-listed in firestore.rules `validProfileStrings`), now
 * evaluated server-side from server counters + server awards.
 */
export function badgeForMetrics(metrics: AchievementMetricsState, unlockedCount: number): string {
  if (metrics.totalChaptersRead >= 1000 || unlockedCount >= 6) return "Pirate King";
  if (metrics.totalChaptersRead >= 400 || unlockedCount >= 5) return "Avid Reader";
  if (metrics.totalChaptersRead >= 150 || unlockedCount >= 4) return "Shonen Specialist";
  if (metrics.totalChaptersRead >= 50 || unlockedCount >= 3) return "Manga Enthusiast";
  if (metrics.totalChaptersRead >= 10 || unlockedCount >= 2) return "Chapter Hunter";
  if (metrics.totalPagesRead >= 50) return "Page Turner";
  return "Beginner";
}

/** Length of the consecutive-day run ending at the largest activity bucket. */
function currentRunFromStats(stats: UserReadingStats): number {
  // Union both maps so a chapter-only day still counts as activity.
  const all = [...new Set([...stats.pagesByDay.keys(), ...stats.chaptersByDay.keys()])].sort((a, b) => a - b);
  if (all.length === 0) return 0;
  let run = 1;
  for (let i = all.length - 1; i > 0; i--) {
    if (all[i] === all[i - 1] + 1) run += 1;
    else break;
  }
  return run;
}

/**
 * One-time seeding from the server-verified reading evidence
 * (`users/{uid}/preferences/reading_positions_*`, the same source the fleet
 * KPI recompute uses). This is a FLOOR, not a migration: positions exist only
 * for named users whose client synced them, page counts are Σ currentPage per
 * chapter (pages reached, not page views), and the client's forgeable
 * DataStore/Firestore counters are deliberately NOT read.
 */
export function seedMetricsFromStats(stats: UserReadingStats, nowMs: number): AchievementMetricsState {
  const todayBucket = Math.floor(nowMs / MS_PER_DAY);
  const todayPages = stats.pagesByDay.get(todayBucket) ?? 0;
  return {
    totalPagesRead: stats.pagesRead,
    totalChaptersRead: stats.chaptersRead,
    pagesOnBestDay: stats.pagesOnBestDay,
    longestStreakDays: stats.longestStreak,
    currentStreakDays: currentRunFromStats(stats),
    pagesToday: todayPages,
    pagesTodayDay: todayPages > 0 ? isoDay(todayBucket * MS_PER_DAY) : "",
    lastActiveDay: stats.lastActivityAt > 0 ? isoDay(Math.floor(stats.lastActivityAt / MS_PER_DAY) * MS_PER_DAY) : "",
    updatedAt: nowMs,
    evidencePagesBaseline: stats.pagesRead,
    evidenceChaptersBaseline: stats.chaptersRead,
  };
}

/**
 * SEC-05 Phase 2 per-entry evidence sanity bound (audit-25 bundle
 * Item 3): one chapter's evidence contribution is clamped to this many
 * pages. Real chapters are far below it (a long chapter runs to a few
 * hundred pages at most), so 2000 is a generous 4–10× headroom that
 * leaves sane data byte-identical while stopping a single forged entry
 * (`currentPage: 999999`) from saturating the evidence total — and with
 * it the clamp ceiling — in one write.
 */
export const MAX_EVIDENCE_PAGES_PER_CHAPTER = 2000;

/**
 * Load one user's reading-position entries from their preferences
 * subcollection (bounded) and recompute their stats for seeding. Returns
 * null when the user has no synced positions (seed from zero instead).
 */
export async function loadSeedMetrics(db: Firestore, uid: string, nowMs: number): Promise<AchievementMetricsState> {
  try {
    const snap = await db.collection("users").doc(uid).collection("preferences").limit(100).get();
    const entries = [];
    const seen = new Set<string>();
    for (const doc of snap.docs) {
      if (!doc.id.startsWith(POSITION_CHUNK_PREFIX)) continue;
      const data = doc.data() ?? {};
      for (const value of Object.values(data)) {
        const entry = toPositionEntry(value);
        if (!entry) continue;
        // Item 3 sanity: toPositionEntry already drops non-string
        // mangaId / non-finite chapterNumber shapes; re-guard here so the
        // evidence derivation never sums an unshape-checked entry, and
        // clamp the page contribution (negative/non-finite dropped by
        // the finite+floor handling below — sane data is unchanged).
        if (typeof entry.mangaId !== "string" || !entry.mangaId) continue;
        if (!Number.isFinite(entry.chapterNumber) || !Number.isFinite(entry.currentPage)) continue;
        const saneEntry = {
          ...entry,
          currentPage: Math.min(Math.max(entry.currentPage, 0), MAX_EVIDENCE_PAGES_PER_CHAPTER),
        };
        const key = `${saneEntry.mangaId}_${saneEntry.chapterNumber}`;
        if (seen.has(key)) continue;
        seen.add(key);
        entries.push(saneEntry);
      }
    }
    if (entries.length === 0) return { ...EMPTY_METRICS, updatedAt: nowMs };
    return seedMetricsFromStats(computeUserStats(uid, entries), nowMs);
  } catch {
    return { ...EMPTY_METRICS, updatedAt: nowMs };
  }
}

// ─── SEC-05 Phase 2 evidence clamp (audit-25 Slice B) ────────────────────────

/**
 * Server-observed reading evidence for one user, derived exactly the way
 * first-event seeding derives it: Σ currentPage over distinct chapters in
 * `reading_positions_*` (pages) and the distinct chapter-entry count
 * (chapters). Named `loadSeedMetrics` reuse keeps ONE derivation; the
 * Phase-2 caller runs it on EVERY event (one bounded preferences scan —
 * the chunk count is small), not only at seeding.
 */
export interface EvidenceTotals {
  pages: number;
  chapters: number;
}

export async function loadEvidenceTotals(
  db: Firestore,
  uid: string,
  nowMs: number,
): Promise<EvidenceTotals> {
  const seeded = await loadSeedMetrics(db, uid, nowMs);
  return { pages: seeded.totalPagesRead, chapters: seeded.totalChaptersRead };
}

/**
 * Slack above the evidence total, cumulative (never per-request):
 *   pages    = max(100, ceil(evidencePages / 2))
 *   chapters = max(10,  ceil(evidenceChapters / 2))
 * Rationale: legit PAGE_READ counts every page VIEW (re-reads included)
 * while evidence counts each chapter's max page reached ONCE, and synced
 * positions can lag the events endpoint (batching, ordering). A 50%
 * margin plus a fixed floor (100 pages / 10 chapters — the size of the
 * `bookworm` / first-chapter awards) absorbs that lag and ordinary
 * re-reading for synced users, while a zero-evidence account can never
 * bank more than the floor no matter how many requests it sends: the
 * allowance is against the LIFETIME total, so spamming does not renew it.
 * Trade-off accepted: a heavy re-reader (views ≫ max-page sums) will be
 * under-counted once claims pass evidence + slack — integrity over
 * exactness for a cosmetic counter.
 */
export const EVIDENCE_PAGE_SLACK_FLOOR = 100;
export const EVIDENCE_CHAPTER_SLACK_FLOOR = 10;

export interface ClaimClamp {
  /** Units of the claim that may be credited (0..claimed). */
  granted: number;
  /** Cumulative lifetime ceiling for this metric: evidence + slack. */
  allowedTotal: number;
  /** Evidence total the ceiling was derived from. */
  evidenceTotal: number;
  slack: number;
}

/**
 * SEC-05 Phase 2: clamp a client-claimed delta to server-observed
 * evidence. The metrics doc's lifetime total IS the consumed baseline
 * (seed floor + everything granted so far; the stored
 * evidence*Baseline fields record what the evidence total was at the
 * last grant for audit), so:
 *   headroom = max(0, evidence + slack - lifetimeTotal)
 *   granted  = min(claimed, headroom)
 * A pre-Phase-2 doc whose total already exceeds the ceiling simply gets
 * headroom 0 until its evidence grows — no migration needed. Metrics
 * with no evidence derivation (streaks/daily buckets are computed from
 * credited events only, see the route) are not clamped directly; they
 * can only move when a clamped-positive amount is credited.
 */
export function clampClaimToEvidence(
  base: AchievementMetricsState,
  event: "PAGE_READ" | "CHAPTER_READ",
  claimed: number,
  evidence: EvidenceTotals,
): ClaimClamp {
  if (event === "PAGE_READ") {
    const slack = Math.max(EVIDENCE_PAGE_SLACK_FLOOR, Math.ceil(evidence.pages / 2));
    const allowedTotal = evidence.pages + slack;
    const headroom = Math.max(0, allowedTotal - base.totalPagesRead);
    return { granted: Math.min(claimed, headroom), allowedTotal, evidenceTotal: evidence.pages, slack };
  }
  const slack = Math.max(EVIDENCE_CHAPTER_SLACK_FLOOR, Math.ceil(evidence.chapters / 2));
  const allowedTotal = evidence.chapters + slack;
  const headroom = Math.max(0, allowedTotal - base.totalChaptersRead);
  return { granted: Math.min(claimed, headroom), allowedTotal, evidenceTotal: evidence.chapters, slack };
}

/** Read every stored definition (invalid docs skipped), order-sorted. */
export async function loadStoredDefinitions(db: Firestore): Promise<AchievementDefinitionDoc[]> {
  const snap = await db.collection("achievementDefinitions").limit(200).get();
  const definitions = snap.docs
    .map((doc) => parseDefinitionDoc(doc.id, doc.data() as Record<string, unknown>))
    .filter((d): d is AchievementDefinitionDoc => d !== null)
    .sort((a, b) => a.order - b.order || a.id.localeCompare(b.id));
  return definitions;
}

/**
 * Effective definitions for evaluation/display: stored docs when the admin
 * has seeded the collection, otherwise the legacy defaults (so awards keep
 * working before the dashboard seed step). Inactive docs are excluded.
 */
export async function loadEffectiveDefinitions(db: Firestore): Promise<{
  definitions: AchievementDefinitionDoc[];
  seeded: boolean;
}> {
  const stored = await loadStoredDefinitions(db);
  if (stored.length === 0) {
    return { definitions: DEFAULT_DEFINITIONS.filter((d) => d.isActive).map((d) => ({ ...d })), seeded: false };
  }
  return { definitions: stored.filter((d) => d.isActive), seeded: true };
}
