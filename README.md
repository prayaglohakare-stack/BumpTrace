# BumpTrace

**Evidence-first diagnostics for breaking Java/Maven dependency updates.**

BumpTrace compares pre-update and breaking Maven dependency trees, inspects changed dependency JAR bytecode with **OW2 ASM** (separating relocated/unshaded classes from genuine API removals), reproduces builds in isolated workspace copies, runs controlled single-dependency counterfactual reversion experiments with post-patch tree verification, and generates structured JSON + standalone HTML diagnostic reports.

> Built as a focused prototype (`v0.1.0-SNAPSHOT`) for **OpenVerse '26**.

---

## Current Capabilities

- **Direct & Transitive Dependency Diffing:** Resolves effective dependency trees via `maven-dependency-plugin:3.8.1:tree` (preserving parent POMs, BOMs, properties, and mediation rules) and surfaces **changed, added, and removed** dependencies with scopes and full provenance paths in CLI output, JSON findings, HTML KPI cards, and tables.
- **Relocation-Aware OW2 ASM Bytecode Analysis:** Inspects public/protected classes, constructors, methods, and fields using OW2 ASM `9.11.1` (JARs fetched via Eclipse Maven Resolver `1.9.27`). When companion JARs from the post-update classpath (e.g., newly added transitive dependencies) are present, relocated/unshaded classes are reported **separately** from unmatched API removals rather than falsely inflating breakage counts or suppressing real removals.
- **Evidence-Gated Counterfactual Validation:** Applies single-dependency reversions in temporary workspace copies (`PomPatcher`), **re-resolves the patched dependency tree to verify the pin took effect**, records the exact Maven goals executed, normalizes temporary workspace paths in failure signatures, and emits strict verdicts:
  - `CONFIRMED_CAUSE` — pre-update passed, breaking failed (non-environment), patched tree verified the reverted version, and running the Maven goals restored `PASS` (`exit 0`).
  - `PATCH_NOT_EFFECTIVE` — Maven still resolved the breaking version after patching (e.g., overridden by a BOM/parent POM/profile).
  - `SIGNATURE_CHANGED` — reverting changed the failure category or normalized signature (partial/interacting cause).
  - `NO_EFFECT` — reverting alone reproduced the same normalized failure signature.
  - `ENVIRONMENT_ERROR` — network/TLS issues, timeouts, JDK mismatches, or inaccessible Docker socket (never blamed on a dependency).
  - `INCONCLUSIVE` — baseline failed, breaking passed, workspace patch failed, or post-patch tree verification was unavailable.
- **Reliable Build Execution:** Uses deadlock-free async stdout/stderr draining (daemon reader thread, 2 MiB capture cap) so timeouts always fire cleanly even on silent hung subprocesses. Strips ANSI CSI escape sequences before trimming version output and exits with code `2` whenever either `preBuild` or `breakingBuild` hits `ENVIRONMENT_ERROR`.
- **Portable Reports:** Outputs schema v1.0 JSON (`report.json`) and a zero-dependency, HTML-escaped standalone dashboard (`report.html`).

---

## Requirements

- **Java:** **OpenJDK 21** required (`maven.compiler.release=21`). On hosts where another JDK (such as OpenJDK 25) is the system default, set `JAVA_HOME` explicitly to your JDK 21 installation before building and running.
- **Maven:** Apache Maven 3.9+ (verified on `3.9.12`).
- **Network access:** Required on first run to resolve Maven Central artifacts into `~/.m2/repository` (subsequent runs can pass `--offline`).
- **Docker (optional):** BumpTrace probes `docker info` honestly. If the daemon socket is unavailable or permission is denied, `--use-docker` reports `ENVIRONMENT_ERROR` and exits with code `2`.

---

## Installation & Build

```bash
# Point JAVA_HOME to OpenJDK 21 (adjust path for your OS/distro)
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"

# Clean build, run all automated tests, and package the shaded executable JAR
mvn -B -ntp clean test package
```

Output executable JAR: `target/bumptrace-0.1.0-SNAPSHOT.jar`.

Latest verified test run: **19 tests run, 0 failures, 0 errors, 0 skipped** across 7 test classes (`BytecodeApiDifferTest`, `CounterfactualInvestigatorTest`, `DependencyDifferTest`, `FailureClassifierTest`, `LocalIsolatedBuildRunnerTest`, `PomPatcherTest`, `ReportWritersTest`).

---

## CLI Usage

```bash
# 1. Check Java, Maven, and Docker isolation status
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
  --goals test-compile \
  --json-out examples/assertj-guava-0968864d08/report.json \
  --html-out examples/assertj-guava-0968864d08/report.html \
  --java-home "$JAVA_HOME"
```

Pass `--use-docker` to require container execution (returns exit code `2` with `ENVIRONMENT_ERROR` if Docker daemon access is unavailable). Pass `--offline` to forward `-o` to Maven builds.

---

## Reproducing the Validated BUMP Benchmark Case

