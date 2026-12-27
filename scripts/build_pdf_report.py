#!/usr/bin/env python3
"""
Renders the matching 10-page A4 vector PDF version of the OpenVerse '26 Round 2
BumpTrace project report using PyCairo (selectable vector text, exact OpenVerse
palette, original template emblem, embedded diagrams and real Firefox screenshots).
"""
import math
from pathlib import Path
import cairo

ROOT = Path("/home/prayag/BumpTrace")
OUT_PDF = ROOT / "docs/report/BumpTrace-OpenVerse-R2-Report.pdf"
EMBLEM = Path("/tmp/openverse_inspect/word/media/image1.png")
IMG_WORKFLOW = ROOT / "docs/diagrams/workflow-diagram.png"
IMG_ARCH = ROOT / "docs/diagrams/architecture-diagram.png"
IMG_TOP = ROOT / "examples/assertj-guava-0968864d08/report-top.png"
IMG_MID = ROOT / "examples/assertj-guava-0968864d08/report-middle.png"

# A4 in PDF points (72 pt/in)
W, H = 595.28, 841.89
M = 34.0  # page margin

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
C_OK_BG = (0xDC / 255, 0xFC / 255, 0xE7 / 255)
C_OK_INK = (0x16 / 255, 0x65 / 255, 0x34 / 255)
C_ERR_BG = (0xFE / 255, 0xE2 / 255, 0xE2 / 255)
C_ERR_INK = (0x99 / 255, 0x1B / 255, 0x1B / 255)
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
    # Cream page background
    ctx.set_source_rgb(*C_CREAM)
    ctx.rectangle(0, 0, W, H)
    ctx.fill()

    # Header band matching OpenVerse template
    ctx.set_source_rgb(*C_DARK)
    ctx.rectangle(0, 0, W, 92)
    ctx.fill()
    ctx.set_source_rgb(*C_GOLD)
    ctx.rectangle(0, 92, W, 4)
    ctx.fill()

    # Big faint section number badge on right
    rrect(ctx, W - M - 48, 22, 48, 46, 8)
    ctx.set_source_rgb(*C_MID)
    ctx.fill()
    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 20, bold=True)
    ext = ctx.text_extents(sec_num)
    ctx.move_to(W - M - 24 - ext.width / 2, 52)
    ctx.show_text(sec_num)

    # Eyebrow + Title + Subtitle
    ctx.set_source_rgb(*C_SAGE_DARK)
    set_font(ctx, FONT, 7.6, bold=True)
    ctx.move_to(M, 30)
    ctx.show_text("O P E N V E R S E  ' 2 6   •   R O U N D  2  P R O J E C T  R E P O R T   •   B U M P T R A C E")

    ctx.set_source_rgb(*C_WHITE)
    set_font(ctx, FONT, 22, bold=True)
    ctx.move_to(M, 58)
    ctx.show_text(title)

    ctx.set_source_rgb(*C_SAGE)
    set_font(ctx, FONT, 10.2)
    ctx.move_to(M, 77)
    ctx.show_text(subtitle)

    # Footer
    ctx.set_source_rgb(*C_SAGE)
    ctx.set_line_width(0.8)
    ctx.move_to(M, H - 30)
    ctx.line_to(W - M, H - 30)
    ctx.stroke()

    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 8.0)
    ctx.move_to(M, H - 17)
    ctx.show_text("BumpTrace  •  OpenVerse '26 Round 2  •  Verified Prototype Report")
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

    # Left accent bar
    rrect(ctx, x, y, 4.5, h, 2)
    ctx.set_source_rgb(*accent)
    ctx.fill()

    # Bullet + Heading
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
    # Header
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
        # calculate wrapped height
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


