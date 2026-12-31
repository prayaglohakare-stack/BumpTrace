# BumpTrace

**Evidence-first diagnostics for breaking Java/Maven dependency updates.**

BumpTrace compares pre-update and breaking Maven dependency trees, inspects changed dependency JAR bytecode with **OW2 ASM** (separating relocated/unshaded classes, bridge matches, and superclass-moved methods from unmatched signatures), reproduces builds via **local temporary-copy execution**, runs controlled single-dependency counterfactual reversion experiments with post-patch tree verification, and generates structured JSON + standalone HTML diagnostic reports.

> Built as a focused prototype (`v0.1.0-SNAPSHOT`, not production-ready) for **OpenVerse '26**. Licensed under the [MIT License](LICENSE).

---

BumpTrace is a Maven-focused Java dependency-regression investigation tool. It does not claim support for Gradle, Bazel, or other build systems (future work).

**Primary real-world case study:** `simplelocalize/simplelocalize-cli` (`0a11c04038`) — direct `org.yaml:snakeyaml` `1.24 → 2.0` bump causing `COMPILATION_FAILURE` (`Class<Configuration>` cannot be converted to `LoaderOptions`), `52` unmatched ASM signatures, verified reversion to `1.24` → `CONFIRMED_CAUSE` (see `examples/simplelocalize-cli-0a11c04038/` and `docs/demo/simplelocalize-cli-0a11c04038/`).

**Secondary real-world case study:** `assertj/assertj-guava` (`0968864d08`) — `org.assertj:assertj-core` `3.22.0 → 3.23.0` introduced `net.bytebuddy:byte-buddy:1.12.10` transitively, rejected by Maven Enforcer (`ENFORCER_FAILURE`, not a bytecode compilation error) → `CONFIRMED_CAUSE` on reversion and `TRIGGER_LOCATED` (not a safe fix) on exclusion.

## Current Capabilities

- **Direct & Transitive Dependency Diffing:** Resolves effective dependency trees via `maven-dependency-plugin:3.8.1:tree` (preserving parent POMs, BOMs, properties, and mediation rules) and surfaces **changed, added, and removed** dependencies with scopes and full provenance paths in CLI output, JSON findings, HTML KPI cards, and tables.
- **Relocation- & Hierarchy-Aware OW2 ASM Bytecode Analysis:** Inspects public/protected classes, constructors, methods, and fields using OW2 ASM `9.11.1` (JARs fetched via Eclipse Maven Resolver `1.9.27`). Reports relocated/unshaded classes (from companion JARs), covariant bridge-method matches, and non-constructor methods resolved in a superclass within the post-update JAR separately from **unmatched signatures** rather than calling every descriptor change a confirmed breaking API removal.
- **Evidence-Gated Counterfactual Validation:** Applies single-dependency reversions in temporary workspace copies (`PomPatcher` — literal direct pins, simple `<properties>` updates/inherited overrides with shared-property disclosure, classifier/type matching, or `<dependencyManagement>` overrides), **re-resolves the patched dependency tree to verify the pin took effect**, supports configurable repeat confirmation (`--repeat-confirmations 2` default in CLI to catch flaky tests), records the exact Maven goals executed (defaulting to `verify`), normalizes cross-platform temporary workspace paths (Linux, macOS, Windows, spaces) and volatile Surefire `Time elapsed:` timings, and emits strict verdicts (`CONFIRMED_CAUSE`, `PATCH_NOT_EFFECTIVE`, `SIGNATURE_CHANGED`, `NO_EFFECT`, `ENVIRONMENT_ERROR`, `INCONCLUSIVE`).
- **Relocation-, Hierarchy-, & Modifier-Aware OW2 ASM Bytecode Analysis:** Inspects public/protected classes, constructors, methods, fields, modifiers (`public -> protected`, `instance <-> static`, `non-final -> final`, `abstract <-> concrete`), class hierarchy/interface changes, and newly added abstract interface methods using OW2 ASM `9.11.1` (JARs fetched via Eclipse Maven Resolver `1.9.27`). Reports relocated/unshaded classes, covariant bridge-method matches, and superclass-moved methods separately from unmatched signatures.
- **Partial-Resolution & Bounded Capture Reliability:** Uses a `512 KiB` head + `1.5 MiB` ring-tail buffer (`2 MiB` total) so Maven's terminal failure at the end of verbose logs is never truncated, sanitizes both build and `MavenTreeResolver` environments with async timeout + descendant cleanup, applies `--offline` consistently across tree resolution/Aether/builds, and preserves baseline evidence on partial tree-resolution failures.
- **Automated Added-Transitive Exclusion Experiments (Separate from Reversion):** For each added transitive dependency, `CounterfactualInvestigator.investigateExclusions(...)` adds an `<exclusion>` under the introducing direct dependency in a fresh temporary copy, re-resolves `dependency:tree` to confirm the artifact is absent (`PATCH_NOT_EFFECTIVE` skips the build if it remains), and runs the same Maven goals. A verified pass is labeled **`TRIGGER_LOCATED` (not a safe fix)** — never conflated with version reversion or claimed safe for downstream callers/OSGi resolvers.
- **Failure-Classification Precedence:** Evaluates the terminal `[ERROR] Failed to execute goal ...` plugin artifact before fallback heuristics so an earlier passing Maven Enforcer banner cannot mask a subsequent test failure, and avoids treating test-thrown `Connection refused` exceptions as host environment errors.
- **Reliable Build Execution:** Uses deadlock-free async stdout/stderr draining (daemon reader thread, 2 MiB capture cap) so timeouts always fire cleanly even on silent hung subprocesses. Strips ANSI CSI escape sequences before trimming version output and exits with code `2` whenever either `preBuild` or `breakingBuild` hits `ENVIRONMENT_ERROR`.
- **Portable Reports:** Outputs schema v1.0 JSON (`report.json`) and a zero-dependency, HTML-escaped standalone dashboard (`report.html`).