Selected benchmark case: **`assertj/assertj-guava` PR #98** (`0968864d08e0fce1e5e1caaf89afddd2cc1b2569`, pre-commit `5705970602ede90f3dc8c001d0d749461c20d56f`) — a one-line minor bump (`org.assertj:assertj-core` `3.22.0 → 3.23.0`, `ENFORCER_FAILURE`).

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
  --goals test-compile \
  --json-out examples/assertj-guava-0968864d08/report.json \
  --html-out examples/assertj-guava-0968864d08/report.html \
  --java-home "$JAVA_HOME"
```

See `examples/assertj-guava-0968864d08/` for the captured `report.json`, `report.html`, `doctor.txt`, `test-results.txt`, `cli-output.txt`, `docker-probe.txt`, and Firefox screenshots.

---

## Execution Modes & Docker Limitation

- **Local isolated execution (`LOCAL_ISOLATED_TEMP_COPY`, active default):** Copies the target project (excluding `.git` and `target`) into a fresh ephemeral temp directory before running baseline, breaking, and each counterfactual Maven build, leaving the source checkout completely untouched. Builds share the host Maven cache (`~/.m2/repository`).
- **Docker execution (`--use-docker`):** `DockerBuildRunner` checks `docker info` explicitly before invoking `docker run`. On hosts where `unix:///var/run/docker.sock` returns `permission denied` or the daemon is unreachable, BumpTrace refuses to misrepresent isolation, marks both builds as `ENVIRONMENT_ERROR`, and exits with code `2`.

---

## Known Limitations

1. **Docker unavailable on development host:** Containerized runs (`DockerBuildRunner`) share the tested `BuildRunner.executeWithTimeout(...)` implementation, but could not be executed against a live container because `unix:///var/run/docker.sock` returned `permission denied`.
2. **Single benchmark category validated end-to-end:** Live validation covers `ENFORCER_FAILURE` (`assertj/assertj-guava`, running `test-compile`, not `test`). Additional categories (`COMPILATION_FAILURE`, `TEST_FAILURE`, `DEPENDENCY_LOCK_FAILURE`, `DEPENDENCY_RESOLUTION_FAILURE`) are future evaluation work.
3. **Single-change version-pin counterfactuals:** Experiments revert one `VERSION_CHANGED` dependency at a time. Coupled multi-dependency upgrades may return `NO_EFFECT` or `SIGNATURE_CHANGED`. Newly added transitive dependencies are surfaced clearly in reports/CLI but are not automatically tested via `<exclusion>` counterfactuals.
4. **Relocation matching scope:** `BytecodeApiDiffer` indexes newly added post-update companion JARs using relocation markers and ≥2-segment package suffixes. Classes relocated into unchanged dependencies or renamed arbitrarily remain in `changes` as unmatched removals.
5. **Static bytecode scope:** OW2 ASM detects removed public/protected classes, constructors, methods, and fields; behavioral/runtime regressions and modifier/supertype changes are not flagged by static diffing alone.
6. **Multi-module & secondary paths:** `DependencyDiffer` retains the shallowest occurrence per `groupId:artifactId[:classifier]`; multi-module reactor diffs are not yet supported.
7. **Report generation note:** The editable DOCX (`docs/report/BumpTrace-OpenVerse-R2-Report.docx`) preserves the original OpenVerse template (`docs/template/openverse-r2-template3-editable.docx`). The matching 10-page A4 PDF (`docs/report/BumpTrace-OpenVerse-R2-Report.pdf`) was rendered with PyCairo because LibreOffice (`soffice`) was not installed on the build host, and reflects the current verified prototype results (`19/19` tests, `17` unmatched ASM removals, `2,260` relocated Byte Buddy classes).

---

## Repository Structure

| Path | Description |
|---|---|
| `src/main/java/dev/bumptrace/` | Modular Java 21 prototype (`resolver`, `bytecode`, `runner`, `experiment`, `report`, `model`, `service`, `BumpTraceCli`) |
| `src/test/java/dev/bumptrace/` | JUnit 5 automated test suite (19 tests) |
| `docs/research/phase1-bump-research.md` | BUMP benchmark research, tool comparison & case justification |
| `examples/assertj-guava-0968864d08/` | Live diagnostic output (`report.json`, `report.html`, CLI logs, screenshots) |
| `docs/diagrams/` | Architecture & workflow vector SVGs and rendered PNGs |
| `docs/template/openverse-r2-template3-editable.docx` | Untouched original OpenVerse project report template |
| `docs/report/` | Completed editable DOCX and 10-page A4 PDF report |
| `scripts/` | Python scripts for building DOCX and PDF reports |
| `tasks/` | Development plan and task checklist |

---

## AI Usage Disclosure

Google Antigravity (Gemini) assisted with benchmark lookup, Java/JUnit 5 scaffolding, bug fixes, SVG diagram drafting, and report formatting. All Maven builds, unit tests, benchmark reproductions, Docker unavailability checks, JSON/HTML outputs, and Firefox screenshots were executed locally and verified directly from tool output. Team names/roles remain clearly marked placeholders (`TBD`). BumpTrace itself contains no runtime AI/LLM components.
