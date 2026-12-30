package dev.bumptrace.report;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.ExclusionExperimentResult;
import dev.bumptrace.model.ExclusionExperimentResult.ExclusionVerdict;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.model.ExperimentResult.Verdict;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Generates a self-contained Editorial Engineering HTML diagnostic report.
 * Zero runtime framework dependencies; works directly from disk without a backend.
 */
public final class HtmlReportWriter {

    public void write(DiagnosticReport report, Path outputFile) throws IOException {
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        Files.writeString(outputFile, render(report), StandardCharsets.UTF_8);
    }

    public String render(DiagnosticReport report) {
        DependencyDiff diff = report.dependencyDiff();
        List<DependencyChange> changed = safeList(diff != null ? diff.changed() : null);
        List<DependencyEntry> added = safeList(diff != null ? diff.added() : null);
        List<DependencyEntry> removed = safeList(diff != null ? diff.removed() : null);
        List<BytecodeDiffResult> bytecodeDiffs = safeList(report.bytecodeDiffs());
        List<ExperimentResult> experiments = safeList(report.experiments());
        List<ExclusionExperimentResult> exclusions = safeList(report.exclusionExperiments());
        List<String> keyFindings = safeList(report.keyFindings());
        List<String> limitations = safeList(report.limitations());
        EnvironmentStatus env = report.environment();
        BuildOutcome pre = report.preBuild();
        BuildOutcome brk = report.breakingBuild();

        StringBuilder sb = new StringBuilder(16384);
        appendHead(sb, report.projectName(), report.caseId());
        appendNav(sb, report.projectName(), report.caseId());
        sb.append("<main class=\"container\">\n");

        appendHeader(sb, report, env);
        appendExecutiveFinding(sb, report, pre, brk, changed, added, removed, experiments, exclusions);
        appendReactorSummary(sb, report.reactorDependencySummary());
        appendProvenance(sb, diff, changed, added, removed, brk);
        appendBuildComparison(sb, pre, brk);
        appendExperiments(sb, experiments, exclusions);
        appendBytecodeAnalysis(sb, bytecodeDiffs);
        appendEvidenceExplorer(sb, diff, changed, added, removed, pre, brk, experiments, exclusions, bytecodeDiffs, keyFindings, env, report.reproducibility());
        appendLimitations(sb, limitations);

        sb.append("</main>\n");
        appendFooter(sb, report);
        appendScriptAndClose(sb);
        return sb.toString();
    }