---

## Requirements

- **Java:** **OpenJDK 21** required (`maven.compiler.release=21`). On hosts where another JDK (such as OpenJDK 25) is the system default, set `JAVA_HOME` explicitly to your JDK 21 installation before building and running.
- **Maven:** Apache Maven 3.9+ (verified on `3.9.12`).
- **Network access:** Required on first run to resolve Maven Central artifacts into `~/.m2/repository` (subsequent runs can pass `--offline`).
- **Docker (optional):** BumpTrace probes `docker info` and the active endpoint honestly. Local **rootless Docker on Linux** has been runtime-validated (see [Execution Modes & Docker Validation Matrix](#execution-modes--docker-validation-matrix)); **rootful, macOS, and Windows Docker runtimes have not been validated**. If the daemon socket is unavailable or permission is denied, `--use-docker` reports `ENVIRONMENT_ERROR` and exits with code `2`.

---

## Installation & Build

```bash
# Point JAVA_HOME to OpenJDK 21 (adjust path for your OS/distro)
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"

# Clean build, run all automated tests, and package the shaded executable JAR
mvn -B -ntp clean verify
```

Output executable JAR: `target/bumptrace-0.1.0-SNAPSHOT.jar`.

Latest verified test run (`mvn -B clean verify`, OpenJDK 21, **`BUILD SUCCESS` in `49.529 s`**): **`103` tests run, `0` failures, `0` errors, `0` skipped** across 21 test classes (including Phase 9D, 10A, 10B, 10C, 10E rootless identity guard, and Phase 11 adversarial/report-integrity regression suites).

CI workflow: `.github/workflows/ci.yml` runs `mvn -B -ntp clean verify` on a cross-platform Java 21 matrix (`ubuntu-latest`, `macos-latest`, `windows-latest`) using `actions/checkout@v5` and `actions/setup-java@v5` with Maven caching. Baseline Run #5 ([`52506826600`](https://github.com/prayaglohakare-stack/BumpTrace/actions/runs/52506826600), commit `6b2c444067161555553aee8d3446390e330bf29e`, prior `clean test package` command) passed on all three platforms (`ubuntu-latest`, `macos-latest`, `windows-latest`).

Multi-page static website: [`docs/index.html`](docs/index.html) (GitHub Pages `/docs`), including the **Analyze Your Project** UI at [`docs/analyze/index.html`](docs/analyze/index.html) (connects to the local loopback backend).

---

## CLI Usage

```bash
# 1. Check Java, Maven, and Docker daemon status
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar doctor

# 2. Compare Maven dependency trees (prints changed, added, removed deps with scopes & paths)
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar diff \
  --pre <path-to-pre-checkout> \
  --breaking <path-to-breaking-checkout>

# 3. Inspect bytecode API changes (optionally pass companion JAR coords for relocation checks)
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar bytecode-diff \
  --group org.assertj --artifact assertj-core --from 3.22.0 --to 3.23.0 \
  --companion net.bytebuddy:byte-buddy:1.12.10

# 4. Run full end-to-end diagnostic pipeline
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar analyze \
  --case-id 0968864d08e0fce1e5e1caaf89afddd2cc1b2569 \
  --project assertj/assertj-guava \
  --pre-ref 5705970602 \
  --breaking-ref 0968864d08 \
  --pre <path-to-pre-checkout> \
  --breaking <path-to-breaking-checkout> \
  --goals verify \
  --repeat-confirmations 2 \
  --json-out examples/assertj-guava-0968864d08/report.json \
  --html-out examples/assertj-guava-0968864d08/report.html \
  --java-home "$JAVA_HOME"
```

Pass `--use-docker` to require container execution (returns exit code `2` with `ENVIRONMENT_ERROR` if Docker daemon access is unavailable). Pass `--offline` to forward `-o` to Maven builds.

---

## Local Web Backend (`server` — Analyze Your Project)

BumpTrace includes a **local-only** HTTP backend (`BumpTraceServer`) bound strictly to `127.0.0.1` for the `/analyze/` web interface. It reuses `AnalysisPipeline`, `JsonReportWriter`, and `HtmlReportWriter` directly with no database or external runtime dependencies.

```bash
# Start the local backend + serve docs/ on the same loopback origin
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar server \
  --port 8090 \
  --jobs-dir .bumptrace-jobs \
  --static-dir docs \
  --java-home "$JAVA_HOME"
```

On startup, the server prints a **random 256-bit local API token** once to stdout (or accepts `--token` / `BUMPTRACE_API_TOKEN`, minimum 16 characters). Paste it into the **Local API token** field at `http://127.0.0.1:8090/analyze/` (stored in `sessionStorage` only; never placed in URLs or query parameters).

### Local HTTP API Reference

| Method & Endpoint | Auth (`X-BumpTrace-Token`) | Purpose |
|---|---|---|
| `GET /api/health` | No | Non-secret server status, Java/Maven/Docker probe (omits host `javaHome` and token), allowed goals, limits |
| `POST /api/validate` | Required | Preflight validation for GitHub JSON (`repoUrl`, `preRef`, `breakingRef`) or multipart ZIP pair (`preZip`, `breakingZip`) |
| `POST /api/jobs` | Required | Queues an asynchronous analysis job (`202 Accepted`) on a single-worker executor |
| `GET /api/jobs` | Required | Lists persisted local jobs from `.bumptrace-jobs` |
| `GET /api/jobs/{id}` | Required | Job status, lifecycle stage, verdict, and report flags |
| `GET /api/jobs/{id}/logs` | Required | Live-streamed, ANSI-stripped, secret-redacted Maven & pipeline logs (capped at 1 MiB/job; `?format=json` optional) |
| `GET /api/jobs/{id}/report.json` | Required | Generated schema v1.0 JSON report (`409` if not ready) |
| `GET /api/jobs/{id}/report.html` | Required | Standalone HTML report with restrictive CSP (`409` if not ready) |
| `DELETE /api/jobs/{id}` | Required | Deletes a terminal job directory (`409` while queued/running, `404` if missing) |

### Security Boundaries (Local-Only Prototype)

- **Not a secure sandbox:** Submitted Maven projects execute arbitrary plugins and tests. Temporary-copy execution shares the host OS, network, and `~/.m2/repository`. **Do not expose this server publicly.**
- **Loopback + exact Origin/CORS:** Bound exclusively to `127.0.0.1`. `Origin` headers are parsed into exact `(scheme, host, port)` tuples and matched against `http://127.0.0.1:<port>`, `http://localhost:<port>`, and `https://prayaglohakare-stack.github.io` (spoofed prefixes or wrong ports return `403`).
- **Token auth:** State-changing and sensitive endpoints verify `X-BumpTrace-Token` in constant time (`MessageDigest.isEqual`). Query-parameter tokens are rejected (`401`). The UI opens reports via authenticated `fetch` → `Blob` URLs.
- **Git fetch hardening:** Restricted strictly to `https://github.com/<owner>/<repo>[.git]` (no other hosts, custom ports, credentials, queries, fragments, or `..`). Rejects DNS results resolving to loopback/private/link-local/multicast IPs, disables system/global git config, hooks (`core.hooksPath=/dev/null`), `file://` protocol, symlinks, and HTTP redirects, and caps extracted worktrees at `200 MiB`.
- **ZIP extraction hardening:** Enforces `50 MiB` compressed cap, `200 MiB` total extracted cap, `50 MiB`/entry, `5,000` entries, compression-ratio check, Zip Slip/absolute/backslash/Windows-drive/null-byte rejection, case-insensitive duplicate normalized path rejection, and ambiguous multi-root `pom.xml` rejection. `ZipInputStream` does not create OS symlinks.
- **Subprocess environment & log redaction:** Maven and Git subprocesses run with a minimal env allowlist (stripping `GITHUB_TOKEN`, `AWS_SECRET_ACCESS_KEY`, `BUMPTRACE_API_TOKEN`, etc.). `LogSanitizer` redacts bearer tokens, `X-BumpTrace-Token`, URL credentials, API keys, and passwords from captured output and 1 MiB-capped job logs.
- **Single-worker queue & restart behavior:** Jobs run sequentially on a single worker thread to avoid `~/.m2/repository` contention. In-flight jobs interrupted by a server shutdown are marked `FAILED` on reload; corrupt `job.json` entries are skipped safely.

---

## Validated BUMP Benchmark Cases (`5` `CONFIRMED_CAUSE` + `2` `REPRODUCED_BUT_UNCONFIRMED`)

Out of **571** BUMP dataset records (**8** attempted total across Phases 1–7; `1` unavailable GitHub repo `artipie/http` PR #552), BumpTrace has reproduced **all 5 BUMP failure categories** end-to-end (`--goals verify --repeat-confirmations 2`). The `103` JUnit 5 tests and `8` synthetic Phase 11 fixtures are **not** counted as benchmark cases, and these selected cases are **not** a general accuracy percentage.

### `CONFIRMED_CAUSE` (`5` cases, all `2/2` repeat confirmations)

| Case | Category | Update | JDK Tested (BUMP) | ASM Diff | Artifacts |
|---|---|---|---|---|---|
| `assertj/assertj-guava` PR #98 (`0968864d08`) | `ENFORCER_FAILURE` | `assertj-core` `3.22.0 → 3.23.0` | OpenJDK `21` (`11`) | `17` unmatched, `2,260` relocated *(exclusion `TRIGGER_LOCATED`, not safe fix)* | [`examples/assertj-guava-0968864d08/`](examples/assertj-guava-0968864d08/) |
| `simplelocalize/simplelocalize-cli` PR #74 (`0a11c04038`) | `COMPILATION_FAILURE` | `snakeyaml` `1.24 → 2.0` | OpenJDK `21` (`11`) | `52` unmatched, `10` moved to superclass | [`examples/simplelocalize-cli-0a11c04038/`](examples/simplelocalize-cli-0a11c04038/) |
| `feedzai/pdb` PR #364 (`04c07b066b`) | `TEST_FAILURE` | `slf4j-api` `1.7.36 → 2.0.4` | OpenJDK `21` (`11`) | `12` unmatched | [`examples/pdb-04c07b066b/`](examples/pdb-04c07b066b/) |
| `jcabi/jcabi-http` PR #408 (`bd46a7fe95`) | `TEST_FAILURE` | `jackson-databind` `2.14.1 → 2.15.2` | Temurin `11.0.33.1` (`11`) | `42` unmatched | [`examples/jcabi-http-bd46a7fe95/`](examples/jcabi-http-bd46a7fe95/) |
| `funkemunky/Kauri` PR #56 (`919c808279`) | `DEPENDENCY_RESOLUTION_FAILURE` | `cc.funkemunky.utils:lombok` `1.18.0 → 1.18.24` | Temurin `11.0.33.1` (`11`) | `UNAVAILABLE` *(custom repo / missing `1.18.24`)* | [`examples/kauri-919c808279/`](examples/kauri-919c808279/) · [Phase 8](examples/kauri-phase8-919c808279/) |

### `REPRODUCED_BUT_UNCONFIRMED` (`2` cases, accurately classified)

| Case | Category | Update | JDK Tested (BUMP) | Why Unconfirmed | Artifacts |
|---|---|---|---|---|---|
| `vandmo/dependency-lock-maven-plugin` PR #69 (`5d2262cc6f`) | `DEPENDENCY_LOCK_FAILURE` | `guava` `31.1-jre → 32.0.0-jre` *(in `.dependency-lock/pom.xml` only)* | OpenJDK `21` (`11`) | Root `pom.xml` unchanged; lockfile diffing/patching not implemented | [`examples/dependency-lock-5d2262cc6f/`](examples/dependency-lock-5d2262cc6f/) |
| `damianszczepanik/cucumber-reporting` PR #1098 (`12684ee6cf`) | `TEST_FAILURE` | `commons-io` `2.7 → 2.11.0` | Temurin `11.0.33.1` (`11`) | Flaky repeat confirmation (`1/2 passed`); `CONFIRMED_CAUSE` properly withheld | [`examples/cucumber-reporting-12684ee6cf/`](examples/cucumber-reporting-12684ee6cf/) |

*(Phase 8 multi-module re-evaluation of `Kauri`: [`examples/kauri-phase8-919c808279/`](examples/kauri-phase8-919c808279/) is a re-evaluation of the **same** case — not a new benchmark candidate — capturing all 4 modules independently (`Kauri`, `API`, `Impl`, `Detections`), attributing `cc.funkemunky.utils:lombok: 1.18.0 → 1.18.24` per module, aggregating to 1 reversion candidate, and verifying `1.18.0` across all 4 modules (`CONFIRMED_CAUSE`, `2/2`). Original Phase 7 artifact [`examples/kauri-919c808279/`](examples/kauri-919c808279/) is preserved unchanged.)*

> **JDK note:** BUMP originally reproduced all seven cases on **Java 11**. Three cases ran on OpenJDK `21.0.13.1`, and three JDK-11-sensitive cases (`jcabi-http`, `Kauri`, `cucumber-reporting`) were re-evaluated on SHA-256-verified user-local Temurin JDK `11.0.33.1+1` via `--java-home`.

```bash
# Clone shallow worktrees into any scratch directory of your choice
WORK_DIR=$(mktemp -d)
git clone --filter=blob:none --no-checkout https://github.com/assertj/assertj-guava.git "$WORK_DIR/assertj-guava"
git -C "$WORK_DIR/assertj-guava" fetch --depth=2 origin 0968864d08e0fce1e5e1caaf89afddd2cc1b2569
git -C "$WORK_DIR/assertj-guava" worktree add --detach "$WORK_DIR/pre" 5705970602ede90f3dc8c001d0d749461c20d56f
git -C "$WORK_DIR/assertj-guava" worktree add --detach "$WORK_DIR/breaking" 0968864d08e0fce1e5e1caaf89afddd2cc1b2569

java -jar target/bumptrace-0.1.0-SNAPSHOT.jar analyze \
  --case-id 0968864d08e0fce1e5e1caaf89afddd2cc1b2569 \
  --project assertj/assertj-guava \
  --pre-ref 5705970602 \
  --breaking-ref 0968864d08 \
  --pre "$WORK_DIR/pre" \
  --breaking "$WORK_DIR/breaking" \
  --goals verify \
  --timeout-seconds 360 \
  --json-out examples/assertj-guava-0968864d08/report.json \
  --html-out examples/assertj-guava-0968864d08/report.html \
  --java-home "$JAVA_HOME"
```

### Automated `analyze --goals verify` Results (`examples/assertj-guava-0968864d08/report.json`)

| Step | Intervention / Ref | Tree Verified | Status & Exit | Timing | Verdict |
|---|---|---|---|---|---|
| Pre-update baseline | `5705970602` (`assertj-core:3.22.0`) | n/a | `PASS` (`0`) | `18,103 ms` (`15.844 s` Maven) | `NONE` |
| Breaking update | `0968864d08` (`assertj-core:3.23.0`) | n/a | `REPRODUCED_FAILURE` (`1`) | `4,417 ms` | `ENFORCER_FAILURE` |
| Version reversion | Pin `org.assertj:assertj-core -> 3.22.0` | `true` (`3.22.0`) | `PASS` (`0`) | `17,219 ms` (`14.993 s` Maven) | **`CONFIRMED_CAUSE`** |
| Automated exclusion | Exclude `net.bytebuddy:byte-buddy` from `org.assertj:assertj-core` | `true` (absent) | `PASS` (`0`) | `17,779 ms` (`15.647 s` Maven) | **`TRIGGER_LOCATED`** *(not a safe fix)* |

Historical Docker probe snapshot (`--use-docker --goals verify`, recorded earlier before rootless Docker was configured): `ENVIRONMENT_ERROR` (`exit 2`, `unix:///var/run/docker.sock` permission denied). Local rootless Docker on Linux has since been runtime-validated; see the matrix below.

### Independent Byte Buddy `<exclusion>` Log Evidence (`byte-buddy-exclusion-experiment.txt`)

Recorded earlier via standalone `mvn -B -ntp verify` runs ([`examples/assertj-guava-0968864d08/byte-buddy-exclusion-experiment.txt`](examples/assertj-guava-0968864d08/byte-buddy-exclusion-experiment.txt)):

| Configuration | `byte-buddy` in `dependency:tree` | `mvn -B -ntp verify` | Unit Tests | Time |
|---|---|---|---|---|
| `breaking` (`assertj-core:3.23.0`) | **Present** (`1.12.10`, `compile`) | **Exit 1** (`ENFORCER_FAILURE`: `Found Banned Dependency`) | not run | `9.141 s` |
| `reverted` (`assertj-core:3.22.0`) | Absent | **Exit 0** (`BUILD SUCCESS`) | `355 run, 0 fail, 0 err, 0 skip` | `02:11 min` |
| `excluded` (`assertj-core:3.23.0` + `<exclusion>`) | **Absent** | **Exit 0** (`BUILD SUCCESS`) | `355 run, 0 fail, 0 err, 0 skip` | `17.099 s` |

**Caveats on the exclusion experiment:**
1. `bnd-resolver:6.2.0:resolve (osgi-integration-resolving)` still resolved `net.bytebuddy.byte-buddy;version='[1.12.9,1.12.10)'` independently into OSGi `-runbundles` (even logging undefined POM properties for `net.bytebuddy:byte-buddy-android:1.12.9`). Maven's `<exclusion>` satisfied `maven-enforcer-plugin`, not OSGi bundle resolution.
2. Passing `assertj-guava`'s 355 unit tests does not guarantee downstream callers invoking Byte Buddy-backed `assertj-core` features at runtime will succeed; they could hit `NoClassDefFoundError`.

### Note on the 17 Unmatched ASM Signatures (`assertj-core` `3.22.0 → 3.23.0`)

BumpTrace separated `2,260` relocated Byte Buddy classes and retained `17` unmatched signatures (`4` nested Byte Buddy classes absent from `byte-buddy:1.12.10` + `13` AssertJ signatures). Independent `javap` inspection confirms the **13 AssertJ entries are not confirmed breaking API deletions**:
- `org.assertj.core.api.Fail.<init>()V`: visibility narrowed from `protected` to `private` on `public final class org.assertj.core.api.Fail`.
- `org.assertj.core.internal.Comparables.checkBoundsValidity`: visibility and erased descriptor changed from `protected (Comparable, Comparable, boolean, boolean)V` to `private (Object, Object, boolean, boolean)V`.
- 11 `public` `org.assertj.core.internal.Comparables` methods (`assertEqualByComparison`, `assertNotEqualByComparison`, `assertLessThan`, `assertIsBefore`, `assertIsBeforeOrEqualTo`, `assertLessThanOrEqualTo`, `assertIsAfter`, `assertGreaterThan`, `assertGreaterThanOrEqualTo`, `assertIsAfterOrEqualTo`, `assertIsBetween`): remained `public`, with generic bound changes (`<T extends Comparable<? super T>>` → `<T>`) altering their erased bytecode descriptors (`Comparable` → `Object`).

Regenerated benchmark outputs (`report.json`, `report.html`, `cli-output.txt`, `doctor.txt`, `test-results.txt`, `docker-probe.txt`, `report-top.png`, `report-middle.png`, `report-full.png`) live in `examples/assertj-guava-0968864d08/` and static copies for GitHub Pages live in `docs/demo/assertj-guava-0968864d08/`.

---

## Execution Modes & Docker Validation Matrix

- **Local temporary-copy execution (`LOCAL_ISOLATED_TEMP_COPY`, active default):** Copies the target project (excluding `.git` and `target`, refusing symlinks that escape the source workspace) into a fresh ephemeral temp directory before running baseline, breaking, and each counterfactual Maven build, leaving the source checkout untouched. This is **not** OS or container isolation: builds share the host OS and network. By default they share `~/.m2/repository` (`SHARED_HOST`); pass `--isolated-session-repo` (`SESSION_ISOLATED`) or `--local-repo <path>` (`USER_LOCAL_REPO`) to isolate Maven repository state.
- **Docker execution (`--use-docker`):** `DockerBuildRunner` applies hardened container controls (`--cap-drop=ALL`, `--security-opt=no-new-privileges`, `--read-only`, `noexec` `/tmp` tmpfs, CPU/memory/PID limits, offline `--network=none`, explicit/session repository bind mounts, and bounded container cleanup). It probes `docker info` and the active endpoint (`DOCKER_HOST` or `docker context inspect`) before running; on rootless Docker it permits container user `0:0` (which maps to the invoking unprivileged host UID) **only** when the endpoint is a local `unix://` socket owned by the invoking host UID, and pins `DOCKER_HOST` across `docker info` and `docker run`.

| Environment | Status | Notes |
|---|---|---|
| Local rootless Docker on Linux | **Runtime validated** | Verified non-root host UID mapping, `CapEff=0`, `NoNewPrivs=1`, read-only rootfs, `noexec` `/tmp`, cgroup limits, `--network=none`, `--isolated-session-repo`, and cleanup (`0` leftover containers/session repos). |
| Rootful Docker daemon | **Not runtime validated** | Non-root numeric UID/GID validation is unit-tested; live rootful daemon execution has not been verified. |
| macOS / Windows Docker | **Not runtime validated** | CI runs `mvn -B -ntp clean verify` on Ubuntu, macOS, and Windows (Java 21), but live Docker containers have not been verified on macOS or Windows. |
| Full-pipeline sandboxing | **Not provided** | `MavenTreeResolver` still executes on the host before Docker builds and may run `.mvn/extensions.xml` or project-controlled code. |

### Reproducibility: Controlled vs Uncontrolled Variables

- **Controlled / recorded by BumpTrace:** Fresh workspace copy per attempt, explicit `--goals` and `--java-home`, optional `--isolated-session-repo` / `--local-repo`, `--offline`, repeat confirmations (`--repeat-confirmations`), and non-secret SHA-256 fingerprints of `~/.m2/settings.xml`, `~/.m2/toolchains.xml`, `.mvn/maven.config`, `.mvn/extensions.xml`, and detected dynamic version ranges.
- **Uncontrolled / disclosed limitations:** External repository contents and upstream metadata, `SNAPSHOT` resolution, Maven plugins and `.mvn/extensions.xml` execution, host-level `settings.xml` mirrors/profiles when present, online Docker outbound network access, lack of per-mount disk quotas, and unverified native JNI compatibility with `noexec` `/tmp`.

### Controlled End-to-End Fixture Demo (Fresh Checkout)

`scripts/run_phase11_fixtures.py` runs 8 self-contained Maven fixtures (A–H: compilation regression, test regression, compatible upgrade, unrelated source failure, multi-module child regression, transitive mediation, offline missing artifact, and flaky test) through the shaded CLI JAR using an isolated temporary Maven repository.

```bash
export JAVA_HOME=/path/to/openjdk-21
mvn -B clean verify
python3 scripts/run_phase11_fixtures.py
# Optional: persist generated JSON/HTML reports outside the repo
# python3 scripts/run_phase11_fixtures.py --output-dir <output-dir>
```

In Fixture G (missing artifact with `--offline`), BumpTrace correctly reports `ENVIRONMENT_ERROR` (exit `2`) because Maven emits `Cannot access ... in offline mode`, distinguishing a missing offline cache entry from an online dependency-resolution regression.

---

## Known Limitations

1. **Docker runtime coverage & host-side resolution:** Local rootless Docker on Linux has been runtime-validated, but rootful Docker, macOS Docker, and Windows Docker remain unverified. `MavenTreeResolver` executes on the host before Docker builds, online Docker mode allows outbound network access, no per-mount disk quota is implemented, and native JNI compatibility with `noexec` `/tmp` has not been established.
2. **Benchmark coverage (`5` `CONFIRMED_CAUSE` + `2` `REPRODUCED_BUT_UNCONFIRMED`):** All five BUMP failure categories have been reproduced end-to-end across selected cases (`8` attempted; `1` unavailable GitHub repo `artipie/http`). These selected cases are **not** a statistically representative accuracy evaluation. `DEPENDENCY_LOCK_FAILURE` remains `REPRODUCED_BUT_UNCONFIRMED` (no lockfile-aware diff/patch), and `cucumber-reporting` remained `REPRODUCED_BUT_UNCONFIRMED` (flaky `1/2` confirmation).
3. **No delta debugging:** Version-reversion experiments revert one `VERSION_CHANGED` dependency at a time. **Delta debugging for coupled multi-dependency upgrades is not implemented** and remains future work. Automated added-transitive `<exclusion>` experiments locate triggers only and do not guarantee runtime safety or OSGi resolution compatibility.
4. **Bytecode comparison limits:** OW2 ASM `BytecodeApiDiffer` separates relocated classes (from newly added companion JARs), public/protected bridge-method matches, and non-constructor superclass moves inside `postApi`. It still does not inspect external superclass JARs, distinguish intentional visibility narrowing from deletion, or detect behavioral/runtime regressions; remaining items are labeled as **unmatched signatures**, not definitive breaking API removals.
5. **Multi-module patching & secondary paths:** Phase 8 captures per-module Maven dependency trees, preserves module-level attribution, and deduplicates shared reactor changes. Phase 9B adds in-reactor declaration ownership resolution (`DeclarationOwnershipResolver`) supporting literal dependency versions, simple parent/child `${prop}` properties, child property overrides, in-reactor `<dependencyManagement>`, multiple independent child declarations, path-containment guards, and post-patch unrelated side-effect detection. **Unsupported Maven semantics** (BOM `<scope>import</scope>`, `<profiles>`, external parent POMs, composite/chained/built-in properties) are intentionally left unpatched as `INCONCLUSIVE`. `DependencyDiffer` retains the shallowest occurrence per `groupId:artifactId[:classifier]`.

---

## Repository Structure

| Path | Description |
|---|---|
| `src/main/java/dev/bumptrace/` | Modular Java 21 prototype (`resolver`, `bytecode`, `runner`, `experiment`, `report`, `model`, `service`, `server`, `BumpTraceCli`) |
| `src/test/java/dev/bumptrace/` | JUnit 5 automated test suite (`103` tests across 21 classes) |
| `docs/` | Multi-page website for GitHub Pages (`/docs`), including `/analyze/` UI |
| `docs/demo/` | Self-contained sanitized copies of all 7 BUMP case reports (+ Phase 8 Kauri) for GitHub Pages |
| `.github/workflows/ci.yml` | GitHub Actions CI (`mvn -B -ntp clean verify` on Java 21: Ubuntu, macOS, Windows) |
| `.github/workflows/pages.yml` | GitHub Pages deployment workflow for `docs/` (requires repo Pages setting enabled) |
| `LICENSE` | MIT License (`Copyright (c) 2026 Prayag Lohakare`) |
| `docs/research/phase1-bump-research.md` | BUMP benchmark research, tool comparison & case justification (historical Phases 1–9B log) |
| `examples/` | Recorded sanitized diagnostic outputs across all 7 BUMP cases (+ Phase 8 Kauri) |
| `docs/diagrams/` | Architecture & workflow vector SVGs and rendered PNGs |
| `docs/template/openverse-r2-template3-editable.docx` | Untouched original OpenVerse project report template |
| `scripts/` | Controlled end-to-end fixture runner (`run_phase11_fixtures.py`) |

---

## AI Usage Disclosure

Google Antigravity (Gemini) assisted with benchmark lookup, Java/JUnit 5 scaffolding, bug fixes, SVG diagram drafting, and documentation formatting. All Maven builds, `103/103` unit/integration tests, `8/8` controlled fixtures, benchmark reproductions, Byte Buddy exclusion experiments, `javap` inspections, rootless Docker runtime validations, JSON/HTML outputs, and Playwright screenshots were executed locally and verified directly from tool output. BumpTrace itself contains no runtime AI/LLM components.
