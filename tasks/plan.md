# BumpTrace Prototype & OpenVerse '26 Report Plan

## Objective
Build a small, technically credible, end-to-end **BumpTrace** Java/Maven prototype that compares dependency trees, diffs bytecode APIs with OW2 ASM, reproduces a real BUMP breaking dependency update, runs controlled counterfactual reversion experiments, generates structured JSON/HTML diagnostic reports, and documents everything honestly in the completed 10-page OpenVerse Round 2 DOCX and PDF report.

## Architecture Decisions
- **Core Stack:** Java 21 + Apache Maven 3.9 + Eclipse Maven Resolver (`1.9.27`) + OW2 ASM (`9.11.1`) + Jackson + Picocli + JUnit 5.
- **Honest Isolation:** Provide a `DockerBuildRunner` adapter alongside `LocalIsolatedBuildRunner` (isolated temp workspace copy with explicit `JAVA_HOME`, timeout, and captured logs). Because `unix:///var/run/docker.sock` currently returns permission denied on this host, BumpTrace detects Docker status via `docker info`, records it honestly, and executes controlled local builds without bypassing permissions.
- **Evidence-First Verdicting:** `CounterfactualInvestigator` never assigns `CONFIRMED_CAUSE` unless:
  1. Pre-update workspace passes,
  2. Breaking-update workspace fails with a reproducible (non-environment) signature, AND
  3. Reverting the single candidate dependency in a fresh temp copy restores `PASS` (or eliminates the failure signature).
- **Safe Tree Resolution:** Primary resolver uses Maven Resolver (Aether) directly from `pom.xml` coordinates; falls back to `mvn dependency:tree` (with clear tagging of which resolver produced the tree) when parent POMs / BOM imports / profiles require Maven's reactor model builder.
- **Report Fidelity:** Edit a copy of `openverse-r2-template3-editable.docx` directly via XML to preserve all OpenVerse branding, colors, borders, emblem (`image1.png`), footer, and 10-page layout. Never overwrite the original template. Export PDF honestly using headless Firefox from a matching A4 HTML/CSS layout (noting LibreOffice is not installed on this host).

## Phases & Checkpoints
1. **Phase 1 — Research & Case Selection:** Inspect BUMP (`chains-project/bump`, Zenodo `10041883`, arXiv `2401.09906`), compare existing Maven tools, select and validate one real reproducible BUMP case.
2. **Phase 2 — Build Prototype:** Implement models, resolver/differ, ASM bytecode differ, build runners & failure classifier, POM patcher & counterfactual investigator, JSON/HTML reporters, CLI, and automated JUnit 5 tests.
3. **Checkpoint — Tests & Build:** `mvn test` passes with 0 failures; `mvn package` builds executable JAR cleanly.
4. **Phase 3 — Verify on Real BUMP Case:** Run BumpTrace end-to-end on the real benchmark case; capture real tree diff, bytecode API diff, logs, diagnostic JSON/HTML, and Firefox screenshots.
5. **Phase 4 — Report & Deliverables:** Generate crisp architecture & workflow diagrams, complete all 10 pages of OpenVerse DOCX + PDF, write README, and verify every deliverable before final commit.

## Risks & Mitigations
| Risk | Impact | Mitigation |
|---|---|---|
| Docker daemon socket inaccessible | Medium | Implement honest `DockerBuildRunner` probe + `LocalIsolatedBuildRunner` temp-copy isolation; document clearly |
| LibreOffice unavailable for DOCX→PDF | Medium | Preserve native editable `.docx` validated against OOXML structure; render matching 10-page A4 PDF via headless Firefox and disclose transparently |
| Maven Central downloads slow / parent POM issues | Medium | Keep benchmark case tiny single-module project; set explicit timeouts and classify network failures as `ENVIRONMENT_ERROR` |
| Unverified team details | Low | Use clearly marked placeholders on Cover, Team & Roles, and Thank You pages — never invent names/contributions |