    private void appendHead(StringBuilder sb, String projectName, String caseId) {
        String title = (isBlank(projectName) ? "BumpTrace" : projectName)
                + (isBlank(caseId) ? "" : " — " + caseId);
        sb.append("""
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>BumpTrace Report — """).append(esc(title)).append("""
                </title>
                  <link rel="preconnect" href="https://fonts.googleapis.com" />
                  <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin />
                  <link href="https://fonts.googleapis.com/css2?family=Instrument+Serif:ital@0;1&family=JetBrains+Mono:wght@400;500;600&family=Plus+Jakarta+Sans:wght@400;500;600;700&display=swap" rel="stylesheet" />
                  <style>
                    :root {
                      --bg: #F7F8FA;
                      --surface: #FFFFFF;
                      --surface-subtle: #F2F4F7;
                      --text-primary: #182230;
                      --text-secondary: #667085;
                      --accent: #4361EE;
                      --accent-soft: #EEF2FF;
                      --accent-border: #C7D2FE;
                      --border: #EAECF0;
                      --border-strong: #D0D5DD;
                      --success: #16845B;
                      --success-bg: #ECFDF3;
                      --success-border: #ABEFC6;
                      --failure: #D64545;
                      --failure-bg: #FEF3F2;
                      --failure-border: #FECDCA;
                      --warning: #B7791F;
                      --warning-bg: #FFFAEB;
                      --warning-border: #FEDF89;
                      --font-serif: 'Instrument Serif', Georgia, Cambria, serif;
                      --font-sans: 'Plus Jakarta Sans', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
                      --font-mono: 'JetBrains Mono', ui-monospace, 'SFMono-Regular', Menlo, monospace;
                      --radius-pill: 999px;
                      --radius-lg: 14px;
                      --radius-md: 10px;
                      --radius-sm: 6px;
                      --ease-out: cubic-bezier(0.22, 1, 0.36, 1);
                    }
                    *, *::before, *::after { box-sizing: border-box; }
                    html { scroll-behavior: smooth; }
                    body {
                      margin: 0;
                      font-family: var(--font-sans);
                      background: var(--bg);
                      color: var(--text-primary);
                      line-height: 1.55;
                      -webkit-font-smoothing: antialiased;
                    }
                    a { color: var(--accent); }
                    :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; border-radius: 4px; }
                    .mono { font-family: var(--font-mono); overflow-wrap: anywhere; }
                    code { font-family: var(--font-mono); font-size: 0.86em; background: var(--surface-subtle); padding: 1px 5px; border-radius: 4px; overflow-wrap: anywhere; }
                    .report-nav {
                      position: sticky; top: 0; z-index: 40;
                      background: rgba(247, 248, 250, 0.94);
                      backdrop-filter: blur(12px); -webkit-backdrop-filter: blur(12px);
                      border-bottom: 1px solid var(--border);
                    }
                    .nav-inner {
                      max-width: 1120px; margin: 0 auto; padding: 11px 24px;
                      display: flex; align-items: center; justify-content: space-between; gap: 16px;
                    }
                    .nav-brand {
                      display: inline-flex; align-items: center; gap: 9px;
                      font-weight: 700; font-size: 14px; letter-spacing: -0.02em;
                      color: var(--text-primary); text-decoration: none; white-space: nowrap;
                    }
                    .nav-mark {
                      width: 24px; height: 24px; border-radius: 6px;
                      background: var(--text-primary); display: grid; place-items: center; flex-shrink: 0;
                    }
                    .nav-links {
                      display: flex; align-items: center; gap: 18px;
                      overflow-x: auto; scrollbar-width: none; font-size: 13px; font-weight: 500;
                    }
                    .nav-links::-webkit-scrollbar { display: none; }
                    .nav-links a { color: var(--text-secondary); text-decoration: none; white-space: nowrap; transition: color 0.16s ease; }
                    .nav-links a:hover { color: var(--text-primary); }
                    .container { max-width: 1120px; margin: 0 auto; padding: 32px 24px 64px; }
                    .section { margin-top: 28px; scroll-margin-top: 72px; }
                    .section-head { margin-bottom: 14px; }
                    .section-title {
                      margin: 0; font-family: var(--font-serif); font-weight: 400;
                      font-size: clamp(1.65rem, 2.8vw, 2.1rem); line-height: 1.12;
                      letter-spacing: -0.015em; color: var(--text-primary);
                    }
                    .section-sub { margin: 4px 0 0; font-size: 13.5px; color: var(--text-secondary); }
                    .panel {
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-lg); padding: 22px 24px;
                    }
                    .inv-header {
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-lg); padding: 26px 28px;
                      display: flex; flex-wrap: wrap; justify-content: space-between; align-items: flex-start; gap: 18px;
                    }
                    .inv-title {
                      margin: 6px 0 10px; font-family: var(--font-serif); font-weight: 400;
                      font-size: clamp(2.1rem, 4.2vw, 3rem); line-height: 1.05;
                      letter-spacing: -0.02em; color: var(--text-primary); overflow-wrap: anywhere;
                    }
                    .inv-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; font-size: 12.5px; color: var(--text-secondary); }
                    .inv-right { display: flex; flex-direction: column; align-items: flex-end; gap: 6px; font-size: 12px; color: var(--text-secondary); text-align: right; }
                    @media (max-width: 720px) {
                      .nav-inner { flex-wrap: wrap; padding: 10px 14px; gap: 8px 12px; }
                      .nav-links { width: 100%; flex-wrap: wrap; gap: 6px 12px; overflow-x: visible; font-size: 12.5px; }
                      .nav-links a { padding: 3px 0; }
                      .inv-right { align-items: flex-start; text-align: left; }
                      .container { padding: 18px 14px 44px; overflow-x: clip; }
                      .inv-header, .panel, .exec-panel, .build-card, .exp-card, .limits-panel { padding: 16px; }
                      .badge { white-space: normal; max-width: 100%; }
                      .kv-grid { grid-template-columns: 1fr; }
                      pre.log-box { max-width: 100%; font-size: 11px; }
                      .table-wrap { max-width: 100%; overflow-x: auto; }
                      .prov-tree { max-width: 100%; overflow-x: auto; }
                      .cmd-line { max-width: 100%; overflow-x: auto; }
                    }
                    .chip {
                      display: inline-flex; align-items: center; gap: 5px;
                      font-family: var(--font-mono); font-size: 11.5px;
                      padding: 3px 9px; border-radius: var(--radius-sm);
                      background: var(--surface-subtle); border: 1px solid var(--border);
                      color: var(--text-primary); max-width: 100%; overflow-wrap: anywhere;
                    }
                    .badge {
                      display: inline-flex; align-items: center; gap: 6px;
                      padding: 3px 10px; border-radius: var(--radius-pill);
                      font-size: 11.5px; font-weight: 600; letter-spacing: 0.01em;
                      border: 1px solid transparent; white-space: nowrap;
                    }
                    .badge-pass { background: var(--success-bg); color: var(--success); border-color: var(--success-border); }
                    .badge-fail { background: var(--failure-bg); color: var(--failure); border-color: var(--failure-border); }
                    .badge-warn { background: var(--warning-bg); color: var(--warning); border-color: var(--warning-border); }
                    .badge-accent { background: var(--accent-soft); color: var(--accent); border-color: var(--accent-border); }
                    .badge-neutral { background: var(--surface-subtle); color: var(--text-secondary); border-color: var(--border); }
                    .exec-panel {
                      position: relative; overflow: hidden;
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-lg); padding: 24px 26px;
                      border-top: 3px solid var(--accent);
                    }
                    .exec-panel.is-fail { border-top-color: var(--failure); }
                    .exec-panel.is-warn { border-top-color: var(--warning); }
                    .exec-panel.is-pass { border-top-color: var(--success); }
                    .exec-panel::before {
                      content: ''; position: absolute; inset: 0; pointer-events: none; opacity: 0;
                      transition: opacity 0.28s ease;
                      background: radial-gradient(460px circle at var(--spot-x, 50%) var(--spot-y, 50%), rgba(67, 97, 238, 0.06), transparent 64%);
                    }
                    .exec-panel:hover::before { opacity: 1; }
                    .exec-panel > * { position: relative; }
                    .exec-kicker {
                      display: flex; flex-wrap: wrap; align-items: center; gap: 10px;
                      font-size: 12px; font-weight: 700; letter-spacing: 0.04em;
                      color: var(--text-primary); margin-bottom: 8px;
                    }
                    .exec-headline {
                      margin: 0 0 8px; font-size: clamp(1.2rem, 2.2vw, 1.5rem);
                      font-weight: 600; letter-spacing: -0.015em; color: var(--text-primary);
                    }
                    .exec-copy { margin: 0; font-size: 14.5px; color: var(--text-secondary); max-width: 78ch; }
                    .exec-metrics {
                      display: grid; grid-template-columns: repeat(auto-fit, minmax(175px, 1fr));
                      gap: 12px; margin-top: 20px; padding-top: 18px; border-top: 1px solid var(--border);
                    }
                    .metric { min-width: 0; }
                    .metric-label { font-size: 11.5px; color: var(--text-secondary); margin-bottom: 4px; }
                    .metric-val { font-size: 15px; font-weight: 600; color: var(--text-primary); overflow-wrap: anywhere; }
                    .metric-hint { font-size: 12px; color: var(--text-secondary); margin-top: 2px; }
                    /* Provenance tree */
                    .prov-list { display: flex; flex-direction: column; gap: 18px; }
                    .prov-tree {
                      font-family: var(--font-mono); font-size: 12.5px;
                      overflow-x: auto; padding-bottom: 4px;
                    }
                    .prov-row {
                      display: flex; align-items: center; gap: 10px;
                      padding: 6px 0; position: relative; min-width: max-content;
                    }
                    .prov-branch {
                      display: inline-block; width: 18px; height: 14px; flex-shrink: 0;
                      border-left: 1.5px solid var(--border-strong); border-bottom: 1.5px solid var(--border-strong);
                      border-bottom-left-radius: 5px; transform: translateY(-4px);
                    }
                    .prov-node {
                      display: inline-flex; align-items: center; gap: 8px;
                      padding: 6px 12px; border-radius: var(--radius-sm);
                      background: var(--bg); border: 1px solid var(--border); color: var(--text-primary);
                    }
                    .prov-node.root { background: var(--surface); border-color: var(--border-strong); font-weight: 600; }
                    .prov-node.changed { background: var(--accent-soft); border-color: var(--accent-border); }
                    .prov-node.added { background: var(--warning-bg); border-color: var(--warning-border); color: var(--text-primary); font-weight: 600; }
                    .prov-node.removed { background: var(--surface-subtle); border-style: dashed; color: var(--text-secondary); text-decoration: line-through; }
                    .prov-node.outcome { background: var(--failure-bg); border-color: var(--failure-border); color: var(--failure); font-weight: 600; }
                    .prov-meta { font-family: var(--font-sans); font-size: 12px; color: var(--text-secondary); }
                    /* Build comparison */
                    .two-col { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
                    @media (max-width: 780px) { .two-col { grid-template-columns: 1fr; } }
                    .build-card {
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-lg); padding: 20px 22px;
                    }
                    .build-card-head {
                      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
                      gap: 10px; margin-bottom: 14px;
                    }
                    .build-card-head h3 { margin: 0; font-size: 15.5px; font-weight: 600; }
                    .kv-grid {
                      display: grid; grid-template-columns: repeat(2, minmax(0, 1fr));
                      gap: 10px 14px; font-size: 13px; margin-bottom: 14px;
                    }
                    .kv-label { font-size: 11.5px; color: var(--text-secondary); }
                    .kv-val { font-family: var(--font-mono); font-size: 12.5px; color: var(--text-primary); font-weight: 500; overflow-wrap: anywhere; }
                    .dur-track { height: 6px; border-radius: var(--radius-pill); background: var(--surface-subtle); overflow: hidden; margin: 10px 0 6px; }
                    .dur-bar { height: 100%; border-radius: var(--radius-pill); background: var(--accent); }
                    .dur-bar.pass { background: var(--success); }
                    .dur-bar.fail { background: var(--failure); }
                    .dur-bar.warn { background: var(--warning); }
                    .cmd-line { font-family: var(--font-mono); font-size: 11.5px; color: var(--text-secondary); background: var(--bg); border: 1px solid var(--border); border-radius: var(--radius-sm); padding: 7px 10px; overflow-x: auto; white-space: nowrap; }
                    /* Experiment cards */
                    .exp-block-title {
                      margin: 0 0 8px; font-size: 14.5px; font-weight: 600; color: var(--text-primary);
                      display: flex; flex-wrap: wrap; align-items: center; gap: 8px;
                    }
                    .callout-note {
                      background: var(--warning-bg); border: 1px solid var(--warning-border);
                      border-left: 3px solid var(--warning); border-radius: var(--radius-md);
                      padding: 11px 14px; font-size: 13px; color: #78350F; margin-bottom: 12px;
                    }
                    .exp-card {
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-lg); padding: 18px 20px; margin-bottom: 12px;
                    }
                    .exp-card:last-child { margin-bottom: 0; }
                    .exp-head {
                      display: flex; flex-wrap: nowrap; align-items: flex-start; justify-content: space-between;
                      gap: 12px; margin-bottom: 10px;
                    }
                    .exp-head > div { min-width: 0; flex: 1; }
                    @media (max-width: 520px) { .exp-head { flex-wrap: wrap; } }
                    .exp-target { font-family: var(--font-mono); font-size: 13px; font-weight: 600; color: var(--text-primary); overflow-wrap: anywhere; }
                    .exp-sub { font-size: 12.5px; color: var(--text-secondary); margin-top: 2px; }
                    .exp-facts {
                      display: flex; flex-wrap: wrap; gap: 8px 18px;
                      padding: 10px 0; border-top: 1px solid var(--border); border-bottom: 1px solid var(--border);
                      font-size: 12.5px; color: var(--text-secondary); margin-bottom: 10px;
                    }
                    .exp-facts strong { color: var(--text-primary); font-weight: 600; }
                    .exp-evidence { margin: 0; font-size: 13.5px; color: var(--text-primary); }
                    /* Bytecode summary */
                    .bc-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; margin: 14px 0 12px; }
                    .bc-stat {
                      background: var(--bg); border: 1px solid var(--border);
                      border-radius: var(--radius-md); padding: 12px 14px;
                    }
                    .bc-stat .num { font-size: 22px; font-weight: 600; letter-spacing: -0.02em; color: var(--text-primary); font-family: var(--font-mono); }
                    .bc-stat .lbl { font-size: 12px; color: var(--text-secondary); margin-top: 2px; }
                    /* Expandable Evidence Explorer */
                    details.evidence-item {
                      background: var(--surface); border: 1px solid var(--border);
                      border-radius: var(--radius-md); margin-bottom: 10px; overflow: hidden;
                    }
                    details.evidence-item summary {
                      cursor: pointer; list-style: none; padding: 14px 18px;
                      display: flex; align-items: center; justify-content: space-between; gap: 12px;
                      font-size: 14px; font-weight: 600; color: var(--text-primary);
                      transition: background 0.16s ease;
                    }
                    details.evidence-item summary::-webkit-details-marker { display: none; }
                    details.evidence-item summary:hover { background: var(--bg); }
                    details.evidence-item summary::after {
                      content: '+'; font-family: var(--font-mono); font-size: 16px; color: var(--text-secondary); flex-shrink: 0;
                    }
                    details.evidence-item[open] summary { border-bottom: 1px solid var(--border); background: var(--bg); }
                    details.evidence-item[open] summary::after { content: '−'; }
                    .evidence-body { padding: 16px 18px; }
                    .table-wrap { width: 100%; overflow-x: auto; -webkit-overflow-scrolling: touch; }
                    table { width: 100%; border-collapse: collapse; font-size: 12.5px; min-width: 540px; }
                    th, td { text-align: left; padding: 9px 10px; border-bottom: 1px solid var(--border); vertical-align: top; }
                    th { background: var(--bg); color: var(--text-secondary); font-size: 11.5px; font-weight: 600; white-space: nowrap; }
                    tr:last-child td { border-bottom: none; }
                    pre.log-box {
                      margin: 8px 0 0; padding: 13px 15px; border-radius: var(--radius-sm);
                      background: #141C24; color: #E4EAF0;
                      font-family: var(--font-mono); font-size: 11.5px; line-height: 1.5;
                      overflow-x: auto; max-height: 280px; white-space: pre;
                    }
                    .log-block + .log-block { margin-top: 16px; }
                    .log-label { font-size: 12.5px; font-weight: 600; color: var(--text-primary); }
                    ul.clean { margin: 8px 0 0 18px; padding: 0; font-size: 13.5px; color: var(--text-secondary); }
                    ul.clean li { margin-bottom: 6px; }
                    .limits-panel {
                      background: var(--surface); border: 1px solid var(--border);
                      border-left: 3px solid var(--warning); border-radius: var(--radius-lg); padding: 20px 24px;
                    }
                    .limits-panel ul { margin: 0 0 0 18px; padding: 0; font-size: 13.5px; color: var(--text-secondary); }
                    .limits-panel li { margin-bottom: 7px; }
                    .limits-panel li:last-child { margin-bottom: 0; }
                    .empty-state { font-size: 13.5px; color: var(--text-secondary); margin: 0; }
                    .report-footer {
                      max-width: 1120px; margin: 0 auto; padding: 22px 24px 40px;
                      border-top: 1px solid var(--border); font-size: 12.5px; color: var(--text-secondary);
                      display: flex; flex-wrap: wrap; justify-content: space-between; gap: 10px;
                    }
                    @keyframes fadeIn { from { opacity: 0; transform: translateY(8px); } to { opacity: 1; transform: translateY(0); } }
                    .fade-in { animation: fadeIn 0.45s var(--ease-out) both; }
                    @media (prefers-reduced-motion: reduce) {
                      html { scroll-behavior: auto; }
                      .fade-in { animation: none; }
                      .exec-panel::before { display: none; }
                    }
                  </style>
                </head>
                <body>
                """);
    }

