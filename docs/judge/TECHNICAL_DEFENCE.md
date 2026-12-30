# BumpTrace — Technical Defence & Judge Q&A Bank

Team: **`.git ignore`** · Leader: **Prayag Lohakare** · VIT Pune · Team size: 1 (solo)

## Core Concepts to Defend
- **Dependency mediation:** Maven selects the nearest definition in the graph (depth, then declaration order). `DependencyDiffer` retains the shallowest occurrence per `groupId:artifactId[:classifier][:type]`.
- **Direct vs transitive:** Depth 1 nodes are direct; depth ≥ 2 nodes are transitive. `assertj-core` is direct while `byte-buddy:1.12.10` is transitive.
- **OW2 ASM bytecode diffing:** Scans public/protected class surfaces (`SKIP_CODE | SKIP_DEBUG | SKIP_FRAMES`), separates relocated companion JAR classes, bridge methods (covariant returns), and non-constructor superclass moves inside `postJar`. Remaining items are labeled **unmatched signatures**, never guaranteed breaking deletions.
- **Counterfactual gate:** `CONFIRMED_CAUSE` requires passing baseline, reproduced non-environment breaking failure, tree-verified single reversion, no unrelated side effects, and consistent repeated fresh-copy builds (`--repeat-confirmations`).
- **Rootless Docker UID mapping:** Inside rootless Docker on Linux, container UID `0` maps to the invoking unprivileged host UID (e.g., `1000`), while container UID `1000` maps to a subuid (`100999`). `DockerBuildRunner` permits `0:0` **only** when `docker info` reports `rootless`, the endpoint is a local `unix://` socket owned by the invoking host UID, and `DOCKER_HOST` is pinned across `docker info` and `docker run`.
- **HTML security & JSON schema v1.0:** All untrusted project strings are HTML-escaped via `HtmlReportWriter.esc()`. Reports keep backward-compatible `schemaVersion: "1.0"`.

---

## 26 Challenging Judge Questions & Accurate Answers

1. **What if a dependency update passes `dependency:tree` diffing but the build fails anyway?**
   BumpTrace runs the counterfactual only when both trees resolve and builds meet preconditions. If no dependency changed (Fixture D), it returns `REPRODUCED_BUT_UNCONFIRMED` rather than blaming anything.
2. **Can BumpTrace produce a false positive `CONFIRMED_CAUSE`?**
   Only in narrow edge cases — e.g., if a flaky test happens to fail twice in breaking runs and pass twice on reversion, or if an external unpinned resource shifts mid-run. Fresh workspace copies, `repeatConfirmations`, symmetric pre/post tree side-effect checks, and reproducibility fingerprints reduce that risk; they do not make it mathematically zero.
3. **Can BumpTrace produce a false negative (`INCONCLUSIVE` / `REPRODUCED_BUT_UNCONFIRMED`)?**
   Yes — intentionally. When coupled dependencies must revert together, when a lockfile owns the version (`dependency-lock-maven-plugin`), when Maven uses unsupported BOM/profile/external-parent syntax, or when a test is flaky (`cucumber-reporting`), BumpTrace refuses to claim `CONFIRMED_CAUSE`.
4. **Why not implement full delta debugging (`ddmin`)?**
   Full Maven builds take seconds to minutes. Single-change reversion keeps cost linear in candidate count (`O(k)`). Delta debugging for coupled updates is documented as future work.
5. **How do you handle Maven BOMs (`<scope>import</scope>`)?**
   BumpTrace does not patch imported BOMs; when ownership cannot be resolved strictly in-reactor, `DeclarationOwnershipResolver` skips patching and reports `INCONCLUSIVE`.
6. **How do you handle Maven `<profiles>`?**
   Profiles are not parsed for declaration ownership. If a profile overrides the pinned version, post-patch `dependency:tree` verification catches it and returns `PATCH_NOT_EFFECTIVE`.
7. **How do you handle external parent POMs?**
   Left unpatched (`INCONCLUSIVE`) because BumpTrace only modifies POMs contained inside the copied project workspace.
8. **What prevents a patch in module A from silently breaking module B?**
   `CounterfactualInvestigator.verifyPatchedTree` performs a symmetric pre/post reactor comparison across **all** analyzed modules (checking added, removed, and changed coordinates/scopes), disclosing unrelated changes and blocking confirmation if coverage is incomplete.
9. **What if a dependency causes a runtime-only regression with no unit test covering it?**
   BumpTrace can only observe what the configured Maven goals execute. If tests pass (`PASS`/`PASS`), it honestly returns `INCONCLUSIVE` (as in Fixture C).
