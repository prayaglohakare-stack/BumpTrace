# BumpTrace — Video Demonstration Script (3–5 Minutes)

> **Status:** Recording script prepared; **no video has been recorded or published yet.** Do not add a video URL to the README or submission form until a real recording is uploaded.

## Setup Before Recording (Do Off-Camera)
1. Terminal font large and legible (16–18pt), dark/high-contrast theme, clean prompt with no personal paths visible (`export PS1='$ '`).
2. Pre-build BumpTrace:
   ```bash
   export JAVA_HOME=/path/to/openjdk-21
   mvn -B clean verify
   ```
3. Have a shallow clone of `simplelocalize/simplelocalize-cli` (pre `0f6ea0c6de`, breaking `0a11c04038`) ready, OR open the pre-recorded sanitized report in `docs/demo/simplelocalize-cli-0a11c04038/report.html`.
4. Pre-run `python3 scripts/run_phase11_fixtures.py` once if showing the controlled fixture table so Maven plugins are cached.

## Timeline & Narration (~4 min)

### 0:00–0:35 — The Problem
- **Visual:** Show BumpTrace `docs/index.html` or README header + a one-line `pom.xml` diff (`org.yaml:snakeyaml` `1.24 → 2.0`).
- **Say:** "Hi, I'm Prayag from team `.git ignore` at VIT Pune. When an automated bot bumps a Maven dependency and your build breaks, you have to prove whether that dependency actually caused the failure. Dependency-diff tools show what changed; Maven logs show where the build stopped. BumpTrace connects them with controlled, reproducible experiments."

### 0:35–1:15 — Live Environment Check
- **Run:**
  ```bash
  java -jar target/bumptrace-0.1.0-SNAPSHOT.jar doctor
  ```
- **Say:** "First, `bumptrace doctor` checks Java, Maven, and Docker daemon availability honestly — on Linux, local rootless Docker is runtime-validated, while rootful, macOS, and Windows Docker remain unverified."

### 1:15–2:15 — Primary Case: SimpleLocalize (`SnakeYAML 1.24 → 2.0`)
- **Run:**
  ```bash
  java -jar target/bumptrace-0.1.0-SNAPSHOT.jar analyze \
    --case-id 0a11c04038 --project simplelocalize/simplelocalize-cli \
    --pre <pre-dir> --breaking <brk-dir> \
    --json-out /tmp/demo/report.json --html-out /tmp/demo/report.html \
    --goals verify --repeat-confirmations 2
  ```
  *(Or walk through `docs/demo/simplelocalize-cli-0a11c04038/cli-output.txt` if recording offline.)*
- **Highlight on screen:**
  1. `Pre Build: PASS`
  2. `Brk Build: REPRODUCED_FAILURE (COMPILATION_FAILURE)` — `Class<Configuration>` cannot be converted to `LoaderOptions`.
  3. `Changed: org.yaml:snakeyaml 1.24 -> 2.0 (direct)`
  4. `ASM Diff: 52 unmatched signature(s), 0 relocated class(es)`
  5. `Revert: org.yaml:snakeyaml -> 1.24 [CONFIRMED_CAUSE, treeVerified=true, exit=0]`

### 2:15–3:05 — Standalone HTML Report & Second Case (AssertJ/Guava)
- **Visual:** Open `docs/demo/simplelocalize-cli-0a11c04038/report.html` in Firefox, expand **Evidence explorer** and **Reproducibility fingerprints**, then briefly show `docs/demo/assertj-guava-0968864d08/report.html`.
- **Say:** "Every run emits schema-v1.0 JSON and a zero-backend, XSS-escaped HTML report. In our second case, `assertj-guava`, updating `assertj-core` `3.22.0 → 3.23.0` introduced `byte-buddy:1.12.10` transitively and tripped Maven Enforcer — not a compilation error. BumpTrace separated 2,260 relocated Byte Buddy classes from 17 unmatched signatures and marked the exclusion test `TRIGGER_LOCATED`, warning it is not a safe runtime fix."

### 3:05–3:50 — Controlled Verification & Honest Limitations
- **Visual:** Show `scripts/run_phase11_fixtures.py` summary table (8/8 passing) and `mvn -B clean verify` (`103/103`).
- **Say:** "Beyond 7 selected BUMP cases — which are not a statistical accuracy benchmark — we validate 8 controlled end-to-end Maven fixtures including flaky tests, unrelated source errors, and offline missing artifacts. Key limitations: Maven only, no multi-dependency delta debugging, and `MavenTreeResolver` still runs on the host before Docker builds."

### 3:50–4:05 — Close
- **Say:** "BumpTrace earns every `CONFIRMED_CAUSE` through reproduced builds and tree-verified counterfactuals. Thank you!"

## Action Required From Prayag
1. Record the terminal + browser walkthrough following the script above (OBS Studio or system screen recorder).
2. Upload to YouTube (Unlisted) or another judge-accessible host.
3. Add the verified link to `README.md` and the OpenVerse submission form.