    private void appendNav(StringBuilder sb, String projectName, String caseId) {
        sb.append("<header class=\"report-nav\"><div class=\"nav-inner\">")
                .append("<a class=\"nav-brand\" href=\"#top\" aria-label=\"BumpTrace report top\">")
                .append("<span class=\"nav-mark\" aria-hidden=\"true\"><svg width=\"13\" height=\"13\" viewBox=\"0 0 16 16\" fill=\"none\">")
                .append("<path d=\"M3 3v10h10\" stroke=\"#FFFFFF\" stroke-width=\"1.8\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/>")
                .append("<circle cx=\"7\" cy=\"8\" r=\"1.8\" fill=\"#4361EE\"/><circle cx=\"12\" cy=\"4\" r=\"1.8\" fill=\"#FFFFFF\"/>")
                .append("<path d=\"M8.3 6.9l2.4-2\" stroke=\"#FFFFFF\" stroke-width=\"1.4\" stroke-linecap=\"round\"/></svg></span>")
                .append("BumpTrace</a>")
                .append("<nav class=\"nav-links\" aria-label=\"Report sections\">")
                .append("<a href=\"#finding\">Finding</a>")
                .append("<a href=\"#provenance\">Provenance</a>")
                .append("<a href=\"#builds\">Builds</a>")
                .append("<a href=\"#experiments\">Experiments</a>")
                .append("<a href=\"#bytecode\">Bytecode</a>")
                .append("<a href=\"#evidence\">Evidence</a>")
                .append("<a href=\"#limitations\">Limitations</a>")
                .append("</nav></div></header>\n");
    }

    private void appendHeader(StringBuilder sb, DiagnosticReport report, EnvironmentStatus env) {
        String project = isBlank(report.projectName()) ? "maven-project" : report.projectName();
        String repoDisplay = project.contains("/") ? project : "Project " + project;
        String caseId = isBlank(report.caseId()) ? "unspecified" : report.caseId();
        String preRef = isBlank(report.preRef()) ? "pre" : report.preRef();
        String brkRef = isBlank(report.breakingRef()) ? "breaking" : report.breakingRef();
        String shortStatus = deriveHeaderStatus(report.preBuild(), report.breakingBuild());

        sb.append("<section id=\"top\" class=\"inv-header fade-in\"><div>")
                .append("<div class=\"inv-meta\"><span>").append(esc(repoDisplay)).append("</span>")
                .append("<span>&middot;</span>").append(statusBadgeForHeader(report.preBuild(), report.breakingBuild(), shortStatus))
                .append("</div>")
                .append("<h1 class=\"inv-title\">").append(esc(project)).append("</h1>")
                .append("<div class=\"inv-meta\">")
                .append("<span class=\"chip\">Case: ").append(esc(caseId)).append("</span>")
                .append("<span class=\"chip\">").append(esc(preRef)).append(" &rarr; ").append(esc(brkRef)).append("</span>")
                .append("</div></div>")
                .append("<div class=\"inv-right\">")
                .append("<div>BumpTrace <span class=\"mono\">v").append(esc(safe(report.toolVersion(), "0.1.0-SNAPSHOT"))).append("</span></div>")
                .append("<div>Schema <span class=\"mono\">v").append(esc(safe(report.schemaVersion(), "1.0"))).append("</span></div>")
                .append("<div>Generated <span class=\"mono\">").append(esc(safe(report.generatedAt(), "unknown"))).append("</span></div>");
        if (env != null && !isBlank(env.activeIsolationMode())) {
            sb.append("<div>Mode <span class=\"mono\">").append(esc(env.activeIsolationMode())).append("</span></div>");
        }
        if (report.reproducibility() != null && !isBlank(report.reproducibility().repositoryMode())) {
            sb.append("<div>Repo <span class=\"mono\">").append(esc(report.reproducibility().repositoryMode())).append("</span></div>");
        }
        sb.append("</div></section>\n");
    }

