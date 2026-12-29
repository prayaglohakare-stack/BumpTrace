#!/usr/bin/env python3
"""
Renders the matching 10-page A4 vector PDF version of the OpenVerse '26
BumpTrace project report using PyCairo (selectable vector text, exact OpenVerse
palette, original template emblem, embedded diagrams and real Firefox screenshots).
"""
import math
import tempfile
import zipfile
from pathlib import Path
import cairo

ROOT = Path(__file__).resolve().parent.parent
TEMPLATE_DOCX = ROOT / "docs/template/openverse-r2-template3-editable.docx"
OUT_PDF = ROOT / "docs/report/BumpTrace-OpenVerse-R2-Report.pdf"
IMG_WORKFLOW = ROOT / "docs/diagrams/workflow-diagram.png"
IMG_ARCH = ROOT / "docs/diagrams/architecture-diagram.png"
IMG_TOP = ROOT / "examples/assertj-guava-0968864d08/report-top.png"
IMG_MID = ROOT / "examples/assertj-guava-0968864d08/report-middle.png"

# A4 in PDF points (72 pt/in)
W, H = 595.28, 841.89
M = 34.0

# Exact OpenVerse '26 template palette
C_DARK = (0x0A / 255, 0x35 / 255, 0x32 / 255)
C_TEAL = (0x0F / 255, 0x76 / 255, 0x6E / 255)
C_MID = (0x1E / 255, 0x4A / 255, 0x46 / 255)
C_CREAM = (0xF7 / 255, 0xF1 / 255, 0xE3 / 255)
C_SAGE = (0xC7 / 255, 0xDD / 255, 0xD8 / 255)
C_SAGE_DARK = (0x9F / 255, 0xC4 / 255, 0xBC / 255)
C_INK = (0x1C / 255, 0x2E / 255, 0x2B / 255)
C_BODY = (0x3F / 255, 0x55 / 255, 0x4E / 255)
C_MUTED = (0x5A / 255, 0x6B / 255, 0x66 / 255)
C_GOLD = (0xF5 / 255, 0xB9 / 255, 0x21 / 255)
C_AMBER = (0xB4 / 255, 0x53 / 255, 0x09 / 255)
C_AMBER_BG = (0xFE / 255, 0xF3 / 255, 0xC7 / 255)
C_WHITE = (1.0, 1.0, 1.0)
C_OK_INK = (0x16 / 255, 0x65 / 255, 0x34 / 255)
C_SOFT = (0xF0 / 255, 0xF6 / 255, 0xF4 / 255)
C_TERM = (0x0F / 255, 0x23 / 255, 0x21 / 255)
C_TERM_TXT = (0xE5 / 255, 0xF2 / 255, 0xEE / 255)

FONT = "Liberation Sans"
MONO = "Liberation Mono"


def rrect(ctx, x, y, w, h, r=8):
    ctx.new_sub_path()
    ctx.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    ctx.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    ctx.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    ctx.arc(x + r, y + r, r, math.pi, 3 * math.pi / 2)
    ctx.close_path()


def set_font(ctx, family, size, bold=False, italic=False):
    slant = cairo.FONT_SLANT_ITALIC if italic else cairo.FONT_SLANT_NORMAL
    weight = cairo.FONT_WEIGHT_BOLD if bold else cairo.FONT_WEIGHT_NORMAL
    ctx.select_font_face(family, slant, weight)
    ctx.set_font_size(size)


def wrap_lines(ctx, text, max_w):
    out = []
    for para in text.split("\n"):
        if not para.strip():
            out.append("")
            continue
        words = para.split(" ")
        cur = words[0]
        for word in words[1:]:
            test = cur + " " + word
            if ctx.text_extents(test).width <= max_w:
                cur = test
            else:
                out.append(cur)
                cur = word
        out.append(cur)
    return out


def draw_wrapped(ctx, text, x, y, max_w, line_h, color=C_BODY, family=FONT, size=9.5, bold=False, italic=False):
    ctx.set_source_rgb(*color)
    set_font(ctx, family, size, bold, italic)
    lines = wrap_lines(ctx, text, max_w)
    cy = y
    for line in lines:
        ctx.move_to(x, cy)
        ctx.show_text(line)
        cy += line_h
    return cy


def draw_image_fit(ctx, img_path: Path, x, y, box_w, box_h, border=True):
    surf = cairo.ImageSurface.create_from_png(str(img_path))
    iw, ih = surf.get_width(), surf.get_height()
    scale = min(box_w / iw, box_h / ih)
    dw, dh = iw * scale, ih * scale
    dx = x + (box_w - dw) / 2
    dy = y + (box_h - dh) / 2
    ctx.save()
    ctx.translate(dx, dy)
    ctx.scale(scale, scale)
    ctx.set_source_surface(surf, 0, 0)
    ctx.paint()
    ctx.restore()
    if border:
        ctx.set_source_rgb(*C_SAGE)
        ctx.set_line_width(0.8)
        ctx.rectangle(dx, dy, dw, dh)
        ctx.stroke()
    return dy + dh