10. **How do you handle flaky tests?**
    `AnalysisPipeline.runRepeatedBuild` executes each baseline/breaking build in a **fresh workspace copy** across `repeatConfirmations` attempts. Any disagreement downgrades the outcome to `INCONCLUSIVE` (demonstrated by Fixture H and BUMP's `cucumber-reporting`).
11. **What if `org.yaml:snakeyaml` has 52 unmatched ASM signatures — are all 52 guaranteed breaking?**
    No. Unmatched signatures may include visibility narrowing, erased generic bounds, or moves to external superclasses. In SimpleLocalize, the **compiler error** proves the breakage and the **verified reversion** establishes causation; ASM is supporting evidence.
12. **Why did `assertj-guava` have 2,260 relocated classes?**
    `assertj-core` `3.23.0` stopped shading Byte Buddy internally and pulled `net.bytebuddy:byte-buddy:1.12.10` transitively. Companion JAR indexing matched those 2,260 classes instead of flooding the report with false removals.
13. **Does `TRIGGER_LOCATED` on an `<exclusion>` mean the user should exclude the dependency?**
    No. On `assertj-guava`, excluding `byte-buddy` passed Maven Enforcer and 355 unit tests, yet `bnd-resolver` still pulled `byte-buddy` into OSGi `-runbundles`, and runtime callers could hit `NoClassDefFoundError`.
14. **Why is Docker mode NOT a full-pipeline sandbox?**
    `MavenTreeResolver` executes on the **host** before Docker builds run, so project-controlled `.mvn/extensions.xml` or plugins can execute outside the container. BumpTrace prints explicit CLI warnings and report findings about this.
15. **Why does rootless Docker run with `--user 0:0`?**
    In rootless user namespaces, container UID `0` maps to the invoking unprivileged host UID (`1000`), while container UID `1000` maps to an unprivileged subuid that cannot write bind-mounted workspace/repo dirs. `0:0` is strictly rejected unless the local Unix socket exists, is a socket, and belongs to the invoking host UID.
16. **Can a remote `ssh://` or `tcp://` rootless Docker daemon trigger `0:0`?**
    No. `verifyLocalRootlessSocketOwnership` rejects non-`unix://`, malformed, missing, non-socket, and foreign-owned endpoints, returning `ENVIRONMENT_ERROR`.
17. **Has rootful, macOS, or Windows Docker been runtime-tested?**
    No. Only local rootless Docker on Linux is runtime-validated. CI runs `mvn -B -ntp clean verify` on Ubuntu, macOS, and Windows (Java 21), which covers unit/integration tests and mocks, not live Docker containers.
18. **What stops a malicious Maven repo or ZIP upload from escaping the workspace?**
    `ZipSafetyExtractor` enforces entry count, compressed/uncompressed size limits, and path containment; `CounterfactualInvestigator.copyWorkspace` rejects symlinks escaping the source workspace; `DeclarationOwnershipResolver.ensureContained` enforces path containment on patch targets.
19. **How does BumpTrace keep `report.html` safe from XSS?**
    Every project-controlled string (coordinates, logs, signatures, findings, reproducibility fields) is escaped through `HtmlReportWriter.esc()`. Verified by `Phase11AdversarialValidationTest.htmlReportEscapesUntrustedContentAndRendersReproducibilityFingerprints`.
20. **How do you prevent `~/.m2/repository` cross-run contamination?**
    Optional `--isolated-session-repo` creates a fresh BumpTrace-owned temp repository per session and deletes it on exit (`finally`); `--local-repo <path>` uses a user-managed directory without deleting it.
21. **Why do you record SHA-256 hashes of `settings.xml` and `.mvn/` files instead of their contents?**
    To detect configuration drift between runs without leaking credentials, tokens, mirrors, or private paths into reports.
22. **Why keep `schemaVersion: "1.0"`?**
    Additive fields (`reproducibility`, `reactorDependencySummary`, `attemptsRun`) preserve backward compatibility with all historical reports under `examples/`.
23. **How do you distinguish an offline missing artifact from a real dependency regression?**
    In Fixture G (`--offline`), Maven logs `Cannot access ... in offline mode`. `FailureClassifier` returns `ENVIRONMENT_ERROR` (exit `2`) instead of falsely blaming the dependency bump.
24. **Why is the local HTTP server de-emphasised?**
    Because GitHub Pages only hosts static files and cannot execute Maven builds. The CLI is the primary, reproducible workflow; the loopback-only token-authenticated HTTP server is an optional local UI.
25. **Why only 7 BUMP benchmark cases instead of hundreds?**
    Full Maven reproduction across Java 11/21 environments is resource-intensive and the Zenodo Docker archive is ~250 GB. We deliberately chose 7 cases spanning all 5 BUMP categories plus 8 controlled fixtures — and explicitly state this is **not** a statistical accuracy evaluation.
26. **How does BumpTrace scale to large multi-module enterprise reactors?**
    Currently it runs one `dependency:tree` reactor invocation and up to `maxExperiments` sequential reversions in fresh workspace copies. Large reactors with dozens of changed dependencies can be slow; configurable caps (`--max-experiments`, `--max-bytecode-diffs`, `--timeout-seconds`) bound runtime and disclose skipped candidates in report findings.

---

## Honest AI Usage Disclosure
AI coding assistants (Google Antigravity / Gemini) assisted with repository exploration, Java/JUnit 5 implementation, bug fixes, test authoring, diagram updates, and documentation drafting. **BumpTrace itself contains zero runtime AI or LLM components** — all diagnostics are deterministic.

All Maven builds, `103/103` unit/integration tests, `8/8` controlled fixtures, BUMP reproductions, live rootless Docker tests, JSON/HTML reports, and PDF visual inspections were executed directly on the local machine and verified from real tool outputs. Prayag Lohakare (team `.git ignore`, VIT Pune) retains full responsibility for understanding, explaining, modifying, and defending the design, implementation, and limitations.