    private void appendExecutiveFinding(StringBuilder sb,
                                        DiagnosticReport report,
                                        BuildOutcome pre,
                                        BuildOutcome brk,
                                        List<DependencyChange> changed,
                                        List<DependencyEntry> added,
                                        List<DependencyEntry> removed,
                                        List<ExperimentResult> experiments,
                                        List<ExclusionExperimentResult> exclusions) {
        String tone = "is-warn";
        String statusHeadline = "ANALYSIS INCONCLUSIVE";
        String badgeClass = "badge-warn";
        if (pre != null && brk != null) {
            if (pre.status() == Status.ENVIRONMENT_ERROR || brk.status() == Status.ENVIRONMENT_ERROR) {
                tone = "is-warn";
                statusHeadline = "ENVIRONMENT ERROR";
                badgeClass = "badge-warn";
            } else if (pre.status() != Status.PASS) {
                tone = "is-warn";
                statusHeadline = "BASELINE DID NOT PASS";
                badgeClass = "badge-warn";
            } else if (brk.status() == Status.REPRODUCED_FAILURE) {
                tone = "is-fail";
                statusHeadline = "BREAKING UPDATE REPRODUCED";
                badgeClass = "badge-fail";
            } else if (brk.status() == Status.PASS) {
                tone = "is-pass";
                statusHeadline = "NO BREAKING FAILURE REPRODUCED";
                badgeClass = "badge-pass";
            }
        }

        String summary = buildPlainExplanation(report, pre, brk, changed, added, experiments);
        String confirmedRevert = experiments.stream()
                .filter(e -> e.verdict() == Verdict.CONFIRMED_CAUSE)
                .map(ExperimentResult::candidateGa)
                .findFirst().orElse(null);
        String triggerExcl = exclusions.stream()
                .filter(e -> e.verdict() == ExclusionVerdict.TRIGGER_LOCATED)
                .map(ExclusionExperimentResult::excludedGa)
                .findFirst().orElse(null);
        long transitiveAdded = added.stream().filter(e -> !e.direct()).count();

        sb.append("<section id=\"finding\" class=\"section\">")
                .append("<div class=\"exec-panel ").append(tone).append(" fade-in\">")
                .append("<div class=\"exec-kicker\">")
                .append("<span class=\"badge ").append(badgeClass).append("\">").append(esc(statusHeadline)).append("</span>");
        if (brk != null && brk.failureCategory() != null && brk.failureCategory() != FailureCategory.NONE) {
            sb.append("<span class=\"chip\">").append(esc(brk.failureCategory().name())).append("</span>");
        }
        sb.append("</div>")
                .append("<h2 class=\"exec-headline\">").append(esc(safe(report.summaryVerdict(), statusHeadline))).append("</h2>")
                .append("<p class=\"exec-copy\">").append(esc(summary)).append("</p>")
                .append("<div class=\"exec-metrics\">");

        String preVal = pre == null ? "Unavailable" : pre.status().name();
        String brkVal = brk == null ? "Unavailable" : brk.status().name();
        sb.append(metric("Baseline / Breaking", preVal + " / " + brkVal,
                brk != null ? "Failure: " + brk.failureCategory() : "No build data"));

        String depVal = changed.size() + " changed / +" + added.size() + " / -" + removed.size();
        String depHint = transitiveAdded > 0
                ? transitiveAdded + " added transitive dependency" + (transitiveAdded > 1 ? "s" : "")
                : "From resolved Maven trees";
        sb.append(metric("Dependency changes", depVal, depHint));

        String revVal = confirmedRevert != null ? "CONFIRMED_CAUSE"
                : (experiments.isEmpty() ? "Not executed" : experiments.get(0).verdict().name());
        String revHint = confirmedRevert != null ? confirmedRevert
                : experiments.size() + " reversion experiment(s)";
        sb.append(metric("Version reversion", revVal, revHint));

        String exclVal = triggerExcl != null ? "TRIGGER_LOCATED"
                : (exclusions.isEmpty() ? "Not executed" : exclusions.get(0).verdict().name());
        String exclHint = triggerExcl != null ? triggerExcl + " (not a safe fix)"
                : exclusions.size() + " exclusion experiment(s)";
        sb.append(metric("Exclusion probe", exclVal, exclHint));

        sb.append("</div></div></section>\n");
    }

    private String buildPlainExplanation(DiagnosticReport report,
                                         BuildOutcome pre,
                                         BuildOutcome brk,
                                         List<DependencyChange> changed,
                                         List<DependencyEntry> added,
                                         List<ExperimentResult> experiments) {
        if (pre == null || brk == null) {
            return "Build outcomes were missing from this report.";
        }
        if (pre.status() == Status.ENVIRONMENT_ERROR || brk.status() == Status.ENVIRONMENT_ERROR) {
            return "At least one build failed due to a host, toolchain, timeout, or transport constraint. No dependency is blamed.";
        }
        if (pre.status() != Status.PASS) {
            return "The pre-update baseline did not pass (" + pre.status() + ": " + pre.failureCategory()
                    + "), so causal attribution was skipped.";
        }
        if (brk.status() != Status.REPRODUCED_FAILURE) {
            return "The breaking update did not reproduce a build failure (" + brk.status() + ").";
        }
        StringBuilder s = new StringBuilder();
        s.append("The pre-update build passed, while the updated build failed with ")
                .append(formatCategory(brk.failureCategory()))
                .append(" (exit ").append(brk.exitCode()).append(").");
        if (!changed.isEmpty()) {
            DependencyChange first = changed.get(0);
            s.append(" Changed ").append(first.direct() ? "direct" : "transitive")
                    .append(" dependency ").append(first.gaKey())
                    .append(" moved from ").append(first.previousVersion())
                    .append(" to ").append(first.newVersion()).append('.');
        }
        if (!added.isEmpty()) {
            DependencyEntry firstAdded = added.get(0);
            s.append(" Newly added ").append(firstAdded.direct() ? "direct" : "transitive")
                    .append(" artifact ").append(firstAdded.coord().gav())
                    .append(" (").append(firstAdded.coord().scope()).append(") appeared in the resolved graph.");
        }
        boolean hasConfirmed = experiments.stream().anyMatch(e -> e.verdict() == Verdict.CONFIRMED_CAUSE);
        if (hasConfirmed) {
            s.append(" Verified version reversion restored a passing build.");
        } else if (!experiments.isEmpty()) {
            s.append(" Version reversion alone did not confirm a single root cause.");
        }
        return s.toString();
    }

    private void appendReactorSummary(StringBuilder sb, ReactorDependencySummary reactor) {
        if (reactor == null || reactor.modulesDiscovered() <= 1) {
            return;
        }
        sb.append("<section id=\"modules\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Multi-module reactor summary</h2>")
                .append("<p class=\"section-sub\">").append(reactor.modulesAnalyzed()).append(" of ")
                .append(reactor.modulesDiscovered()).append(" module(s) analyzed")
                .append(reactor.modulesFailed() > 0 ? ", " + reactor.modulesFailed() + " failed/unmatched" : "")
                .append(", ").append(reactor.affectedModules()).append(" affected");
        if (reactor.partialCoverage()) {
            sb.append(" <span class=\"badge badge-warn\">PARTIAL COVERAGE</span>");
        }
        sb.append(".</p></div><div class=\"panel\"><div class=\"prov-list\">");
        for (ModuleDependencyDiff m : safeList(reactor.modules())) {
            String badgeCls = m.status() == ModuleStatus.ANALYZED
                    ? (m.hasChanges() ? "badge-fail" : "badge-pass")
                    : "badge-warn";
            sb.append("<div style=\"padding:10px 0;border-bottom:1px solid var(--border)\">")
                    .append("<div style=\"display:flex;flex-wrap:wrap;align-items:center;gap:8px;justify-content:space-between\">")
                    .append("<div><strong class=\"mono\">").append(esc(m.moduleId())).append("</strong> ")
                    .append("<span class=\"chip\">").append(esc(m.relativeModulePath())).append("</span></div>")
                    .append("<span class=\"badge ").append(badgeCls).append("\">").append(esc(m.status().name())).append("</span></div>");
            if (m.status() == ModuleStatus.ANALYZED && m.diff() != null) {
                DependencyDiff md = m.diff();
                sb.append("<div class=\"metric-hint\" style=\"margin-top:6px\">")
                        .append(md.changed().size()).append(" changed, ")
                        .append(md.added().size()).append(" added, ")
                        .append(md.removed().size()).append(" removed</div>");
                for (DependencyChange c : safeList(md.changed())) {
                    sb.append("<div class=\"mono\" style=\"font-size:12px;margin-top:4px;color:var(--text-secondary)\">")
                            .append(esc(c.gaKey())).append(": ").append(esc(c.previousVersion()))
                            .append(" → ").append(esc(c.newVersion()))
                            .append(" (").append(c.direct() ? "direct" : "transitive").append(")</div>");
                }
            } else if (!isBlank(m.error())) {
                sb.append("<div class=\"metric-hint\" style=\"margin-top:6px;color:var(--warning)\">")
                        .append(esc(m.error())).append("</div>");
            }
            sb.append("</div>");
        }
        sb.append("</div></div></section>\n");
    }

