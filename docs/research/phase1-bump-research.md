# Phase 1 — Research & Benchmark Case Validation

## 1. The BUMP Benchmark

**BUMP** (*Benchmark of Reproducible Breaking Dependency Updates*, SANER 2024) provides real-world, reproducible breaking dependency updates in Java projects built with Apache Maven.

- **Paper:** Frank Reyes, Yogya Gamage, Gabriel Skoglund, Benoit Baudry, and Martin Monperrus. *"BUMP: A Benchmark of Reproducible Breaking Dependency Updates."* SANER 2024. arXiv: https://arxiv.org/abs/2401.09906 (DOI: `10.1109/SANER60148.2024.00024`).
- **GitHub Repository:** https://github.com/chains-project/bump/
- **Zenodo Archive:** https://zenodo.org/records/10041883 (`bump.tar.gz`, ~149.9 GB compressed; ~250 GB free disk space recommended to load all 1,142 pre/breaking Docker images).

### Dataset Structure (verified directly against `chains-project/bump`)
The repository organizes JSON metadata records by reproduction status under `data/`:
- `data/benchmark/` — **571** successfully reproduced breaking dependency updates (confirmed via GitHub API listing).
- `data/in-progress-reproductions/` — candidate updates awaiting reproduction.
- `data/sanity-check-failures/` — candidates filtered out by sanity checks.
- `data/unsuccessful-reproductions/` — failed reproduction records.

Each file is named `<breakingCommitSHA>.json` and stores the GitHub PR URL, project/organization, `preCommit` / `breakingCommit`, `prAuthor`, `updatedDependency` (groupId, artifactId, previousVersion, newVersion, scope, versionUpdateType, Maven Central source links), `javaVersionUsedForReproduction`, `failureCategory`, and `docker run ghcr.io/chains-project/breaking-updates:<sha>{-pre,-breaking}` reproduction commands.

### Failure Categories Reported in arXiv:2401.09906
Across the 571 reproducible updates in 153 Java/Maven projects:

| Category | Count | Share | Typical Root Cause |
|---|---:|---:|---|
| Compilation Failure | 243 | 43% | Removed/changed APIs, constructor/method signatures, incompatible types |
| Test Failure | 188 | 33% | Behavioral/runtime changes passing compilation but failing tests |
| Enforcer Failure | 121 | 21% | Violated `maven-enforcer-plugin` rules (e.g., `bannedDependencies`, `dependencyConvergence`) |
| Dependency Lock Failure | 14 | 2% | Lockfile or checksum mismatches |
| Dependency Resolution Failure | 5 | 1% | Missing artifacts or unresolvable dependency graph |

*(Note: Percentages are rounded as reported in the BUMP paper; counts sum to 571.)*

---

## 2. Existing Tools vs. BumpTrace's Value

| Tool | Primary Role | What It Already Solves Well | Gap That BumpTrace Addresses |
|---|---|---|---|
| **Dependabot / Renovate** | Automated PR updater | Discovers newer versions, opens single-line bump PRs | Reports CI pass/fail only; does not isolate transitive culprits or run controlled reversion experiments |
| **Maven Enforcer Plugin** | Build policy gate | Detects banned dependencies, convergence clashes, Java versions | Fails build with a rule message; does not compare pre/post trees, inspect bytecode diffs, or automate counterfactual confirmation |
| **japicmp / Revapi** | Bytecode/API diffing | Flags binary/source API incompatibilities between two JAR versions | Static API analysis alone cannot confirm whether an update *actually* caused a Maven build failure (e.g., Enforcer or behavioral failures) |
| **OpenRewrite** | Automated AST refactoring | Applies pre-authored migration recipes for known framework upgrades | Requires recipes for known migrations; not a root-cause diagnostic engine for unexpected breaking PRs |
| **BumpTrace (this prototype)** | **Evidence-based failure diagnostics** | Combines pre/post Maven tree diff, OW2 ASM bytecode diff, controlled build reproduction, failure classification (separating environment errors), and single-change counterfactual reversion experiments | Clearly reports `CONFIRMED_CAUSE` only when experimental reversion restores a green build, and stays honest when Docker or experiments are unavailable/inconclusive |

---

## 3. Selected & Validated Benchmark Case

