#!/usr/bin/env python3
"""
Populates a copy of the official OpenVerse '26 DOCX template with the current
verified BumpTrace implementation results, diagrams, and real Firefox screenshots.

Never modifies the original template file.
"""
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
TEMPLATE = ROOT / "docs/template/openverse-r2-template3-editable.docx"
OUT_DOCX = ROOT / "docs/report/BumpTrace-OpenVerse-R2-Report.docx"
VALIDATE = Path(os.environ["DOCX_VALIDATE"]) if "DOCX_VALIDATE" in os.environ else None

W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
WP_NS = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
PIC_NS = "http://schemas.openxmlformats.org/drawingml/2006/picture"
REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"

W = f"{{{W_NS}}}"
R = f"{{{R_NS}}}"

IMAGES = {
    "workflow": ROOT / "docs/diagrams/workflow-diagram.png",
    "arch": ROOT / "docs/diagrams/architecture-diagram.png",
    "report_top": ROOT / "examples/assertj-guava-0968864d08/report-top.png",
    "report_mid": ROOT / "examples/assertj-guava-0968864d08/report-middle.png",
}


def png_size(path: Path):
    data = path.read_bytes()
    assert data[:8] == b"\x89PNG\r\n\x1a\n", f"Not PNG: {path}"
    w, h = struct.unpack(">II", data[16:24])
    return w, h


def get_p_text(p):
    return "".join(t.text or "" for t in p.findall(f".//{W}t"))


def set_p_text(p, new_text):
    """Replace text inside a paragraph while preserving its first run's formatting."""
    runs = p.findall(f"{W}r")
    if not runs:
        r = ET.SubElement(p, f"{W}r")
        t = ET.SubElement(r, f"{W}t")
        t.text = new_text
        return
    first_r = runs[0]
    first_rpr = first_r.find(f"{W}rPr")
    for r in runs:
        if r.find(f"{W}br[@{W}type='page']") is not None:
            continue
        if r.find(f".//{W}drawing") is not None:
            continue
        p.remove(r)
    new_r = ET.Element(f"{W}r")
    if first_rpr is not None:
        new_r.append(ET.fromstring(ET.tostring(first_rpr)))
    t = ET.SubElement(new_r, f"{W}t")
    if new_text.startswith(" ") or new_text.endswith(" "):
        t.set("{http://www.w3.org/XML/1998/namespace}space", "preserve")
    t.text = new_text
    p.append(new_r)


def make_image_paragraph(rel_id: str, doc_pr_id: int, name: str, width_in: float, img_path: Path, caption: str = ""):
    pw, ph = png_size(img_path)
    cx = int(width_in * 914400)
    cy = int(cx * (ph / pw))

    p = ET.Element(f"{W}p")
    ppr = ET.SubElement(p, f"{W}pPr")
    jc = ET.SubElement(ppr, f"{W}jc")
    jc.set(f"{W}val", "center")
    sp = ET.SubElement(ppr, f"{W}spacing")
    sp.set(f"{W}before", "120")
    sp.set(f"{W}after", "60")

    r = ET.SubElement(p, f"{W}r")
    drawing = ET.SubElement(r, f"{W}drawing")
    inline = ET.SubElement(drawing, f"{{{WP_NS}}}inline", distT="0", distB="0", distL="0", distR="0")
    ET.SubElement(inline, f"{{{WP_NS}}}extent", cx=str(cx), cy=str(cy))
    ET.SubElement(inline, f"{{{WP_NS}}}effectExtent", l="0", t="0", r="0", b="0")
    ET.SubElement(inline, f"{{{WP_NS}}}docPr", id=str(doc_pr_id), name=name)
    c_nv = ET.SubElement(inline, f"{{{WP_NS}}}cNvGraphicFramePr")
    ET.SubElement(c_nv, f"{{{A_NS}}}graphicFrameLocks", noChangeAspect="1")
    graphic = ET.SubElement(inline, f"{{{A_NS}}}graphic")
    gdata = ET.SubElement(graphic, f"{{{A_NS}}}graphicData", uri="http://schemas.openxmlformats.org/drawingml/2006/picture")
    pic = ET.SubElement(gdata, f"{{{PIC_NS}}}pic")
    nv_pic_pr = ET.SubElement(pic, f"{{{PIC_NS}}}nvPicPr")
    ET.SubElement(nv_pic_pr, f"{{{PIC_NS}}}cNvPr", id=str(doc_pr_id), name=name)
    ET.SubElement(nv_pic_pr, f"{{{PIC_NS}}}cNvPicPr")
    blip_fill = ET.SubElement(pic, f"{{{PIC_NS}}}blipFill")
    blip = ET.SubElement(blip_fill, f"{{{A_NS}}}blip")
    blip.set(f"{R}embed", rel_id)
    stretch = ET.SubElement(blip_fill, f"{{{A_NS}}}stretch")
    ET.SubElement(stretch, f"{{{A_NS}}}fillRect")
    sp_pr = ET.SubElement(pic, f"{{{PIC_NS}}}spPr")
    xfrm = ET.SubElement(sp_pr, f"{{{A_NS}}}xfrm")
    ET.SubElement(xfrm, f"{{{A_NS}}}off", x="0", y="0")
    ET.SubElement(xfrm, f"{{{A_NS}}}ext", cx=str(cx), cy=str(cy))
    prst = ET.SubElement(sp_pr, f"{{{A_NS}}}prstGeom", prst="rect")
    ET.SubElement(prst, f"{{{A_NS}}}avLst")

    cap_p = None
    if caption:
        cap_p = ET.Element(f"{W}p")
        cppr = ET.SubElement(cap_p, f"{W}pPr")
        cjc = ET.SubElement(cppr, f"{W}jc")
        cjc.set(f"{W}val", "center")
        csp = ET.SubElement(cppr, f"{W}spacing")
        csp.set(f"{W}before", "0")
        csp.set(f"{W}after", "100")
        cr = ET.SubElement(cap_p, f"{W}r")
        crpr = ET.SubElement(cr, f"{W}rPr")
        ET.SubElement(crpr, f"{W}i")
        sz = ET.SubElement(crpr, f"{W}sz")
        sz.set(f"{W}val", "17")
        clr = ET.SubElement(crpr, f"{W}color")
        clr.set(f"{W}val", "5A6B66")
        ct = ET.SubElement(cr, f"{W}t")
        ct.text = caption
    return p, cap_p