    private void appendProvenance(StringBuilder sb,
                                  DependencyDiff diff,
                                  List<DependencyChange> changed,
                                  List<DependencyEntry> added,
                                  List<DependencyEntry> removed,
                                  BuildOutcome brk) {
        sb.append("<section id=\"provenance\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Dependency provenance</h2>")
                .append("<p class=\"section-sub\">Generated directly from the resolved Maven dependency graph");
        if (diff != null && !isBlank(diff.resolverUsed())) {
            sb.append(" (<code>").append(esc(diff.resolverUsed())).append("</code>)");
        }
        sb.append(".</p></div><div class=\"panel\">");

        if (changed.isEmpty() && added.isEmpty() && removed.isEmpty()) {
            sb.append("<p class=\"empty-state\">No dependency version, scope, or membership differences were detected between the pre-update and breaking trees.</p>");
        } else {
            sb.append("<div class=\"prov-list\">");
            boolean attachFailure = brk != null && brk.status() == Status.REPRODUCED_FAILURE
                    && brk.failureCategory() != null && brk.failureCategory() != FailureCategory.NONE;
            String leafLabel = attachFailure ? formatCategory(brk.failureCategory()) : null;

            for (DependencyEntry e : added) {
                List<String> path = safeList(e.path());
                renderProvenanceChain(sb, path, "added", e.coord().version() + " (" + e.coord().scope() + ", added "
                        + (e.direct() ? "direct" : "transitive") + ")", leafLabel);
            }
            for (DependencyChange c : changed) {
                List<String> path = !safeList(c.postPath()).isEmpty() ? c.postPath() : safeList(c.prePath());
                String detail = c.previousVersion() + " → " + c.newVersion() + " ("
                        + (c.direct() ? "direct" : "transitive") + ")";
                // Only attach failure leaf directly to changed dependency when no added transitive exists
                renderProvenanceChain(sb, path, "changed", detail, added.isEmpty() ? leafLabel : null);
            }
            for (DependencyEntry e : removed) {
                List<String> path = safeList(e.path());
                renderProvenanceChain(sb, path, "removed", e.coord().version() + " (removed "
                        + (e.direct() ? "direct" : "transitive") + ")", null);
            }
            sb.append("</div>");
        }
        sb.append("</div></section>\n");
    }

    private void renderProvenanceChain(StringBuilder sb,
                                       List<String> path,
                                       String leafClass,
                                       String leafMeta,
                                       String failureLeafLabel) {
        if (path.isEmpty()) {
            return;
        }
        sb.append("<div class=\"prov-tree\" role=\"group\" aria-label=\"Dependency provenance path\">");
        for (int i = 0; i < path.size(); i++) {
            boolean isRoot = (i == 0);
            boolean isLeaf = (i == path.size() - 1);
            String indentPx = String.valueOf(Math.max(0, i - 1) * 24);
            String nodeCls = isLeaf ? leafClass : (isRoot ? "root" : "");
            sb.append("<div class=\"prov-row\" style=\"padding-left:").append(indentPx).append("px\">");
            if (!isRoot) {
                sb.append("<span class=\"prov-branch\" aria-hidden=\"true\"></span>");
            }
            sb.append("<span class=\"prov-node ").append(nodeCls).append("\">")
                    .append(esc(path.get(i))).append("</span>");
            if (isLeaf && !isBlank(leafMeta)) {
                sb.append("<span class=\"prov-meta\">").append(esc(leafMeta)).append("</span>");
            }
            sb.append("</div>");
        }
        if (!isBlank(failureLeafLabel)) {
            int indent = Math.max(0, path.size() - 1) * 24;
            sb.append("<div class=\"prov-row\" style=\"padding-left:").append(indent).append("px\">")
                    .append("<span class=\"prov-branch\" aria-hidden=\"true\"></span>")
                    .append("<span class=\"prov-node outcome\">").append(esc(failureLeafLabel)).append("</span>")
                    .append("<span class=\"prov-meta\">observed build failure category</span></div>");
        }
        sb.append("</div>");
    }

    private void appendBuildComparison(StringBuilder sb, BuildOutcome pre, BuildOutcome brk) {
        long maxDur = Math.max(1L, Math.max(pre != null ? pre.durationMs() : 0L, brk != null ? brk.durationMs() : 0L));
        sb.append("<section id=\"builds\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Build comparison</h2>")
                .append("<p class=\"section-sub\">Baseline and breaking builds executed in fresh temporary copies of the project.</p></div>")
                .append("<div class=\"two-col\">");
        appendBuildCard(sb, "Pre-update build", pre, maxDur);
        appendBuildCard(sb, "Breaking update build", brk, maxDur);
        sb.append("</div></section>\n");
    }

    private void appendBuildCard(StringBuilder sb, String title, BuildOutcome outcome, long maxDur) {
        sb.append("<article class=\"build-card\">");
        if (outcome == null) {
            sb.append("<div class=\"build-card-head\"><h3>").append(esc(title))
                    .append("</h3><span class=\"badge badge-neutral\">UNAVAILABLE</span></div>")
                    .append("<p class=\"empty-state\">No build result recorded.</p></article>");
            return;
        }
        int pct = (int) Math.max(4, Math.min(100, Math.round((outcome.durationMs() * 100.0) / maxDur)));
        String barClass = switch (outcome.status()) {
            case PASS -> "pass";
            case REPRODUCED_FAILURE -> "fail";
            case ENVIRONMENT_ERROR -> "warn";
            case INCONCLUSIVE -> "";
        };
        sb.append("<div class=\"build-card-head\"><h3>").append(esc(title)).append("</h3>")
                .append(statusBadge(outcome.status())).append("</div>")
                .append("<div class=\"kv-grid\">")
                .append("<div><div class=\"kv-label\">Category</div><div class=\"kv-val\">").append(esc(outcome.failureCategory() != null ? outcome.failureCategory().name() : "UNKNOWN")).append("</div></div>")
                .append("<div><div class=\"kv-label\">Exit code</div><div class=\"kv-val\">").append(outcome.exitCode()).append("</div></div>")
                .append("<div><div class=\"kv-label\">Duration</div><div class=\"kv-val\">").append(formatMs(outcome.durationMs())).append("</div></div>")
                .append("<div><div class=\"kv-label\">JDK</div><div class=\"kv-val\">").append(esc(safe(outcome.javaVersionUsed(), "unknown"))).append("</div></div>")
                .append("</div>")
                .append("<div class=\"dur-track\" aria-hidden=\"true\"><div class=\"dur-bar ").append(barClass)
                .append("\" style=\"width:").append(pct).append("%\"></div></div>");
        if (!isBlank(outcome.command())) {
            sb.append("<div class=\"cmd-line\" title=\"Executed command\">").append(esc(outcome.command())).append("</div>");
        }
        int sigCount = safeList(outcome.signatures()).size();
        if (sigCount > 0) {
            sb.append("<p class=\"exp-sub\" style=\"margin-top:10px\">").append(sigCount)
                    .append(" extracted failure signature(s) available in the Evidence explorer below.</p>");
        }
        sb.append("</article>");
    }

