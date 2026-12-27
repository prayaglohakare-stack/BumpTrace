# BumpTrace Task Checklist

- [x] Inspect workspace, Java/Maven/Docker/PDF tools, and template DOCX
- [x] Research BUMP benchmark (GitHub, Zenodo, arXiv 2401.09906) and existing tools
- [x] Validate & select reproducible BUMP benchmark case (`assertj/assertj-guava` `0968864d08`)
- [x] Write Phase 1 research documentation (`docs/research/phase1-bump-research.md`)
- [x] Scaffold Maven project (`pom.xml`, `.gitignore`)
- [x] Implement core models, Maven Resolver + differ, and ASM bytecode API differ
- [x] Implement build runners (local isolated + Docker probe), failure classifier, POM patcher, and counterfactual investigator
- [x] Implement JSON/HTML diagnostic report writers and Picocli CLI
- [x] Write and run JUnit 5 automated test suite (`mvn test` — 13/13 passing)
- [x] Run BumpTrace end-to-end against real BUMP benchmark case and capture artifacts
- [x] Generate architecture & workflow diagrams + Firefox screenshots of HTML report
- [x] Complete 10-page OpenVerse Round 2 DOCX report + PDF export (all 10 pages visually inspected)
- [x] Write README with setup, usage, reproduction steps, and honest limitations
- [x] Final verification & clean git commits on `feat/bumptrace-prototype`
