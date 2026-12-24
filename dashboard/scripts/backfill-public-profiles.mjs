#!/usr/bin/env node
/**
 * FB-01 backfill (owner decision D1: BACKFILL FIRST, then fail-closed).
 *
 * Legacy NAMED accounts predate `publicProfiles`; under the old rules a
 * missing profile doc/flag read as PUBLIC. The rules now fail closed
 * (missing doc or missing flag = private), so every named Auth account
 * that lacks a `publicProfiles/{uid}` doc first gets an explicit
 * all-private flags doc:
 *
 *   { isPublic: false, showLibraryPublic: false, showListsPublic: false }
 *
 * Anonymous guest sessions are deliberately NOT backfilled (owner
 * decision 2026-12-24): most Auth users are anonymous, guests are not
 * supposed to have profile docs at all (the app only creates them in
 * signed-in flows), and the fail-closed rules already make a missing
 * guest doc private. Anonymous accounts (empty `providerData` on the
 * Auth UserRecord) are counted (`skippedAnonymous`) and never created
 * for. NOTE: the Dec-2026 runs of the pre-correction script blind-created
 * all-private docs for some guest uids too — harmless (every flag false,
 * and fail-closed rules make them private regardless); they are left in
 * place, since deleting them would burn daily read/write quota for no
 * privacy gain.
 *
 * Safety properties:
 *   - Default is DRY-RUN. Writes happen only with --apply.
 *   - Blind-create strategy (2026-12-16 revision): the Firestore free-tier
 *     DAILY READ quota was exhausted, so existence reads (getAll) fail with
 *     RESOURCE_EXHAUSTED while writes still work. Instead of reading, each
 *     named Auth uid gets a per-doc `create()` of the private flags: a doc
 *     that already exists fails ALREADY_EXISTS and is counted as covered —
 *     never overwritten, never clobbered. Coverage proof after --apply,
 *     over NAMED users only: written + alreadyExisting == namedUsers
 *     (missingProfiles=0).
 *   - Only named Auth accounts are enumerated (auth.listUsers, paginated,
 *     anonymous skipped); only false flags are ever written. Existing
 *     profiles — public or private — are untouched (create cannot
 *     overwrite).
 *   - Idempotent: a re-run counts every doc ALREADY_EXISTS and writes 0.
 *   - RESOURCE_EXHAUSTED on a create retries with backoff, then aborts
 *     with counts (safe to re-run; written docs stay written).
 *   - Logs counts only. No uids, emails or error payloads are printed.
 *
 * Usage (from dashboard/):
 *   node scripts/backfill-public-profiles.mjs           # dry run (default)
 *   node scripts/backfill-public-profiles.mjs --apply   # write the missing docs
 *
 * Credentials follow fleet-report.mjs: FIREBASE_SERVICE_ACCOUNT (the whole
 * service-account JSON) from the environment, else the multi-line block in
 * dashboard/.env.local. The PEM carries literal newlines, so the value is
 * read as a string-aware JSON-object BLOCK and raw control characters
 * inside string literals are escaped before parsing (the fleet-report /
 * rc-gate repair). The credential is never printed.
 *
 * Deploy order (load-bearing): run --apply to completion and confirm
 * missingProfiles=0 on a re-run BEFORE deploying the fail-closed
 * firestore.rules. See tmp/review/impl-rules-2026-12-15.md (runbook).
 */
import { readFileSync } from "node:fs";
import { cert, getApps, initializeApp } from "firebase-admin/app";
import { getAuth } from "firebase-admin/auth";
import { getFirestore } from "firebase-admin/firestore";

const PAGE_SIZE = 1000;
const BATCH_SIZE = 400;
/** The ONLY payload this script ever writes: explicit private flags. */
const PRIVATE_FLAGS = Object.freeze({
  isPublic: false,
  showLibraryPublic: false,
  showListsPublic: false,
});

/* ── credential parsing (fleet-report.mjs pattern, condensed) ────────────── */

/** Index just past the `}` closing the JSON object at `start`, or -1. */
function endOfJsonObject(text, start) {
  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let i = start; i < text.length; i++) {
    const ch = text[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === "\\") escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') inString = true;
    else if (ch === "{") depth++;
    else if (ch === "}") {
      depth--;
      if (depth === 0) return i + 1;
    }
  }
  return -1;
}