    private void appendExperiments(StringBuilder sb,
                                   List<ExperimentResult> experiments,
                                   List<ExclusionExperimentResult> exclusions) {
        sb.append("<section id=\"experiments\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Experimental verification</h2>")
                .append("<p class=\"section-sub\">Version reversion and transitive exclusion experiments are executed and reported separately. Every patched POM is re-verified with <code>dependency:tree</code> before running Maven goals.</p></div>");

        sb.append("<div class=\"two-col\">");
        // Left column: Version reversion
        sb.append("<div><h3 class=\"exp-block-title\">Version reversion experiments <span class=\"badge badge-neutral\">")
                .append(experiments.size()).append("</span></h3>");
        if (experiments.isEmpty()) {
            sb.append("<div class=\"panel\"><p class=\"empty-state\">No version-reversion experiments were executed (build preconditions were not met or no version changes were detected).</p></div>");
        } else {
            for (ExperimentResult e : experiments) {
                BuildOutcome out = e.buildOutcome();
                sb.append("<article class=\"exp-card\">")
                        .append("<div class=\"exp-head\"><div>")
                        .append("<div class=\"exp-target\">").append(esc(e.candidateGa())).append("</div>")
                        .append("<div class=\"exp-sub\">").append(esc(e.intervention())).append("</div></div>")
                        .append(verdictBadge(e.verdict())).append("</div>")
                        .append("<div class=\"exp-facts\">")
                        .append("<span>Layer: <strong>").append(e.direct() ? "Direct" : "Transitive").append("</strong></span>")
                        .append("<span>Tree verified: <strong>").append(e.patchVerified() ? "Verified" : "Unverified").append("</strong></span>");
                if (e.attemptsRun() > 0) {
                    sb.append("<span>Attempts: <strong>").append(e.attemptsPassed()).append("/").append(e.attemptsRun())
                            .append(e.consistent() ? " consistent" : " inconsistent")
                            .append(e.attemptsRun() < 2 && e.verdict() == Verdict.CONFIRMED_CAUSE ? " (warning: &lt;2)" : "")
                            .append("</strong></span>");
                }
                sb.append("<span>Goals: <strong>").append(esc(String.join(" ", safeList(e.goalsExecuted())))).append("</strong></span>");
                if (out != null) {
                    sb.append("<span>Build: <strong>").append(esc(out.status().name())).append(" (exit ").append(out.exitCode())
                            .append(", ").append(formatMs(out.durationMs())).append(")</strong></span>");
                }
                sb.append("</div><p class=\"exp-evidence\">").append(esc(e.evidence())).append("</p></article>");
            }
        }
        sb.append("</div>");

        // Right column: Added transitive exclusion
        sb.append("<div><h3 class=\"exp-block-title\">Added transitive exclusion experiments <span class=\"badge badge-neutral\">")
                .append(exclusions.size()).append("</span></h3>")
                .append("<div class=\"callout-note\"><strong>Trigger, not safe fix:</strong> A <code>TRIGGER_LOCATED</code> result means excluding the added transitive artifact satisfied the Maven build. Separate resolvers (such as OSGi <code>bnd-resolver</code>) or runtime callers may still require it.</div>");
        if (exclusions.isEmpty()) {
            sb.append("<div class=\"panel\"><p class=\"empty-state\">No transitive exclusion experiments were executed (no added transitive dependencies or build preconditions were not met).</p></div>");
        } else {
            for (ExclusionExperimentResult ex : exclusions) {
                BuildOutcome out = ex.buildOutcome();
                sb.append("<article class=\"exp-card\">")
                        .append("<div class=\"exp-head\"><div>")
                        .append("<div class=\"exp-target\">").append(esc(ex.excludedGa())).append(":").append(esc(ex.excludedVersion())).append("</div>")
                        .append("<div class=\"exp-sub\">Excluded from <code>").append(esc(ex.introducingDirectGa())).append("</code></div></div>")
                        .append(exclusionVerdictBadge(ex.verdict())).append("</div>")
                        .append("<div class=\"exp-facts\">")
                        .append("<span>Tree absent: <strong>").append(ex.patchVerified() ? "Verified" : "Not verified").append("</strong></span>")
                        .append("<span>Goals: <strong>").append(esc(String.join(" ", safeList(ex.goalsExecuted())))).append("</strong></span>");
                if (out != null) {
                    sb.append("<span>Build: <strong>").append(esc(out.status().name())).append(" (exit ").append(out.exitCode())
                            .append(", ").append(formatMs(out.durationMs())).append(")</strong></span>");
                }
                sb.append("</div><p class=\"exp-evidence\">").append(esc(ex.evidence())).append("</p></article>");
            }
        }
        sb.append("</div></div></section>\n");
    }

    private void appendBytecodeAnalysis(StringBuilder sb, List<BytecodeDiffResult> bytecodeDiffs) {
        sb.append("<section id=\"bytecode\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Bytecode analysis</h2>")
                .append("<p class=\"section-sub\">Public and protected JAR surface comparison via OW2 ASM. Unmatched signatures are not labeled as confirmed API deletions without caller or source verification.</p></div>");
        if (bytecodeDiffs.isEmpty()) {
            sb.append("<div class=\"panel\"><p class=\"empty-state\">No changed dependency JAR pairs were inspected.</p></div>");
        } else {
            for (BytecodeDiffResult b : bytecodeDiffs) {
                int matchedByHierarchy = b.totalMovedToSuperclass() + b.totalBridgeMatched();
                int approxRetained = Math.max(0, b.prePublicClasses() - b.totalRelocatedClasses() - b.totalChangesCount());
                sb.append("<article class=\"panel\" style=\"margin-bottom:14px\">")
                        .append("<div class=\"exp-head\"><div>")
                        .append("<div class=\"exp-target\">").append(esc(b.artifactGa()))
                        .append(" <span style=\"font-weight:400;color:var(--text-secondary)\">(")
                        .append(esc(b.previousVersion())).append(" &rarr; ").append(esc(b.newVersion())).append(")</span></div>")
                        .append("<div class=\"exp-sub\">").append(esc(safe(b.note(), "Inspected with OW2 ASM."))).append("</div></div>")
                        .append("<span class=\"badge badge-neutral\">").append(esc(safe(b.status(), "UNKNOWN"))).append("</span></div>")
                        .append("<div class=\"bc-grid\">")
                        .append(bcStat(b.prePublicClasses() + " → " + b.postPublicClasses(), "Public classes (pre → post)"))
                        .append(bcStat(String.valueOf(approxRetained), "Matched / retained est."))
                        .append(bcStat(String.valueOf(b.totalRelocatedClasses()), "Relocated / unshaded"))
                        .append(bcStat(String.valueOf(matchedByHierarchy), "Superclass / bridge matched"))
                        .append(bcStat(String.valueOf(b.totalChangesCount()), "Unmatched signatures"))
                        .append("</div>")
                        .append("<p class=\"exp-sub\">Note: \"Unmatched signatures\" may include visibility narrowing, generic type-bound erasure changes, or methods moved to external superclasses. Full signature lists appear in the Evidence explorer.</p>")
                        .append("</article>");
            }
        }
        sb.append("</section>\n");
    }

