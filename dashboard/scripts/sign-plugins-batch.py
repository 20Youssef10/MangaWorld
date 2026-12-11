#!/usr/bin/env python3
"""Batch sign/promote wrapper around `sign-plugin.py` (Train A slice 5).

Signs and (with --apply) promotes a batch of staged plugin candidates using
the signer's own gates — this wrapper never re-implements signing: every
sign/promote is a subprocess call to `sign-plugin.py`, and the dry-run
promote-equivalent checks call the signer's own verify functions. It NEVER
deploys (no `vercel` invocation anywhere in this file); deployment stays the
deliberate human step from `dashboard/`.

Input shape (one positional TARGET argument):

  * Directory — a staging root in the `_incoming` layout:
    `<root>/<id>/plugin.json` (flat) or `<root>/<id>/v<n>/plugin.json`
    (versioned; preferred when both exist, mirroring the signer's
    `resolve_staging_dir`, with a note) containing `plugin.json` plus
    `source.js`/`source.wasm` siblings as the engine requires. Subdirs
    without a `plugin.json` are skipped. Multiple versioned dirs for one id
    are ambiguous and abort the batch before any write.

  * JSON list file — `[{"id": ..., "version": ..., "manifest": "<path>",
    "js": "<path>", "wasm": "<path>"}, ...]`. Only `manifest` is required;
    `id`/`version` are cross-checked against the manifest when present, and
    `js`/`wasm` default to the sibling `source.js`/`source.wasm` next to the
    manifest. Relative paths resolve against the cwd, then the repo root.

Modes:

  * Default (dry-run): `--selftest` once, then per candidate: sign IN PLACE
    in staging via the signer's `--out <manifest>` (the only place the
    signer writes; a refused gate writes nothing), verify the signed bytes
    with the signer's functions (`verify_payload` + pin checks + the
    refuse-overwrite target check — the same checks `--promote` runs), and
    print the planned `index.json` edits. When the staging root is the
    canonical `dashboard/plugins/_incoming`, the real
    `sign-plugin.py --promote <id> --dry-run` subprocess is run as well.
    Nothing live is written: no `public/` copies, no index edits.

  * `--apply`: restricted to canonical staging candidates (every candidate
    must live under `dashboard/plugins/_incoming`; arbitrary roots are
    refused before any write — use dry-run for those). Pre-flights every
    target version dir (refuse-overwrite for the whole batch), runs
    `--selftest`, then signs + promotes each candidate via subprocess,
    stopping at the first failure with `index.json` still untouched
    (already-promoted candidates remain as orphan public dirs, which
    `--check-published` ignores; re-running after fixing the failure is
    safe because promote refuses existing version dirs). The index bump is
    written LAST and atomically (temp file + `os.replace` in the same
    directory): existing entries update in place, new ids append in
    candidate order, one `updatedAt` for the batch.

Usage:
  python3 dashboard/scripts/sign-plugins-batch.py <staging-root|list.json> [--apply]
      [--key <PRIVATE_KEY.b64>]

The signing key is loaded only by the signer subprocess (default:
`tmp/secrets/plugin-signing-official-1/PRIVATE_KEY.b64` under the repo root,
the offline custody copy — never an env var). This wrapper prints key paths
and public hashes only, never key material.
"""

import argparse
import importlib.util
import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone

REPO = os.path.normpath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
)
SIGNER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sign-plugin.py")
STAGING_DIR = os.path.join(REPO, "dashboard", "plugins", "_incoming")
DIST_DIR = os.path.join(REPO, "dashboard", "public", "plugins")
INDEX_PATH = os.path.join(DIST_DIR, "index.json")
# Mirror of the distribution host the signer asserts (checkManifestUrl host).
DIST_HOST = "mangaworld-admin.vercel.app"
DEFAULT_KEY = os.path.join(
    REPO, "tmp", "secrets", "plugin-signing-official-1", "PRIVATE_KEY.b64"
)
VERSION_DIR_RE = re.compile(r"^v(\d+)$")