def build_pdf():
    OUT_PDF.parent.mkdir(parents=True, exist_ok=True)
    surface = cairo.PDFSurface(str(OUT_PDF), W, H)
    ctx = cairo.Context(surface)
    cw = W - 2 * M

    # =========================================================================
    # PAGE 1: COVER
    # =========================================================================
    ctx.set_source_rgb(*C_DARK)
    ctx.rectangle(0, 0, W, H)
    ctx.fill()

    # Top gold bar
    ctx.set_source_rgb(*C_GOLD)
    ctx.rectangle(0, 0, W, 10)
    ctx.fill()

    # Decorative soft circle accent
    ctx.set_source_rgba(15 / 255, 118 / 255, 110 / 255, 0.28)
    ctx.arc(W - 40, 120, 180, 0, 2 * math.pi)
    ctx.fill()

    # Original OpenVerse emblem (image1.png)
    if EMBLEM.exists():
        draw_image_fit(ctx, EMBLEM, M, 68, 92, 76, border=False)

    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 10.5, bold=True)
    ctx.move_to(M, 195)
    ctx.show_text("R O U N D  2   •   P R O J E C T  R E P O R T   •   O P E N V E R S E  ' 2 6")

    ctx.set_source_rgb(*C_WHITE)
    set_font(ctx, FONT, 56, bold=True)
    ctx.move_to(M, 260)
    ctx.show_text("BumpTrace")

    ctx.set_source_rgb(*C_SAGE_DARK)
    set_font(ctx, FONT, 15)
    draw_wrapped(
        ctx,
        "Evidence-first diagnostics for breaking Java/Maven dependency updates — combining tree diffs, OW2 ASM bytecode inspection, and controlled counterfactual experiments.",
        M, 298, cw - 40, 22, color=C_SAGE, size=14.5
    )

    # Gold rule
    ctx.set_source_rgb(*C_GOLD)
    ctx.rectangle(M, 378, 120, 4)
    ctx.fill()

    # Verified prototype highlight strip
    rrect(ctx, M, 412, cw, 82, 10)
    ctx.set_source_rgb(*C_MID)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_TEAL)
    ctx.set_line_width(1.2)
    ctx.stroke()

    stats = [
        ("571 Cases", "BUMP benchmark studied\n(SANER 2024)"),
        ("13 / 13 Pass", "JUnit 5 automated tests\n0 failures, 0 errors"),
        ("CONFIRMED", "Real case 0968864d08\nassertj-guava PR #98"),
        ("2,277 Symbols", "Byte Buddy unshading\ncaught via OW2 ASM"),
    ]
    sw = cw / 4
    for i, (big, sub) in enumerate(stats):
        sx = M + i * sw + 14
        ctx.set_source_rgb(*C_GOLD)
        set_font(ctx, FONT, 14.5, bold=True)
        ctx.move_to(sx, 443)
        ctx.show_text(big)
        draw_wrapped(ctx, sub, sx, 461, sw - 22, 12, color=C_SAGE, size=8.5)

    # Metadata cards matching OpenVerse Cover placeholders (honest TBDs!)
    meta = [
        ("T E A M  N A M E", "[Your Team Name — TBD]"),
        ("T E A M  L E A D E R", "[Team Leader Name — TBD]"),
        ("C O L L E G E  N A M E", "[Your College Name — TBD]"),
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
    set_font(ctx, FONT, 9.0)
    ctx.move_to(M, H - 36)
    ctx.show_text("Prototype v0.1.0-SNAPSHOT  •  Java 21 + Apache Maven 3.9.12 + Eclipse Aether 1.9.27 + OW2 ASM 9.11.1  •  10 Pages")
    ctx.show_page()

    # =========================================================================
    # PAGE 2: 01 — PROBLEM STATEMENT
    # =========================================================================
    draw_page_chrome(ctx, 2, "01", "Problem Statement", "Why breaking dependency PRs waste engineering time")

    y = 120
    y = draw_card(
        ctx, M, y, cw, 118,
        "Who is affected?",
        "Java and Maven application developers, open-source maintainers, and CI teams relying on automated dependency bots such as Dependabot and Renovate. Every day these bots open single-line pom.xml version bumps across thousands of repositories. When a build breaks, maintainers must manually determine whether the fault lies in the direct bump, a hidden transitive dependency, a policy conflict, or the CI environment itself.",
        accent=C_TEAL, body_size=9.5, line_h=14.2
    )
    y = 250
    y = draw_card(
        ctx, M, y, cw, 128,
        "What happens today?",
        "PR diffs only show the direct version string change and CI reports a binary pass/fail log. Transitive dependency shifts stay invisible. For example, in BUMP benchmark case 0968864d08 (assertj/assertj-guava PR #98), Dependabot bumped org.assertj:assertj-core from 3.22.0 to 3.23.0 — a seemingly minor update. In reality, 3.23.0 unshaded Byte Buddy and added net.bytebuddy:byte-buddy:1.12.10 as a brand-new transitive compile dependency, tripping the project's maven-enforcer-plugin bannedDependencies rule.",
        accent=C_AMBER, body_size=9.5, line_h=14.2
    )
    y = 390
    y = draw_card(
        ctx, M, y, cw, 108,
        "Why does it matter now?",
        "Without controlled diagnosis, engineers waste time bisecting dependency trees by hand, reading noisy Maven stack traces, or wrongly blaming a dependency for environment errors (network timeouts, TLS issues, JDK mismatches, or Docker daemon errors). Automated updates are only sustainable when failures arrive with reproducible, evidence-backed root-cause explanations.",
        accent=C_TEAL, body_size=9.5, line_h=14.2
    )

    # BUMP Benchmark Distribution Chart (Vector!)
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
        ("Enforcer Failure (our validated case)", 121, 21, C_AMBER),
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
        # Track
        rrect(ctx, bar_x, by + 2, bar_max_w, 15, 4)
        ctx.set_source_rgb(*C_SOFT)
        ctx.fill()
        # Bar
        bw = max(6, bar_max_w * (cnt / 243.0))
        rrect(ctx, bar_x, by + 2, bw, 15, 4)
        ctx.set_source_rgb(*col)
        ctx.fill()
        # Value
        ctx.set_source_rgb(*C_DARK)
        set_font(ctx, FONT, 8.6, bold=True)
        ctx.move_to(bar_x + bar_max_w + 10, by + 13)
        ctx.show_text(f"{cnt} ({pct}%)")
        by += 28

    draw_wrapped(
        ctx,
        "Note: Percentages match rounded values published in arXiv:2401.09906; raw counts sum to 571. BUMP's bulk Docker archive (bump.tar.gz) is ~149.9 GB; BumpTrace reproduced case 0968864d08 cleanly from its pinned GitHub commits without downloading the full archive.",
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
        "BumpTrace is a lightweight, modular Java 21 CLI prototype that diagnoses failing Maven dependency updates in one deterministic pipeline: (1) compare pre-update and breaking Maven dependency trees, (2) inspect changed JAR bytecode via OW2 ASM, (3) reproduce both builds in isolated workspace copies, (4) run controlled single-dependency reversion experiments, and (5) emit structured JSON + standalone HTML reports.",
        accent=C_TEAL, body_size=9.5, line_h=14.2
    )
    draw_card(
        ctx, M, 240, cw, 124,
        "Key benefit (verified on real BUMP case 0968864d08)",
        "On assertj/assertj-guava PR #98 (org.assertj:assertj-core 3.22.0 → 3.23.0), BumpTrace:\n• Reproduced pre-update PASS (8,948 ms, exit 0) vs. breaking ENFORCER_FAILURE (4,331 ms, exit 1).\n• Surfaced the hidden transitive addition: net.bytebuddy:byte-buddy:1.12.10 (compile scope, depth 2).\n• Detected via OW2 ASM why it happened: assertj-core dropped from 2,985 to 737 public classes (2,277 removed symbols, chiefly org.assertj.core.internal.bytebuddy.* from unshading Byte Buddy).\n• Confirmed org.assertj:assertj-core causally via isolated reversion (PASS, 9,988 ms, exit 0).",
        accent=C_OK_INK, body_size=9.1, line_h=13.7, bg=C_WHITE
    )
    draw_card(
        ctx, M, 376, cw, 92,
        "What makes it different?",
        "BumpTrace never guesses causation from static diffs alone. It enforces an evidence gate: CONFIRMED_CAUSE is emitted only when pre-update passes, breaking fails with a non-environment signature, and reverting that single candidate restores a passing build. Environment failures (timeouts, network, JDK mismatches, Docker socket denial) are strictly isolated as ENVIRONMENT_ERROR.",
        accent=C_AMBER, body_size=9.4, line_h=14.0
    )

    # Tool comparison table
    ctx.set_source_rgb(*C_DARK)
    set_font(ctx, FONT, 11.2, bold=True)
    ctx.move_to(M, 496)
    ctx.show_text("How BumpTrace Complements Existing Java/Maven Tools")

    draw_table(
        ctx, M, 506,
        [108, 124, 146, cw - 378],
        ["Tool", "Primary Role", "What It Already Solves", "Gap BumpTrace Addresses"],
        [
            ["Dependabot /\nRenovate", "PR updater bot", "Finds newer versions; opens single-line pom.xml bump PRs.", "Reports only CI pass/fail; hides transitive additions & root cause."],
            ["Maven Enforcer\nPlugin", "Build policy gate", "Blocks banned dependencies, convergence clashes & bad JDKs.", "No tree diff, bytecode diff, or counterfactual verification."],
            ["japicmp /\nRevapi", "API compatibility\nanalyzer", "Flags binary/source breaks between two JAR versions.", "Static diff cannot prove causality for a specific build failure."],
            ["OpenRewrite", "AST refactoring\nengine", "Applies migration recipes for known framework upgrades.", "Targets known recipes; not an arbitrary failure-triage tool."],
            ["BumpTrace\n(prototype)", "Evidence-based\ndiagnostics", "Combines tree diff + ASM diff + isolated build + reversion.", "Separates env errors & proves causation experimentally."],
        ],
        row_h=24, font_size=8.1
    )

    # Callout strip
    rrect(ctx, M, 738, cw, 54, 8)
    ctx.set_source_rgb(*C_AMBER_BG)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_GOLD)
    ctx.set_line_width(1.0)
    ctx.stroke()
    draw_wrapped(
        ctx,
        "Scope honesty: BumpTrace is a focused prototype demonstrating one reproducible end-to-end case plus 13 unit tests. It complements — rather than replaces — updater bots, Enforcer rules, or OpenRewrite.",
        M + 14, 759, cw - 28, 13, color=C_AMBER, size=8.9, bold=True
    )
    ctx.show_page()

    # =========================================================================
    # PAGE 4: 03 — HOW IT WORKS
    # =========================================================================
    draw_page_chrome(ctx, 4, "03", "How It Works", "From failing PR to verified root-cause evidence")

    end_y = draw_image_fit(ctx, IMG_WORKFLOW, M, 114, cw, 226, border=True)
    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 8.0, italic=True)
    ctx.move_to(M + 12, end_y + 13)
    ctx.show_text("Figure 1: BumpTrace 6-stage diagnostic workflow with evidence-gated verdict classification (zero unverified blame).")

    draw_card(
        ctx, M, 366, cw, 92,
        "Step 1 — User starts & environment probe",
        "The user supplies --pre and --breaking Maven project directories (plus optional --goals, --java-home, or --use-docker). `bumptrace doctor` probes Java 21.0.13.1, Maven 3.9.12, and Docker daemon access. On this host, `unix:///var/run/docker.sock` returned permission denied, so BumpTrace transparently records LOCAL_ISOLATED_TEMP_COPY.",
        accent=C_TEAL, body_size=9.1, line_h=13.5
    )
    draw_card(
        ctx, M, 470, cw, 110,
        "Step 2 — Resolve trees, inspect bytecode & run counterfactuals",
        "AnalysisPipeline executes maven-dependency-plugin:3.8.1:tree on both snapshots (preserving parent POMs, BOM imports, and mediation rules), computes direct vs. transitive diffs with full provenance paths, resolves changed JARs via Eclipse Aether 1.9.27, scans removed public/protected APIs via OW2 ASM 9.11.1, reproduces both builds in clean temp copies, and patches pom.xml copies one dependency at a time via PomPatcher.",
        accent=C_AMBER, body_size=9.1, line_h=13.5
    )
    draw_card(
        ctx, M, 592, cw, 92,
        "Step 3 — User gets structured, auditable report",
        "JsonReportWriter exports schema v1.0 machine-readable output (report.json) for CI archiving; HtmlReportWriter produces a self-contained dashboard (report.html) with KPI cards, HTML-escaped Maven log excerpts, dependency paths, ASM symbol tables, counterfactual verdict badges, environment metadata, and explicit limitations.",
        accent=C_DARK, body_size=9.1, line_h=13.5
    )

    # Actual CLI invocation box
    rrect(ctx, M, 700, cw, 94, 7)
    ctx.set_source_rgb(*C_TERM)
    ctx.fill()
    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 7.6, bold=True)
    ctx.move_to(M + 12, 717)
    ctx.show_text("REAL EXECUTION OUTPUT  •  assertj/assertj-guava (0968864d08)  •  ANALYZE_RC=0")
    cli_lines = [
        "$ java -jar target/bumptrace-0.1.0-SNAPSHOT.jar analyze --case-id 0968864d08... --goals test-compile",
        "Verdict   : CONFIRMED_CAUSE — Controlled reversion confirmed responsibility: org.assertj:assertj-core.",
        "Pre Build : PASS (NONE)  |  Brk Build : REPRODUCED_FAILURE (ENFORCER_FAILURE)",
        "Changes   : 1 (1 direct, 0 transitive)  |  Added: 1 transitive (net.bytebuddy:byte-buddy:1.12.10)",
    ]
    ly = 735
    for ln in cli_lines:
        ctx.set_source_rgb(*C_TERM_TXT)
        set_font(ctx, MONO, 7.1)
        ctx.move_to(M + 12, ly)
        ctx.show_text(ln)
        ly += 13.5
    ctx.show_page()

    # =========================================================================
    # PAGE 5: 04 — KEY FEATURES (+ REAL FIREFOX SCREENSHOTS!)
    # =========================================================================
    draw_page_chrome(ctx, 5, "04", "Key Features", "Demonstrated end-to-end on BUMP case 0968864d08")

    # Compact 2x2 feature grid
    fw = (cw - 12) / 2
    fh = 90
    draw_card(ctx, M, 114, fw, fh, "Direct & Transitive Tree Diff",
              "Distinguishes direct bumps from hidden transitive additions with full provenance paths (e.g., assertj-guava → assertj-core → byte-buddy).",
              accent=C_TEAL, body_size=8.4, line_h=12.0)
    draw_card(ctx, M + fw + 12, 114, fw, fh, "OW2 ASM Bytecode API Diff",
              "Inspects public/protected JAR surfaces via ClassReader; caught Byte Buddy unshading (2,985 → 737 classes; 2,277 removed symbols).",
              accent=C_AMBER, body_size=8.4, line_h=12.0)
    draw_card(ctx, M, 214, fw, fh, "Honest Failure Classification",
              "Separates BUMP's 5 failure types from ENVIRONMENT_ERROR (network, timeout, JDK, Docker). Verified with --use-docker (exit 2).",
              accent=C_DARK, body_size=8.4, line_h=12.0)
    draw_card(ctx, M + fw + 12, 214, fw, fh, "Counterfactual Reversion",
              "DOM-safe PomPatcher modifies temp copies only. Assigns CONFIRMED_CAUSE only when reverting 1 dependency restores exit 0.",
              accent=C_OK_INK, body_size=8.4, line_h=12.0)

    # Real Firefox Screenshots with clean caption spacing
    y1 = draw_image_fit(ctx, IMG_TOP, M, 314, cw, 208, border=True)
    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 7.6, italic=True)
    ctx.move_to(M, y1 + 11)
    ctx.show_text("Figure 2: Real Firefox screenshot — BumpTrace HTML report header, KPI cards (2,277 ASM removals), and reproduced ENFORCER_FAILURE.")

    y2 = draw_image_fit(ctx, IMG_MID, M, 548, cw, 212, border=True)
    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 7.6, italic=True)
    ctx.move_to(M, y2 + 11)
    ctx.show_text("Figure 3: Real Firefox screenshot — Hidden transitive net.bytebuddy:byte-buddy:1.12.10 path and CONFIRMED_CAUSE reversion (9,988 ms).")
    ctx.show_page()

    # =========================================================================
    # PAGE 6: 05 — SYSTEM ARCHITECTURE
    # =========================================================================
    draw_page_chrome(ctx, 6, "05", "System Architecture", "Modular Java 21 architecture with honest isolation")

    ay = draw_image_fit(ctx, IMG_ARCH, M, 114, cw, 298, border=True)
    ctx.set_source_rgb(*C_MUTED)
    set_font(ctx, FONT, 8.0, italic=True)
    ctx.move_to(M + 10, ay + 12)
    ctx.show_text("Figure 4: BumpTrace modular architecture — inputs, AnalysisPipeline, resolver/ASM/runner modules, reports, and host boundaries.")

    y = 442
    draw_card(ctx, M, y, cw, 78, "Report UI & CLI (dev.bumptrace)",
              "Picocli 4.7.7 exposes four focused commands: doctor, diff, bytecode-diff, and analyze. HtmlReportWriter emits a zero-dependency, HTML-escaped report matching OpenVerse colors so no frontend server or bundler is required.",
              accent=C_TEAL, body_size=8.9, line_h=13.0)
    y += 88
    draw_card(ctx, M, y, cw, 88, "Core Java Engine (resolver, bytecode, runner, experiment)",
              "MavenTreeResolver combines maven-dependency-plugin:3.8.1:tree (for effective POM/BOM accuracy) with Eclipse Aether 1.9.27 (for JAR resolution). BytecodeApiDiffer uses OW2 ASM 9.11.1. FailureClassifier separates real failures from environment errors. PomPatcher and CounterfactualInvestigator isolate changes inside temporary workspace copies only.",
              accent=C_DARK, body_size=8.9, line_h=13.0)
    y += 98
    draw_card(ctx, M, y, cw, 70, "Storage & Diagnostic Artifacts (no database required)",
              "Immutable Java 21 records serialize directly to pretty-printed JSON (Jackson 2.23.1, schema v1.0) and standalone HTML. Eliminating external databases keeps the prototype portable, deterministic, and easy to attach to CI builds.",
              accent=C_TEAL, body_size=8.9, line_h=13.0)
    y += 80
    draw_card(ctx, M, y, cw, 82, "External Services & Honest Isolation Boundaries",
              "Uses Maven Central + ~/.m2 cache, OpenJDK 21 / Maven 3.9.12 subprocesses, and BUMP benchmark JSON metadata from GitHub. DockerBuildRunner is implemented and probed via `docker info`; on this host `unix:///var/run/docker.sock` returned permission denied, so BumpTrace honestly falls back to LOCAL_ISOLATED_TEMP_COPY.",
              accent=C_AMBER, body_size=8.9, line_h=13.0)
    ctx.show_page()

    # =========================================================================
    # PAGE 7: 06 — TECH STACK
    # =========================================================================
    draw_page_chrome(ctx, 7, "06", "Tech Stack", "Verified versions from pom.xml & local execution environment")

    ts_end = draw_table(
        ctx, M, 114,
        [98, 166, cw - 264],
        ["Layer", "Technology & Version", "Why Chosen"],
        [
            ["Language & JDK", "Java 21 (OpenJDK 21.0.13.1)", "Records, pattern matching, strong Maven ecosystem support; target cases built with explicit JAVA_HOME."],
            ["Build System", "Apache Maven 3.9.12", "Matches the BUMP benchmark ecosystem and executes native lifecycle phases and Enforcer plugins."],
            ["Dependency Graph", "Eclipse Maven Resolver 1.9.27\n+ dependency-plugin 3.8.1", "Aether resolves artifact JARs directly; dependency:tree handles parent POMs, BOM imports & profiles."],
            ["Bytecode Analysis", "OW2 ASM 9.11.1", "Fast, zero-bloat bytecode scanner for public/protected classes, constructors, methods & fields."],
            ["CLI Interface", "Picocli 4.7.7", "Clean subcommands (doctor, diff, bytecode-diff, analyze) with typed flags and built-in help."],
            ["Report Output", "Jackson 2.23.1 + HTML5/CSS3", "Deterministic JSON schema v1.0 for automation plus portable HTML report with escaped logs."],
            ["Testing", "JUnit Jupiter 5.12.2 + Surefire 3.5.3", "Automated unit tests including synthetic ASM-generated JAR diffs and mock counterfactuals."],
            ["Isolation", "Temp-copy runner + Docker 29.10.2", "Honest Docker probe; gracefully falls back to copied temp dirs when daemon socket is denied."],
            ["Packaging", "maven-shade-plugin 3.6.0", "Builds single executable JAR: target/bumptrace-0.1.0-SNAPSHOT.jar."],
        ],
        row_h=18, font_size=7.7
    )

    # Verified test suite summary box (positioned dynamically below top table — zero overlap!)
    test_hdr_y = ts_end + 26
    ctx.set_source_rgb(*C_DARK)
    set_font(ctx, FONT, 10.8, bold=True)
    ctx.move_to(M, test_hdr_y)
    ctx.show_text("Verified Automated Test Suite Results (Surefire 3.5.3  •  Actual Execution)")

    tr_end = draw_table(
        ctx, M, test_hdr_y + 10,
        [192, 46, 52, 48, cw - 338],
        ["Test Class", "Tests", "Failures", "Errors", "What It Proves"],
        [
            ["BytecodeApiDifferTest", "2", "0", "0", "ASM detects removed ctor & method in generated JARs; handles missing JAR."],
            ["CounterfactualInvestigatorTest", "2", "0", "0", "CONFIRMED_CAUSE only when revert passes; skips when baseline fails."],
            ["DependencyDifferTest", "2", "0", "0", "Direct vs. transitive diff, added/removed deps & [INFO] tree parser."],
            ["FailureClassifierTest", "4", "0", "0", "Pass, javac error, Enforcer BannedDependencies, network/timeout errors."],
            ["PomPatcherTest", "2", "0", "0", "Direct version pin & transitive <dependencyManagement> override."],
            ["ReportWritersTest", "1", "0", "0", "JSON serialization + safe HTML escaping of log output (<script>)."],
            ["TOTAL (BUILD SUCCESS)", "13", "0", "0", "0 skipped  •  Verified via `mvn -B -ntp test package`"],
        ],
        row_h=17, font_size=7.6, header_bg=C_TEAL
    )

    # Data sources note positioned dynamically below test table
    note_y = tr_end + 18
    rrect(ctx, M, note_y, cw, 64, 8)
    ctx.set_source_rgb(*C_SOFT)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_SAGE)
    ctx.stroke()
    draw_wrapped(
        ctx,
        "AI / APIs in runtime: None — BumpTrace itself is 100% deterministic and makes zero LLM API calls.\nExternal sources: Maven Central (repo1.maven.org), GitHub BUMP metadata (chains-project/bump), arXiv:2401.09906, Zenodo 10041883.\nDeployment status: Local executable shaded JAR prototype only — not deployed as a hosted service.",
        M + 14, note_y + 18, cw - 28, 13.5, color=C_INK, size=8.1
    )
    ctx.show_page()

    # =========================================================================
    # PAGE 8: 07 — IMPACT & FUTURE SCOPE (+ HONEST LIMITATIONS & AI DISCLOSURE)
    # =========================================================================
    draw_page_chrome(ctx, 8, "07", "Impact & Future Scope", "Target users, honest limitations & AI usage disclosure")

    draw_card(ctx, M, 118, cw, 92, "Target users",
              "Java/Maven engineering teams triaging Dependabot or Renovate PRs, library maintainers auditing shading/packaging changes (like Byte Buddy unshading), and software-engineering researchers reproducing BUMP benchmark failures systematically.",
              accent=C_TEAL, body_size=9.2, line_h=13.6)

    draw_card(ctx, M, 222, cw, 110, "Practical impact & verified evidence",
              "• Reduces guesswork by surfacing hidden transitive dependency additions and provenance paths automatically.\n• Prevents wasted debugging on infrastructure errors (verified: --use-docker exited cleanly with ENVIRONMENT_ERROR, RC=2).\n• Demonstrated end-to-end on real BUMP case 0968864d08: pre PASS (8,948 ms), breaking ENFORCER_FAILURE (4,331 ms), reversion PASS (9,988 ms), ASM caught 2,277 removed symbols from unshading Byte Buddy.",
              accent=C_OK_INK, body_size=9.0, line_h=13.5)

    draw_card(ctx, M, 344, cw, 126, "Known limitations (documented honestly)",
              "• Docker daemon access: socket unix:///var/run/docker.sock returned permission denied on this host; isolated temp-copy Maven runner was used instead (sharing ~/.m2/repository).\n• Single-dependency counterfactuals: reverts one dependency at a time and may return NO_EFFECT / SIGNATURE_CHANGED on coupled multi-library upgrades.\n• Static bytecode scope: OW2 ASM detects removed public/protected classes, constructors, methods, and fields; behavioral/runtime regressions require test execution.\n• Single benchmark case validated live: full evaluation across all 571 BUMP cases is future work.",
              accent=C_AMBER, body_size=8.8, line_h=13.1)

    draw_card(ctx, M, 480, cw, 132, "Future improvements",
              "1. Multi-category BUMP evaluation: run BumpTrace across compilation, test, lockfile, and resolution cases (e.g., simplelocalize-cli snakeyaml 1.24 → 2.0, s4u/sign-maven-plugin slf4j-api 1.7.36 → 2.0.2).\n2. Rootless container isolation: Podman or rootless Docker with pinned JDK 11/17/21 images and clean per-run Maven caches.\n3. Delta debugging: isolate coupled multi-dependency upgrades when single-change reversions return NO_EFFECT.\n4. CI & PR integration: GitHub Action posting concise BumpTrace evidence comments directly on failing Dependabot/Renovate PRs.",
              accent=C_DARK, body_size=8.8, line_h=13.0)

    # Concise, honest AI usage disclosure box
    rrect(ctx, M, 628, cw, 114, 8)
    ctx.set_source_rgb(*C_AMBER_BG)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_GOLD)
    ctx.set_line_width(1.2)
    ctx.stroke()

    ctx.set_source_rgb(*C_AMBER)
    set_font(ctx, FONT, 10.5, bold=True)
    ctx.move_to(M + 16, 650)
    ctx.show_text("AI Usage Disclosure")
    draw_wrapped(
        ctx,
        "Google Antigravity (Gemini) was used to assist with literature/benchmark lookup, Java prototype and JUnit 5 test scaffolding, SVG diagram drafting, and DOCX/PDF formatting. Every Maven build, unit test (13/13), BUMP benchmark reproduction (assertj/assertj-guava 0968864d08), Docker unavailability check, JSON/HTML diagnostic report, and Firefox screenshot cited in this report was executed locally and verified directly from tool output. No test counts, logs, screenshots, benchmarks, team names, or deployment claims were fabricated. BumpTrace itself contains no runtime AI/LLM components.",
        M + 16, 669, cw - 32, 13.0, color=C_INK, size=8.6
    )

    draw_wrapped(
        ctx,
        "PDF note: LibreOffice (soffice) is not installed on this host. BumpTrace-OpenVerse-R2-Report.docx is provided natively as an editable copy of the organizer's template; this matching 10-page PDF was rendered directly with PyCairo preserving the exact OpenVerse palette, emblem, content, diagrams, and screenshots.",
        M, 762, cw, 11.5, color=C_MUTED, size=7.8, italic=True
    )
    ctx.show_page()

    # =========================================================================
    # PAGE 9: 08 — TEAM & ROLES (HONEST PLACEHOLDERS ONLY!)
    # =========================================================================
    draw_page_chrome(ctx, 9, "08", "Team & Roles", "Placeholders only — update before final submission")

    roles = [
        ("Team Leader — [Name TBD]",
         "Role & Contribution: [To be filled in by team before submission — e.g., architecture, Maven Resolver / ASM integration, or report ownership.]\nGitHub / Contact: [TBD]"),
        ("Member 2 — [Name TBD]",
         "Role & Contribution: [To be filled in by team — remove this card if your team has fewer than 4 members.]\nGitHub / Contact: [TBD]"),
        ("Member 3 — [Name TBD]",
         "Role & Contribution: [To be filled in by team — remove this card if your team has fewer than 4 members.]\nGitHub / Contact: [TBD]"),
        ("Member 4 — [Name TBD]",
         "Role & Contribution: [To be filled in by team — remove this card if your team has fewer than 4 members.]\nGitHub / Contact: [TBD]"),
    ]
    ry = 128
    for heading, body in roles:
        draw_card(ctx, M, ry, cw, 108, heading, body, accent=C_TEAL, body_size=9.5, line_h=14.5)
        ry += 126

    # Integrity checklist card
    rrect(ctx, M, 644, cw, 136, 8)
    ctx.set_source_rgb(*C_SOFT)
    ctx.fill_preserve()
    ctx.set_source_rgb(*C_SAGE)
    ctx.stroke()
    ctx.set_source_rgb(*C_DARK)
    set_font(ctx, FONT, 10.6, bold=True)
    ctx.move_to(M + 16, 667)
    ctx.show_text("Submission Checklist (Before Uploading to OpenVerse)")
    draw_wrapped(
        ctx,
        "☐  Replace [Your Team Name — TBD], [Team Leader Name — TBD], and [Your College Name — TBD] on Cover, Team & Roles, and Thank You.\n☐  Add verified member names and actual contributions; remove unused member cards.\n☐  Re-open BumpTrace-OpenVerse-R2-Report.docx in Word/LibreOffice if desired and re-export PDF after filling team details.\n☐  Verify repository link, README.md, examples/assertj-guava-0968864d08/, and demo artifacts are included in your submission.",
        M + 16, 688, cw - 32, 15.5, color=C_BODY, size=8.8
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

    if EMBLEM.exists():
        draw_image_fit(ctx, EMBLEM, W / 2 - 46, 175, 92, 76, border=False)

    tag = "OPENVERSE '26   •   ROUND 2"
    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 11, bold=True)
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

    team_line = "[Your Team Name — TBD]"
    ctx.set_source_rgb(*C_GOLD)
    set_font(ctx, FONT, 13, bold=True)
    tlw = ctx.text_extents(team_line).width
    ctx.move_to((W - tlw) / 2, 520)
    ctx.show_text(team_line)

    ldr = "[Team Leader Name — TBD]  •  [Your College Name — TBD]"
    ctx.set_source_rgb(*C_SAGE_DARK)
    set_font(ctx, FONT, 11.5)
    lw = ctx.text_extents(ldr).width
    ctx.move_to((W - lw) / 2, 545)
    ctx.show_text(ldr)

    # References footer block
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