    private void appendEvidenceExplorer(StringBuilder sb,
                                        DependencyDiff diff,
                                        List<DependencyChange> changed,
                                        List<DependencyEntry> added,
                                        List<DependencyEntry> removed,
                                        BuildOutcome pre,
                                        BuildOutcome brk,
                                        List<ExperimentResult> experiments,
                                        List<ExclusionExperimentResult> exclusions,
                                        List<BytecodeDiffResult> bytecodeDiffs,
                                        List<String> keyFindings,
                                        EnvironmentStatus env,
                                        dev.bumptrace.runner.ReproducibilityInspector.ReproducibilityInfo reproducibility) {
        sb.append("<section id=\"evidence\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Evidence explorer</h2>")
                .append("<p class=\"section-sub\">Expand any section to inspect full dependency tables, experiment outputs, build logs, and bytecode entries.</p></div>");

        // 1. Dependency tree differences
        sb.append("<details class=\"evidence-item\"><summary>Dependency tree differences (")
                .append(changed.size()).append(" changed, ").append(added.size()).append(" added, ").append(removed.size())
                .append(" removed)</summary><div class=\"evidence-body\">");
        if (diff != null) {
            sb.append("<p class=\"exp-sub\" style=\"margin:0 0 12px\">Pre nodes: <strong>").append(diff.preTotalCount())
                    .append("</strong> &middot; Post nodes: <strong>").append(diff.postTotalCount())
                    .append("</strong> &middot; Resolver: <code>").append(esc(safe(diff.resolverUsed(), "unknown"))).append("</code></p>");
        }
        if (changed.isEmpty() && added.isEmpty() && removed.isEmpty()) {
            sb.append("<p class=\"empty-state\">No dependency differences recorded.</p>");
        } else {
            if (!changed.isEmpty()) {
                sb.append("<p class=\"log-label\">Changed dependencies</p><div class=\"table-wrap\"><table><thead><tr><th>Dependency</th><th>Layer</th><th>Version / Scope</th><th>Depth</th><th>Path</th></tr></thead><tbody>");
                for (DependencyChange c : changed) {
                    sb.append("<tr><td><code>").append(esc(c.gaKey())).append("</code></td>")
                            .append("<td>").append(c.direct() ? "Direct" : "Transitive").append("</td>")
                            .append("<td><code>").append(esc(c.previousVersion())).append("</code> &rarr; <code>").append(esc(c.newVersion())).append("</code>")
                            .append(java.util.Objects.equals(c.previousScope(), c.newScope()) ? "" : " (scope " + esc(safe(c.previousScope(), "unknown")) + " → " + esc(safe(c.newScope(), "unknown")) + ")")
                            .append("</td><td>").append(c.previousDepth()).append(" &rarr; ").append(c.newDepth())
                            .append("</td><td><code>").append(esc(String.join(" → ", safeList(c.postPath())))).append("</code></td></tr>");
                }
                sb.append("</tbody></table></div>");
            }
            if (!added.isEmpty()) {
                sb.append("<p class=\"log-label\" style=\"margin-top:16px\">Added dependencies</p><div class=\"table-wrap\"><table><thead><tr><th>Dependency</th><th>Layer</th><th>Version / Scope</th><th>Path</th></tr></thead><tbody>");
                for (DependencyEntry e : added) {
                    sb.append("<tr><td><code>").append(esc(e.coord().gaKey())).append("</code></td>")
                            .append("<td>").append(e.direct() ? "Direct" : "Transitive").append("</td>")
                            .append("<td><code>").append(esc(e.coord().version())).append("</code> (").append(esc(e.coord().scope())).append(")</td>")
                            .append("<td><code>").append(esc(String.join(" → ", safeList(e.path())))).append("</code></td></tr>");
                }
                sb.append("</tbody></table></div>");
            }
            if (!removed.isEmpty()) {
                sb.append("<p class=\"log-label\" style=\"margin-top:16px\">Removed dependencies</p><div class=\"table-wrap\"><table><thead><tr><th>Dependency</th><th>Layer</th><th>Previous Version / Scope</th><th>Previous Path</th></tr></thead><tbody>");
                for (DependencyEntry e : removed) {
                    sb.append("<tr><td><code>").append(esc(e.coord().gaKey())).append("</code></td>")
                            .append("<td>").append(e.direct() ? "Direct" : "Transitive").append("</td>")
                            .append("<td><code>").append(esc(e.coord().version())).append("</code> (").append(esc(e.coord().scope())).append(")</td>")
                            .append("<td><code>").append(esc(String.join(" → ", safeList(e.path())))).append("</code></td></tr>");
                }
                sb.append("</tbody></table></div>");
            }
        }
        sb.append("</div></details>");

        // 2. Build logs & extracted signatures
        sb.append("<details class=\"evidence-item\"><summary>Build logs &amp; extracted failure signatures</summary><div class=\"evidence-body\">");
        appendBuildLogBlock(sb, "Pre-update baseline", pre);
        appendBuildLogBlock(sb, "Breaking update", brk);
        sb.append("</div></details>");

        // 3. Experiment outputs
        sb.append("<details class=\"evidence-item\"><summary>Experiment verification logs (")
                .append(experiments.size() + exclusions.size()).append(")</summary><div class=\"evidence-body\">");
        if (experiments.isEmpty() && exclusions.isEmpty()) {
            sb.append("<p class=\"empty-state\">No experiment logs recorded.</p>");
        } else {
            for (ExperimentResult e : experiments) {
                sb.append("<div class=\"log-block\"><div class=\"log-label\">Reversion: <code>")
                        .append(esc(e.candidateGa())).append(" → ").append(esc(e.testedVersion()))
                        .append("</code> — ").append(esc(e.verdict().name())).append("</div>")
                        .append("<p class=\"exp-sub\">Tree verification: ").append(esc(safe(e.patchVerificationNote(), "n/a"))).append("</p>");
                if (e.buildOutcome() != null && !isBlank(e.buildOutcome().logExcerpt())) {
                    sb.append("<pre class=\"log-box\">").append(esc(e.buildOutcome().logExcerpt())).append("</pre>");
                }
                sb.append("</div>");
            }
            for (ExclusionExperimentResult ex : exclusions) {
                sb.append("<div class=\"log-block\"><div class=\"log-label\">Exclusion: <code>")
                        .append(esc(ex.excludedGa())).append("</code> from <code>").append(esc(ex.introducingDirectGa()))
                        .append("</code> — ").append(esc(ex.verdict().name())).append("</div>")
                        .append("<p class=\"exp-sub\">Tree verification: ").append(esc(safe(ex.patchVerificationNote(), "n/a"))).append("</p>");
                if (ex.buildOutcome() != null && !isBlank(ex.buildOutcome().logExcerpt())) {
                    sb.append("<pre class=\"log-box\">").append(esc(ex.buildOutcome().logExcerpt())).append("</pre>");
                }
                sb.append("</div>");
            }
        }
        sb.append("</div></details>");

        // 4. Bytecode details
        int totalUnmatched = bytecodeDiffs.stream().mapToInt(BytecodeDiffResult::totalChangesCount).sum();
        int totalRelocated = bytecodeDiffs.stream().mapToInt(BytecodeDiffResult::totalRelocatedClasses).sum();
        sb.append("<details class=\"evidence-item\"><summary>Bytecode signature details (")
                .append(totalUnmatched).append(" unmatched, ").append(totalRelocated).append(" relocated)</summary><div class=\"evidence-body\">");
        if (bytecodeDiffs.isEmpty()) {
            sb.append("<p class=\"empty-state\">No bytecode diff entries recorded.</p>");
        } else {
            for (BytecodeDiffResult b : bytecodeDiffs) {
                var changes = safeList(b.changes());
                var relocated = safeList(b.relocatedClasses());
                sb.append("<p class=\"log-label\">").append(esc(b.artifactGa())).append(" (<code>")
                        .append(esc(b.previousVersion())).append("</code> &rarr; <code>").append(esc(b.newVersion())).append("</code>)</p>");
                if (!changes.isEmpty()) {
                    int shown = Math.min(changes.size(), 25);
                    sb.append("<p class=\"exp-sub\">Unmatched signatures (showing ").append(shown).append(" of ").append(b.totalChangesCount()).append(")</p>")
                            .append("<div class=\"table-wrap\"><table><thead><tr><th>Type</th><th>Owner</th><th>Signature</th></tr></thead><tbody>");
                    for (int i = 0; i < shown; i++) {
                        var ch = changes.get(i);
                        sb.append("<tr><td><span class=\"badge badge-warn\">").append(esc(ch.type() != null ? ch.type().name() : "UNKNOWN"))
                                .append("</span></td><td><code>").append(esc(ch.ownerClass()))
                                .append("</code></td><td><code>").append(esc(ch.signatureDisplay())).append("</code></td></tr>");
                    }
                    sb.append("</tbody></table></div>");
                }
                if (!relocated.isEmpty()) {
                    int shown = Math.min(relocated.size(), 15);
                    sb.append("<p class=\"exp-sub\" style=\"margin-top:14px\">Relocated / unshaded classes matched in companion JARs (showing ")
                            .append(shown).append(" of ").append(b.totalRelocatedClasses()).append(")</p>")
                            .append("<div class=\"table-wrap\"><table><thead><tr><th>Original Class</th><th>Relocated Class</th><th>Companion</th><th>Match</th></tr></thead><tbody>");
                    for (int i = 0; i < shown; i++) {
                        var rel = relocated.get(i);
                        sb.append("<tr><td><code>").append(esc(rel.originalClass()))
                                .append("</code></td><td><code>").append(esc(rel.relocatedClass()))
                                .append("</code></td><td><code>").append(esc(rel.targetArtifactGa())).append(":").append(esc(rel.targetVersion()))
                                .append("</code></td><td>").append(rel.exactMemberMatch() ? "Exact" : "Partial").append("</td></tr>");
                    }
                    sb.append("</tbody></table></div>");
                }
                if (changes.isEmpty() && relocated.isEmpty()) {
                    sb.append("<p class=\"empty-state\">No unmatched signatures or relocated classes reported for this artifact.</p>");
                }
            }
        }
        sb.append("</div></details>");

        // 5. Supporting findings & environment metadata
        sb.append("<details class=\"evidence-item\"><summary>Supporting findings &amp; execution environment</summary><div class=\"evidence-body\">");
        if (!keyFindings.isEmpty()) {
            sb.append("<div class=\"log-label\">Key findings</div><ul class=\"clean\">");
            for (String f : keyFindings) {
                sb.append("<li>").append(esc(f)).append("</li>");
            }
            sb.append("</ul>");
        }
        if (env != null) {
            sb.append("<div class=\"log-label\" style=\"margin-top:16px\">Environment</div><div class=\"kv-grid\" style=\"margin-top:8px\">")
                    .append("<div><div class=\"kv-label\">Java</div><div class=\"kv-val\">").append(esc(safe(env.javaVersion(), "unknown"))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Maven</div><div class=\"kv-val\">").append(esc(safe(env.mavenVersion(), "unknown"))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">OS</div><div class=\"kv-val\">").append(esc(safe(env.osInfo(), "unknown"))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Execution mode</div><div class=\"kv-val\">").append(esc(safe(env.activeIsolationMode(), "unknown"))).append("</div></div>")
                    .append("</div><p class=\"exp-sub\"><strong>Docker status:</strong> ").append(esc(safe(env.dockerNote(), "not probed"))).append("</p>");
        }
        if (reproducibility != null) {
            sb.append("<div class=\"log-label\" style=\"margin-top:16px\">Reproducibility fingerprints</div><div class=\"kv-grid\" style=\"margin-top:8px\">")
                    .append("<div><div class=\"kv-label\">Repository mode</div><div class=\"kv-val\">").append(esc(safe(reproducibility.repositoryMode(), "unknown"))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Goals</div><div class=\"kv-val\">").append(esc(reproducibility.mavenGoals().isEmpty() ? "none" : String.join(" ", reproducibility.mavenGoals()))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Host settings.xml</div><div class=\"kv-val\">").append(esc(formatFingerprint(reproducibility.hostSettingsPresent(), reproducibility.hostSettingsSha256()))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Host toolchains.xml</div><div class=\"kv-val\">").append(esc(formatFingerprint(reproducibility.hostToolchainsPresent(), reproducibility.hostToolchainsSha256()))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Project .mvn/maven.config</div><div class=\"kv-val\">").append(esc(formatFingerprint(reproducibility.projectMavenConfigPresent(), reproducibility.projectMavenConfigSha256()))).append("</div></div>")
                    .append("<div><div class=\"kv-label\">Project .mvn/extensions.xml</div><div class=\"kv-val\">").append(esc(formatFingerprint(reproducibility.projectExtensionsPresent(), reproducibility.projectExtensionsSha256()))).append("</div></div>")
                    .append("</div>");
            if (!reproducibility.dynamicVersionRanges().isEmpty()) {
                sb.append("<p class=\"exp-sub\"><strong>Dynamic version ranges:</strong> <code>")
                        .append(esc(String.join(", ", reproducibility.dynamicVersionRanges()))).append("</code></p>");
            }
        }
        sb.append("</div></details></section>\n");
    }

