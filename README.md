# BumpTrace

**Evidence-first diagnostics for breaking Java/Maven dependency updates.**

BumpTrace compares pre-update and breaking Maven dependency trees, inspects changed dependency JAR bytecode with **OW2 ASM**, reproduces builds in isolated workspace copies, runs controlled single-dependency counterfactual reversion experiments, and generates structured JSON + standalone HTML diagnostic reports.

> Built as a focused prototype (`v0.1.0-SNAPSHOT`) for **OpenVerse '26 Round 2**.

---

## Key Principle

BumpTrace never claims a dependency caused a failure unless experimental evidence supports it:

- **`CONFIRMED_CAUSE`** — emitted **only** when the pre-update baseline passes, the breaking update fails with a reproducible (non-environment) signature, **and** reverting that single dependency restores a passing build (`exit 0`).
- **`SIGNATURE_CHANGED`** — reverting changed the failure category or signature (interacting/partial cause).
- **`NO_EFFECT`** — reverting alone reproduced the same failure.
- **`ENVIRONMENT_ERROR`** — network/TLS issues, timeouts, JDK mismatches, or inaccessible Docker socket (never blamed on a dependency).
- **`INCONCLUSIVE`** — baseline already failed, breaking passed, or workspace patch failed.

---

## Requirements

- **Java:** OpenJDK 21 (`JAVA_HOME` set accordingly)
- **Maven:** Apache Maven 3.9+
- **Internet access** (first run only, to resolve Maven Central artifacts into `~/.m2/repository`)
- **Docker:** Optional. BumpTrace probes `docker info` honestly; if the daemon socket is unavailable or permission is denied, `--use-docker` reports `ENVIRONMENT_ERROR` and default mode uses isolated temp-copy workspaces (`LOCAL_ISOLATED_TEMP_COPY`).

---

## Build & Test

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"

mvn -B -ntp test package
```

Verified result (`target/surefire-reports/`): **13 tests run, 0 failures, 0 errors, 0 skipped** across 6 test classes (`BytecodeApiDifferTest`, `CounterfactualInvestigatorTest`, `DependencyDifferTest`, `FailureClassifierTest`, `PomPatcherTest`, `ReportWritersTest`).

Shaded executable JAR output: `target/bumptrace-0.1.0-SNAPSHOT.jar`.

---

## CLI Usage

```bash
# 1. Check Java, Maven, and Docker isolation availability honestly
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar doctor

# 2. Compare Maven dependency trees only
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar diff \
  --pre /path/to/pre \
  --breaking /path/to/breaking

# 3. Inspect removed public/protected bytecode symbols between two JAR versions (OW2 ASM)
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar bytecode-diff \
  --group org.assertj --artifact assertj-core --from 3.22.0 --to 3.23.0

# 4. Run full end-to-end diagnosis (tree diff + ASM + controlled builds + counterfactuals)
java -jar target/bumptrace-0.1.0-SNAPSHOT.jar analyze \
  --case-id 0968864d08e0fce1e5e1caaf89afddd2cc1b2569 \
  --project assertj/assertj-guava \
  --pre-ref 5705970602 \
  --breaking-ref 0968864d08 \
  --pre /path/to/assertj-pre \
  --breaking /path/to/assertj-breaking \
  --goals test-compile \
  --json-out examples/assertj-guava-0968864d08/report.json \
  --html-out examples/assertj-guava-0968864d08/report.html
```

Pass `--use-docker` to require container execution (returns exit code `2` with `ENVIRONMENT_ERROR` if Docker daemon access is unavailable).

---

## Reproducing the Validated BUMP Benchmark Case

Selected case: **`assertj/assertj-guava` PR #98** (`0968864d08e0fce1e5e1caaf89afddd2cc1b2569` — `org.assertj:assertj-core` `3.22.0 → 3.23.0`, `ENFORCER_FAILURE`).

```bash
mkdir -p /tmp/bump-cases /tmp/bump-worktrees
git clone --filter=blob:none --no-checkout https://github.com/assertj/assertj-guava.git /tmp/bump-cases/assertj-guava
git -C /tmp/bump-cases/assertj-guava fetch --depth=2 origin 0968864d08e0fce1e5e1caaf89afddd2cc1b2569
git -C /tmp/bump-cases/assertj-guava worktree add --detach /tmp/bump-worktrees/assertj-pre 5705970602ede90f3dc8c001d0d749461c20d56f
git -C /tmp/bump-cases/assertj-guava worktree add --detach /tmp/bump-worktrees/assertj-breaking 0968864d08e0fce1e5e1caaf89afddd2cc1b2569
```

Then run command `#4` above.