/** The value of `key` in .env-style text, read as a BLOCK (may span lines). */
function extractBlock(text, key) {
  const re = new RegExp("^[ \\t]*(?:export[ \\t]+)?" + key + "[ \\t]*=", "gm");
  const m = re.exec(text);
  if (!m) return null;
  let i = m.index + m[0].length;
  while (i < text.length && (text[i] === " " || text[i] === "\t")) i++;
  if (text[i] !== "{") {
    const nl = text.indexOf("\n", i);
    return nl === -1 ? text.slice(i) : text.slice(i, nl);
  }
  const end = endOfJsonObject(text, i);
  return end === -1 ? text.slice(i) : text.slice(i, end);
}

/** Escape raw control characters inside JSON string literals (PEM newlines). */
function repairJson(text) {
  let out = "";
  let inString = false;
  let escaped = false;
  for (const ch of text) {
    if (inString) {
      if (escaped) { escaped = false; out += ch; continue; }
      if (ch === "\\") { escaped = true; out += ch; continue; }
      if (ch === '"') { inString = false; out += ch; continue; }
      const code = ch.codePointAt(0);
      if (code < 0x20) {
        out += ch === "\n" ? "\\n" : ch === "\r" ? "\\r" : ch === "\t" ? "\\t"
          : "\\u" + code.toString(16).padStart(4, "0");
        continue;
      }
      out += ch;
      continue;
    }
    if (ch === '"') inString = true;
    out += ch;
  }
  return out;
}

function parseServiceAccount(raw, source) {
  const candidates = [];
  if (typeof raw === "string" && raw.trim()) {
    candidates.push(raw.trim());
    const repaired = repairJson(raw);
    if (repaired !== raw) candidates.push(repaired);
  }
  for (const attempt of candidates) {
    let parsed;
    try {
      parsed = JSON.parse(attempt);
      // Fleet-report parity: a quoted JSON string wrapping the document.
      if (typeof parsed === "string") parsed = JSON.parse(parsed);
    } catch {
      continue;
    }
    if (
      parsed && typeof parsed === "object" && !Array.isArray(parsed)
      && parsed.client_email && parsed.private_key && parsed.project_id
    ) {
      return parsed;
    }
  }
  throw new Error(
    `FIREBASE_SERVICE_ACCOUNT (${source}) is not a valid service-account JSON ` +
    `(expected client_email, private_key and project_id).`
  );
}

function serviceAccount() {
  const fromEnv = process.env.FIREBASE_SERVICE_ACCOUNT;
  if (fromEnv && fromEnv.trim()) {
    const trimmed = fromEnv.trim();
    const block = trimmed.startsWith("{") ? trimmed : extractBlock(fromEnv, "FIREBASE_SERVICE_ACCOUNT");
    return parseServiceAccount(block ?? trimmed, "process.env.FIREBASE_SERVICE_ACCOUNT");
  }
  const file = new URL("../.env.local", import.meta.url);
  let env;
  try {
    env = readFileSync(file, "utf8");
  } catch {
    throw new Error(
      "FIREBASE_SERVICE_ACCOUNT is not set in the environment and " +
      "dashboard/.env.local could not be read. Export the service-account JSON."
    );
  }
  const block = extractBlock(env, "FIREBASE_SERVICE_ACCOUNT");
  if (!block) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT not found in dashboard/.env.local (and not set in the environment).");
  }
  return parseServiceAccount(block, "dashboard/.env.local");
}

/* ── main ─────────────────────────────────────────────────────────────────── */

function isAlreadyExists(err) {
  // gRPC ALREADY_EXISTS (6). The message is matched, never printed: it can
  // carry document paths (uids), and this script logs counts only.
  return String(err?.code) === "6" || /ALREADY_EXISTS/.test(String(err?.message ?? ""));
}