- **BUMP Case ID (Breaking Commit SHA):** `0968864d08e0fce1e5e1caaf89afddd2cc1b2569`
- **Project:** `assertj/assertj-guava` (AssertJ fluent assertions for Guava)
- **PR URL:** https://github.com/assertj/assertj-guava/pull/98 (authored by `dependabot[bot]`)
- **Pre-Update Commit:** `5705970602ede90f3dc8c001d0d749461c20d56f`
- **One-Line `pom.xml` Change:** `org.assertj:assertj-core` `3.22.0` → `3.23.0` (`compile` scope, `minor` semver bump)
- **BUMP Recorded Failure Category:** `ENFORCER_FAILURE`
- **BUMP Recorded Java Version:** `11`
- **Source / Comparison Links:**
  - GitHub compare: https://github.com/assertj/assertj-core/compare/assertj-core-3.22.0...assertj-core-3.23.0
  - Pre sources: https://repo1.maven.org/maven2/org/assertj/assertj-core/3.22.0/assertj-core-3.22.0-sources.jar
  - Breaking sources: https://repo1.maven.org/maven2/org/assertj/assertj-core/3.23.0/assertj-core-3.23.0-sources.jar
- **License:** Apache-2.0

### Why This Case Was Chosen
1. **Practical & lightweight:** Single-module Maven project (~39 main sources, 87 test sources) that reproduces without downloading the 149.9 GB Zenodo Docker archive.
2. **Deceptively subtle failure:** Dependabot proposed a **minor** version bump (`3.22.0 → 3.23.0`), and the PR diff does **not** mention `net.bytebuddy:byte-buddy` anywhere.
3. **Real transitive dependency impact:** `assertj-guava`'s `maven-enforcer-plugin` `bannedDependencies` rule restricts `compile`-scope artifacts strictly to `org.assertj:assertj-core`. Updating to `3.23.0` introduces a **new transitive `compile` dependency** (`net.bytebuddy:byte-buddy:1.12.10`), breaking the build.
4. **Fast, clean local reproduction:** Verified on OpenJDK 21 + Apache Maven 3.9.12 (pre passes `test-compile` in ~22s / `validate` in ~4.5s; breaking fails `enforcer:enforce` in ~10s).

### Local Reproduction Environment (Verified)
- **OS:** Linux (`7.0.0-48-generic`, `amd64`)
- **JDK Used:** OpenJDK `21` (`/usr/lib/jvm/java-21-openjdk-amd64`) *(note: BUMP originally used JDK 11; the project compiles cleanly on JDK 21 with its existing `pom.xml` `[11,)` enforcer rule)*
- **Maven:** Apache Maven `3.9.12`
- **Docker:** CLI `29.10.2` installed, **daemon socket returned `permission denied` (`unix:///var/run/docker.sock`)** — documented honestly; local isolated temp-copy Maven runner was used instead.

### Actual Failure Signature Captured Locally
```text
[INFO] --- enforcer:3.0.0:enforce (enforce-java-and-dependencies) @ assertj-guava ---
[WARNING] Rule 0: org.apache.maven.plugins.enforcer.BannedDependencies failed with message:
Found Banned Dependency: net.bytebuddy:byte-buddy:jar:1.12.10
Use 'mvn dependency:tree' to locate the source of the banned dependencies.
[ERROR] Failed to execute goal org.apache.maven.plugins:maven-enforcer-plugin:3.0.0:enforce (enforce-java-and-dependencies) on project assertj-guava: Some Enforcer rules have failed.
```

---

## 4. Phase 5 — Expanded Benchmark Validation (3 Real Categories)

In Phase 5, we scanned all **571** JSON records in `chains-project/bump` `data/benchmark/` (excluding the 149.9 GB Zenodo Docker archive), shortlisted **6** distinct candidate cases spanning `COMPILATION_FAILURE` and `TEST_FAILURE`, attempted **4** new cases alongside the existing AssertJ case, and validated **2** new real-world cases end-to-end on OpenJDK `21.0.13.1` (`--goals verify --repeat-confirmations 2`).

### Shortlist & Attempt Outcomes