def load_signer():
    """Import `sign-plugin.py` (hyphenated filename → importlib), as the
    deployed verifier does — reuse, never re-implement, JCS/Ed25519/pin rules."""
    spec = importlib.util.spec_from_file_location("sign_plugin", SIGNER)
    if spec is None or spec.loader is None:
        raise SystemExit("cannot load sign-plugin.py from %s" % SIGNER)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def rel(path):
    try:
        return os.path.relpath(path, REPO)
    except ValueError:
        return path


def resolve_path(p):
    """Relative paths resolve against the cwd, then the repo root."""
    if os.path.isabs(p) or os.path.exists(p):
        return os.path.normpath(p)
    cand = os.path.normpath(os.path.join(REPO, p))
    return cand if os.path.exists(cand) else os.path.normpath(p)


def read_manifest_node(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def make_candidate(
    manifest_path, js_path=None, wasm_path=None, expect_id=None, expect_version=None
):
    manifest_path = resolve_path(manifest_path)
    node = read_manifest_node(manifest_path)
    pid, ver, engine = node.get("id"), node.get("version"), node.get("engine")
    if expect_id is not None and expect_id != pid:
        raise ValueError(
            "manifest %s declares id %r but list says %r"
            % (rel(manifest_path), pid, expect_id)
        )
    if expect_version is not None and expect_version != ver:
        raise ValueError(
            "manifest %s declares version %r but list says %r"
            % (rel(manifest_path), ver, expect_version)
        )
    base_dir = os.path.dirname(manifest_path)
    if engine == "script":
        payload = (
            resolve_path(js_path) if js_path else os.path.join(base_dir, "source.js")
        )
        flag, payload_arg = "--js", payload
    elif engine == "wasm":
        payload = (
            resolve_path(wasm_path)
            if wasm_path
            else os.path.join(base_dir, "source.wasm")
        )
        flag, payload_arg = "--wasm", payload
    else:
        payload, flag, payload_arg = None, "--js", "none"
    return {
        "id": pid,
        "version": ver,
        "engine": engine,
        "kind": (
            "script"
            if engine == "script"
            else ("wasm" if engine == "wasm" else "descriptor")
        ),
        "minAppVersion": node.get("minAppVersion"),
        "manifest": manifest_path,
        "dir": base_dir,
        "flag": flag,
        "payload": payload,
        "payload_arg": payload_arg,
    }


def discover_directory(root):
    root = resolve_path(root)
    if not os.path.isdir(root):
        raise SystemExit("batch REFUSED: staging root %s is not a directory" % root)
    candidates = []
    for name in sorted(os.listdir(root)):
        id_dir = os.path.join(root, name)
        if not os.path.isdir(id_dir):
            continue
        flat = os.path.join(id_dir, "plugin.json")
        versioned = sorted(
            d
            for d in os.listdir(id_dir)
            if VERSION_DIR_RE.match(d)
            and os.path.isfile(os.path.join(id_dir, d, "plugin.json"))
        )
        if len(versioned) > 1:
            raise SystemExit(
                "batch REFUSED: ambiguous staging for %r — %s all contain plugin.json; "
                "keep ONE candidate (mirror of resolve_staging_dir)"
                % (name, ", ".join(versioned))
            )
        if versioned:
            chosen = os.path.join(id_dir, versioned[0], "plugin.json")
            if os.path.isfile(flat):
                print(
                    "note: ignoring the flat candidate at %s (versioned %s preferred, as the signer does)"
                    % (rel(flat), versioned[0])
                )
        elif os.path.isfile(flat):
            chosen = flat
        else:
            continue  # fixtures/support dirs without a manifest are not candidates
        candidates.append(make_candidate(chosen))
    return candidates


def discover_json_list(path):
    path = resolve_path(path)
    with open(path, encoding="utf-8") as f:
        items = json.load(f)
    if not isinstance(items, list) or not items:
        raise SystemExit(
            "batch REFUSED: manifest list %s is not a non-empty JSON list" % path
        )
    candidates = []
    for i, item in enumerate(items):
        if not isinstance(item, dict) or "manifest" not in item:
            raise SystemExit("batch REFUSED: list entry %d has no 'manifest' path" % i)
        candidates.append(
            make_candidate(
                item["manifest"],
                js_path=item.get("js"),
                wasm_path=item.get("wasm"),
                expect_id=item.get("id"),
                expect_version=item.get("version"),
            )
        )
    return candidates


def is_canonical_staging(candidate_dir):
    cand = os.path.realpath(candidate_dir)
    root = os.path.realpath(STAGING_DIR)
    return os.path.commonpath([cand, root]) == root


def run_signer(args):
    """One signer subprocess; returns (exit_code, combined_output). Signer
    output carries pin hashes and paths only — never key material."""
    proc = subprocess.run(
        [sys.executable, SIGNER] + args, capture_output=True, text=True
    )
    return proc.returncode, (proc.stdout or "") + (proc.stderr or "")


def sign_candidate(cand, key_path):
    code, out = run_signer(
        [
            "--manifest",
            cand["manifest"],
            cand["flag"],
            cand["payload_arg"],
            "--key",
            key_path,
            "--out",
            cand["manifest"],
        ]
    )
    print(out.rstrip())
    if code != 0:
        raise RuntimeError(
            "signer refused %s v%s (exit %d)" % (cand["id"], cand["version"], code)
        )
    return cand


def verify_signed_candidate(signer, cand):
    """The promote gate's own checks, via signer functions: signature under
    the pin, both-direction pin rules, and refuse-overwrite on the target."""
    pub = signer.load_public_key_b64(signer.DASH_PIN)
    node, _ = signer.verify_payload(cand["manifest"], pub, "staged payload")
    if node["id"] != cand["id"]:
        raise RuntimeError(
            "staged manifest id %r != candidate id %r" % (node["id"], cand["id"])
        )
    signer.check_script_pin(node, cand["dir"], "staged payload")
    signer.check_wasm_pin(node, cand["dir"], "staged payload")
    dst = os.path.join(DIST_DIR, cand["id"], "v%d" % cand["version"])
    if os.path.exists(dst):
        raise RuntimeError(
            "target %s already exists — versions are immutable" % rel(dst)
        )


def planned_index_edit(cand):
    url = "https://%s/plugins/%s/v%d/plugin.json" % (
        DIST_HOST,
        cand["id"],
        cand["version"],
    )
    return (
        "planned index: %s -> version %d kind=%s manifestUrl=%s "
        "(updatedAt set at apply time)"
        % (cand["id"], cand["version"], cand["kind"], url)
    ), url


def load_index():
    with open(INDEX_PATH, encoding="utf-8") as f:
        return json.load(f)


def bump_index(candidates):
    """Index written LAST and atomically (temp file + os.replace)."""
    index = load_index()
    entries = index.get("entries")
    if not isinstance(entries, list):
        raise RuntimeError("index.json entries missing/not a list — refusing to bump")
    by_id = {e.get("id"): e for e in entries if isinstance(e, dict)}
    updated_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    for cand in candidates:
        url = "https://%s/plugins/%s/v%d/plugin.json" % (
            DIST_HOST,
            cand["id"],
            cand["version"],
        )
        if cand["id"] in by_id:
            entry = by_id[cand["id"]]
            entry["version"] = cand["version"]
            entry["kind"] = cand["kind"]
            entry["minAppVersion"] = cand["minAppVersion"]
            entry["manifestUrl"] = url
        else:
            entry = {
                "id": cand["id"],
                "version": cand["version"],
                "kind": cand["kind"],
                "minAppVersion": cand["minAppVersion"],
                "manifestUrl": url,
            }
            entries.append(entry)
            by_id[cand["id"]] = entry
    index["updatedAt"] = updated_at
    tmp = INDEX_PATH + ".tmp-batch"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(json.dumps(index, ensure_ascii=False, indent=2) + "\n")
    os.replace(tmp, INDEX_PATH)
    print("index bumped: %s (updatedAt %s)" % (rel(INDEX_PATH), updated_at))


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="Batch sign/promote staged plugins via sign-plugin.py. "
        "Dry-run by default; never deploys."
    )
    ap.add_argument("target", help="staging-root directory or JSON manifest-list file")
    ap.add_argument(
        "--key",
        default=DEFAULT_KEY,
        help="offline private key path (default: %(default)s)",
    )
    ap.add_argument(
        "--apply",
        action="store_true",
        help="execute sign + promote + index bump (canonical staging only); "
        "without this flag only dry-run staging writes happen",
    )
    args = ap.parse_args(argv)

    if not os.path.isfile(args.key):
        print(
            "batch REFUSED: signing key not found at %s (offline custody path; name only)"
            % args.key
        )
        return 1

    target = resolve_path(args.target)
    if os.path.isdir(target):
        candidates = discover_directory(target)
    elif os.path.isfile(target) and target.endswith(".json"):
        candidates = discover_json_list(target)
    else:
        print(
            "batch REFUSED: target %s is neither a staging directory nor a .json list"
            % target
        )
        return 1
    if not candidates:
        print("batch REFUSED: no staged candidates found under %s" % rel(target))
        return 1

    signer = load_signer()

    if args.apply:
        # Pre-flight everything before any write: canonical staging only,
        # refuse-overwrite on every target, payloads present.
        for cand in candidates:
            if not is_canonical_staging(cand["dir"]):
                print(
                    "batch REFUSED (--apply): candidate %s v%s is not under canonical staging %s; "
                    "dry-run arbitrary roots, apply only _incoming candidates"
                    % (cand["id"], cand["version"], rel(STAGING_DIR))
                )
                return 1
            dst = os.path.join(DIST_DIR, cand["id"], "v%d" % cand["version"])
            if os.path.exists(dst):
                print(
                    "batch REFUSED (--apply): target %s already exists — versions are immutable"
                    % rel(dst)
                )
                return 1
            if cand["payload"] is not None and not os.path.isfile(cand["payload"]):
                print(
                    "batch REFUSED (--apply): %s payload missing at %s"
                    % (cand["id"], rel(cand["payload"]))
                )
                return 1

    code, out = run_signer(["--selftest"])
    print(out.rstrip())
    if code != 0:
        print(
            "batch REFUSED: signer --selftest failed (exit %d) — nothing signed" % code
        )
        return 1

    mode = "APPLY" if args.apply else "DRY-RUN"
    print("batch %s: %d candidate(s)" % (mode, len(candidates)))
    failures = []
    done = []
    for cand in candidates:
        label = "%s v%s (%s)" % (cand["id"], cand["version"], cand["engine"])
        print("--- %s: %s" % (label, rel(cand["manifest"])))
        try:
            sign_candidate(cand, args.key)
            try:
                verify_signed_candidate(signer, cand)
            except SystemExit as ex:
                raise RuntimeError(str(ex).replace("sign-plugin REFUSED: ", ""))
            print("promote-check (signer verify functions): OK for %s" % label)
            if is_canonical_staging(cand["dir"]):
                promo_args = ["--promote", cand["id"]] + (
                    [] if args.apply else ["--dry-run"]
                )
                code, out = run_signer(promo_args)
                print(out.rstrip())
                if code != 0:
                    raise RuntimeError("promote %s failed (exit %d)" % (label, code))
            elif args.apply:
                raise RuntimeError(
                    "internal: non-canonical candidate reached apply promote"
                )
            planned, _url = planned_index_edit(cand)
            print(planned)
            done.append(cand)
        except Exception as ex:
            failures.append("%s: %s" % (label, ex))
            print("FAILED %s: %s" % (label, ex))
            if args.apply:
                print(
                    "batch APPLY stopped at first failure; index.json NOT written "
                    "(already-promoted candidates, if any, are orphan public dirs — "
                    "see report/repair by re-running after the fix is staged)"
                )
                return 1

    if failures:
        print(
            "batch DRY-RUN finished with %d failure(s); nothing live was written:"
            % len(failures)
        )
        for f in failures:
            print("  - %s" % f)
        return 1

    if args.apply:
        bump_index(done)
        print(
            "batch APPLY complete: %d promoted + index bumped. NOT deployed — "
            "deploy remains the separate human `vercel --prod` step." % len(done)
        )
    else:
        print(
            "batch DRY-RUN complete: %d candidate(s) signed in staging and verified; "
            "planned index edits above; nothing live written, nothing deployed."
            % len(done)
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