def draw_page_chrome(ctx, page_num: int, sec_num: str, title: str, subtitle: str):
    ctx.set_source_rgb(*C_CREAM)
    ctx.rectangle(0, 0, W, H)
    ctx.fill()

    ctx.set_source_rgb(*C_DARK)
    ctx.rectangle(0, 0, W, 92)
    ctx.fill()
    ctx.set_source_rgb(*C_GOLD)
    ctx.rectangle(0, 92, W, 4)
    ctx.fill()

    rrect(ctx, W - M - 48, 22, 48, 46, 8)
    ctx.set_source_rgb(*C_MID)
    ctx.fill()
    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 20, bold=True)
    ext = ctx.text_extents(sec_num)
    ctx.move_to(W - M - 24 - ext.width / 2, 52)
    ctx.show_text(sec_num)

    ctx.set_source_rgb(*C_SAGE_DARK)
    set_font(ctx, FONT, 7.6, bold=True)
    ctx.move_to(M, 30)
    ctx.show_text("O P E N V E R S E  ' 2 6   •   P R O J E C T  R E P O R T   •   B U M P T R A C E")

    ctx.set_source_rgb(*C_WHITE)
    set_font(ctx, FONT, 22, bold=True)
    ctx.move_to(M, 58)
    ctx.show_text(title)

    ctx.set_source_rgb(*C_SAGE)
    set_font(ctx, FONT, 10.2)
    ctx.move_to(M, 77)
    ctx.show_text(subtitle)

    ctx.set_source_rgb(*C_SAGE)
    ctx.set_line_width(0.8)
    ctx.move_to(M, H - 30)
    ctx.line_to(W - M, H - 30)
    ctx.stroke()

    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 8.0)
    ctx.move_to(M, H - 17)
    ctx.show_text("BumpTrace  •  .git ignore  •  VIT Pune  •  OpenVerse '26")
    pstr = f"Page {page_num} of 10"
    pext = ctx.text_extents(pstr)
    ctx.move_to(W - M - pext.width, H - 17)
    ctx.show_text(pstr)


def draw_card(ctx, x, y, w, h, heading: str, body: str, accent=C_TEAL, body_size=9.2, line_h=13.4, bg=C_WHITE):
    rrect(ctx, x, y, w, h, 8)
    ctx.set_source_rgb(*bg)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_SAGE)
    ctx.set_line_width(0.9)
    ctx.stroke()

    rrect(ctx, x, y, 4.5, h, 2)
    ctx.set_source_rgb(*accent)
    ctx.fill()

    ctx.set_source_rgb(*accent)
    ctx.arc(x + 17, y + 18, 3.2, 0, 2 * math.pi)
    ctx.fill()
    ctx.set_source_rgb(*C_DARK)
    set_font(ctx, FONT, 11.2, bold=True)
    ctx.move_to(x + 26, y + 22)
    ctx.show_text(heading)

    return draw_wrapped(ctx, body, x + 16, y + 40, w - 28, line_h, color=C_BODY, size=body_size)


def draw_table(ctx, x, y, col_ws, headers, rows, row_h=20, font_size=8.1, header_bg=C_DARK):
    total_w = sum(col_ws)
    ctx.set_source_rgb(*header_bg)
    ctx.rectangle(x, y, total_w, row_h + 2)
    ctx.fill()
    cx = x
    ctx.set_source_rgb(*C_WHITE)
    set_font(ctx, FONT, font_size, bold=True)
    for cw, htxt in zip(col_ws, headers):
        ctx.move_to(cx + 6, y + row_h - 5)
        ctx.show_text(htxt)
        cx += cw
    cy = y + row_h + 2
    for r_i, row in enumerate(rows):
        set_font(ctx, FONT, font_size)
        wrapped_cells = [wrap_lines(ctx, str(val), cw - 10) for cw, val in zip(col_ws, row)]
        max_lines = max(len(c) for c in wrapped_cells)
        rh = max(row_h, max_lines * (font_size + 3.2) + 8)
        ctx.set_source_rgb(*(C_WHITE if r_i % 2 == 0 else C_SOFT))
        ctx.rectangle(x, cy, total_w, rh)
        ctx.fill()
        ctx.set_source_rgb(*C_SAGE)
        ctx.set_line_width(0.5)
        ctx.move_to(x, cy + rh)
        ctx.line_to(x + total_w, cy + rh)
        ctx.stroke()

        cx = x
        for col_i, (cw, lines) in enumerate(zip(col_ws, wrapped_cells)):
            ctx.set_source_rgb(*(C_DARK if col_i == 0 else C_BODY))
            set_font(ctx, FONT, font_size, bold=(col_i == 0))
            ly = cy + font_size + 4
            for ln in lines:
                ctx.move_to(cx + 6, ly)
                ctx.show_text(ln)
                ly += font_size + 3.2
            cx += cw
        cy += rh
    ctx.set_source_rgb(*C_SAGE)
    ctx.set_line_width(0.8)
    ctx.rectangle(x, y, total_w, cy - y)
    ctx.stroke()
    return cy


def extract_emblem(tmp_dir: Path) -> Path | None:
    if not TEMPLATE_DOCX.exists():
        return None
    out = tmp_dir / "image1.png"
    with zipfile.ZipFile(TEMPLATE_DOCX) as z:
        if "word/media/image1.png" in z.namelist():
            out.write_bytes(z.read("word/media/image1.png"))
            return out
    return None