| BUMP SHA | Project & PR | Category | Dependency Update | Java (BUMP) | Outcome on OpenJDK 21 |
|---|---|---|---|---|---|
| `0968864d08` | `assertj/assertj-guava` PR #98 | `ENFORCER_FAILURE` | `org.assertj:assertj-core` `3.22.0 → 3.23.0` (`minor`) | `11` | **Validated** (`CONFIRMED_CAUSE`; exclusion `TRIGGER_LOCATED`, not safe fix) |
| `0a11c04038` | `simplelocalize/simplelocalize-cli` PR #74 | `COMPILATION_FAILURE` | `org.yaml:snakeyaml` `1.24 → 2.0` (`major`) | `11` | **Validated** (`CONFIRMED_CAUSE`, `2/2` passed) |
| `04c07b066b` | `feedzai/pdb` PR #364 | `TEST_FAILURE` | `org.slf4j:slf4j-api` `1.7.36 → 2.0.4` (`major`) | `11` | **Validated** (`CONFIRMED_CAUSE`, `2/2` passed) |
| `12684ee6cf` | `damianszczepanik/cucumber-reporting` PR #1098 | `TEST_FAILURE` | `commons-io:commons-io` `2.7 → 2.11.0` (`minor`) | `11` | Attempted — **baseline failed on JDK 21** (`Unsupported class file major version 65` from JMockit); honestly reported `INCONCLUSIVE` |
| `60c05d7f41` | `artipie/http` PR #552 | `TEST_FAILURE` | `org.junit.jupiter:junit-jupiter-engine` `5.8.1 → 5.10.0` (`minor`) | `11` | Attempted — **unavailable** (`Repository not found` on GitHub) |
| `bd46a7fe95` | `jcabi/jcabi-http` PR #408 | `TEST_FAILURE` | `com.fasterxml.jackson.core:jackson-databind` `2.14.1 → 2.15.2` (`minor`) | `11` | Attempted — **baseline failed on JDK 21** (`NoSuchFieldError: JCTree$JCImport.qualid` from Lombok on `javac` 21); honestly reported `INCONCLUSIVE` |

### Comparative Results Table (3 Validated Cases)

| Case | Original BUMP Category | Observed Category | Baseline | Breaking Build | BumpTrace Diagnosis | Reversion | Confirmation |
|---|---|---|---|---|---|---|---|
| `assertj/assertj-guava` (`0968864d08`) | `ENFORCER_FAILURE` | `ENFORCER_FAILURE` | `PASS` (`19,178 ms`) | `REPRODUCED_FAILURE` (`4,413 ms`) | `CONFIRMED_CAUSE` (`org.assertj:assertj-core`) | Direct pin `3.22.0` (`treeVerified=true`) | `2/2 passed` |
| `simplelocalize/simplelocalize-cli` (`0a11c04038`) | `COMPILATION_FAILURE` | `COMPILATION_FAILURE` | `PASS` (`100,423 ms`) | `REPRODUCED_FAILURE` (`8,718 ms`) | `CONFIRMED_CAUSE` (`org.yaml:snakeyaml`) | Direct pin `1.24` (`treeVerified=true`) | `2/2 passed` |
| `feedzai/pdb` (`04c07b066b`) | `TEST_FAILURE` | `TEST_FAILURE` | `PASS` (`154,972 ms`) | `REPRODUCED_FAILURE` (`26,939 ms`) | `CONFIRMED_CAUSE` (`org.slf4j:slf4j-api`) | `<dependencyManagement>` override `1.7.36` (`treeVerified=true`) | `2/2 passed` |

- **BUMP dataset size:** 571 reproducible records (`data/benchmark/`).
- **Cases attempted (total across Phases 1–5):** 6 (1 existing + 5 new attempts).
- **Cases reproduced & diagnosed end-to-end:** **3** (`ENFORCER_FAILURE`, `COMPILATION_FAILURE`, `TEST_FAILURE`).
- **Artifacts:** `examples/assertj-guava-0968864d08/`, `examples/simplelocalize-cli-0a11c04038/`, `examples/pdb-04c07b066b/`.
- **Known environment deviation:** BUMP originally reproduced all three cases on **Java 11**; no JDK 11 is installed on this host, so all local runs used **OpenJDK `21.0.13.1`**.
- **Categories not yet validated:** `DEPENDENCY_LOCK_FAILURE` (14 in BUMP) and `DEPENDENCY_RESOLUTION_FAILURE` (5 in BUMP; tested only via synthetic fixture, not a live BUMP case).

---

## 5. Phase 6 — `DEPENDENCY_LOCK_FAILURE` Investigation

