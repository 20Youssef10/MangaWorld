/**
 * Source plugin trust pins (mirror of the app's `PluginTrust`).
 *
 * PUBLIC halves only — safe to commit. Signing is offline: the private
 * signing key is never stored in any environment variable (it was removed
 * from Vercel on 2026-10-18) and lives only in the gitignored offline
 * custody copy under `tmp/secrets/`. Never add private key material here.
 *
 * The publish pipeline (Phase 2B) signs canonical `plugin.json` bytes with the
 * private key, then independently verifies with the public pin below before
 * promoting — same wire format the app verifies with Tink.
 */
export const PLUGIN_SIGNING_KEY_ID = "official-1";

/** Raw 32-byte Ed25519 public key, base64. */
export const PLUGIN_SIGNING_PUBLIC_KEY_B64 =
  "o01gRyLfjV9Zxuo8rOxYB/kdMvPt9mLHbv/tKN9k9FM=";

/**
 * Wave-1F (FE-05/FE-06) CONTROL key — capability-separated from the
 * manifest signing key above. `official-2` signs ONLY signed kill-switch
 * envelopes and key-revocation payloads; the app verifier rejects
 * `official-2`-signed manifests (`ManifestParser`) and rejects
 * `official-1`-signed control payloads. Generated 2026-12-15 (D5
 * ceremony); private half lives ONLY in the gitignored offline custody
 * copy `tmp/secrets/plugin-signing-official-2/` — never in Vercel env,
 * never in git. Public half only here, as above.
 */
export const PLUGIN_CONTROL_KEY_ID = "official-2";

/** Raw 32-byte Ed25519 public key, base64 (mirror of `PluginTrust.OFFICIAL2_PUBLIC_KEY_B64`). */
export const PLUGIN_CONTROL_PUBLIC_KEY_B64 =
  "MlUrv3qvorZ1gpGU6yFBcm3Ai2WhJ9TpkD6PyYbPGsQ=";

/** Firebase Remote Config transport key for cross-signed rotation announcements. */
export const PLUGIN_ROTATION_RC_KEY = "plugin_key_rotation";

/** Firebase Remote Config transport key for the control-signed kill-switch envelope (Wave-1F dual-read; legacy `plugin_kill_switch` is never reshaped). */
export const PLUGIN_KILL_SWITCH_SIGNED_RC_KEY = "plugin_kill_switch_signed";

/** Firebase Remote Config transport key for control-signed key-revocation payloads (Wave-1F). */
export const PLUGIN_KEY_REVOCATION_RC_KEY = "plugin_key_revocation_signed";