def add_image_rel(rels_root, filename):
    existing_ids = {el.get("Id") for el in rels_root}
    idx = 20
    while f"rId{idx}" in existing_ids:
        idx += 1
    rid = f"rId{idx}"
    rel = ET.SubElement(rels_root, f"{{{REL_NS}}}Relationship")
    rel.set("Id", rid)
    rel.set("Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/image")
    rel.set("Target", f"media/{filename}")
    return rid


def main():
    OUT_DOCX.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="bumptrace_docx_") as tmp:
        work = Path(tmp)
        with zipfile.ZipFile(TEMPLATE) as z:
            z.extractall(work)

        doc_path = work / "word/document.xml"
        rels_path = work / "word/_rels/document.xml.rels"
        footer_path = work / "word/footer1.xml"
        media_dir = work / "word/media"

        ns_map = {
            "wpc": "http://schemas.microsoft.com/office/word/2010/wordprocessingCanvas",
            "mc": "http://schemas.openxmlformats.org/markup-compatibility/2006",
            "o": "urn:schemas-microsoft-com:office:office",
            "r": R_NS,
            "m": "http://schemas.openxmlformats.org/officeDocument/2006/math",
            "v": "urn:schemas-microsoft-com:vml",
            "wp14": "http://schemas.microsoft.com/office/word/2010/wordprocessingDrawing",
            "wp": WP_NS,
            "w10": "urn:schemas-microsoft-com:office:word",
            "w": W_NS,
            "w14": "http://schemas.microsoft.com/office/word/2010/wordml",
            "wpg": "http://schemas.microsoft.com/office/word/2010/wordprocessingGroup",
            "wpi": "http://schemas.microsoft.com/office/word/2010/wordprocessingInk",
            "wne": "http://schemas.microsoft.com/office/word/2006/wordml",
            "wps": "http://schemas.microsoft.com/office/word/2010/wordprocessingShape",
            "a": A_NS,
            "pic": PIC_NS,
        }
        for prefix, uri in ns_map.items():
            ET.register_namespace(prefix, uri)

        doc_tree = ET.parse(str(doc_path))
        doc_root = doc_tree.getroot()
        ET.register_namespace("", REL_NS)
        rels_tree = ET.parse(str(rels_path))
        rels_root = rels_tree.getroot()

        # Update footer1.xml to remove template instructions and match project branding
        if footer_path.exists():
            ftr_tree = ET.parse(str(footer_path))
            ftr_root = ftr_tree.getroot()
            for p in ftr_root.findall(f".//{W}p"):
                txt = get_p_text(p)
                if "Team Name" in txt or "Replace placeholder" in txt:
                    set_p_text(p, ".git ignore  |  OpenVerse '26        •        BumpTrace Project Report")
            ftr_tree.write(str(footer_path), xml_declaration=True, encoding="UTF-8")

        rel_map = {}
        for key, src in IMAGES.items():
            fname = f"bumptrace_{key}.png"
            shutil.copy2(src, media_dir / fname)
            rel_map[key] = add_image_rel(rels_root, fname)

        placeholder_texts = [
            # Page 1: Problem Statement
            "Java/Maven developers, library maintainers, and CI teams relying on automated dependency bots such as Dependabot and Renovate. In the BUMP benchmark (SANER 2024; 571 reproducible failures across 153 Java/Maven projects), breaking updates span compilation (43%), tests (33%), Maven Enforcer (21%), lockfiles (2%), and resolution (1%).",
            "Automated PR bots open one-line pom.xml version bumps and report only pass/fail CI logs. Transitive changes stay hidden: in assertj/assertj-guava PR #98 (commit 0968864d08), bumping assertj-core 3.22.0 → 3.23.0 looks minor, yet it unshades Byte Buddy and silently adds net.bytebuddy:byte-buddy:1.12.10, tripping bannedDependencies.",
            "Without controlled diagnosis, engineers manually bisect trees, chase misleading stack traces, or blame dependencies for environment errors (network timeouts, JDK mismatches, Docker failures). BumpTrace replaces guesswork with repeatable evidence before engineers merge, pin, or revert.",
            # Page 2: Our Solution
            "BumpTrace is a modular Java 21 / Maven CLI prototype (v0.1.0-SNAPSHOT, not production-ready) that compares pre-update and breaking Maven dependency trees, performs relocation- and hierarchy-aware OW2 ASM bytecode diffing, reproduces builds via local temporary-copy execution, and runs verified single-change counterfactual reversions to emit JSON and HTML diagnostic reports.",
            "On BUMP case 0968864d08 (assertj/assertj-guava PR #98), BumpTrace reproduced baseline PASS (10,843 ms, exit 0) vs. breaking ENFORCER_FAILURE (4,583 ms, exit 1), surfaced added transitive net.bytebuddy:byte-buddy:1.12.10 (compile, depth 2), separated 2,260 relocated Byte Buddy classes from 17 unmatched signatures (4 nested Byte Buddy classes + 13 AssertJ visibility/generic-bound changes — not confirmed API deletions), and confirmed org.assertj:assertj-core via tree-verified reversion. A separate <exclusion> experiment for byte-buddy also passed mvn verify (355/355 tests), though bnd-resolver still pulled byte-buddy into OSGi -runbundles.",
            "Existing tools solve slices: Dependabot/Renovate propose bumps; Maven Enforcer enforces policies; japicmp/Revapi diff APIs statically; OpenRewrite applies known recipes. BumpTrace closes the causal loop — it verifies the patched tree took effect, normalizes temp paths and elapsed timings in signatures, only assigns CONFIRMED_CAUSE when reversion restores a passing build, and distinguishes test exceptions from host ENVIRONMENT_ERROR.",
            # Page 3: How It Works
            "The user provides pre-update and breaking Maven project directories (plus optional --goals, --java-home, --offline, or --use-docker). `bumptrace doctor` probes Java 21.0.13.1, Maven 3.9.12 (ANSI stripped cleanly), and Docker daemon access. Because unix:///var/run/docker.sock returned permission denied in the current verification environment, live runs used local temporary-copy execution (LOCAL_ISOLATED_TEMP_COPY, sharing ~/.m2/repository).",
            "AnalysisPipeline resolves both effective dependency trees (maven-dependency-plugin:3.8.1:tree), surfaces changed/added/removed dependencies with scopes and provenance paths, fetches changed and newly added companion JARs via Eclipse Maven Resolver (Aether 1.9.27), runs relocation- and hierarchy-aware OW2 ASM 9.11.1 diffing, executes builds with deadlock-free async stdout/stderr timeout draining, and verifies each PomPatcher reversion against the re-resolved tree.",
            "BumpTrace outputs report.json (schema v1.0) and a self-contained HTML dashboard (report.html) showing verdict banner, KPI cards (including added/removed deps and separate relocated class counts), Maven log excerpts, tree provenance tables, ASM unmatched-signature vs. relocated tables, counterfactual verification status and goals executed, environment metadata, and honest limitations.",
            # Page 4: Key Features
            "Surfaces changed, added, and removed dependencies with artifact coordinates, scopes, and full provenance paths across CLI output (diff and analyze), keyFindings, and HTML KPI cards/tables — clearly exposing hidden transitive additions such as net.bytebuddy:byte-buddy:1.12.10 (compile) via assertj-guava → assertj-core → byte-buddy.",
            "Uses OW2 ASM 9.11.1 ClassReader to separate relocated/unshaded classes (from companion JARs), bridge-method matches, and non-constructor superclass moves from unmatched signatures. On assertj-core 3.22.0 → 3.23.0, it separated 2,260 relocated Byte Buddy classes while retaining 17 unmatched signatures (4 Byte Buddy nested classes + 13 AssertJ items: Fail() narrowed protected→private, Comparables.checkBoundsValidity narrowed & erased, and 11 public Comparables generic-bound changes — not confirmed API deletions).",
            "PomPatcher modifies temporary workspace copies only. CounterfactualInvestigator re-resolves the patched tree to verify the pin took effect (returning PATCH_NOT_EFFECTIVE if overridden, or INCONCLUSIVE if unverified), records Maven goals executed (test-compile), and normalizes ephemeral temp paths and volatile Surefire 'Time elapsed:' values when comparing failure signatures.",
            "BuildRunner drains merged stdout/stderr asynchronously on a daemon thread (2 MiB cap) so timeouts fire cleanly even on silent hung subprocesses. FailureClassifier evaluates the terminal failed Maven goal before fallback checks (preventing passing Enforcer banners from masking test failures) and distinguishes test-thrown Connection refused errors from host ENVIRONMENT_ERROR.",
            # Page 5: System Architecture
            "Standalone HTML diagnostic report (HtmlReportWriter) with HTML-escaped build logs, KPI cards (changed / +added / -removed and unmatched vs. relocated counts), provenance tables, counterfactual verification badges, and dedicated relocated-class table. No frontend server or bundler is required.",
            "Modular Java 21 packages orchestrated by AnalysisPipeline and exposed via Picocli 4.7.7 CLI (`doctor`, `diff`, `bytecode-diff --companion`, `analyze`): resolver/, bytecode/, runner/, experiment/, report/, model/, and service/. Packaged as an executable shaded JAR (target/bumptrace-0.1.0-SNAPSHOT.jar).",
            "No database is required for this prototype. All state is captured as immutable Java records serialized to formatted JSON (Jackson 2.23.1, schema v1.0) and standalone HTML under the chosen output directory.",
            "Maven Central and local ~/.m2 cache via Eclipse Aether 1.9.27; OpenJDK 21 & Maven 3.9.12 subprocesses; BUMP benchmark JSON metadata from GitHub. Docker daemon execution is unavailable in the current verification environment (unix:///var/run/docker.sock returned permission denied), so the live benchmark used local temporary-copy execution (LOCAL_ISOLATED_TEMP_COPY) sharing ~/.m2/repository.",
            # Page 6: Tech Stack
            "Static self-contained HTML5/CSS3 generated by HtmlReportWriter + Picocli 4.7.7 CLI (zero frontend framework or server required).",
            "Java 21 (OpenJDK 21.0.13.1), Apache Maven 3.9.12, Eclipse Maven Resolver / Aether 1.9.27, OW2 ASM 9.11.1, SLF4J 1.7.36 (api + simple + jcl-over-slf4j aligned), and JUnit Jupiter 5.12.2 + Surefire 3.5.3 (23/23 automated tests passed, 0 failures, 0 errors, 0 skipped).",
            "None — structured diagnostics persist as Jackson 2.23.1 JSON (report.json) and standalone HTML (report.html) for easy archival and review.",
            "No LLM/AI calls exist inside BumpTrace itself — diagnosis is deterministic and evidence-based. External data sources are Maven Central and BUMP benchmark metadata (github.com/chains-project/bump, arXiv:2401.09906, Zenodo 10041883).",
            "Local executable shaded JAR prototype (maven-shade-plugin 3.6.0) using local temporary-copy execution (LOCAL_ISOLATED_TEMP_COPY). DockerBuildRunner is untested against a live daemon and returns ENVIRONMENT_ERROR (exit code 2) when Docker access is unavailable. Not deployed as a hosted service and not production-ready.",
            # Page 7: Impact & Future Scope
            "Java/Maven developers, open-source maintainers triaging Dependabot/Renovate PRs, library authors auditing shading/packaging changes (like Byte Buddy unshading), and software-engineering researchers studying reproducible dependency failures.",
            "Reduces guesswork on deceptive breaking PRs by surfacing hidden transitive additions, separating relocated shaded classes from unmatched signatures, verifying counterfactual causality against re-resolved trees, and separating test failures from host environment errors. Only one BUMP case (0968864d08) has been experimentally validated; 23/23 automated tests pass.",
            "Prototype scope limits (not production-ready): (1) Docker daemon unavailable on verification host — live run used local temporary-copy execution sharing ~/.m2/repository, and Docker execution was not tested end-to-end; (2) Only one BUMP case validated (ENFORCER_FAILURE); compilation, test, lock, and resolution cases are future work; (3) Delta debugging for coupled multi-dependency updates is not implemented and remains future work; (4) In the separate byte-buddy <exclusion> test, mvn verify passed (355/355 tests), but bnd-resolver still pulled byte-buddy into OSGi -runbundles and runtime NoClassDefFoundError risk remains; (5) ASM reports unmatched signatures, not definitive API removals.",
            # Page 8: Team & Roles (solo project — no TBDs, no invented members!)
            "Prayag Lohakare  •  Team: .git ignore  •  VIT Pune  •  Team Size: 1 (solo). Sole developer responsible for architecture, Java/Maven implementation, ASM relocation analysis, counterfactual validation, automated testing, live benchmark verification, and report preparation.",
            "Not applicable — solo project (team size: 1).",
            "Not applicable — solo project (team size: 1).",
            "Not applicable — solo project (team size: 1).",
        ]

        exact_map = {
            "R O U N D  2   •   P R O J E C T  R E P O R T": "P R O J E C T  R E P O R T",
            "O P E N V E R S E  ' 2 6   •   R O U N D  2  R E P O R T": "O P E N V E R S E  ' 2 6   •   P R O J E C T  R E P O R T",
            "OpenVerse '26": "BumpTrace",
            "Minimum 8 pages  •  Maximum 25 pages": "Evidence-First Maven Dependency Failure Diagnostics  •  OpenVerse '26",
            "Your Team Name": ".git ignore",
            "Leader Name": "Prayag Lohakare",
            "Your College Name": "VIT Pune",
            "What problem are you solving?": "Why breaking dependency PRs waste engineering time",
            "Your idea in one clear line": "Evidence-first diagnosis for Maven breaking updates",
            "Step-by-step flow": "From failing PR to verified root-cause evidence",
            "What your product does": "Verified prototype results on BUMP case 0968864d08",
            "How the system is built": "Modular Java 21 architecture (local temporary copies)",
            "Tools and technologies used": "Verified versions from pom.xml & 23/23 passing tests",
            "Who benefits and what next": "Impact, honest limitations & future scope",
            "Who built what": "Team .git ignore  •  VIT Pune  •  Team Size: 1 (solo)",
            "Introduce every team member and their contribution to the project.": "Solo project built for OpenVerse '26.",
            "Team Name": ".git ignore",
            "Leader Name  •  College Name": "Prayag Lohakare  •  VIT Pune  •  Team Size: 1 (solo)",
            "Thank you to the judges and organizersfor this opportunity.": "Thank you to the judges and organizers for this opportunity.  •  BumpTrace v0.1.0-SNAPSHOT",
            "●  Step 1 — User starts": "●  Step 1 — Probe environment & inputs",
            "●  Step 2 — System processes": "●  Step 2 — Diff trees, check relocations & verify counterfactuals",
            "●  Step 3 — User gets result": "●  Step 3 — Review structured diagnostic report",
            "●  Feature 1 — Benefit": "●  Added Transitive Dependency Reporting — Exposes hidden additions",
            "●  Feature 2 — Benefit": "●  Relocation-Aware OW2 ASM Diff — Separates 2,260 relocated vs. 17 unmatched",
            "●  Feature 3 — Benefit": "●  Verified Counterfactuals — Tree check, goals & normalized signatures",
            "●  Feature 4 — Benefit": "●  Reliable Runner & Timeouts — Async draining, ANSI fix & exit code 2",
            "●  Frontend": "●  Report UI & CLI",
            "●  Backend / API": "●  Core Java Engine",
            "●  Database": "●  Storage & Artifacts",
            "●  External services": "●  External Ecosystem & Isolation",
            "●  Frontend —": "●  UI / CLI —",
            "●  Backend —": "●  Core Engine —",
            "●  Database —": "●  Persistence —",
            "●  AI / APIs —": "●  External Data Sources —",
            "●  Deployment —": "●  Packaging / Runtime —",
            "●  Future improvements": "●  Limitations & Future Scope",
            "●  Team Leader —": "●  Team Leader — Prayag Lohakare (Solo)",
            "●  Member 2 —": "●  Team Details —",
            "●  Member 3 —": "●  Institution —",
            "●  Member 4 —": "●  Project Status —",
        }

        ph_idx = 0
        for p in doc_root.findall(f".//{W}p"):
            txt = get_p_text(p)
            if txt.startswith("Write your content here."):
                if ph_idx < len(placeholder_texts):
                    # Adjust the last 3 unused member slots to useful solo metadata (no invented members!)
                    if ph_idx == 26:
                        set_p_text(p, "Team: .git ignore  |  Team Size: 1 (solo)")
                    elif ph_idx == 27:
                        set_p_text(p, "College: VIT Pune")
                    elif ph_idx == 28:
                        set_p_text(p, "Prototype v0.1.0-SNAPSHOT (not production-ready). Docker daemon unavailable on verification host; live run used LOCAL_ISOLATED_TEMP_COPY.")
                    else:
                        set_p_text(p, placeholder_texts[ph_idx])
                    ph_idx += 1
            elif txt.startswith("Tip: Replace this placeholder") or txt.startswith("How to use: Click any text"):
                set_p_text(p, "")
            elif txt in exact_map:
                set_p_text(p, exact_map[txt])

        assert ph_idx == len(placeholder_texts), f"Placeholder count mismatch: used {ph_idx}/{len(placeholder_texts)}"

        body = doc_root.find(f"{W}body")
        insert_jobs = [
            ("03", "workflow", 6.45, "Figure 1: BumpTrace end-to-end diagnostic workflow with evidence-gated verdict classification.", 101),
            ("04", "report_top", 5.85, "Figure 2: Baseline Firefox screenshot of HTML report KPIs (1 changed / +1 / -0, 17 unmatched signatures, 2,260 relocated classes).", 102),
            ("04", "report_mid", 5.85, "Figure 3: Real Firefox screenshot showing hidden transitive net.bytebuddy:byte-buddy:1.12.10 path and VERIFIED counterfactual reversion.", 103),
            ("05", "arch", 6.45, "Figure 4: BumpTrace modular Java 21 system architecture and external runtime boundaries.", 104),
        ]

        section_breaks = {}
        current_sec = None
        for child in list(body):
            t = get_p_text(child)
            for sec in ("01", "02", "03", "04", "05", "06", "07", "08"):
                if t.startswith(sec + "O P E N V E R S E"):
                    current_sec = sec
            if current_sec and child.tag == f"{W}p" and child.find(f".//{W}br[@{W}type='page']") is not None:
                section_breaks[current_sec] = child

        for sec, img_key, width_in, caption, doc_pr_id in insert_jobs:
            anchor = section_breaks[sec]
            img_p, cap_p = make_image_paragraph(rel_map[img_key], doc_pr_id, f"bt_{img_key}", width_in, IMAGES[img_key], caption)
            pos = list(body).index(anchor)
            body.insert(pos, img_p)
            if cap_p is not None:
                body.insert(pos + 1, cap_p)

        doc_tree.write(str(doc_path), xml_declaration=True, encoding="UTF-8")
        ET.register_namespace("", REL_NS)
        rels_tree.write(str(rels_path), xml_declaration=True, encoding="UTF-8")

        if OUT_DOCX.exists():
            OUT_DOCX.unlink()
        with zipfile.ZipFile(OUT_DOCX, "w", zipfile.ZIP_DEFLATED) as zout:
            for path in sorted(work.rglob("*")):
                if path.is_file():
                    zout.write(path, path.relative_to(work).as_posix())

    print(f"Wrote {OUT_DOCX} ({OUT_DOCX.stat().st_size} bytes)")
    print(f"Replaced {ph_idx} content blocks cleanly.")

    if VALIDATE is not None and VALIDATE.exists():
        res = subprocess.run(
            [sys.executable, str(VALIDATE), str(OUT_DOCX), "--original", str(TEMPLATE)],
            capture_output=True, text=True
        )
        print("=== VALIDATE STDOUT ===")
        print(res.stdout)
        if res.stderr:
            print("=== VALIDATE STDERR ===")
            print(res.stderr)
        print(f"VALIDATE_RC={res.returncode}")


if __name__ == "__main__":
    main()