    private void appendBuildLogBlock(StringBuilder sb, String title, BuildOutcome outcome) {
        sb.append("<div class=\"log-block\"><div class=\"log-label\">").append(esc(title));
        if (outcome == null) {
            sb.append("</div><p class=\"empty-state\">No build output recorded.</p></div>");
            return;
        }
        sb.append(" &mdash; ").append(esc(outcome.status().name())).append(" (exit ").append(outcome.exitCode()).append(")</div>");
        List<String> sigs = safeList(outcome.signatures());
        if (!sigs.isEmpty()) {
            sb.append("<ul class=\"clean\">");
            for (String s : sigs) {
                sb.append("<li><code>").append(esc(s)).append("</code></li>");
            }
            sb.append("</ul>");
        }
        if (!isBlank(outcome.logExcerpt())) {
            sb.append("<pre class=\"log-box\">").append(esc(outcome.logExcerpt())).append("</pre>");
        }
        sb.append("</div>");
    }

    private void appendLimitations(StringBuilder sb, List<String> limitations) {
        sb.append("<section id=\"limitations\" class=\"section\">")
                .append("<div class=\"section-head\"><h2 class=\"section-title\">Limitations</h2>")
                .append("<p class=\"section-sub\">Known boundaries and unverified claims for this diagnostic run.</p></div>")
                .append("<div class=\"limits-panel\">");
        if (limitations.isEmpty()) {
            sb.append("<p class=\"empty-state\">No limitations were recorded for this report.</p>");
        } else {
            sb.append("<ul>");
            for (String lim : limitations) {
                sb.append("<li>").append(esc(lim)).append("</li>");
            }
            sb.append("</ul>");
        }
        sb.append("</div></section>\n");
    }

    private void appendFooter(StringBuilder sb, DiagnosticReport report) {
        sb.append("<footer class=\"report-footer\">")
                .append("<div>Generated by <strong>BumpTrace</strong> <span class=\"mono\">v")
                .append(esc(safe(report.toolVersion(), "0.1.0-SNAPSHOT"))).append("</span> &middot; Self-contained HTML report (no backend required)</div>")
                .append("<div>Case <span class=\"mono\">").append(esc(safe(report.caseId(), "unspecified"))).append("</span></div>")
                .append("</footer>\n");
    }

    private void appendScriptAndClose(StringBuilder sb) {
        sb.append("""
                <script>
                  (function () {
                    var reduce = window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
                    if (!reduce) {
                      document.querySelectorAll('.exec-panel').forEach(function (card) {
                        card.addEventListener('pointermove', function (e) {
                          var r = card.getBoundingClientRect();
                          card.style.setProperty('--spot-x', (e.clientX - r.left) + 'px');
                          card.style.setProperty('--spot-y', (e.clientY - r.top) + 'px');
                        });
                      });
                    }
                  })();
                </script>
                </body>
                </html>
                """);
    }

    private static String deriveHeaderStatus(BuildOutcome pre, BuildOutcome brk) {
        if (pre == null || brk == null) {
            return "INCOMPLETE";
        }
        if (pre.status() == Status.ENVIRONMENT_ERROR || brk.status() == Status.ENVIRONMENT_ERROR) {
            return "ENVIRONMENT_ERROR";
        }
        if (pre.status() != Status.PASS) {
            return "BASELINE_FAILED";
        }
        return brk.status() == Status.REPRODUCED_FAILURE ? "REPRODUCED" : brk.status().name();
    }

    private static String statusBadgeForHeader(BuildOutcome pre, BuildOutcome brk, String label) {
        String cls = switch (label) {
            case "REPRODUCED" -> "badge-fail";
            case "PASS" -> "badge-pass";
            case "ENVIRONMENT_ERROR", "BASELINE_FAILED" -> "badge-warn";
            default -> "badge-neutral";
        };
        return "<span class=\"badge " + cls + "\">" + esc(label) + "</span>";
    }

    private static String statusBadge(Status status) {
        if (status == null) {
            return "<span class=\"badge badge-neutral\">UNKNOWN</span>";
        }
        return switch (status) {
            case PASS -> "<span class=\"badge badge-pass\">PASS</span>";
            case REPRODUCED_FAILURE -> "<span class=\"badge badge-fail\">REPRODUCED_FAILURE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-warn\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-neutral\">INCONCLUSIVE</span>";
        };
    }

    private static String verdictBadge(Verdict verdict) {
        if (verdict == null) {
            return "<span class=\"badge badge-neutral\">UNKNOWN</span>";
        }
        return switch (verdict) {
            case CONFIRMED_CAUSE -> "<span class=\"badge badge-pass\">CONFIRMED_CAUSE</span>";
            case FAILURE_SIGNATURE_CHANGED -> "<span class=\"badge badge-warn\">SIGNATURE_CHANGED</span>";
            case NO_EFFECT -> "<span class=\"badge badge-fail\">NO_EFFECT</span>";
            case PATCH_NOT_EFFECTIVE -> "<span class=\"badge badge-warn\">PATCH_NOT_EFFECTIVE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-warn\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-neutral\">INCONCLUSIVE</span>";
        };
    }

    private static String exclusionVerdictBadge(ExclusionVerdict verdict) {
        if (verdict == null) {
            return "<span class=\"badge badge-neutral\">UNKNOWN</span>";
        }
        return switch (verdict) {
            case TRIGGER_LOCATED -> "<span class=\"badge badge-warn\">TRIGGER_LOCATED (not a safe fix)</span>";
            case STILL_FAILING -> "<span class=\"badge badge-fail\">STILL_FAILING</span>";
            case PATCH_NOT_EFFECTIVE -> "<span class=\"badge badge-warn\">PATCH_NOT_EFFECTIVE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-warn\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-neutral\">INCONCLUSIVE</span>";
        };
    }

    private static String metric(String label, String val, String hint) {
        return "<div class=\"metric\"><div class=\"metric-label\">" + esc(label)
                + "</div><div class=\"metric-val\">" + esc(val)
                + "</div><div class=\"metric-hint\">" + esc(hint) + "</div></div>";
    }

    private static String bcStat(String num, String lbl) {
        return "<div class=\"bc-stat\"><div class=\"num\">" + esc(num)
                + "</div><div class=\"lbl\">" + esc(lbl) + "</div></div>";
    }

    private static String formatCategory(FailureCategory category) {
        if (category == null || category == FailureCategory.NONE) {
            return "Build failure";
        }
        return switch (category) {
            case ENFORCER_FAILURE -> "Maven Enforcer failure";
            case COMPILATION_FAILURE -> "Compilation failure";
            case TEST_FAILURE -> "Test failure";
            case DEPENDENCY_LOCK_FAILURE -> "Dependency lock failure";
            case DEPENDENCY_RESOLUTION_FAILURE -> "Dependency resolution failure";
            case ENVIRONMENT_ERROR -> "Environment error";
            case OTHER_BUILD_FAILURE -> "Build failure";
            case NONE -> "No failure";
        };
    }

    private static String formatFingerprint(boolean present, String sha256) {
        if (!present) {
            return "absent";
        }
        if (isBlank(sha256)) {
            return "present";
        }
        return "present (sha256:" + (sha256.length() > 12 ? sha256.substring(0, 12) : sha256) + ")";
    }

    private static String formatMs(long ms) {
        return String.format(java.util.Locale.ROOT, "%,d ms", ms);
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String safe(String s, String fallback) {
        return isBlank(s) ? fallback : s;
    }

    static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
