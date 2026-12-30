# BumpTrace — Judge Explanation Guide

## 30-Second Explanation
When a developer updates a Maven dependency and a previously passing build starts failing, BumpTrace answers one question with reproducible evidence: **did that specific dependency update actually cause the failure?** It compares resolved dependency trees, inspects bytecode API changes with OW2 ASM, reproduces both builds in fresh workspace copies, runs tree-verified counterfactual reversion/exclusion experiments, and writes self-contained JSON and HTML reports.

## 90-Second Explanation
Automated update bots make dependency bumps look like one-line version changes, but transitive additions and packaging shifts frequently break Maven builds. Standard dependency-diff tools tell you *what changed*, and raw Maven logs tell you *where the build stopped* — neither verifies *causation*.

BumpTrace bridges that gap with a 5-stage deterministic pipeline (no runtime AI/LLM calls):
1. **Resolve & diff dependency trees** per module using Maven's `dependency:tree` (capturing direct/transitive paths, scopes, types, and classifiers).
2. **Inspect bytecode API changes** with OW2 ASM, separating relocated/unshaded companion classes, bridge methods, and superclass moves from unmatched signatures.
3. **Reproduce baseline and breaking builds** in fresh temporary workspace copies (repeated when `--repeat-confirmations >= 2` to catch flaky tests).
4. **Run controlled counterfactual experiments** — revert one candidate version (or exclude one added transitive dependency), **re-verify the patched tree**, and rerun the same Maven goals.
5. **Emit evidence-backed reports** (schema v1.0 JSON + escaped standalone HTML).

On `simplelocalize/simplelocalize-cli`, updating `org.yaml:snakeyaml` from `1.24` to `2.0` caused a compilation error (`Class<Configuration>` cannot be converted to `LoaderOptions`). BumpTrace flagged 52 unmatched ASM signatures, reverted `snakeyaml` to `1.24`, confirmed the resolved tree changed, and reproduced a passing build → `CONFIRMED_CAUSE`.

## 3-Minute Technical Explanation
BumpTrace is a **Maven-focused Java 21 diagnostic CLI** (with an optional loopback-only HTTP interface).

- **Scope:** Maven only (`pom.xml` projects). Gradle, Bazel, and other build systems are future work.
- **Why not just `mvn dependency:tree` or `japicmp`?** Existing tools do tree diffing or binary compatibility scanning very well. BumpTrace does not try to replace them; it *combines* resolved graph diffs with controlled build reproduction and **tree-verified counterfactual testing**. A version change or unmatched bytecode signature alone never earns `CONFIRMED_CAUSE`.
- **What `CONFIRMED_CAUSE` actually establishes:**
  1. The pre-update baseline passed.
  2. The breaking revision reproduced a non-environment failure.
  3. The single candidate dependency pin was restored and re-verified via `dependency:tree`.
  4. The patched build passed across repeated fresh workspace copies with no detected unrelated dependency side effects.
- **What it does NOT establish:** It does **not** prove the reverted version is a safe long-term fix (e.g., security fixes may be reverted), does **not** prove an `<exclusion>` is runtime/OSGi-safe (`TRIGGER_LOCATED` means trigger only), and does **not** perform multi-dependency delta debugging for coupled updates.
- **Current validation:** 103/103 JUnit 5 tests (21 classes), 8/8 controlled end-to-end Maven fixtures (`scripts/run_phase11_fixtures.py`), 7 selected BUMP benchmark cases (5 `CONFIRMED_CAUSE` + 2 `REPRODUCED_BUT_UNCONFIRMED`), and local rootless Docker runtime validation on Linux.

## Environment Matrix (Java 11 vs Java 21)

Results are **not** silently pooled into a single accuracy metric.

| Validation Set | Build JDK | Target JDK | Maven / OS | Note |
|---|---|---|---|---|
| Automated JUnit 5 suite (103 tests) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | CI also passes on Ubuntu, macOS, Windows (Java 21) |
| Controlled fixtures A–H (8/8) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | Synthetic isolated repo via `scripts/run_phase11_fixtures.py` |
| `assertj-guava` (`0968864d08`) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | BUMP metadata specifies Java 11 |
| `simplelocalize-cli` (`0a11c04038`) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | BUMP metadata specifies Java 11 |
| `feedzai/pdb` (`04c07b066b`) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | BUMP metadata specifies Java 11 |
| `jcabi-http`, `Kauri`, `cucumber-reporting` | OpenJDK 21.0.13.1 | Temurin JDK 11.0.33.1+1 | 3.9.12 / Linux | Matches BUMP Java 11 target |
| `dependency-lock-maven-plugin` (`5d2262cc6f`) | OpenJDK 21.0.13.1 | OpenJDK 21.0.13.1 | 3.9.12 / Linux | Reproduced `DEPENDENCY_LOCK_FAILURE`, remained `REPRODUCED_BUT_UNCONFIRMED` |

**Benchmark disclaimer:** 7 selected BUMP cases demonstrate end-to-end feasibility across all 5 BUMP failure categories — they are **not** a statistically representative accuracy evaluation. BumpTrace makes **no** precision, recall, or accuracy percentage claims.

## Delta Debugging & Coupled Updates
Multi-dependency delta debugging is **not** implemented. BumpTrace reverts one `VERSION_CHANGED` dependency at a time because testing arbitrary subsets scales exponentially (`2^n`) in full Maven build time. When two upgrades must move together to restore a green build, single-change reversion safely stops at `REPRODUCED_BUT_UNCONFIRMED` or `INCONCLUSIVE` instead of guessing.
