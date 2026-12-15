#!/usr/bin/env node
/**
 * FB-01 backfill (owner decision D1: BACKFILL FIRST, then fail-closed).
 *
 * Legacy accounts predate `publicProfiles`; under the old rules a missing
 * profile doc/flag read as PUBLIC. The rules now fail closed (missing doc
 * or missing flag = private), so every Auth account that lacks a
 * `publicProfiles/{uid}` doc first gets an explicit all-private flags doc:
 *
 *   { isPublic: false, showLibraryPublic: false, showListsPublic: false }
 *
 * Safety properties:
 *   - Default is DRY-RUN (reads only). Writes happen only with --apply.
 *   - Writes use batch `create()` — a profile that appears between the
 *     existence check and the commit is never overwritten (the create
 *     fails ALREADY_EXISTS and is counted as skipped, never clobbered).
 *   - Only Auth accounts are enumerated (auth.listUsers, paginated); only
 *     uids with NO profile doc are written, and only false flags are ever
 *     written. Existing profiles — public or private — are untouched.
 *   - Idempotent: a re-run finds the backfilled docs and writes nothing.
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
  const unknown = args.filter((a) => a !== "--apply" && a !== "--dry-run");
  if (unknown.length > 0) {
    console.error("usage: node scripts/backfill-public-profiles.mjs [--apply|--dry-run]");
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

  let authUsers = 0;
  let existingProfiles = 0;
  const missingRefs = [];

  let pageToken;
  do {
    const page = await auth.listUsers(PAGE_SIZE, pageToken);
    pageToken = page.pageToken;
    authUsers += page.users.length;
    const refs = page.users.map((u) => db.doc(`publicProfiles/${u.uid}`));
    for (let i = 0; i < refs.length; i += BATCH_SIZE) {
      const snaps = await db.getAll(...refs.slice(i, i + BATCH_SIZE));
      snaps.forEach((snap) => {
        if (snap.exists) existingProfiles++;
        else missingRefs.push(snap.ref);
      });
    }
  } while (pageToken);

  let written = 0;
  let skippedExistingAtWrite = 0;
  let failed = 0;

  if (apply) {
    for (let i = 0; i < missingRefs.length; i += BATCH_SIZE) {
      const chunk = missingRefs.slice(i, i + BATCH_SIZE);
      const batch = db.batch();
      chunk.forEach((ref) => batch.create(ref, PRIVATE_FLAGS));
      try {
        await batch.commit();
        written += chunk.length;
      } catch {
        // One raced create fails the whole batch commit. Retry per-doc so
        // the rest of the chunk still lands; raced docs count as skipped.
        for (const ref of chunk) {
          try {
            await ref.create(PRIVATE_FLAGS);
            written++;
          } catch (err) {
            if (isAlreadyExists(err)) skippedExistingAtWrite++;
            else failed++;
          }
        }
      }
    }
  }

  console.log(JSON.stringify({
    mode: apply ? "apply" : "dry-run",
    authUsers,
    existingProfiles,
    missingProfiles: missingRefs.length,
    written,
    skippedExistingAtWrite,
    failed,
  }));
  if (!apply && missingRefs.length > 0) {
    console.log("Dry run only — re-run with --apply to write the missing private profile docs.");
  }
  if (failed > 0) process.exitCode = 1;
}

main().catch((err) => {
  // Counts/code only: error messages can embed uids or credential fragments.
  console.error(`backfill-public-profiles failed: code=${err?.code ?? "unknown"}`);
  process.exit(1);
});
