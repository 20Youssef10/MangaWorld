// Real lint: native flat config (Next 16 ships eslint-config-next as flat
// configs only — the Next 15 legacy-compat bridge is gone upstream and
// must not be reintroduced).
// `npm run lint` enforces it; Vercel builds keep `ignoreDuringBuilds`
// until the remaining `any`-debt is typed (F6).
import nextVitals from "eslint-config-next/core-web-vitals";

const config = [
  { ignores: [".next/**", "out/**", "build/**", "next-env.d.ts"] },
  ...nextVitals,
];

export default config;