### Captured Real Results (`examples/assertj-guava-0968864d08/`)
- **Pre-update (`5705970602`):** `PASS` (`NONE`, exit `0`, `8,948 ms`)
- **Breaking update (`0968864d08`):** `REPRODUCED_FAILURE` (`ENFORCER_FAILURE`, exit `1`, `4,331 ms`) — `Found Banned Dependency: net.bytebuddy:byte-buddy:jar:1.12.10`
- **Tree diff:** 1 direct change (`org.assertj:assertj-core` `3.22.0 → 3.23.0`), **1 hidden transitive addition** (`net.bytebuddy:byte-buddy:1.12.10`, compile scope, depth 2)
- **OW2 ASM diff:** `assertj-core` dropped from `2,985` → `737` public/protected classes (`2,277` removed symbols, predominantly unshaded `org.assertj.core.internal.bytebuddy.*`)
- **Counterfactual reversion:** Pinning `org.assertj:assertj-core` back to `3.22.0` restored `PASS` (exit `0`, `9,988 ms`) → **`CONFIRMED_CAUSE`**

---

## Repository Index

| Path | Description |
|---|---|
| `src/main/java/dev/bumptrace/` | Modular Java 21 prototype (`resolver`, `bytecode`, `runner`, `experiment`, `report`, `model`, `service`, `BumpTraceCli`) |
| `src/test/java/dev/bumptrace/` | JUnit 5 automated test suite (13 tests) |
| `docs/research/phase1-bump-research.md` | BUMP benchmark research, tool comparison & case justification |
| `examples/assertj-guava-0968864d08/` | Real `report.json`, `report.html`, `doctor.txt`, `test-results.txt`, `docker-probe.txt`, and Firefox screenshots |
| `docs/diagrams/` | Architecture & workflow vector SVGs and rendered PNGs |
| `docs/template/openverse-r2-template3-editable.docx` | Untouched copy of original OpenVerse Round 2 template |
| `docs/report/BumpTrace-OpenVerse-R2-Report.docx` | Completed 10-page editable DOCX report (with honest team placeholders) |
| `docs/report/BumpTrace-OpenVerse-R2-Report.pdf` | Completed 10-page A4 vector PDF report |
| `scripts/` | Reproducible Python scripts used to build the DOCX and PDF reports |

---

## Honest Limitations

1. **Docker access:** On this development host, `unix:///var/run/docker.sock` returned `permission denied`, so live runs used isolated temporary workspace copies sharing `~/.m2/repository` rather than containers.
2. **Single-change counterfactuals:** Reverts one dependency version at a time; coupled multi-dependency upgrades may return `NO_EFFECT` or `SIGNATURE_CHANGED`.
3. **Static bytecode scope:** OW2 ASM detects removed public/protected classes, constructors, methods, and fields; behavioral/runtime changes without signature removals require test execution.
4. **Single benchmark case validated end-to-end:** Full evaluation across all 571 BUMP cases is future work.
5. **DOCX/PDF toolchain note:** LibreOffice (`soffice`) and `defusedxml` were not installed on this host. The `.docx` XML and ZIP integrity were validated via Python stdlib `xml.etree.ElementTree`, and the matching 10-page PDF was rendered directly with PyCairo.

---

## AI Usage Disclosure

Google Antigravity (Gemini) assisted with benchmark lookup, Java/JUnit 5 scaffolding, SVG diagram drafting, and DOCX/PDF formatting. All Maven builds, unit tests (`13/13`), benchmark reproductions, Docker unavailability checks, JSON/HTML reports, and Firefox screenshots were executed locally and verified directly from tool output. Team names/roles remain clearly marked placeholders (`TBD`). BumpTrace itself contains no runtime AI/LLM components.