def build_pdf():
    OUT_PDF.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="bumptrace_pdf_") as tmp:
        emblem = extract_emblem(Path(tmp))
        surface = cairo.PDFSurface(str(OUT_PDF), W, H)
        ctx = cairo.Context(surface)
        cw = W - 2 * M

        # =========================================================================
        # PAGE 1: COVER
        # =========================================================================
        ctx.set_source_rgb(*C_DARK)
        ctx.rectangle(0, 0, W, H)
        ctx.fill()

        ctx.set_source_rgb(*C_GOLD)
        ctx.rectangle(0, 0, W, 10)
        ctx.fill()

        ctx.set_source_rgba(15 / 255, 118 / 255, 110 / 255, 0.28)
        ctx.arc(W - 40, 120, 180, 0, 2 * math.pi)
        ctx.fill()

        if emblem and emblem.exists():
            draw_image_fit(ctx, emblem, M, 68, 92, 76, border=False)

        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 10.5, bold=True)
        ctx.move_to(M, 195)
        ctx.show_text("P R O J E C T  R E P O R T   •   O P E N V E R S E  ' 2 6")

        ctx.set_source_rgb(*C_WHITE)
        set_font(ctx, FONT, 56, bold=True)
        ctx.move_to(M, 260)
        ctx.show_text("BumpTrace")

        ctx.set_source_rgb(*C_SAGE_DARK)
        draw_wrapped(
            ctx,
            "Evidence-first diagnostics for breaking Java/Maven dependency updates — combining tree provenance diffs, relocation-aware OW2 ASM analysis, and verified counterfactual experiments.",
            M, 298, cw - 40, 22, color=C_SAGE, size=14.5
        )

        ctx.set_source_rgb(*C_GOLD)
        ctx.rectangle(M, 378, 120, 4)
        ctx.fill()

        # Verified metrics highlight strip
        rrect(ctx, M, 412, cw, 82, 10)
        ctx.set_source_rgb(*C_MID)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_TEAL)
        ctx.set_line_width(1.2)
        ctx.stroke()

        stats = [
            ("23 / 23 Pass", "JUnit 5 automated tests\n0 failures, 0 errors"),
            ("17 Unmatched", "ASM signatures\n(not confirmed deletions)"),
            ("2,260 Relocated", "Byte Buddy classes\nmatched in companion JAR"),
            ("CONFIRMED", "Tree-verified reversion\nassertj-guava 0968864d08"),
        ]
        sw = cw / 4
        for i, (big, sub) in enumerate(stats):
            sx = M + i * sw + 12
            ctx.set_source_rgb(*C_GOLD)
            set_font(ctx, FONT, 13.5, bold=True)
            ctx.move_to(sx, 443)
            ctx.show_text(big)
            draw_wrapped(ctx, sub, sx, 461, sw - 20, 12, color=C_SAGE, size=8.4)

        # Actual team details (no TBDs!)
        meta = [
            ("T E A M  N A M E  •  S I Z E", ".git ignore   •   Team Size: 1 (solo)"),
            ("T E A M  L E A D E R", "Prayag Lohakare"),
            ("C O L L E G E  N A M E", "VIT Pune"),
        ]
        my = 550
        for lbl, val in meta:
            rrect(ctx, M, my, cw, 56, 8)
            ctx.set_source_rgba(1, 1, 1, 0.06)
            ctx.fill_preserve()
            ctx.set_source_rgba(199 / 255, 221 / 255, 216 / 255, 0.28)
            ctx.set_line_width(0.8)
            ctx.stroke()
            ctx.set_source_rgb(*C_GOLD)
            set_font(ctx, FONT, 8.2, bold=True)
            ctx.move_to(M + 18, my + 22)
            ctx.show_text(lbl)
            ctx.set_source_rgb(*C_WHITE)
            set_font(ctx, FONT, 14.5, bold=True)
            ctx.move_to(M + 18, my + 43)
            ctx.show_text(val)
            my += 70

        ctx.set_source_rgb(*C_SAGE_DARK)
        set_font(ctx, FONT, 8.8)
        ctx.move_to(M, H - 36)
        ctx.show_text("Prototype v0.1.0-SNAPSHOT (not production-ready)  •  Java 21 + Maven 3.9.12 + Aether 1.9.27 + OW2 ASM 9.11.1  •  10 Pages")
        ctx.show_page()

        # =========================================================================
        # PAGE 2: 01 — PROBLEM STATEMENT
        # =========================================================================
        draw_page_chrome(ctx, 2, "01", "Problem Statement", "Why breaking dependency PRs waste engineering time")

        draw_card(
            ctx, M, 120, cw, 118,
            "Who is affected?",
            "Java and Maven application developers, open-source maintainers, and CI teams relying on automated dependency bots such as Dependabot and Renovate. Every day these bots open single-line pom.xml version bumps across thousands of repositories. When a build breaks, maintainers must manually determine whether the fault lies in the direct bump, a hidden transitive dependency, a policy conflict, or the build environment itself.",
            accent=C_TEAL, body_size=9.5, line_h=14.2
        )
        draw_card(
            ctx, M, 250, cw, 128,
            "What happens today?",
            "PR diffs only show the direct version string change and CI reports a binary pass/fail log. Transitive dependency shifts stay invisible. For example, in BUMP benchmark case 0968864d08 (assertj/assertj-guava PR #98), Dependabot bumped org.assertj:assertj-core from 3.22.0 to 3.23.0 — a seemingly minor update. In reality, 3.23.0 unshaded Byte Buddy and added net.bytebuddy:byte-buddy:1.12.10 as a brand-new transitive compile dependency, tripping maven-enforcer-plugin bannedDependencies.",
            accent=C_AMBER, body_size=9.5, line_h=14.2
        )
        draw_card(
            ctx, M, 390, cw, 108,
            "Why does it matter now?",
            "Without controlled diagnosis, engineers waste time bisecting dependency trees by hand, reading noisy Maven stack traces, or wrongly blaming a dependency for environment errors (network timeouts, TLS issues, JDK mismatches, or Docker daemon errors). Automated updates are only sustainable when failures arrive with reproducible, evidence-backed root-cause explanations.",
            accent=C_TEAL, body_size=9.5, line_h=14.2
        )

        cy = 516
        rrect(ctx, M, cy, cw, 232, 8)
        ctx.set_source_rgb(*C_WHITE)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_SAGE)
        ctx.set_line_width(0.9)
        ctx.stroke()

        ctx.set_source_rgb(*C_DARK)
        set_font(ctx, FONT, 9.9, bold=True)
        ctx.move_to(M + 16, cy + 24)
        ctx.show_text("BUMP Benchmark Failure Categories (SANER 2024  •  571 Cases / 153 Java Projects)")
        ctx.set_source_rgb(*C_MUTED)
        set_font(ctx, FONT, 8.2)
        ctx.move_to(M + 16, cy + 39)
        ctx.show_text("Source: Reyes et al., arXiv:2401.09906  •  github.com/chains-project/bump  •  zenodo.org/records/10041883")

        cats = [
            ("Compilation Failure", 243, 43, C_DARK),
            ("Test Failure", 188, 33, C_TEAL),
            ("Enforcer Failure (validated case)", 121, 21, C_AMBER),
            ("Dependency Lock Failure", 14, 2, C_MUTED),
            ("Dependency Resolution Failure", 5, 1, C_SAGE_DARK),
        ]
        by = cy + 62
        bar_x = M + 188
        bar_max_w = cw - 270
        for label, cnt, pct, col in cats:
            ctx.set_source_rgb(*C_INK)
            set_font(ctx, FONT, 8.9, bold=("Enforcer" in label))
            ctx.move_to(M + 16, by + 13)
            ctx.show_text(label)
            rrect(ctx, bar_x, by + 2, bar_max_w, 15, 4)
            ctx.set_source_rgb(*C_SOFT)
            ctx.fill()
            bw = max(6, bar_max_w * (cnt / 243.0))
            rrect(ctx, bar_x, by + 2, bw, 15, 4)
            ctx.set_source_rgb(*col)
            ctx.fill()
            ctx.set_source_rgb(*C_DARK)
            set_font(ctx, FONT, 8.6, bold=True)
            ctx.move_to(bar_x + bar_max_w + 10, by + 13)
            ctx.show_text(f"{cnt} ({pct}%)")
            by += 28

        draw_wrapped(
            ctx,
            "Note: Percentages match rounded values published in arXiv:2401.09906; raw counts sum to 571. BUMP's bulk Docker archive (bump.tar.gz) is ~149.9 GB; BumpTrace reproduced case 0968864d08 from its pinned GitHub commits using local temporary-copy execution.",
            M + 16, cy + 209, cw - 32, 11.5, color=C_MUTED, size=7.8, italic=True
        )
        ctx.show_page()

        # =========================================================================
        # PAGE 3: 02 — OUR SOLUTION
        # =========================================================================
        draw_page_chrome(ctx, 3, "02", "Our Solution", "Evidence-first diagnosis for Maven breaking updates")

        draw_card(
            ctx, M, 120, cw, 108,
            "Core idea",
            "BumpTrace is a modular Java 21 CLI prototype (v0.1.0-SNAPSHOT) that diagnoses failing Maven dependency updates in one deterministic pipeline: (1) compare pre-update and breaking Maven dependency trees, (2) inspect changed JAR bytecode with relocation- and hierarchy-aware OW2 ASM diffing, (3) reproduce both builds via local temporary-copy execution, (4) run tree-verified single-change counterfactual reversions, and (5) emit structured JSON + HTML reports.",
            accent=C_TEAL, body_size=9.4, line_h=14.0
        )
        draw_card(
            ctx, M, 240, cw, 130,
            "Key benefit (current live run on BUMP case 0968864d08)",
            "On assertj/assertj-guava PR #98 (org.assertj:assertj-core 3.22.0 → 3.23.0), BumpTrace:\n• Reproduced pre-update PASS (10,843 ms, exit 0) vs. breaking ENFORCER_FAILURE (4,583 ms, exit 1).\n• Surfaced added transitive net.bytebuddy:byte-buddy:1.12.10 (compile, depth 2) via assertj-guava → assertj-core → byte-buddy.\n• Separated 2,260 relocated Byte Buddy classes from 17 unmatched signatures (4 nested Byte Buddy classes + 13 AssertJ visibility/generic-bound changes — not confirmed API deletions).\n• Separate <exclusion> test: excluding byte-buddy passed mvn verify (355/355 tests), though bnd-resolver still pulled byte-buddy into OSGi -runbundles.",
            accent=C_OK_INK, body_size=8.9, line_h=13.2
        )
        draw_card(
            ctx, M, 382, cw, 92,
            "What makes it different?",
            "BumpTrace enforces strict causal guardrails: CONFIRMED_CAUSE is emitted only when pre-update passes, breaking fails (non-environment), the re-resolved patched tree confirms the reverted version took effect, and executing the target Maven goals restores exit 0. Otherwise it returns PATCH_NOT_EFFECTIVE, SIGNATURE_CHANGED, NO_EFFECT, ENVIRONMENT_ERROR, or INCONCLUSIVE.",
            accent=C_AMBER, body_size=9.2, line_h=13.6
        )

        ctx.set_source_rgb(*C_DARK)
        set_font(ctx, FONT, 11.2, bold=True)
        ctx.move_to(M, 502)
        ctx.show_text("How BumpTrace Complements Existing Java/Maven Tools")

        draw_table(
            ctx, M, 512,
            [108, 124, 146, cw - 378],
            ["Tool", "Primary Role", "What It Already Solves", "Gap BumpTrace Addresses"],
            [
                ["Dependabot /\nRenovate", "PR updater bot", "Finds newer versions; opens single-line pom.xml bump PRs.", "Reports only CI pass/fail; hides transitive additions & root cause."],
                ["Maven Enforcer\nPlugin", "Build policy gate", "Blocks banned dependencies, convergence clashes & bad JDKs.", "No tree diff, bytecode diff, or counterfactual verification."],
                ["japicmp /\nRevapi", "API compatibility\nanalyzer", "Flags binary/source breaks between two JAR versions.", "Static diff cannot prove causality for a specific build failure."],
                ["OpenRewrite", "AST refactoring\nengine", "Applies migration recipes for known framework upgrades.", "Targets known recipes; not an arbitrary failure-triage tool."],
                ["BumpTrace\n(prototype)", "Evidence-based\ndiagnostics", "Combines tree diff + relocation-aware ASM + verified reversion.", "Separates env errors & avoids overclaiming causation."],
            ],
            row_h=24, font_size=8.1
        )

        rrect(ctx, M, 742, cw, 50, 8)
        ctx.set_source_rgb(*C_AMBER_BG)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_GOLD)
        ctx.set_line_width(1.0)
        ctx.stroke()
        draw_wrapped(
            ctx,
            "Prototype status: BumpTrace is a focused prototype (not production-ready) validated end-to-end on one benchmark case (ENFORCER_FAILURE) plus 23 automated unit tests. Delta debugging for coupled updates is not implemented.",
            M + 14, 761, cw - 28, 12.6, color=C_AMBER, size=8.6, bold=True
        )
        ctx.show_page()

        # =========================================================================
        # PAGE 4: 03 — HOW IT WORKS
        # =========================================================================
        draw_page_chrome(ctx, 4, "03", "How It Works", "From failing PR to verified root-cause evidence")

        end_y = draw_image_fit(ctx, IMG_WORKFLOW, M, 114, cw, 224, border=True)
        ctx.set_source_rgb(*C_MUTED)
        set_font(ctx, FONT, 8.0, italic=True)
        ctx.move_to(M + 12, end_y + 13)
        ctx.show_text("Figure 1: BumpTrace 6-stage diagnostic workflow with evidence-gated verdict classification.")

        draw_card(
            ctx, M, 364, cw, 88,
            "Step 1 — User starts & environment probe",
            "The user supplies --pre and --breaking Maven project directories (plus optional --goals, --java-home, --offline, or --use-docker). `bumptrace doctor` probes Java 21.0.13.1, Maven 3.9.12 (ANSI stripped cleanly), and Docker daemon access. Because unix:///var/run/docker.sock returned permission denied, live runs used local temporary-copy execution (LOCAL_ISOLATED_TEMP_COPY, sharing ~/.m2/repository).",
            accent=C_TEAL, body_size=9.0, line_h=13.2
        )
        draw_card(
            ctx, M, 464, cw, 110,
            "Step 2 — Diff trees, check relocations & verify counterfactuals",
            "AnalysisPipeline executes maven-dependency-plugin:3.8.1:tree on both snapshots, surfaces changed/added/removed dependencies with scopes and provenance paths, fetches changed and newly added companion JARs via Eclipse Aether 1.9.27, runs relocation-aware OW2 ASM 9.11.1 diffing, executes builds using deadlock-free async stdout/stderr timeout draining, and re-resolves each PomPatcher reversion tree to confirm the pinned version took effect.",
            accent=C_AMBER, body_size=8.9, line_h=13.0
        )
        draw_card(
            ctx, M, 586, cw, 86,
            "Step 3 — Structured, auditable JSON + HTML reports",
            "JsonReportWriter exports schema v1.0 output (report.json); HtmlReportWriter builds a self-contained HTML dashboard (report.html) featuring KPI cards, escaped Maven logs, dependency provenance tables, separate unmatched vs. relocated ASM tables, counterfactual tree-verification badges, executed goals, and environment limitations.",
            accent=C_DARK, body_size=8.9, line_h=13.0
        )

        rrect(ctx, M, 688, cw, 108, 7)
        ctx.set_source_rgb(*C_TERM)
        ctx.fill()
        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 7.6, bold=True)
        ctx.move_to(M + 12, 705)
        ctx.show_text("REAL EXECUTION OUTPUT  •  assertj/assertj-guava (0968864d08)  •  NO SLF4J WARNINGS  •  ANALYZE_RC=0")
        cli_lines = [
            "Verdict   : CONFIRMED_CAUSE — Verified reversion confirmed responsibility: org.assertj:assertj-core.",
            "Pre Build : PASS (NONE)  |  Brk Build : REPRODUCED_FAILURE (ENFORCER_FAILURE)",
            "Changed   : 1 (1 direct, 0 transitive) via org.assertj:assertj-guava -> org.assertj:assertj-core",
            "Added     : 1 [ADDED TRANSITIVE] net.bytebuddy:byte-buddy:1.12.10 (compile)",
            "            via org.assertj:assertj-guava -> org.assertj:assertj-core -> net.bytebuddy:byte-buddy",
            "ASM Diff  : org.assertj:assertj-core (3.22.0 -> 3.23.0) — 17 unmatched removal(s), 2260 relocated class(es)",
        ]
        ly = 722
        for ln in cli_lines:
            ctx.set_source_rgb(*C_TERM_TXT)
            set_font(ctx, MONO, 6.85)
            ctx.move_to(M + 12, ly)
            ctx.show_text(ln)
            ly += 11.8
        ctx.show_page()

        # =========================================================================
        # PAGE 5: 04 — KEY FEATURES (+ REAL UPDATED FIREFOX SCREENSHOTS!)
        # =========================================================================
        draw_page_chrome(ctx, 5, "04", "Key Features", "Verified prototype results on BUMP case 0968864d08")

        fw = (cw - 12) / 2
        fh = 92
        draw_card(ctx, M, 114, fw, fh, "Added Transitive Reporting",
                  "Surfaces changed, added, and removed deps with scopes & paths in CLI, keyFindings, and HTML KPIs (1 changed / +1 / -0).",
                  accent=C_TEAL, body_size=8.3, line_h=11.9)
        draw_card(ctx, M + fw + 12, 114, fw, fh, "Relocation- & Hierarchy-Aware ASM",
                  "Separates 2,260 relocated Byte Buddy classes, bridge matches & superclass moves from 17 unmatched signatures (not confirmed deletions).",
                  accent=C_AMBER, body_size=8.3, line_h=11.9)
        draw_card(ctx, M, 216, fw, fh, "Verified Counterfactuals",
                  "Re-resolves patched trees (VERIFIED / PATCH_NOT_EFFECTIVE), records goals, normalizes temp paths & elapsed timings.",
                  accent=C_OK_INK, body_size=8.3, line_h=11.9)
        draw_card(ctx, M + fw + 12, 216, fw, fh, "Runner & Failure Precedence",
                  "Async stdout/stderr draining (2 MiB cap), terminal-goal precedence, test-vs-infra error split, ANSI strip & exit 2 on env errors.",
                  accent=C_DARK, body_size=8.3, line_h=11.9)

        y1 = draw_image_fit(ctx, IMG_TOP, M, 320, cw, 204, border=True)
        ctx.set_source_rgb(*C_MUTED)
        set_font(ctx, FONT, 7.5, italic=True)
        ctx.move_to(M, y1 + 11)
        ctx.show_text("Figure 2: Baseline Firefox screenshot — HTML KPIs (1 changed / +1 / -0, 17 unmatched signatures, 2,260 relocated classes).")

        y2 = draw_image_fit(ctx, IMG_MID, M, 548, cw, 210, border=True)
        ctx.set_source_rgb(*C_MUTED)
        set_font(ctx, FONT, 7.5, italic=True)
        ctx.move_to(M, y2 + 11)
        ctx.show_text("Figure 3: Real Firefox screenshot — Hidden transitive net.bytebuddy:byte-buddy:1.12.10 path and VERIFIED counterfactual reversion.")
        ctx.show_page()

        # =========================================================================
        # PAGE 6: 05 — SYSTEM ARCHITECTURE
        # =========================================================================
        draw_page_chrome(ctx, 6, "05", "System Architecture", "Modular Java 21 architecture (local temporary copies)")

        ay = draw_image_fit(ctx, IMG_ARCH, M, 114, cw, 294, border=True)
        ctx.set_source_rgb(*C_MUTED)
        set_font(ctx, FONT, 8.0, italic=True)
        ctx.move_to(M + 10, ay + 12)
        ctx.show_text("Figure 4: BumpTrace modular architecture — inputs, AnalysisPipeline, resolver/ASM/runner modules, reports, and host boundaries.")

        y = 438
        draw_card(ctx, M, y, cw, 78, "Report UI & CLI (dev.bumptrace)",
                  "Picocli 4.7.7 exposes doctor, diff, bytecode-diff (optional --companion), and analyze. HtmlReportWriter emits a zero-dependency, HTML-escaped report showing added/removed transitives, counterfactual verification badges, and relocated class tables.",
                  accent=C_TEAL, body_size=8.8, line_h=12.8)
        y += 88
        draw_card(ctx, M, y, cw, 92, "Core Java Engine (resolver, bytecode, runner, experiment)",
                  "MavenTreeResolver combines maven-dependency-plugin:3.8.1:tree with Eclipse Aether 1.9.27. BytecodeApiDiffer indexes newly added companion JARs for relocation matching without suppressing unmatched removals. BuildRunner drains streams asynchronously with a 2 MiB cap. CounterfactualInvestigator verifies patched trees and normalizes temp paths in failure signatures.",
                  accent=C_DARK, body_size=8.8, line_h=12.8)
        y += 102
        draw_card(ctx, M, y, cw, 68, "Storage & Diagnostic Artifacts (no database required)",
                  "Immutable Java 21 records serialize directly to formatted JSON (Jackson 2.23.1, schema v1.0) and standalone HTML, keeping the prototype self-contained and easy to inspect.",
                  accent=C_TEAL, body_size=8.8, line_h=12.8)
        y += 78
        draw_card(ctx, M, y, cw, 84, "External Ecosystem & Docker Environment Constraint",
                  "Uses Maven Central + ~/.m2 cache, OpenJDK 21 / Maven 3.9.12 subprocesses, and BUMP benchmark JSON metadata from GitHub. Docker daemon execution is unavailable in the current verification environment (unix:///var/run/docker.sock permission denied); the live benchmark ran via local temporary-copy execution (LOCAL_ISOLATED_TEMP_COPY) sharing ~/.m2/repository.",
                  accent=C_AMBER, body_size=8.8, line_h=12.8)
        ctx.show_page()

        # =========================================================================
        # PAGE 7: 06 — TECH STACK & 23/23 TEST SUITE
        # =========================================================================
        draw_page_chrome(ctx, 7, "06", "Tech Stack", "Verified versions from pom.xml & 23/23 passing tests")

        ts_end = draw_table(
            ctx, M, 114,
            [98, 166, cw - 264],
            ["Layer", "Technology & Version", "Why Chosen"],
            [
                ["Language & JDK", "Java 21 (OpenJDK 21.0.13.1)", "Records, pattern matching, explicit JAVA_HOME targeting for reproducible Maven runs."],
                ["Build System", "Apache Maven 3.9.12", "Matches the BUMP benchmark ecosystem and executes native lifecycle & Enforcer plugins."],
                ["Dependency Graph", "Eclipse Maven Resolver 1.9.27\n+ dependency-plugin 3.8.1", "Aether resolves JARs & companion artifacts; dependency:tree preserves parent POMs & BOMs."],
                ["Bytecode Analysis", "OW2 ASM 9.11.1", "Scans bytecode separating relocations, bridge matches & superclass moves from unmatched signatures."],
                ["Logging", "SLF4J 1.7.36 (api + simple)", "Aligned with Maven Resolver 1.9.27 to eliminate StaticLoggerBinder startup warnings."],
                ["CLI Interface", "Picocli 4.7.7", "Typed subcommands (doctor, diff, bytecode-diff, analyze) with clean exit codes (2 on env err)."],
                ["Report Output", "Jackson 2.23.1 + HTML5/CSS3", "Deterministic JSON schema v1.0 plus portable HTML report with escaped logs."],
                ["Testing & CI", "JUnit Jupiter 5.12.2 + Surefire 3.5.3\n+ GitHub Actions (ci.yml)", "23 automated tests covering ASM hierarchy, timing norm, precedence & timeouts."],
                ["Packaging", "maven-shade-plugin 3.6.0", "Builds executable JAR: target/bumptrace-0.1.0-SNAPSHOT.jar (MIT License; not deployed)."],
            ],
            row_h=17, font_size=7.6
        )

        test_hdr_y = ts_end + 22
        ctx.set_source_rgb(*C_DARK)
        set_font(ctx, FONT, 10.6, bold=True)
        ctx.move_to(M, test_hdr_y)
        ctx.show_text("Automated Test Suite Results (mvn -B -ntp clean test package  •  23/23 Passed)")

        tr_end = draw_table(
            ctx, M, test_hdr_y + 9,
            [192, 42, 48, 44, cw - 326],
            ["Test Class", "Tests", "Fail", "Err", "What It Proves"],
            [
                ["BytecodeApiDifferTest", "4", "0", "0", "Relocations, superclass move, covariant bridge method & genuine removal."],
                ["CounterfactualInvestigatorTest", "6", "0", "0", "Tree-verified verdict, PATCH_NOT_EFFECTIVE, path & elapsed-time norm."],
                ["DependencyDifferTest", "2", "0", "0", "Direct vs. transitive diff, added/removed deps & [INFO] tree parser."],
                ["FailureClassifierTest", "6", "0", "0", "Terminal-goal precedence, test Connection refused vs. transport env err."],
                ["LocalIsolatedBuildRunnerTest", "2", "0", "0", "ANSI stripping before trim & 1s timeout firing on silent sleeping process."],
                ["PomPatcherTest", "2", "0", "0", "Direct version pin & transitive <dependencyManagement> override."],
                ["ReportWritersTest", "1", "0", "0", "Findings provenance, KPI/relocated HTML tables & <script> escaping."],
                ["TOTAL (BUILD SUCCESS)", "23", "0", "0", "0 skipped  •  0 failures  •  0 errors  •  BUILD SUCCESS in 13.366 s"],
            ],
            row_h=16, font_size=7.45, header_bg=C_TEAL
        )

        note_y = tr_end + 16
        rrect(ctx, M, note_y, cw, 62, 8)
        ctx.set_source_rgb(*C_SOFT)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_SAGE)
        ctx.stroke()
        draw_wrapped(
            ctx,
            "Runtime AI/LLMs: None — BumpTrace itself is deterministic and makes zero LLM API calls.\nExternal sources: Maven Central (repo1.maven.org), GitHub BUMP metadata (chains-project/bump), arXiv:2401.09906, Zenodo 10041883.\nEnvironment note: Docker daemon unavailable on verification host; live run executed in LOCAL_ISOLATED_TEMP_COPY mode.",
            M + 14, note_y + 18, cw - 28, 13.0, color=C_INK, size=8.0
        )
        ctx.show_page()

        # =========================================================================
        # PAGE 8: 07 — IMPACT & FUTURE SCOPE
        # =========================================================================
        draw_page_chrome(ctx, 8, "07", "Impact & Future Scope", "Target users, honest limitations & roadmap")

        draw_card(ctx, M, 120, cw, 94, "Target users",
                  "Java/Maven engineering teams triaging Dependabot or Renovate PRs, library maintainers auditing shading/packaging changes (like Byte Buddy unshading), and software-engineering researchers reproducing BUMP benchmark failures systematically.",
                  accent=C_TEAL, body_size=9.2, line_h=13.8)

        draw_card(ctx, M, 228, cw, 118, "Practical impact & verified evidence",
                  "• Surfaces hidden transitive additions across CLI, findings & HTML KPIs (1 changed / +1 / -0).\n• Separates 2,260 relocated Byte Buddy classes from 17 unmatched signatures (javap verified: Fail() narrowed protected→private, Comparables.checkBoundsValidity narrowed & erased, 11 public Comparables generic-bound changes — not confirmed API deletions).\n• Controlled byte-buddy <exclusion> experiment passed mvn verify (355/355 tests, exit 0), confirming Byte Buddy caused the Maven Enforcer failure (reverted 3.22.0 also passed 355/355).\n• Terminal-goal precedence & elapsed-time normalization prevent false diagnoses (23/23 tests pass).",
                  accent=C_OK_INK, body_size=8.45, line_h=12.6)

        draw_card(ctx, M, 360, cw, 152, "Known limitations (prototype — not production-ready)",
                  "• Docker daemon unavailable: unix:///var/run/docker.sock returned permission denied. Live runs used local temporary-copy execution sharing ~/.m2/repository; DockerBuildRunner was not executed end-to-end against a live container.\n• Single live benchmark case: only assertj/assertj-guava PR #98 (ENFORCER_FAILURE) has been experimentally validated. Compilation, test, lock, and resolution cases remain future work.\n• No delta debugging: counterfactuals revert one VERSION_CHANGED dependency at a time; delta debugging for coupled multi-dependency upgrades is not implemented.\n• Exclusion caveat: bnd-resolver:6.2.0:resolve still pulled net.bytebuddy.byte-buddy into OSGi -runbundles even when excluded from Maven's tree, and runtime NoClassDefFoundError risk remains for callers using Byte Buddy-backed AssertJ APIs.",
                  accent=C_AMBER, body_size=8.35, line_h=12.5)

        draw_card(ctx, M, 526, cw, 138, "Future improvements",
                  "1. Multi-category BUMP evaluation: run BumpTrace across compilation, test, lockfile, and resolution cases (e.g., simplelocalize-cli snakeyaml 1.24 → 2.0, s4u/sign-maven-plugin slf4j-api 1.7.36 → 2.0.2).\n2. Rootless container isolation: Podman or rootless Docker with pinned JDK 11/17/21 images and clean per-run Maven caches.\n3. Delta debugging & exclusions: implement delta debugging for coupled multi-dependency upgrades and automate <exclusion> counterfactuals for newly added transitive dependencies.\n4. Multi-module support & CI PR comments: support reactor POMs and concise GitHub Action diagnostic comments on failing dependency PRs.",
                  accent=C_DARK, body_size=8.7, line_h=13.0)

        rrect(ctx, M, 682, cw, 62, 8)
        ctx.set_source_rgb(*C_SOFT)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_SAGE)
        ctx.stroke()
        draw_wrapped(
            ctx,
            "Current readiness status: Working local prototype (v0.1.0-SNAPSHOT), validated on one BUMP benchmark case with 23/23 passing unit tests. Not deployed as a hosted service and not claimed to be production-ready.",
            M + 16, 706, cw - 32, 13.5, color=C_INK, size=8.7, bold=True
        )
        ctx.show_page()

        # =========================================================================
        # PAGE 9: 08 — TEAM & ROLES (SOLO — .git ignore / Prayag Lohakare / VIT Pune)
        # =========================================================================
        draw_page_chrome(ctx, 9, "08", "Team & Roles", "Team .git ignore  •  VIT Pune  •  Team Size: 1 (solo)")

        draw_card(
            ctx, M, 134, cw, 186,
            "Prayag Lohakare — Team Leader (Solo Developer)",
            "Team: .git ignore\nCollege: VIT Pune\nTeam Size: 1 (solo)\n\nOwnership & Contributions:\n• End-to-end architecture and Java 21 / Maven implementation of BumpTrace.\n• Maven Resolver / dependency:tree diffing, relocation- and hierarchy-aware OW2 ASM bytecode analysis, counterfactual tree verification, failure-classification precedence, and CLI/HTML/JSON reporting.\n• Automated JUnit 5 test suite (23/23 passing), GitHub Actions CI, Byte Buddy exclusion experiment, live BUMP benchmark reproduction (assertj/assertj-guava 0968864d08), diagrams, and project report.",
            accent=C_TEAL, body_size=9.5, line_h=14.6
        )

        # Compact project profile grid (clean, balanced, zero empty filler)
        rrect(ctx, M, 344, cw, 214, 8)
        ctx.set_source_rgb(*C_WHITE)
        ctx.fill_preserve()
        ctx.set_source_rgb(*C_SAGE)
        ctx.set_line_width(0.9)
        ctx.stroke()

        ctx.set_source_rgb(*C_DARK)
        set_font(ctx, FONT, 11.2, bold=True)
        ctx.move_to(M + 18, 370)
        ctx.show_text("Verified Project Snapshot")

        draw_table(
            ctx, M + 18, 384,
            [168, cw - 204],
            ["Attribute", "Value"],
            [
                ["Project", "BumpTrace (v0.1.0-SNAPSHOT prototype — not production-ready)"],
                ["Team / Leader / Size", ".git ignore  •  Prayag Lohakare  •  1 (solo)"],
                ["Institution", "VIT Pune"],
                ["Core Stack", "Java 21, Apache Maven 3.9.12, Maven Resolver 1.9.27, OW2 ASM 9.11.1, SLF4J 1.7.36"],
                ["Automated Tests", "23 / 23 passed (0 failures, 0 errors, 0 skipped)"],
                ["Validated BUMP Case", "assertj/assertj-guava PR #98 (0968864d08) — ENFORCER_FAILURE (only case)"],
                ["Execution Mode", "Local temporary-copy execution (Docker untested end-to-end on host)"],
            ],
            row_h=19, font_size=8.2, header_bg=C_TEAL
        )
        ctx.show_page()

        # =========================================================================
        # PAGE 10: THANK YOU
        # =========================================================================
        ctx.set_source_rgb(*C_DARK)
        ctx.rectangle(0, 0, W, H)
        ctx.fill()

        ctx.set_source_rgb(*C_GOLD)
        ctx.rectangle(0, 0, W, 10)
        ctx.fill()

        ctx.set_source_rgba(15 / 255, 118 / 255, 110 / 255, 0.25)
        ctx.arc(W / 2, H / 2 - 40, 220, 0, 2 * math.pi)
        ctx.fill()

        if emblem and emblem.exists():
            draw_image_fit(ctx, emblem, W / 2 - 46, 175, 92, 76, border=False)

        tag = "OPENVERSE '26"
        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 11.5, bold=True)
        tw = ctx.text_extents(tag).width
        ctx.move_to((W - tw) / 2, 294)
        ctx.show_text(tag)

        ty_txt = "Thank You"
        ctx.set_source_rgb(*C_WHITE)
        set_font(ctx, FONT, 50, bold=True)
        tyw = ctx.text_extents(ty_txt).width
        ctx.move_to((W - tyw) / 2, 362)
        ctx.show_text(ty_txt)

        sub_txt = "Thank you to the judges and organizers for this opportunity."
        ctx.set_source_rgb(*C_SAGE)
        set_font(ctx, FONT, 14)
        sw2 = ctx.text_extents(sub_txt).width
        ctx.move_to((W - sw2) / 2, 405)
        ctx.show_text(sub_txt)

        ctx.set_source_rgb(*C_GOLD)
        ctx.rectangle(W / 2 - 55, 434, 110, 3.5)
        ctx.fill()

        proj = "BumpTrace  v0.1.0-SNAPSHOT"
        ctx.set_source_rgb(*C_WHITE)
        set_font(ctx, FONT, 17, bold=True)
        pw = ctx.text_extents(proj).width
        ctx.move_to((W - pw) / 2, 488)
        ctx.show_text(proj)

        team_line = ".git ignore"
        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 13.5, bold=True)
        tlw = ctx.text_extents(team_line).width
        ctx.move_to((W - tlw) / 2, 520)
        ctx.show_text(team_line)

        ldr = "Prayag Lohakare  •  VIT Pune  •  Team Size: 1 (solo)"
        ctx.set_source_rgb(*C_SAGE_DARK)
        set_font(ctx, FONT, 11.5)
        lw = ctx.text_extents(ldr).width
        ctx.move_to((W - lw) / 2, 545)
        ctx.show_text(ldr)

        rrect(ctx, M + 24, 650, cw - 48, 108, 8)
        ctx.set_source_rgba(1, 1, 1, 0.06)
        ctx.fill_preserve()
        ctx.set_source_rgba(199 / 255, 221 / 255, 216 / 255, 0.25)
        ctx.stroke()

        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 8.8, bold=True)
        ctx.move_to(M + 40, 672)
        ctx.show_text("PRIMARY REFERENCES")
        refs = (
            "•  BUMP Benchmark Paper: Reyes et al., SANER 2024 — https://arxiv.org/abs/2401.09906\n"
            "•  BUMP GitHub Repository: https://github.com/chains-project/bump/\n"
            "•  BUMP Zenodo Archive: https://zenodo.org/records/10041883\n"
            "•  Validated Case: https://github.com/assertj/assertj-guava/pull/98 (commit 0968864d08)"
        )
        draw_wrapped(ctx, refs, M + 40, 690, cw - 80, 14.5, color=C_SAGE, size=8.4)

        ctx.show_page()
        surface.finish()
    print(f"Wrote {OUT_PDF} ({OUT_PDF.stat().st_size} bytes)")


if __name__ == "__main__":
    build_pdf()