- **BUMP Case ID:** `5d2262cc6f0c2e204919fd91338f2004891cb1be` (`vandmo/dependency-lock-maven-plugin` PR #69, pre-commit `39ad8fcef81655f93c17218fc4b9d7c28ad4b5c3`)
- **Changed file:** `.dependency-lock/pom.xml` only (`com.google.guava:guava` `31.1-jre → 32.0.0-jre`, `scope=provided`). Root `pom.xml` was **not** modified.
- **Local reproduction (OpenJDK `21.0.13.1`, Maven `3.9.12`):**
  - Pre (`39ad8fcef8`): `PASS` (`exit 0`, `14,629 ms` inside BumpTrace / `56.491 s` standalone)
  - Breaking (`5d2262cc6f`): `REPRODUCED_FAILURE` (`DEPENDENCY_LOCK_FAILURE`, `exit 1`, `4,126 ms`) — `Expected com.google.guava:guava:jar:32.0.0-jre:provided:jar but found com.google.guava:guava:jar:31.1-jre:provided:jar`
- **BumpTrace verdict:** **`REPRODUCED_BUT_UNCONFIRMED`** (`0 changed, 0 added, 0 removed` in root `pom.xml` tree diff; `0` counterfactual experiments run).
- **Honest status:** Reproduced and accurately classified, **not** counted as a `CONFIRMED_CAUSE` case because BumpTrace does not yet perform lockfile-aware diffing or counterfactual patching.
- **Artifacts:** `examples/dependency-lock-5d2262cc6f/{cli-output.txt,report.json,report.html}` (no secrets or personal paths; `/tmp/` paths inside raw Maven logs reflect ephemeral scratch workspaces).

---

## 6. Phase 6b — `DEPENDENCY_RESOLUTION_FAILURE` Investigation (`funkemunky/Kauri` PR #56)

- **BUMP Case ID:** `919c808279d233d4babd9b2321606620786febaa` (`funkemunky/Kauri` PR #56, pre-commit `a279fe3bca1281a45930c39f05bc40f5dbf7af3c`)
- **Structure:** 3-module Maven reactor (`API`, `Impl`, `Detections`) with custom repositories (`nexus.funkemunky.cc`, `jitpack.io`).
- **Changed file:** `pom.xml` (`cc.funkemunky.utils:lombok` `1.18.0 → 1.18.24`, `scope=provided`).
- **Local reproduction (OpenJDK `21.0.13.1`, Maven `3.9.12`):**
  - Pre (`a279fe3b`): `exit 1` — `lombok:1.18.0` resolved, **but** compilation failed on JDK 21 (`NoSuchFieldError: JCTree$JCImport.qualid`, Lombok vs. `javac` 21 incompatibility).
  - Breaking (`919c8082`): `exit 1` — `DEPENDENCY_RESOLUTION_FAILURE` reproduced (`Could not find artifact cc.funkemunky.utils:lombok:jar:1.18.24 in funkemunky-releases / jitpack.io / central`).
- **Honest status:** **Invalidated / `INCONCLUSIVE` on OpenJDK 21** because the pre-update baseline failed under JDK 21 (BUMP originally used Java 11). BumpTrace was not claimed to diagnose it, and it is **not** counted as a validated benchmark case.

---

## 7. Phase 7 — Java 11 Re-Evaluation of Previously Invalidated Candidates

Installed user-local **Eclipse Temurin JDK `11.0.33.1+1`** (`OpenJDK11U-jdk_x64_linux_hotspot_11.0.33.1_1.tar.gz`) under `$HOME/.local/jdk/jdk-11.0.33.1+1` without modifying system Java, global `JAVA_HOME`, or CI:
- **Published & verified SHA-256:** `3119b6dd17543e8e61fd0186f9325414bf2601270bf1edf8a314b9a51c5fb89d` (exact match).
- All target builds executed with `--java-home "$HOME/.local/jdk/jdk-11.0.33.1+1"` while BumpTrace itself ran on OpenJDK `21.0.13.1`.

### Results on Temurin Java 11

1. **`damianszczepanik/cucumber-reporting` PR #1098 (`12684ee6cf`, `commons-io` `2.7 → 2.11.0`, `TEST_FAILURE`):**
   - Pre (`3a51ded9c1`): `PASS` (`exit 0`, `47.389 s`) | Breaking (`12684ee6cf`): `REPRODUCED_FAILURE` (`TEST_FAILURE`, `exit 1`, `25.327 s`)
   - Reversion `-> 2.7`: **`INCONCLUSIVE` (`treeVerified=true`, `[attempts: 1/2 passed]`)** — attempt 2 failed under `maven-surefire-plugin:2.18.1:test`; `CONFIRMED_CAUSE` properly withheld.
   - Final verdict: **`REPRODUCED_BUT_UNCONFIRMED`** | Artifacts: `examples/cucumber-reporting-12684ee6cf/`.
   - ASM Diff: `4` unmatched signature(s), `4` moved to superclass.

2. **`jcabi/jcabi-http` PR #408 (`bd46a7fe95`, `jackson-databind` `2.14.1 → 2.15.2`, `TEST_FAILURE`):**
   - Pre (`846661ce04`): `PASS` (`exit 0`, `02:17 min`) | Breaking (`bd46a7fe95`): `REPRODUCED_FAILURE` (`TEST_FAILURE`, `exit 1`, `23.740 s`, `NoClassDefFound com/fasterxml/jackson/core/exc/StreamConstraintsException`)
   - Reversion `-> 2.14.1`: **`CONFIRMED_CAUSE` (`treeVerified=true`, `[attempts: 2/2 passed]`)**
   - Artifacts: `examples/jcabi-http-bd46a7fe95/`.
   - ASM Diff: `42` unmatched signature(s), `0` relocated.

3. **`funkemunky/Kauri` PR #56 (`919c808279`, `cc.funkemunky.utils:lombok` `1.18.0 → 1.18.24`, `DEPENDENCY_RESOLUTION_FAILURE`):**
   - Pre (`a279fe3bca`): `PASS` (`exit 0`, all 3 modules `API`, `Impl`, `Detections` built in `27.277 s`) | Breaking (`919c808279`): `REPRODUCED_FAILURE` (`DEPENDENCY_RESOLUTION_FAILURE`, `exit 1`, `0.510 s`)
   - Reversion `-> 1.18.0`: **`CONFIRMED_CAUSE` (`treeVerified=true`, `[attempts: 2/2 passed]`)**
   - Artifacts: `examples/kauri-919c808279/`.
   - **Limitations documented:** ASM diff is `UNAVAILABLE` (Aether queries Maven Central only; `1.18.24` does not exist in any repo). In this 3-module reactor, Maven overwrote the single `dependency:tree` `-DoutputFile`, so provenance reflected only the last module (`Detections`).

### Cumulative Benchmark Accounting (Out of `571` BUMP Records)

- **Attempted:** **`8`** distinct candidates
- **`CONFIRMED_CAUSE` (`2/2`):** **`5`** (`assertj-guava`, `simplelocalize-cli`, `feedzai/pdb`, `jcabi-http`, `Kauri`)
- **`REPRODUCED_BUT_UNCONFIRMED`:** **`2`** (`dependency-lock-maven-plugin`, `cucumber-reporting`)
- **Unavailable on GitHub:** **`1`** (`artipie/http` PR #552)
- **Automated JUnit 5 unit tests (counted separately):** `58` passing (`0` failures, `0` errors, `0` skipped)

---

## 8. Phase 8 — Multi-Module Dependency Intelligence & Kauri Re-Evaluation

**Goal:** Fix the single-`-DoutputFile` reactor collision exposed by `funkemunky/Kauri` PR #56 without altering existing benchmark artifacts or inflating benchmark counts.

### Implementation Summary
- **Per-module capture:** For multi-module reactors (`discovered.size() > 1`), `MavenTreeResolver.resolveReactorTrees()` runs `mvn -B -ntp [-o] --fail-at-end org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree -DoutputType=text -DoutputFile=target/bumptrace-tree-<uuid>.txt`, parses each module's independent output file, records missing/malformed outputs as `FAILED` (`partialCoverage=true`), and deletes all temp files in `finally`. Single-module projects retain the exact `resolveProjectTree()` path.
- **Module matching & aggregation:** `DependencyDiffer.diffReactor()` prefers unique Maven coordinates (`groupId:artifactId`), falls back to normalized `relativeModulePath`, flags unmatched/ambiguous modules explicitly, and `aggregate()` deduplicates shared changes for downstream analysis.
- **Counterfactual safety:** `CounterfactualInvestigator` deduplicates candidates by `gaKey` and verifies patched versions across **all** analyzed reactor modules via `ReactorTreeVerifier` (downgrading to `INCONCLUSIVE` if any module cannot be verified).
- **Reporting:** Added additive `reactorDependencySummary` field to JSON schema `1.0`, plus multi-module summary sections in CLI and HTML reports (omitted for single-module projects).

### Kauri Phase 8 Re-Evaluation (Not a New Benchmark Case)
- **Artifacts:** [`examples/kauri-phase8-919c808279/`](../../examples/kauri-phase8-919c808279/) (original Phase 7 artifact [`examples/kauri-919c808279/`](../../examples/kauri-919c808279/) preserved unchanged).
- **JDK:** User-local Temurin `jdk-11.0.33.1+1` (`--goals verify --repeat-confirmations 2`).
- **Modules captured:** **`4/4`** (`dev.brighten.anticheat:Kauri` `.`, `dev.brighten.anticheat:API` `API`, `dev.brighten.anticheat:Impl` `Impl`, `dev.brighten.anticheat:Detections` `Detections`), `0` failed, `4` affected, `partialCoverage: false`.
- **Attribution:** Each module independently reported `cc.funkemunky.utils:lombok: 1.18.0 -> 1.18.24 (direct)`.
- **Aggregation & counterfactual:** Deduplicated to `1` reversion candidate (`cc.funkemunky.utils:lombok -> 1.18.0`), verified across all `4` modules, **`CONFIRMED_CAUSE` (`2/2` confirmations)**.
- **Pre / Breaking builds:** Pre `PASS` (`exit 0`, `16708 ms`), Breaking `REPRODUCED_FAILURE` (`DEPENDENCY_RESOLUTION_FAILURE`, `exit 1`, `2801 ms`).
- **Remaining limitations:** ASM diff remains `UNAVAILABLE` (Maven Central-only Aether lookup). Counterfactual POM patching still targets the root `pom.xml`; module-local patching for non-inherited child-only declarations remains future work.

### Updated Test & Benchmark Accounting
- **Benchmark counts (unchanged):** `8` attempted out of `571` BUMP records → `5` `CONFIRMED_CAUSE`, `2` `REPRODUCED_BUT_UNCONFIRMED`, `1` unavailable (`artipie/http` PR #552).
- **Automated JUnit 5 tests (counted separately):** **`65`** passing (`0` failures, `0` errors, `0` skipped — original `58` + `7` in `MultiModuleDependencyTest`, including a real synthetic 3-module Maven reactor integration test).

---

## 9. Phase 9B — Module-Local Counterfactual Intelligence

**Scope:** Narrowed in-reactor declaration ownership resolution and safe multi-module patch targeting without guessing unsupported Maven semantics.

### Capabilities Verified
- `DeclarationOwnershipResolver` walks in-reactor `<parent>` chains with strict workspace path-containment (`ensureContained`, blocking `..` traversal and symlink escapes).
- Supports: literal `<dependencies>` versions (root or child), simple `${prop}` properties (parent or child override), in-reactor `<dependencyManagement>`, and multiple independent child-module declarations of the same GA (patched in one isolated temp workspace).
- `PomPatcher.pinPropertyValue(...)` deterministically reverts resolved `<properties>` entries.
- `CounterfactualInvestigator` enforces `expectedModuleIds` verification across all relevant modules and detects unrelated post-patch dependency version changes (disclosing them and downgrading to `INCONCLUSIVE`).
- Unsupported/ambiguous cases (`BOM_IMPORT`, `PROFILE_CONTROLLED`, composite/chained/built-in properties, external parents) are skipped as `INCONCLUSIVE`.

### Verification Results
- **OpenJDK 21 (`mvn -B -ntp clean verify`):** **`71` tests passed, `0` failures, `0` errors, `0` skipped** (`BUILD SUCCESS` in `43.857 s`; original `65` + `6` in `ModuleLocalCounterfactualTest`).
- **Kauri regression (Temurin `jdk-11.0.33.1+1`, output `<temp-dir>/`):** `4/4` modules analyzed, `[pom.xml] Pinned direct <dependency> cc.funkemunky.utils:lombok -> 1.18.0` (`SHARED_INHERITED`), verified across all `4` modules with zero unrelated side effects, **`CONFIRMED_CAUSE` (`2/2`)**. Existing `examples/kauri-919c808279/` and `examples/kauri-phase8-919c808279/` preserved untouched.
- **Benchmark counts (unchanged):** `8` attempted out of `571` BUMP records (`5` `CONFIRMED_CAUSE`, `2` `REPRODUCED_BUT_UNCONFIRMED`, `1` unavailable).

---

> **Current Status Note:** This document preserves the historical Phase 1–9B research log and test counts as recorded at each milestone. As of Phase 11 &amp; OpenVerse Round 3, BumpTrace passes **`103/103` automated JUnit 5 tests across `21` classes** (`mvn -B clean verify`, OpenJDK 21), **`8/8` controlled end-to-end Maven fixtures** (`scripts/run_phase11_fixtures.py`), and **local rootless Docker runtime validation on Linux** (rootful, macOS, and Windows Docker remain unverified; `MavenTreeResolver` still runs on the host before Docker builds). See [`README.md`](../../README.md) for the current summary.
