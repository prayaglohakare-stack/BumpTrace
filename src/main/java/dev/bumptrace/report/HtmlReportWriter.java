package dev.bumptrace.report;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.ExclusionExperimentResult;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Generates a self-contained HTML diagnostic report for human review and sharing.
 * Styled to match the OpenVerse '26 deep-teal / warm-amber visual identity.
 */
public final class HtmlReportWriter {

    public void write(DiagnosticReport report, Path outputFile) throws IOException {
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        Files.writeString(outputFile, render(report), StandardCharsets.UTF_8);
    }

    public String render(DiagnosticReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>BumpTrace Diagnostic Report — """).append(esc(report.caseId())).append("""
                </title>
                  <style>
                    :root {
                      --teal-dark: #0A3532;
                      --teal: #0F766E;
                      --teal-mid: #1E4A46;
                      --cream: #F7F1E3;
                      --sage-border: #C7DDD8;
                      --ink: #1C2E2B;
                      --muted: #5A6B66;
                      --amber: #B45309;
                      --amber-bg: #FEF3C7;
                      --ok-bg: #DCFCE7;
                      --ok-ink: #166534;
                      --err-bg: #FEE2E2;
                      --err-ink: #991B1B;
                      --info-bg: #E0F2FE;
                      --info-ink: #075985;
                    }
                    * { box-sizing: border-box; }
                    body {
                      margin: 0;
                      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Liberation Sans", sans-serif;
                      background: var(--cream);
                      color: var(--ink);
                      line-height: 1.45;
                    }
                    .hero {
                      background: linear-gradient(135deg, var(--teal-dark) 0%, var(--teal-mid) 100%);
                      color: #fff;
                      padding: 28px 36px;
                      border-bottom: 5px solid #F5B921;
                    }
                    .hero .eyebrow {
                      font-size: 11px;
                      letter-spacing: 2px;
                      text-transform: uppercase;
                      color: #9FC4BC;
                      margin-bottom: 6px;
                    }
                    .hero h1 { margin: 0 0 6px 0; font-size: 28px; font-weight: 700; }
                    .hero .sub { font-size: 13px; color: #D7EAE5; }
                    .container { max-width: 1180px; margin: 24px auto; padding: 0 24px 40px; }
                    .kpi-grid {
                      display: grid;
                      grid-template-columns: repeat(4, 1fr);
                      gap: 14px;
                      margin-bottom: 20px;
                    }
                    .kpi {
                      background: #fff;
                      border: 1px solid var(--sage-border);
                      border-top: 4px solid var(--teal);
                      border-radius: 8px;
                      padding: 14px 16px;
                    }
                    .kpi.warn { border-top-color: #F59E0B; }
                    .kpi.err { border-top-color: #B91C1C; }
                    .kpi .label { font-size: 11px; text-transform: uppercase; letter-spacing: 0.8px; color: var(--muted); }
                    .kpi .val { font-size: 22px; font-weight: 700; color: var(--teal-dark); margin-top: 4px; }
                    .kpi .hint { font-size: 12px; color: var(--muted); margin-top: 2px; }
                    section {
                      background: #fff;
                      border: 1px solid var(--sage-border);
                      border-radius: 8px;
                      padding: 20px 22px;
                      margin-bottom: 18px;
                    }
                    h2 {
                      margin: 0 0 12px 0;
                      font-size: 16px;
                      color: var(--teal-dark);
                      border-bottom: 2px solid var(--sage-border);
                      padding-bottom: 6px;
                    }
                    .verdict-banner {
                      background: var(--amber-bg);
                      border-left: 5px solid #F59E0B;
                      padding: 12px 16px;
                      border-radius: 6px;
                      margin-bottom: 18px;
                      font-weight: 600;
                      color: #78350F;
                    }
                    .badge {
                      display: inline-block;
                      padding: 2px 8px;
                      border-radius: 999px;
                      font-size: 11px;
                      font-weight: 700;
                      letter-spacing: 0.3px;
                    }
                    .badge-pass { background: var(--ok-bg); color: var(--ok-ink); }
                    .badge-fail { background: var(--err-bg); color: var(--err-ink); }
                    .badge-env { background: var(--amber-bg); color: var(--amber); }
                    .badge-info { background: var(--info-bg); color: var(--info-ink); }
                    table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
                    th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid #E6EFEA; vertical-align: top; }
                    th { background: #F0F6F4; color: var(--teal-dark); font-size: 11.5px; text-transform: uppercase; letter-spacing: 0.4px; }
                    code, pre {
                      font-family: "JetBrains Mono", "Fira Code", "Liberation Mono", monospace;
                      font-size: 11.5px;
                    }
                    pre {
                      background: #0F2321;
                      color: #E5F2EE;
                      padding: 12px 14px;
                      border-radius: 6px;
                      overflow-x: auto;
                      max-height: 260px;
                      white-space: pre-wrap;
                      word-break: break-word;
                      margin: 8px 0 0;
                    }
                    .two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
                    .meta-kv { font-size: 12.5px; color: var(--muted); }
                    .meta-kv strong { color: var(--teal-dark); }
                    ul.clean { margin: 8px 0 0 18px; padding: 0; font-size: 13px; }
                    ul.clean li { margin-bottom: 4px; }
                  </style>
                </head>
                <body>
                <div class="hero">
                  <div class="eyebrow">BumpTrace v""").append(esc(report.toolVersion()))
                .append(" &bull; Evidence-Based Dependency Failure Diagnostics</div>")
                .append("<h1>").append(esc(report.projectName())).append("</h1>")
                .append("<div class=\"sub\">Case: <code>").append(esc(report.caseId()))
                .append("</code> &nbsp;|&nbsp; Pre: <code>").append(esc(report.preRef()))
                .append("</code> &nbsp;&rarr;&nbsp; Breaking: <code>").append(esc(report.breakingRef()))
                .append("</code> &nbsp;|&nbsp; Generated: ").append(esc(report.generatedAt()))
                .append("</div></div>\n<div class=\"container\">\n");

        sb.append("<div class=\"verdict-banner\">Summary Verdict: ").append(esc(report.summaryVerdict())).append("</div>\n");

        // KPI row — surfaces changed + added + removed deps AND separates genuine ASM removals from relocated classes
        DependencyDiff diff = report.dependencyDiff();
        int totalApiRemovals = report.bytecodeDiffs().stream().mapToInt(BytecodeDiffResult::totalChangesCount).sum();
        int totalRelocated = report.bytecodeDiffs().stream().mapToInt(BytecodeDiffResult::totalRelocatedClasses).sum();
        long confirmed = report.experiments().stream().filter(e -> e.verdict() == ExperimentResult.Verdict.CONFIRMED_CAUSE).count();
        long transitiveAdded = diff.added().stream().filter(e -> !e.direct()).count();

        String depVal = diff.changed().size() + " changed / +" + diff.added().size() + " / -" + diff.removed().size();
        String depHint = diff.directChangedCount() + " direct, " + diff.transitiveChangedCount() + " transitive"
                + (transitiveAdded > 0 ? " (" + transitiveAdded + " transitive added)" : "");

        sb.append("<div class=\"kpi-grid\">");
        sb.append(kpi("Pre / Breaking Build", report.preBuild().status() + " / " + report.breakingBuild().status(),
                "Category: " + report.breakingBuild().failureCategory(), "err"));
        sb.append(kpi("Dependency Changes", depVal, depHint, ""));
        sb.append(kpi("ASM Unmatched Signatures", String.valueOf(totalApiRemovals),
                totalRelocated + " relocated/unshaded class(es) reported separately", "warn"));
        sb.append(kpi("Confirmed Causes", String.valueOf(confirmed),
                report.experiments().size() + " counterfactual run(s)", ""));
        sb.append("</div>\n");

        // Key Findings
        sb.append("<section><h2>Key Findings</h2><ul class=\"clean\">");
        for (String f : report.keyFindings()) {
            sb.append("<li>").append(esc(f)).append("</li>");
        }
        sb.append("</ul></section>\n");

        // Controlled Build Reproduction
        sb.append("<section><h2>1. Controlled Build Reproduction</h2><div class=\"two-col\">");
        sb.append(renderBuildCard("Pre-Update Baseline", report.preBuild()));
        sb.append(renderBuildCard("Breaking Update", report.breakingBuild()));
        sb.append("</div></section>\n");

        // Dependency Diff
        sb.append("<section><h2>2. Dependency Tree Comparison (").append(esc(diff.resolverUsed())).append(")</h2>");
        sb.append("<p class=\"meta-kv\">Pre nodes: <strong>").append(diff.preTotalCount())
                .append("</strong> &nbsp;|&nbsp; Post nodes: <strong>").append(diff.postTotalCount())
                .append("</strong> &nbsp;|&nbsp; Changed: <strong>").append(diff.changed().size())
                .append("</strong> &nbsp;|&nbsp; Added: <strong>").append(diff.added().size())
                .append("</strong> &nbsp;|&nbsp; Removed: <strong>").append(diff.removed().size())
                .append("</strong></p>");
        if (!diff.changed().isEmpty()) {
            sb.append("<table><thead><tr><th>Dependency</th><th>Layer</th><th>Version / Scope Change</th><th>Depth</th><th>Dependency Path</th></tr></thead><tbody>");
            for (DependencyDiff.DependencyChange c : diff.changed()) {
                sb.append("<tr><td><code>").append(esc(c.gaKey())).append("</code></td>")
                        .append("<td><span class=\"badge ").append(c.direct() ? "badge-info" : "badge-env").append("\">")
                        .append(c.direct() ? "DIRECT" : "TRANSITIVE").append("</span></td>")
                        .append("<td><code>").append(esc(c.previousVersion())).append("</code> &rarr; <code>")
                        .append(esc(c.newVersion())).append("</code>")
                        .append(c.previousScope().equals(c.newScope()) ? "" : " (scope " + esc(c.previousScope()) + "→" + esc(c.newScope()) + ")")
                        .append("</td><td>").append(c.previousDepth()).append(" &rarr; ").append(c.newDepth())
                        .append("</td><td><code>").append(esc(String.join(" → ", c.postPath()))).append("</code></td></tr>");
            }
            sb.append("</tbody></table>");
        }
        if (!diff.added().isEmpty()) {
            sb.append("<p class=\"meta-kv\" style=\"margin-top:14px\"><strong>Added Dependencies (").append(diff.added().size()).append(")</strong></p>");
            sb.append("<table><thead><tr><th>Dependency</th><th>Layer</th><th>Version / Scope</th><th>Dependency Path</th></tr></thead><tbody>");
            for (DependencyDiff.DependencyEntry e : diff.added()) {
                sb.append("<tr><td><code>").append(esc(e.coord().gaKey())).append("</code></td>")
                        .append("<td><span class=\"badge ").append(e.direct() ? "badge-info" : "badge-env").append("\">")
                        .append(e.direct() ? "DIRECT" : "TRANSITIVE").append("</span></td>")
                        .append("<td><code>").append(esc(e.coord().version())).append("</code> (").append(esc(e.coord().scope())).append(")</td>")
                        .append("<td><code>").append(esc(String.join(" → ", e.path()))).append("</code></td></tr>");
            }
            sb.append("</tbody></table>");
        }
        if (!diff.removed().isEmpty()) {
            sb.append("<p class=\"meta-kv\" style=\"margin-top:14px\"><strong>Removed Dependencies (").append(diff.removed().size()).append(")</strong></p>");
            sb.append("<table><thead><tr><th>Dependency</th><th>Layer</th><th>Previous Version / Scope</th><th>Previous Path</th></tr></thead><tbody>");
            for (DependencyDiff.DependencyEntry e : diff.removed()) {
                sb.append("<tr><td><code>").append(esc(e.coord().gaKey())).append("</code></td>")
                        .append("<td><span class=\"badge ").append(e.direct() ? "badge-info" : "badge-env").append("\">")
                        .append(e.direct() ? "DIRECT" : "TRANSITIVE").append("</span></td>")
                        .append("<td><code>").append(esc(e.coord().version())).append("</code> (").append(esc(e.coord().scope())).append(")</td>")
                        .append("<td><code>").append(esc(String.join(" → ", e.path()))).append("</code></td></tr>");
            }
            sb.append("</tbody></table>");
        }
        sb.append("</section>\n");

        // Counterfactual Experiments (Version Reversion)
        sb.append("<section><h2>3. Controlled Version-Reversion Experiments</h2>");
        if (report.experiments().isEmpty()) {
            sb.append("<p class=\"meta-kv\">No version-reversion experiments were executed (baseline or breaking build did not meet preconditions, or no version changes detected).</p>");
        } else {
            sb.append("<table><thead><tr><th>Candidate</th><th>Intervention &amp; Goals</th><th>Tree Verified</th><th>Build Outcome</th><th>Verdict</th><th>Evidence</th></tr></thead><tbody>");
            for (ExperimentResult e : report.experiments()) {
                sb.append("<tr><td><code>").append(esc(e.candidateGa())).append("</code><br/>")
                        .append("<span class=\"meta-kv\">").append(e.direct() ? "Direct" : "Transitive").append("</span></td>")
                        .append("<td>").append(esc(e.intervention()))
                        .append("<br/><span class=\"meta-kv\">Goals: <code>").append(esc(String.join(" ", e.goalsExecuted()))).append("</code></span></td>")
                        .append("<td><span class=\"badge ").append(e.patchVerified() ? "badge-pass" : "badge-env").append("\">")
                        .append(e.patchVerified() ? "VERIFIED" : "UNVERIFIED").append("</span>")
                        .append("<br/><span class=\"meta-kv\">").append(esc(e.patchVerificationNote())).append("</span></td>")
                        .append("<td>").append(statusBadge(e.buildOutcome().status()))
                        .append("<br/><span class=\"meta-kv\">exit ").append(e.buildOutcome().exitCode())
                        .append(", ").append(e.buildOutcome().durationMs()).append(" ms</span></td>")
                        .append("<td>").append(verdictBadge(e.verdict())).append("</td>")
                        .append("<td>").append(esc(e.evidence())).append("</td></tr>");
            }
            sb.append("</tbody></table>");
        }
        sb.append("</section>\n");

        // Added Transitive Exclusion Experiments (Separate from Version Reversion)
        sb.append("<section><h2>3b. Added Transitive Exclusion Experiments (Separate from Version Reversion)</h2>");
        sb.append("<p class=\"meta-kv\"><strong>Interpretation:</strong> A <code>TRIGGER_LOCATED</code> pass means excluding the added transitive dependency removed the build failure trigger — it does <strong>not</strong> mean excluding it is a safe fix. Separate resolvers (e.g., OSGi <code>bnd-resolver</code>) or runtime callers may still require the artifact.</p>");
        if (report.exclusionExperiments().isEmpty()) {
            sb.append("<p class=\"meta-kv\">No transitive exclusion experiments were executed (no added transitive dependencies, or build preconditions were not met).</p>");
        } else {
            sb.append("<table><thead><tr><th>Excluded Transitive</th><th>Introducing Direct Dep &amp; Intervention</th><th>Tree Verified Absent</th><th>Build Outcome</th><th>Verdict</th><th>Evidence</th></tr></thead><tbody>");
            for (ExclusionExperimentResult ex : report.exclusionExperiments()) {
                sb.append("<tr><td><code>").append(esc(ex.excludedGa())).append(":").append(esc(ex.excludedVersion())).append("</code><br/>")
                        .append("<span class=\"meta-kv\">Path: <code>").append(esc(String.join(" → ", ex.provenancePath()))).append("</code></span></td>")
                        .append("<td><code>").append(esc(ex.introducingDirectGa())).append("</code><br/>")
                        .append(esc(ex.intervention()))
                        .append("<br/><span class=\"meta-kv\">Goals: <code>").append(esc(String.join(" ", ex.goalsExecuted()))).append("</code></span></td>")
                        .append("<td><span class=\"badge ").append(ex.patchVerified() ? "badge-pass" : "badge-env").append("\">")
                        .append(ex.patchVerified() ? "ABSENT" : "NOT VERIFIED").append("</span>")
                        .append("<br/><span class=\"meta-kv\">").append(esc(ex.patchVerificationNote())).append("</span></td>")
                        .append("<td>").append(statusBadge(ex.buildOutcome().status()))
                        .append("<br/><span class=\"meta-kv\">exit ").append(ex.buildOutcome().exitCode())
                        .append(", ").append(ex.buildOutcome().durationMs()).append(" ms</span></td>")
                        .append("<td>").append(exclusionVerdictBadge(ex.verdict())).append("</td>")
                        .append("<td>").append(esc(ex.evidence())).append("</td></tr>");
            }
            sb.append("</tbody></table>");
        }
        sb.append("</section>\n");

        // Bytecode Diffs (OW2 ASM)
        sb.append("<section><h2>4. Bytecode API Compatibility Diff (OW2 ASM)</h2>");
        if (report.bytecodeDiffs().isEmpty()) {
            sb.append("<p class=\"meta-kv\">No changed dependency JAR pairs were inspected.</p>");
        } else {
            for (BytecodeDiffResult b : report.bytecodeDiffs()) {
                sb.append("<p class=\"meta-kv\"><strong>").append(esc(b.artifactGa())).append("</strong> (<code>")
                        .append(esc(b.previousVersion())).append("</code> &rarr; <code>").append(esc(b.newVersion()))
                        .append("</code>) &nbsp;|&nbsp; Status: <strong>").append(esc(b.status()))
                        .append("</strong> &nbsp;|&nbsp; Public classes: ").append(b.prePublicClasses())
                        .append(" &rarr; ").append(b.postPublicClasses())
                        .append(" &nbsp;|&nbsp; Unmatched signatures: <strong>").append(b.totalChangesCount())
                        .append("</strong> &nbsp;|&nbsp; Relocated/unshaded: <strong>").append(b.totalRelocatedClasses())
                        .append(b.totalMovedToSuperclass() > 0 ? "</strong> &nbsp;|&nbsp; Superclass-moved: <strong>" + b.totalMovedToSuperclass() : "")
                        .append(b.totalBridgeMatched() > 0 ? "</strong> &nbsp;|&nbsp; Bridge-matched: <strong>" + b.totalBridgeMatched() : "")
                        .append("</strong><br/>").append(esc(b.note())).append("</p>");
                if (!b.changes().isEmpty()) {
                    sb.append("<p class=\"meta-kv\" style=\"margin-top:10px\"><strong>Unmatched Signatures (").append(b.totalChangesCount()).append(") — not definitive breaking removals without caller/source verification</strong></p>");
                    sb.append("<table><thead><tr><th>Type</th><th>Owner</th><th>Unmatched Public/Protected Signature</th></tr></thead><tbody>");
                    int shown = Math.min(b.changes().size(), 20);
                    for (int i = 0; i < shown; i++) {
                        var ch = b.changes().get(i);
                        sb.append("<tr><td><span class=\"badge badge-fail\">").append(esc(ch.type().name()))
                                .append("</span></td><td><code>").append(esc(ch.ownerClass()))
                                .append("</code></td><td><code>").append(esc(ch.signatureDisplay())).append("</code></td></tr>");
                    }
                    sb.append("</tbody></table>");
                    if (b.totalChangesCount() > shown) {
                        sb.append("<p class=\"meta-kv\">Showing top ").append(shown).append(" of ")
                                .append(b.totalChangesCount()).append(" unmatched entries; exported entries are in the JSON report.</p>");
                    }
                }
                if (!b.relocatedClasses().isEmpty()) {
                    sb.append("<p class=\"meta-kv\" style=\"margin-top:14px\"><strong>Relocated / Unshaded Classes Matched in Companion JARs (").append(b.totalRelocatedClasses()).append(")</strong></p>");
                    sb.append("<table><thead><tr><th>Original Class</th><th>Relocated Class</th><th>Companion Artifact</th><th>Members</th></tr></thead><tbody>");
                    int shown = Math.min(b.relocatedClasses().size(), 15);
                    for (int i = 0; i < shown; i++) {
                        var rel = b.relocatedClasses().get(i);
                        sb.append("<tr><td><code>").append(esc(rel.originalClass())).append("</code></td>")
                                .append("<td><code>").append(esc(rel.relocatedClass())).append("</code></td>")
                                .append("<td><code>").append(esc(rel.targetArtifactGa())).append(":").append(esc(rel.targetVersion())).append("</code></td>")
                                .append("<td><span class=\"badge ").append(rel.exactMemberMatch() ? "badge-pass" : "badge-info").append("\">")
                                .append(rel.exactMemberMatch() ? "EXACT" : "PARTIAL").append("</span></td></tr>");
                    }
                    sb.append("</tbody></table>");
                    if (b.totalRelocatedClasses() > shown) {
                        sb.append("<p class=\"meta-kv\">Showing top ").append(shown).append(" of ")
                                .append(b.totalRelocatedClasses()).append(" relocated classes; exported entries are in the JSON report.</p>");
                    }
                }
            }
        }
        sb.append("</section>\n");

        // Environment & Limitations
        var env = report.environment();
        sb.append("<section><h2>5. Execution Environment &amp; Honest Limitations</h2><div class=\"two-col\"><div>")
                .append("<p class=\"meta-kv\"><strong>Java:</strong> ").append(esc(env.javaVersion())).append("<br/>")
                .append("<strong>JAVA_HOME:</strong> <code>").append(esc(env.javaHome())).append("</code><br/>")
                .append("<strong>Maven:</strong> ").append(esc(env.mavenVersion())).append("<br/>")
                .append("<strong>OS:</strong> ").append(esc(env.osInfo())).append("<br/>")
                .append("<strong>Isolation Mode:</strong> <code>").append(esc(env.activeIsolationMode())).append("</code><br/>")
                .append("<strong>Docker Status:</strong> ").append(esc(env.dockerNote())).append("</p></div>")
                .append("<div><strong>Limitations</strong><ul class=\"clean\">");
        for (String lim : report.limitations()) {
            sb.append("<li>").append(esc(lim)).append("</li>");
        }
        sb.append("</ul></div></div></section>\n</div></body></html>\n");
        return sb.toString();
    }

    private String renderBuildCard(String title, BuildOutcome outcome) {
        StringBuilder sb = new StringBuilder();
        sb.append("<div><p class=\"meta-kv\"><strong>").append(esc(title)).append(":</strong> ")
                .append(statusBadge(outcome.status())).append(" &nbsp; <code>")
                .append(esc(outcome.failureCategory().name())).append("</code><br/>")
                .append("Exit: <strong>").append(outcome.exitCode()).append("</strong> &nbsp;|&nbsp; Duration: <strong>")
                .append(outcome.durationMs()).append(" ms</strong> &nbsp;|&nbsp; JDK: <code>")
                .append(esc(outcome.javaVersionUsed())).append("</code><br/>")
                .append("Cmd: <code>").append(esc(outcome.command())).append("</code></p>");
        if (!outcome.signatures().isEmpty()) {
            sb.append("<p class=\"meta-kv\"><strong>Extracted Signatures:</strong></p><ul class=\"clean\">");
            for (String s : outcome.signatures()) {
                sb.append("<li><code>").append(esc(s)).append("</code></li>");
            }
            sb.append("</ul>");
        }
        if (outcome.logExcerpt() != null && !outcome.logExcerpt().isBlank()) {
            sb.append("<pre>").append(esc(outcome.logExcerpt())).append("</pre>");
        }
        sb.append("</div>");
        return sb.toString();
    }

    private static String statusBadge(BuildOutcome.Status status) {
        return switch (status) {
            case PASS -> "<span class=\"badge badge-pass\">PASS</span>";
            case REPRODUCED_FAILURE -> "<span class=\"badge badge-fail\">REPRODUCED_FAILURE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-env\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-info\">INCONCLUSIVE</span>";
        };
    }

    private static String verdictBadge(ExperimentResult.Verdict verdict) {
        return switch (verdict) {
            case CONFIRMED_CAUSE -> "<span class=\"badge badge-pass\">CONFIRMED_CAUSE</span>";
            case FAILURE_SIGNATURE_CHANGED -> "<span class=\"badge badge-env\">SIGNATURE_CHANGED</span>";
            case NO_EFFECT -> "<span class=\"badge badge-fail\">NO_EFFECT</span>";
            case PATCH_NOT_EFFECTIVE -> "<span class=\"badge badge-env\">PATCH_NOT_EFFECTIVE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-env\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-info\">INCONCLUSIVE</span>";
        };
    }

    private static String exclusionVerdictBadge(ExclusionExperimentResult.ExclusionVerdict verdict) {
        return switch (verdict) {
            case TRIGGER_LOCATED -> "<span class=\"badge badge-env\">TRIGGER_LOCATED (not a safe fix)</span>";
            case STILL_FAILING -> "<span class=\"badge badge-fail\">STILL_FAILING</span>";
            case PATCH_NOT_EFFECTIVE -> "<span class=\"badge badge-env\">PATCH_NOT_EFFECTIVE</span>";
            case ENVIRONMENT_ERROR -> "<span class=\"badge badge-env\">ENVIRONMENT_ERROR</span>";
            case INCONCLUSIVE -> "<span class=\"badge badge-info\">INCONCLUSIVE</span>";
        };
    }

    private static String kpi(String label, String val, String hint, String extraClass) {
        String cls = (extraClass == null || extraClass.isBlank()) ? "kpi" : "kpi " + extraClass;
        return "<div class=\"" + cls + "\"><div class=\"label\">" + esc(label)
                + "</div><div class=\"val\">" + esc(val)
                + "</div><div class=\"hint\">" + esc(hint) + "</div></div>";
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
