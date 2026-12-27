#!/usr/bin/env python3
"""
Populates a copy of the official OpenVerse '26 Round 2 DOCX template
with verified BumpTrace content, diagrams, and real Firefox screenshots.

Never modifies the original template file.
"""
import os
import shutil
import struct
import subprocess
import sys
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

ROOT = Path("/home/prayag/BumpTrace")
TEMPLATE = ROOT / "docs/template/openverse-r2-template3-editable.docx"
OUT_DOCX = ROOT / "docs/report/BumpTrace-OpenVerse-R2-Report.docx"
WORK = Path("/tmp/bumptrace_docx_build")
MERGE_RUNS = Path("/home/prayag/.gemini/config/skills/docx/scripts/merge_runs.py")
VALIDATE = Path("/home/prayag/.gemini/config/skills/docx/scripts/office/validate.py")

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
    # Preserve rPr of first text run
    first_r = runs[0]
    first_rpr = first_r.find(f"{W}rPr")
    for r in runs:
        # Don't remove page breaks or existing cover drawings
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
    extent = ET.SubElement(inline, f"{{{WP_NS}}}extent", cx=str(cx), cy=str(cy))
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
    if WORK.exists():
        shutil.rmtree(WORK)
    WORK.mkdir(parents=True)
    OUT_DOCX.parent.mkdir(parents=True, exist_ok=True)

    with zipfile.ZipFile(TEMPLATE) as z:
        z.extractall(WORK)

    # Coalesce fragmented runs so every text label is clean
    pass  # Template paragraphs already have contiguous text runs

    doc_path = WORK / "word/document.xml"
    rels_path = WORK / "word/_rels/document.xml.rels"
    media_dir = WORK / "word/media"

    ns_map = {
        'wpc': 'http://schemas.microsoft.com/office/word/2010/wordprocessingCanvas',
        'mc': 'http://schemas.openxmlformats.org/markup-compatibility/2006',
        'o': 'urn:schemas-microsoft-com:office:office',
        'r': R_NS,
        'm': 'http://schemas.openxmlformats.org/officeDocument/2006/math',
        'v': 'urn:schemas-microsoft-com:vml',
        'wp14': 'http://schemas.microsoft.com/office/word/2010/wordprocessingDrawing',
        'wp': WP_NS,
        'w10': 'urn:schemas-microsoft-com:office:word',
        'w': W_NS,
        'w14': 'http://schemas.microsoft.com/office/word/2010/wordml',
        'wpg': 'http://schemas.microsoft.com/office/word/2010/wordprocessingGroup',
        'wpi': 'http://schemas.microsoft.com/office/word/2010/wordprocessingInk',
        'wne': 'http://schemas.microsoft.com/office/word/2006/wordml',
        'wps': 'http://schemas.microsoft.com/office/word/2010/wordprocessingShape',
        'a': A_NS,
        'pic': PIC_NS,
    }
    for prefix, uri in ns_map.items():
        ET.register_namespace(prefix, uri)
    doc_tree = ET.parse(str(doc_path))
    doc_root = doc_tree.getroot()
    ET.register_namespace('', REL_NS)
    rels_tree = ET.parse(str(rels_path))
    rels_root = rels_tree.getroot()

    # Copy embedded diagrams & real Firefox screenshots into word/media/
    rel_map = {}
    for key, src in IMAGES.items():
        fname = f"bumptrace_{key}.png"
        shutil.copy2(src, media_dir / fname)
        rel_map[key] = add_image_rel(rels_root, fname)

    # Exact content replacements matched against template text (checked sequentially)
    paragraphs = doc_root.findall(f".//{W}p")
    placeholder_texts = [
        # Page 1: Problem Statement
        "Java/Maven developers, library maintainers, and CI teams relying on automated dependency bots such as Dependabot and Renovate. In the BUMP benchmark (SANER 2024; 571 reproducible failures across 153 Java/Maven projects), breaking updates span compilation (43%), tests (33%), Maven Enforcer (21%), lockfiles (2%), and resolution (1%).",
        "Automated PR bots open one-line pom.xml version bumps and report only pass/fail CI logs. Transitive changes stay hidden: in assertj/assertj-guava PR #98 (commit 0968864d08), bumping assertj-core 3.22.0 → 3.23.0 looks minor, yet it unshades Byte Buddy and silently adds net.bytebuddy:byte-buddy:1.12.10, tripping bannedDependencies.",
        "Without controlled diagnosis, engineers manually bisect trees, chase misleading stack traces, or blame dependencies for environment errors (network timeouts, JDK mismatches, Docker failures). BumpTrace replaces guesswork with repeatable evidence before engineers merge, pin, or revert.",
        # Page 2: Our Solution
        "BumpTrace is a modular Java 21 / Maven CLI prototype that compares pre-update and breaking Maven dependency trees, diffs changed JAR APIs with OW2 ASM, reproduces builds cleanly, and runs single-change counterfactual reversion experiments to produce structured JSON and HTML diagnostic reports.",
        "On BUMP case 0968864d08 (assertj/assertj-guava PR #98), BumpTrace reproduced baseline PASS (8,948 ms) vs breaking ENFORCER_FAILURE (4,331 ms), surfaced newly added transitive net.bytebuddy:byte-buddy:1.12.10, detected 2,277 removed symbols from Byte Buddy unshading in assertj-core 3.23.0, and confirmed org.assertj:assertj-core via reversion (PASS, 9,988 ms).",
        "Existing tools solve slices: Dependabot/Renovate propose bumps; Maven Enforcer enforces policies; japicmp/Revapi diff APIs statically; OpenRewrite applies known recipes. BumpTrace closes the causal loop — it only assigns CONFIRMED_CAUSE when reverting that single dependency actually restores a passing build, and explicitly separates ENVIRONMENT_ERROR and INCONCLUSIVE runs.",
        # Page 3: How It Works
        "The user provides pre-update and breaking Maven project directories (plus optional --goals, --java-home, or --use-docker). BumpTrace runs `doctor` to probe Java 21, Maven 3.9.12, and Docker daemon access honestly, recording LOCAL_ISOLATED_TEMP_COPY when Docker socket access is denied.",
        "AnalysisPipeline resolves both effective dependency trees (maven-dependency-plugin:3.8.1:tree for full parent/BOM/profile accuracy), diffs direct vs. transitive changes with provenance paths, fetches changed JARs via Eclipse Maven Resolver (Aether 1.9.27), scans public/protected APIs with OW2 ASM 9.11.1, reproduces both builds in temp copies, and runs isolated PomPatcher reversions.",
        "BumpTrace outputs report.json (schema v1.0) and a self-contained HTML dashboard (report.html) containing verdict banner, KPI summary, build logs, tree diff, ASM symbol removals, experiment matrix, environment metadata, and honest limitations. Pre=PASS, breaking=FAIL, and single-dep reversion=PASS are required before emitting CONFIRMED_CAUSE.",
        # Page 4: Key Features
        "Compares pre/post Maven trees while preserving full dependency provenance paths (e.g., assertj-guava → assertj-core → net.bytebuddy:byte-buddy:1.12.10), separating direct bumps from hidden transitive additions.",
        "Uses OW2 ASM 9.11.1 ClassReader to detect removed public/protected classes, constructors, methods, and fields between JAR versions (revealing assertj-core 3.22.0 → 3.23.0 dropped from 2,985 to 737 public classes — 2,277 removed symbols).",
        "FailureClassifier maps logs to BUMP's 5 failure categories plus ENVIRONMENT_ERROR (network, TLS, timeout, JDK mismatch, Docker socket denied) so infrastructure faults are never blamed on a dependency. Verified with --use-docker exiting cleanly with ENVIRONMENT_ERROR (RC=2).",
        "PomPatcher edits only temporary workspace copies (direct version pin or <dependencyManagement> override for transitives). Each experiment emits CONFIRMED_CAUSE, SIGNATURE_CHANGED, NO_EFFECT, ENVIRONMENT_ERROR, or INCONCLUSIVE — all backed by actual exit codes and timings.",
        # Page 5: System Architecture
        "Standalone HTML diagnostic report (HtmlReportWriter) styled to match the OpenVerse palette, with HTML-escaped build logs, KPI cards, provenance tables, and verdict badges. No external web server or frontend framework is required to view report.html.",
        "Modular Java 21 packages orchestrated by AnalysisPipeline and exposed via Picocli CLI (`doctor`, `diff`, `bytecode-diff`, `analyze`): resolver/, bytecode/, runner/, experiment/, report/, model/, and service/. Packaged as an executable shaded JAR (target/bumptrace-0.1.0-SNAPSHOT.jar).",
        "No database is required for the prototype. All state is captured as immutable Java records serialized to pretty-printed JSON (Jackson 2.23.1, schema v1.0) and self-contained HTML under the chosen output directory.",
        "Maven Central and local ~/.m2 cache via Eclipse Aether 1.9.27; OpenJDK 21 & Maven 3.9.12 subprocesses; optional DockerBuildRunner adapter (probed via `docker info`; on this host `unix:///var/run/docker.sock` returned permission denied, transparently falling back to temp-copy isolation); BUMP benchmark JSON metadata from GitHub.",
        # Page 6: Tech Stack
        "Static self-contained HTML5/CSS3 generated by HtmlReportWriter (zero JS build step) + Picocli 4.7.7 CLI — lightweight, portable, CI-friendly, and verified in Firefox via Playwright MCP.",
        "Java 21 (OpenJDK 21.0.13.1), Apache Maven 3.9.12, Eclipse Maven Resolver / Aether 1.9.27, OW2 ASM 9.11.1, and JUnit Jupiter 5.12.2 (13/13 unit tests passing, 0 failures, 0 errors, 0 skipped).",
        "None — intentional prototype simplicity. Structured diagnostics persist cleanly as Jackson 2.23.1 JSON (report.json) and standalone HTML (report.html) for easy git diffing, archival, and CI artifact upload.",
        "No LLM/AI calls are inside BumpTrace itself — all diagnosis is deterministic and evidence-based. External data sources are Maven Central and BUMP benchmark JSON metadata (github.com/chains-project/bump, arXiv:2401.09906, Zenodo 10041883).",
        "Local executable shaded JAR (maven-shade-plugin 3.6.0) with isolated temp-copy Maven runner. DockerBuildRunner adapter is implemented and tested (honestly reports DOCKER_UNAVAILABLE when socket access is denied). Production CI deployment is not yet deployed.",
        # Page 7: Impact & Future Scope
        "Java/Maven application developers, open-source maintainers triaging Dependabot/Renovate PRs, library authors validating packaging changes (like shading/unshading), and software-engineering researchers reproducing BUMP benchmark cases.",
        "Cuts manual triage of deceptive breaking PRs by surfacing hidden transitive additions and verifying causality before pinning or upgrading. Prototype validated end-to-end on real BUMP case 0968864d08 (13/13 automated tests green, verified JSON/HTML output, Firefox screenshots).",
        "Planned: (1) Test full BUMP suite across compilation/test/lock/resolution categories; (2) Root-less Docker/Podman isolation with pinned JDK toolchains; (3) Multi-dependency delta debugging for coupled upgrades; (4) GitHub Action PR comment integration. AI Usage Disclosure: Antigravity (Gemini) assisted with research synthesis, Java/test scaffolding, SVG diagram drafting, and report formatting. All builds, tests, benchmark reproductions, and outputs were executed locally and verified; unverified details remain placeholders.",
        # Page 8: Team & Roles (honest placeholders — zero fabricated names!)
        "[Leader Name — TBD]  |  Role & exact contributions to be filled in by team before submission.",
        "[Member 2 Name — TBD]  |  Leave blank or remove if team has fewer than 4 members.",
        "[Member 3 Name — TBD]  |  Leave blank or remove if team has fewer than 4 members.",
        "[Member 4 Name — TBD]  |  Leave blank or remove if team has fewer than 4 members.",
    ]

    exact_map = {
        "OpenVerse '26": "BumpTrace",
        "Minimum 8 pages  •  Maximum 25 pages": "Controlled Dependency-Update Failure Diagnostics  •  OpenVerse '26 Round 2",
        "Your Team Name": "[Your Team Name — TBD]",
        "Leader Name": "[Team Leader Name — TBD]",
        "Your College Name": "[Your College Name — TBD]",
        "What problem are you solving?": "Why breaking dependency PRs waste engineering time",
        "Your idea in one clear line": "Evidence-first diagnosis for Maven breaking updates",
        "Step-by-step flow": "From failing PR to verified root-cause evidence",
        "What your product does": "Demonstrated end-to-end on BUMP case 0968864d08",
        "How the system is built": "Modular Java 21 architecture with honest isolation",
        "Tools and technologies used": "Verified versions from pom.xml & local environment",
        "Who benefits and what next": "Impact, honest limitations & AI usage disclosure",
        "Who built what": "Team placeholders — update before final submission",
        "Team Name": "[Your Team Name — TBD]",
        "Leader Name  •  College Name": "[Team Leader Name — TBD]  •  [Your College Name — TBD]",
        "Thank you to the judges and organizersfor this opportunity.": "Thank you to the judges and organizers for this opportunity.  •  BumpTrace v0.1.0-SNAPSHOT",
        "●  Step 1 — User starts": "●  Step 1 — Probe environment & inputs",
        "●  Step 2 — System processes": "●  Step 2 — Diff trees, scan bytecode & run experiments",
        "●  Step 3 — User gets result": "●  Step 3 — Review evidence-gated report",
        "●  Feature 1 — Benefit": "●  Direct & Transitive Tree Diff — Reveals hidden additions",
        "●  Feature 2 — Benefit": "●  OW2 ASM Bytecode Diff — Pinpoints removed API symbols",
        "●  Feature 3 — Benefit": "●  Honest Failure Classification — Separates env errors",
        "●  Feature 4 — Benefit": "●  Counterfactual Reversion — Proves causation before blaming",
        "●  Frontend": "●  Report UI & CLI",
        "●  Backend / API": "●  Core Java Engine",
        "●  Database": "●  Storage & Artifacts",
        "●  External services": "●  External Ecosystem",
        "●  Frontend —": "●  UI / CLI —",
        "●  Backend —": "●  Core Engine —",
        "●  Database —": "●  Persistence —",
        "●  AI / APIs —": "●  AI / Data Sources —",
        "●  Deployment —": "●  Packaging / Runtime —",
        "●  Future improvements": "●  Future Improvements & AI Usage Disclosure",
        "●  Member 2 —": "●  Member 2 — [TBD]",
        "●  Member 3 —": "●  Member 3 — [TBD]",
        "●  Member 4 —": "●  Member 4 — [TBD]",
    }

    ph_idx = 0
    for p in paragraphs:
        txt = get_p_text(p)
        if txt.startswith("Write your content here."):
            if ph_idx < len(placeholder_texts):
                set_p_text(p, placeholder_texts[ph_idx])
                ph_idx += 1
        elif txt.startswith("Tip: Replace this placeholder") or txt.startswith("How to use: Click any text"):
            set_p_text(p, "")
        elif txt in exact_map:
            set_p_text(p, exact_map[txt])

    assert ph_idx == len(placeholder_texts), f"Placeholder count mismatch: used {ph_idx}/{len(placeholder_texts)}"

    # Insert real diagrams & Firefox screenshots into the exact body positions (before each page's tip table)
    body = doc_root.find(f"{W}body")
    insert_jobs = [
        ("03", "workflow", 6.45, "Figure 1: BumpTrace end-to-end diagnostic workflow with evidence-gated verdict classification.", 101),
        ("04", "report_top", 5.85, "Figure 2: Real Firefox screenshot of BumpTrace HTML report header, KPIs, and reproduced failure (assertj/assertj-guava 0968864d08).", 102),
        ("04", "report_mid", 5.85, "Figure 3: Real Firefox screenshot showing hidden transitive addition (net.bytebuddy:byte-buddy:1.12.10) and CONFIRMED_CAUSE reversion.", 103),
        ("05", "arch", 6.45, "Figure 4: BumpTrace modular Java 21 system architecture and external runtime boundaries.", 104),
    ]

    # Map section number ("03", "04", "05") -> body index of its Tip table
    tip_indices = {}
    current_sec = None
    for idx, child in enumerate(list(body)):
        t = get_p_text(child)
        for sec in ("01", "02", "03", "04", "05", "06", "07", "08"):
            if t.startswith(sec + "O P E N V E R S E"):
                current_sec = sec
        if current_sec and (t.startswith("Tip:") or (child.tag == f"{W}tbl" and current_sec not in tip_indices and t == "")):
            pass
    # Safer: find the page-break <w:p> ending each section and insert right before it!
    section_breaks = {}
    current_sec = None
    children = list(body)
    for idx, child in enumerate(children):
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
    rels_tree.write(str(rels_path), xml_declaration=True, encoding="UTF-8")

    # Re-zip cleanly without directory entries
    if OUT_DOCX.exists():
        OUT_DOCX.unlink()
    with zipfile.ZipFile(OUT_DOCX, "w", zipfile.ZIP_DEFLATED) as zout:
        for path in sorted(WORK.rglob("*")):
            if path.is_file():
                arc = path.relative_to(WORK).as_posix()
                zout.write(path, arc)

    print(f"Wrote {OUT_DOCX} ({OUT_DOCX.stat().st_size} bytes)")
    print(f"Replaced {ph_idx} content blocks cleanly.")

    # Validate OOXML structure against original template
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
