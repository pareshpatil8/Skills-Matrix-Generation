# Security scans (T57)

Run 2026-12-04 in the build container on code at base `bab3d0a` (486 commits). Scripts: `scripts/security/` (`secrets.sh`, `sbom.sh`, `cve.sh`, `zap.sh`; shared `common.sh`, `gitleaks.toml`). Output goes to `target/security/` (git-ignored). Docker is required for gitleaks, Trivy and ZAP. No script takes or prints a secret.

**Result: 0 Critical, 0 High, 0 unresolved findings of any severity above Medium/Low.** The one Medium (missing CSP, ZAP 10038) was fixed in T63; the rest are justified below.

## 1. Tools and what ran

| Check | Tool (version: latest at run) | Ran | Result |
|---|---|---|---|
| Secret scan, full git history | gitleaks (`zricethezav/gitleaks`) | yes | 20 raw findings, all false positives, allowlisted; 0 after allowlist |
| SBOM Maven | CycloneDX Maven plugin 2.9.1 (CLI, no pom change), runtime scope | yes | 112 components |
| SBOM npm | `npm sbom` (lockfile, 567 components incl. build tooling) | yes | see note |
| CVE, Maven | Trivy `sbom` on the CycloneDX file | yes | 0 vulnerabilities |
| CVE, npm | Trivy `sbom` + `npm audit` | yes | 5 Moderate, 0 High/Critical, all build-time (section 3) |
| ZAP baseline | `zaproxy/zap-stable`, unauthenticated, jar with `dev` profile | yes | 0 FAIL; 1 Medium, 1 Low, 2 Info |

Not run: OWASP dependency-check and Grype (NVD `nvd.nist.gov` and `services.nvd.nist.gov`, `grype.anchore.io`, `api.osv.dev`, `ossindex.sonatype.org` are blocked by the container proxy); Trivy's default DB on `ghcr.io` is blocked too, so the DB came from `mirror.gcr.io/aquasec/trivy-db:2` (Trivy DB, same content). Trivy detection was proven with a log4j-core 2.14.1 canary SBOM (CVE-2021-44228 reported). Not run: authenticated ZAP scan and ZAP active scan (see section 4). Image/OS-package scanning of a container image: no image is built by this repo.

Note: `npm sbom --omit=dev` drops `@angular/core` and `@angular/common` (npm bug seen with this lockfile), so the full lockfile is scanned. The Maven SBOM excludes test scope and `tools/taskctl` is a build-time module.

## 2. Secret scan

20 findings, all rule `generic-api-key`, none a credential:
- `contracts/gitlab/**`, `contracts/sonarqube/**` (14): verbatim vendor documentation examples (UUID `Idempotency-Key`, Sonar issue/analysis keys, the GitLab docs sample `runners_token`); provenance in `contracts/gitlab/README.md`.
- `WebhookFixtures.java`, `SourceConnectionTesterTest.java` (3 history entries): literal test constants (`whsec-0123456789-abcdef`, `tok-SECRET-123`).
- `docs/execution/wip/*.patch` (3): snapshots of the same fixtures.

`scripts/security/gitleaks.toml` allowlists exactly `^contracts/`, `^backend/*/src/test/` and `^docs/execution/wip/`. Rerun with the allowlist: "no leaks found". Findings are written redacted. No production path (`src/main`, `deploy/`, `docs/runbooks`) has a finding. Any real credential in these allowlisted paths would be missed: keep fixtures synthetic.

## 3. SBOM / CVE

Maven: 0 known vulnerabilities across 112 runtime components (Spring Boot 4.2.0 BOM, Jackson 3.1.8, PDFBox 3.0.8, springdoc 3.2.1 and transitive).

npm (`npm audit`, 0 prod-dependency findings; Trivy 6 Medium, same packages):

| Package | Severity | Path | Disposition |
|---|---|---|---|
| minimatch (GHSA-g3hv-75wg-m249, GHSA-c859-jr93-m5j4) | Moderate | `@stryker-mutator/core` (dev) | Not exploitable: mutation-test tool, runs on developer/CI hosts on repo-controlled globs, never shipped; no fix upstream |
| qs (4 advisories) via `typed-rest-client` | Moderate | build tooling (dev) | Not shipped; DoS needs attacker-controlled input to a CLI tool; `npm audit fix` available, not applied (lockfile churn under the gate for no runtime effect) |

`npm audit --omit=dev` reports 0 vulnerabilities (11 prod packages).

## 4. ZAP baseline

Target: `http://localhost:18080` (packaged jar, `dev` profile, throwaway H2). Spider found 7 URLs (SPA shell, assets, robots/sitemap 404). 58 rules passed, 0 FAIL.

| Alert | Risk | Disposition |
|---|---|---|
| CSP header not set (10038) | Medium | **Fixed (T63).** `SecurityConfig.CSP` sends `default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; font-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'` on every response. `'unsafe-inline'` is for styles only: with `style-src 'self'` Chromium blocked 3 inline styles (Angular injects component styles as `<style>` elements at runtime); scripts stay strict. Verified: `SecurityTest.strictContentSecurityPolicyOnApiAndSpaResponses` (API, health, SPA routes and index); Playwright Chromium against the built SPA (`npm run build`) served by the dev-profile app: login page and the UI-16 page after login as the bootstrap admin, 0 CSP console violations, 0 page errors, 0 failed requests. Only those two pages were loaded; other pages and a real GitLab/Sonar-fed session were not. ZAP was not re-run after the fix |
| Cookie No HttpOnly (`XSRF-TOKEN`) | Low | By design: the SPA must read it (`CookieCsrfTokenRepository.withHttpOnlyFalse`, `SecurityConfig:73`); the session cookie is HttpOnly, Secure, SameSite=Strict. The XSRF cookie is Secure and SameSite=Strict |
| Modern Web Application, Session Management Response Identified | Info | None needed |

Also probed by hand (unauthenticated): `/v3/api-docs`, `/actuator/env`, `/actuator/heapdump`, `/api/v1/system/info` all 401; only `/actuator/health` is public. Limits: the baseline is passive and unauthenticated, so authenticated endpoints and active attacks (injection, authorization bypass) are not covered by ZAP; they rest on `security/SecurityTest` and the R-series reviews. TLS and HSTS cannot be judged on plain HTTP in dev; verify behind the real TLS terminator with `zap.sh` (`ZAP_TARGET`) or `scripts/smoke/`.

## 5. Re-run

`scripts/security/secrets.sh`, `sbom.sh` then `cve.sh` (exit 1 on any High/Critical), `zap.sh`. Behind a proxy export `HTTPS_PROXY` and `SSL_CERT_FILE`; they are forwarded to containers. Override the Trivy DB with `TRIVY_DB_REPOSITORY` where `ghcr.io` is reachable.