async function main() {
  const args = process.argv.slice(2);
  const skipArg = args.find((a) => a.startsWith("--skip="));
  const skip = skipArg ? Number(skipArg.slice("--skip=".length)) || 0 : 0;
  const unknown = args.filter(
    (a) => a !== "--apply" && a !== "--dry-run" && !a.startsWith("--skip=")
  );
  if (unknown.length > 0 || skip < 0) {
    console.error("usage: node scripts/backfill-public-profiles.mjs [--apply|--dry-run] [--skip=N]");
    process.exitCode = 2;
    return;
  }
  const apply = args.includes("--apply");

  const sa = serviceAccount();
  if (getApps().length === 0) {
    initializeApp({
      credential: cert({
        projectId: sa.project_id,
        clientEmail: sa.client_email,
        privateKey: sa.private_key,
      }),
    });
  }
  const auth = getAuth();
  const db = getFirestore();

  // Enumerate NAMED users only. Anonymous guest sessions have an empty
  // providerData array on the Auth UserRecord (no linked providers —
  // the dashboard's D-7 guest definition); they intentionally have no
  // publicProfiles doc (see header) and are counted, never created for.
  // A missing/non-array providerData (not a real listUsers shape) is
  // treated as NAMED: a wasted create is harmless, skipping a real
  // named user would silently corrupt the completeness metric.
  const namedUids = [];
  let skippedAnonymous = 0;
  let pageToken;
  do {
    const page = await auth.listUsers(PAGE_SIZE, pageToken);
    pageToken = page.pageToken;
    page.users.forEach((u) => {
      if (Array.isArray(u.providerData) && u.providerData.length === 0) {
        skippedAnonymous++;
      } else {
        namedUids.push(u.uid);
      }
    });
  } while (pageToken);
  const namedUsers = namedUids.length;

  if (!apply) {
    // Blind-create cannot prove missingness without reads (and the daily
    // read quota may be exhausted) — dry-run reports the attempt size only.
    console.log(JSON.stringify({
      mode: "dry-run", namedUsers, skippedAnonymous, wouldAttemptCreates: namedUsers,
      note: "named users only (anonymous guests intentionally have no profile docs); blind-create: existing docs count ALREADY_EXISTS, never overwritten",
    }));
    return;
  }

  const isQuota = (err) =>
    String(err?.code) === "8" || /RESOURCE_EXHAUSTED/.test(String(err?.message ?? ""));
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  let written = 0;
  let alreadyExisting = 0;
  let failed = 0;
  // Batched commits (single-doc ref.create() RPCs throttle/hang under
  // quota pressure — measured 2026-12-16; WriteBatch commits stay fast).
  // A batch is atomic: one ALREADY_EXISTS fails the chunk, so split it
  // recursively (batch-of-1 commits in the fallback, never ref.create()).
  async function applyChunk(refs, attempt) {
    if (refs.length === 0) return;
    const batch = db.batch();
    refs.forEach((ref) => batch.create(ref, PRIVATE_FLAGS));
    try {
      await batch.commit();
      written += refs.length;
    } catch (err) {
      if (isAlreadyExists(err)) {
        if (refs.length === 1) {
          alreadyExisting++;
        } else {
          const mid = Math.floor(refs.length / 2);
          await applyChunk(refs.slice(0, mid), 0);
          await applyChunk(refs.slice(mid), 0);
        }
      } else if (isQuota(err) && attempt < 5) {
        await sleep(Math.min(1000 * 2 ** attempt, 30000));
        await applyChunk(refs, attempt + 1);
      } else {
        failed += refs.length;
      }
    }
  }
  // --skip=N: resume offset for quota-throttled runs, indexing the NAMED
  // enumeration (named-user order is stable; a prior run's counts prove
  // the skipped prefix covered). WARNING: --skip values from the
  // pre-correction Dec-2026 runs indexed the ALL-Auth enumeration and do
  // NOT map onto this array — re-runs are idempotent (ALREADY_EXISTS), so
  // resume from --skip=0 rather than reusing an old offset.
  // Pacing between chunks keeps under the per-minute write burst quota.
  const CHUNK = 10;
  for (let i = skip; i < namedUids.length; i += CHUNK) {
    const refs = namedUids.slice(i, i + CHUNK).map((uid) => db.doc(`publicProfiles/${uid}`));
    await applyChunk(refs, 0);
    console.log(JSON.stringify({ progress: Math.min(i + CHUNK, namedUids.length), written, alreadyExisting, failed }));
    await sleep(300);
  }

  console.log(JSON.stringify({
    mode: "apply",
    namedUsers,
    skippedAnonymous,
    skippedPrefix: skip,
    // Coverage over named users = written + alreadyExisting; missingProfiles
    // is the uncovered remainder (namedUsers - skip - written -
    // alreadyExisting == failed; deploy gate: must be 0 before rules deploy).
    missingProfiles: failed,
    written,
    alreadyExisting,
    failed,
  }));
  if (failed > 0) process.exitCode = 1;
}

main().catch((err) => {
  // Counts/code only: error messages can embed uids or credential fragments.
  console.error(`backfill-public-profiles failed: code=${err?.code ?? "unknown"}`);
  process.exit(1);
});
