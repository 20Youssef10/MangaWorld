# `example-wasm/` — wasm-kind TEMPLATE (not a real source)

This folder is the reference template for `engine: "wasm"` plugins. It is
**never promoted as-is**: `example.com` is not a manga site, and the payload
is a spike guest (see provenance below), not a source implementation. Copy it
as the starting point for a real wasm source, then follow the publish flow
below (same human sign-off gate as descriptors and scripts).

Files:

- `plugin.json` — unsigned template. `wasmSha256` and `signature` are
  placeholders completed at sign time (`COMPUTE_AT_PROMOTE_SEE_README` /
  `ADDED_AT_SIGN_STEP_SEE_README`, exactly as `example-script/` does it).
  The private key is held only in offline custody per
  `dashboard/lib/plugin-keys.ts` — never in any environment variable, never
  committed. `logo` ships `null` (logo pinning is a later slice).
- `source.wasm` — **provenance:** a byte copy of the app spike guest
  `app/src/test/resources/wasmspike/spike-guest.wasm` (the uncommitted
  Chicory/WAMR spike harness guest, `guest-lib.rs` alongside it in the app
  test resources; SHA-256 at copy time:
  `fb33ba2b5c4b35ff18a126900558fbfa3e55f838b4d5fd9fd3d36b6d193e00af`,
  8272 bytes). It exists so the wasm signing/verification tooling has a real
  binary to pin, cap and hash in tests. It is a **template fixture, NOT a
  publishable plugin** — its entries are spike probes (echo/hash, a
  manonga-shaped parse, an infinite-loop probe), not a manga source.

## Publish checklist (wasm kind)

1. **Stage**: copy this folder to `_incoming/<id>/` (or `_incoming/<id>/v<n>/`),
   retarget `baseUrl` + `allowedHosts` (literal hosts only, no wildcards in
   v1) + `names`, set `minAppVersion` to the first wasm-capable app version,
   and replace `source.wasm` with the real guest build.
2. **CI validates**: schema + semantics, Ed25519 signature against the pinned
   `official-1` key, `source.wasm` byte cap (512 KiB — `WASM_MAX_BYTES`,
   freeze Q1, provisional twin of `SCRIPT_MAX_BYTES`), fixture smoke through
   the real wasm engine on device/JVM as applicable.
3. **Hash**: the signer computes `wasmSha256` from the `--wasm` bytes and
   injects it (a staged placeholder is replaced; a disagreeing pin is a hard
   refusal). The app re-checks this at download AND at install AND at
   boot-resume — a mismatch anywhere fails closed.
4. **Human reviewer approves** (CI passing is necessary but NOT sufficient).
5. **Sign + verify (offline)**:
   `python3 dashboard/scripts/sign-plugin.py --selftest` first, then
   `python3 dashboard/scripts/sign-plugin.py --manifest <plugin.json> --wasm <source.wasm> --key <PRIVATE_KEY.b64> --out <plugin.json>`.
   `--wasm` on a non-wasm manifest, `--js` on a wasm manifest, a missing
   `--wasm` payload, a mismatched pin, an oversized payload, a future
   `issuedAt`, or a key that does not derive the pinned public key all
   refuse **before anything is written**. Batch signing is available via
   `dashboard/scripts/sign-plugins-batch.py` (dry-run by default).
6. **Promote**: `python3 dashboard/scripts/sign-plugin.py --promote <id>`
   copies the signed `plugin.json` + `source.wasm` byte-for-byte into
   `dashboard/public/plugins/<id>/v<version>/`, refusing to overwrite an
   existing version dir. Then move the superseded version to
   `dashboard/plugins/_archive/<id>/` and bump `public/plugins/index.json`
   (`version` + `kind: "wasm"` + `updatedAt`) — or let the batch wrapper's
   `--apply` do the promote + index bump (it never deploys).
7. **Deploy** is a separate, deliberate human step (`vercel --prod` from
   `dashboard/`; git auto-deploy is off). The batch wrapper never deploys.
8. **Rollback**: re-publish a previously signed archived version (manifest +
   `source.wasm` together — they are pinned to each other by `wasmSha256`);
   the app transactionally re-points its local active-version pointer.
   Downgrades to never-signed bytes are refused on-device.

## Rules (wasm-specific, on top of the descriptor rules)

- `wasmApi` must be supported by the app (`1` today); anything else is
  `INCOMPATIBLE` at the compat gate, not a schema error. `wasmApi` is
  wasm-only, `bridgeApi`/`scriptSha256` are script-only, and `wasmSha256`
  is wasm-only — the app parser fails closed on any cross-placement, and
  the signer mirrors those pairing rules exactly.
- `config` must be `{}` for wasm (the app's config whitelist for wasm is
  empty) — engine deviations for wasm live in code, not config. (The signer
  schema deliberately does not mirror the config-key whitelist, as with
  script/descriptor engines; the app remains the authority there.)
- `source.wasm` is capped at 512 KiB (`WASM_MAX_BYTES`, freeze Q1
  provisional) at sign time, at promote time, in `--check-published`, in
  the deployed-distribution verifier, and on device.
