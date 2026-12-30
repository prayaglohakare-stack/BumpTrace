package dev.bumptrace;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.bytecode.BytecodeApiDiffer.CompanionJar;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.DockerBuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import dev.bumptrace.runner.ReproducibilityInspector;
import dev.bumptrace.server.BumpTraceServer;
import dev.bumptrace.service.AnalysisPipeline;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * BumpTrace CLI entry point.
 */
@Command(
        name = "bumptrace",
        mixinStandardHelpOptions = true,
        version = "BumpTrace " + AnalysisPipeline.TOOL_VERSION,
        description = "Diagnose Java/Maven breaking dependency updates using tree diffs, ASM bytecode inspection, and controlled counterfactual builds.",
        subcommands = {
                BumpTraceCli.AnalyzeCmd.class,
                BumpTraceCli.DiffCmd.class,
                BumpTraceCli.BytecodeDiffCmd.class,
                BumpTraceCli.DoctorCmd.class,
                BumpTraceCli.ServerCmd.class
        }
)
public final class BumpTraceCli implements Runnable {

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    public static void main(String[] args) {
        int code = new CommandLine(new BumpTraceCli()).execute(args);
        System.exit(code);
    }

    @Command(name = "doctor", description = "Check Java, Maven, and Docker isolation status honestly.")
    static final class DoctorCmd implements Callable<Integer> {
        @Override
        public Integer call() {
            EnvironmentStatus env = BuildRunner.probeEnvironment();
            System.out.println("=== BumpTrace Environment Check ===");
            System.out.println("Java Version : " + env.javaVersion());
            System.out.println("JAVA_HOME    : " + env.javaHome());
            System.out.println("Maven        : " + env.mavenVersion());
            System.out.println("OS           : " + env.osInfo());
            System.out.println("Docker CLI   : " + env.dockerCliAvailable());
            System.out.println("Docker Daemon: " + env.dockerDaemonAccessible());
            System.out.println("Docker Note  : " + env.dockerNote());
            System.out.println("Active Mode  : " + env.activeIsolationMode());
            return 0;
        }
    }

    @Command(name = "diff", description = "Compare Maven dependency trees of pre-update and breaking-update directories.")
    static final class DiffCmd implements Callable<Integer> {
        @Option(names = "--pre", required = true, description = "Path to pre-update Maven project directory.")
        Path preDir;
        @Option(names = "--breaking", required = true, description = "Path to breaking-update Maven project directory.")
        Path breakingDir;
        @Option(names = "--java-home", description = "Optional JAVA_HOME override for Maven.")
        Path javaHome;

        @Override
        public Integer call() throws Exception {
            MavenTreeResolver resolver = buildResolver(javaHome);
            ReactorTreeResult pre = resolver.resolveReactorTrees(preDir);
            ReactorTreeResult post = resolver.resolveReactorTrees(breakingDir);
            DependencyDiffer differ = new DependencyDiffer();
            if (pre.isMultiModule() || post.isMultiModule()) {
                ReactorDependencySummary summary = differ.diffReactor(pre, post, "maven-dependency-plugin:3.8.1:tree");
                printReactorSummary(summary);
                DependencyDiff agg = differ.aggregate(summary, "maven-dependency-plugin:3.8.1:tree (multi-module)");
                System.out.println();
                System.out.println("=== Aggregated Reactor Dependency Diff ===");
                printDependencySummary(agg);
            } else {
                DependencyNode preNode = pre.firstAnalyzedTree();
                DependencyNode postNode = post.firstAnalyzedTree();
                if (preNode == null || postNode == null) {
                    throw new IllegalStateException("Failed to resolve single-module dependency tree.");
                }
                DependencyDiff diff = differ.diff(preNode, postNode, "maven-dependency-plugin:3.8.1:tree");
                printDependencySummary(diff);
            }
            return 0;
        }
    }

    @Command(name = "bytecode-diff", description = "Compare public/protected bytecode API surfaces of two Maven artifact versions using OW2 ASM.")
    static final class BytecodeDiffCmd implements Callable<Integer> {
        @Option(names = "--group", required = true, description = "Maven groupId.")
        String groupId;
        @Option(names = "--artifact", required = true, description = "Maven artifactId.")
        String artifactId;
        @Option(names = "--from", required = true, description = "Previous version.")
        String fromVersion;
        @Option(names = "--to", required = true, description = "New version.")
        String toVersion;
        @Option(names = "--companion", description = "Optional companion JAR coord (groupId:artifactId:version) for relocation checks.")
        List<String> companionCoords = new ArrayList<>();

        @Override
        public Integer call() {
            MavenTreeResolver resolver = MavenTreeResolver.defaultResolver();
            Optional<Path> preJar = resolver.resolveJar(groupId, artifactId, "", fromVersion);
            Optional<Path> postJar = resolver.resolveJar(groupId, artifactId, "", toVersion);
            List<CompanionJar> companions = new ArrayList<>();
            for (String gav : companionCoords) {
                String[] parts = gav.split(":");
                if (parts.length == 3) {
                    resolver.resolveJar(parts[0], parts[1], "", parts[2])
                            .ifPresent(p -> companions.add(new CompanionJar(parts[0] + ":" + parts[1], parts[2], p)));
                }
            }
            BytecodeDiffResult res = new BytecodeApiDiffer().diffJars(
                    groupId + ":" + artifactId, fromVersion, toVersion,
                    preJar.orElse(null), postJar.orElse(null), companions);
            System.out.println("Artifact  : " + res.artifactGa() + " (" + fromVersion + " -> " + toVersion + ")");
            System.out.println("Status    : " + res.status() + " — " + res.note());
            System.out.println("Classes   : " + res.prePublicClasses() + " -> " + res.postPublicClasses());
            System.out.println("Unmatched : " + res.totalChangesCount() + " removed symbol(s)");
            System.out.println("Relocated : " + res.totalRelocatedClasses() + " class(es) matched in companion JAR(s)");
            res.changes().stream().limit(25).forEach(ch ->
                    System.out.println("  [" + ch.type() + "] " + ch.signatureDisplay()));
            res.relocatedClasses().stream().limit(10).forEach(rel ->
                    System.out.println("  [RELOCATED -> " + rel.targetArtifactGa() + ":" + rel.targetVersion() + "] "
                            + rel.originalClass() + " -> " + rel.relocatedClass()));
            return "ANALYZED".equals(res.status()) ? 0 : 1;
        }
    }

    @Command(name = "analyze", description = "Run the full BumpTrace diagnostic pipeline and write JSON + HTML reports.")
    static final class AnalyzeCmd implements Callable<Integer> {
        @Option(names = "--case-id", defaultValue = "custom-case", description = "Case identifier (e.g., BUMP commit SHA).")
        String caseId;
        @Option(names = "--project", defaultValue = "maven-project", description = "Human-readable project name.")
        String projectName;
        @Option(names = "--pre-ref", defaultValue = "pre", description = "Pre-update commit/tag label.")
        String preRef;
        @Option(names = "--breaking-ref", defaultValue = "breaking", description = "Breaking commit/tag label.")
        String breakingRef;
        @Option(names = "--pre", required = true, description = "Path to pre-update Maven project directory.")
        Path preDir;
        @Option(names = "--breaking", required = true, description = "Path to breaking-update Maven project directory.")
        Path breakingDir;
        @Option(names = "--goals", defaultValue = "verify", description = "Comma-separated Maven goals to execute (default: verify).")
        String goalsCsv;
        @Option(names = "--json-out", required = true, description = "Output path for JSON diagnostic report.")
        Path jsonOut;
        @Option(names = "--html-out", description = "Optional output path for standalone HTML diagnostic report.")
        Path htmlOut;
        @Option(names = "--java-home", description = "Optional JAVA_HOME path for target project builds.")
        Path javaHome;
        @Option(names = "--use-docker", description = "Run builds inside Docker (fails honestly if daemon is unreachable).")
        boolean useDocker;
        @Option(names = "--docker-image", defaultValue = "maven:3.9.12-eclipse-temurin-21", description = "Docker image when --use-docker is set.")
        String dockerImage;
        @Option(names = "--max-experiments", defaultValue = "5", description = "Maximum counterfactual reversion experiments.")
        int maxExperiments;
        @Option(names = "--max-bytecode-diffs", defaultValue = "5", description = "Maximum changed JAR pairs inspected via ASM.")
        int maxBytecodeDiffs;
        @Option(names = "--timeout-seconds", defaultValue = "240", description = "Per-build timeout in seconds.")
        long timeoutSeconds;
        @Option(names = "--offline", description = "Pass -o to Maven builds and dependency resolution.")
        boolean offline;
        @Option(names = "--local-repo", description = "Optional user-specified Maven local repository path (-Dmaven.repo.local).")
        Path localRepo;
        @Option(names = "--isolated-session-repo", description = "Create a temporary writable Maven local repository for this session only (cleaned up on exit).")
        boolean isolatedSessionRepo;
        @Option(names = "--repeat-confirmations", defaultValue = "2", description = "Number of consistent PASS runs required to award CONFIRMED_CAUSE.")
        int repeatConfirmations;

        @Override
        public Integer call() throws Exception {
            if (localRepo != null && isolatedSessionRepo) {
                System.err.println("Error: --local-repo and --isolated-session-repo are mutually exclusive.");
                return 2;
            }
            Path ownedSessionRepo = isolatedSessionRepo ? ReproducibilityInspector.createSessionRepository() : null;
            Path explicitRepo = ownedSessionRepo != null
                    ? ownedSessionRepo
                    : (localRepo != null ? localRepo.toAbsolutePath().normalize() : null);
            try {
                MavenTreeResolver resolver = buildResolver(javaHome, offline, timeoutSeconds, explicitRepo);
                Path resolvedJavaHome = javaHome != null ? javaHome
                        : Path.of(Optional.ofNullable(System.getenv("JAVA_HOME")).filter(s -> !s.isBlank())
                        .orElse(System.getProperty("java.home")));
                BuildRunner runner = useDocker
                        ? new DockerBuildRunner(dockerImage, timeoutSeconds, offline, explicitRepo)
                        : new LocalIsolatedBuildRunner("mvn", resolvedJavaHome, timeoutSeconds, offline, explicitRepo);
                if (useDocker) {
                    System.err.println("WARNING: Docker mode applies hardened container controls (runtime isolation depends on the host daemon; "
                            + "validated against local rootless Docker on Linux, not universally verified across all environments), "
                            + "and MavenTreeResolver still executes on the host before Docker builds and may run .mvn/extensions.xml or project-controlled code.");
                }
                List<String> goals = List.of(goalsCsv.split(",")).stream()
                        .map(String::trim).filter(s -> !s.isEmpty()).toList();

                AnalysisPipeline pipeline = new AnalysisPipeline(
                        resolver, new DependencyDiffer(), new BytecodeApiDiffer(), runner,
                        maxExperiments, null, repeatConfirmations);
                DiagnosticReport report = pipeline.run(
                        caseId, projectName, preRef, breakingRef, preDir, breakingDir, goals, maxBytecodeDiffs);

                new JsonReportWriter().write(report, jsonOut);
                if (htmlOut != null) {
                    new HtmlReportWriter().write(report, htmlOut);
                }

                System.out.println("=== BumpTrace Diagnostic Summary ===");
                System.out.println("Verdict   : " + report.summaryVerdict());
                System.out.println("Pre Build : " + report.preBuild().status() + " (" + report.preBuild().failureCategory() + ")");
                System.out.println("Brk Build : " + report.breakingBuild().status() + " (" + report.breakingBuild().failureCategory() + ")");
                if (report.reproducibility() != null) {
                    System.out.println("Repo Mode : " + report.reproducibility().repositoryMode());
                }
                if (report.reactorDependencySummary() != null && report.reactorDependencySummary().modulesDiscovered() > 1) {
                    printReactorSummary(report.reactorDependencySummary());
                }
                printDependencySummary(report.dependencyDiff());
                for (BytecodeDiffResult b : report.bytecodeDiffs()) {
                    System.out.printf("ASM Diff  : %s (%s -> %s) — %d unmatched signature(s), %d relocated class(es)%s%s%n",
                            b.artifactGa(), b.previousVersion(), b.newVersion(),
                            b.totalChangesCount(), b.totalRelocatedClasses(),
                            b.totalMovedToSuperclass() > 0 ? ", " + b.totalMovedToSuperclass() + " moved to superclass" : "",
                            b.totalBridgeMatched() > 0 ? ", " + b.totalBridgeMatched() + " bridge-matched" : "");
                }
                for (var e : report.experiments()) {
                    System.out.printf("Revert    : %s -> %s [%s, treeVerified=%s, exit=%d]%n",
                            e.candidateGa(), e.testedVersion(), e.verdict(), e.patchVerified(), e.buildOutcome().exitCode());
                }
                for (var ex : report.exclusionExperiments()) {
                    System.out.printf("Exclusion : exclude %s from %s [%s, treeVerified=%s, exit=%d]%s%n",
                            ex.excludedGa(), ex.introducingDirectGa(), ex.verdict(), ex.patchVerified(),
                            ex.buildOutcome().exitCode(),
                            ex.verdict() == dev.bumptrace.model.ExclusionExperimentResult.ExclusionVerdict.TRIGGER_LOCATED
                                    ? " (trigger located, NOT a safe fix)" : "");
                }
                System.out.println("JSON      : " + jsonOut);
                if (htmlOut != null) {
                    System.out.println("HTML      : " + htmlOut);
                }
                boolean envFailure = report.preBuild().status() == BuildOutcome.Status.ENVIRONMENT_ERROR
                        || report.breakingBuild().status() == BuildOutcome.Status.ENVIRONMENT_ERROR;
                return envFailure ? 2 : 0;
            } finally {
                // Only deletes BumpTrace-owned session temp repos; user-specified --local-repo is never deleted.
                ReproducibilityInspector.deleteSessionRepositoryIfOwned(explicitRepo, ownedSessionRepo);
            }
        }
    }

    @Command(name = "server", description = "Start the local-only HTTP backend (127.0.0.1) for the Analyze Your Project UI.")
    static final class ServerCmd implements Callable<Integer> {
        @Option(names = "--port", defaultValue = "8090", description = "Loopback port to listen on (127.0.0.1 only).")
        int port;
        @Option(names = "--jobs-dir", defaultValue = ".bumptrace-jobs", description = "Directory for persistent local job metadata and reports.")
        Path jobsDir;
        @Option(names = "--static-dir", defaultValue = "docs", description = "Optional static website directory to serve on the same loopback origin.")
        Path staticDir;
        @Option(names = "--java-home", description = "Default JAVA_HOME path for target Maven builds.")
        Path javaHome;
        @Option(names = "--token", description = "Optional local API token (min 16 chars). Defaults to BUMPTRACE_API_TOKEN or a generated 256-bit random token.")
        String token;

        @Override
        public Integer call() throws Exception {
            Path resolvedJavaHome = javaHome != null ? javaHome
                    : Path.of(Optional.ofNullable(System.getenv("JAVA_HOME")).filter(s -> !s.isBlank())
                    .orElse(System.getProperty("java.home")));
            String effectiveToken = (token != null && !token.isBlank()) ? token : System.getenv("BUMPTRACE_API_TOKEN");
            BumpTraceServer srv = new BumpTraceServer(port, jobsDir, staticDir, resolvedJavaHome, effectiveToken);
            Runtime.getRuntime().addShutdownHook(new Thread(srv::close));
            srv.start();
            System.out.println("=== BumpTrace Local Server (127.0.0.1 ONLY) ===");
            System.out.println("Analyze UI : http://127.0.0.1:" + srv.port() + "/analyze/");
            System.out.println("Health API : http://127.0.0.1:" + srv.port() + "/api/health");
            System.out.println("API Token  : " + srv.apiToken());
            System.out.println("             (Paste this into the Analyze UI; do not share, log, or commit it.)");
            System.out.println("Jobs Dir   : " + jobsDir.toAbsolutePath());
            System.out.println("JAVA_HOME  : " + resolvedJavaHome.toAbsolutePath());
            System.out.println("WARNING    : Local-only MVP. Maven projects execute arbitrary plugins/tests (NOT a sandbox).");
            Thread.currentThread().join();
            return 0;
        }
    }

    static void printReactorSummary(ReactorDependencySummary summary) {
        System.out.println("=== Multi-Module Reactor Summary ===");
        System.out.println("Reactor   : " + summary.reactorRootId());
        System.out.printf("Modules   : %d discovered, %d analyzed, %d failed, %d affected%s%n",
                summary.modulesDiscovered(), summary.modulesAnalyzed(), summary.modulesFailed(),
                summary.affectedModules(), summary.partialCoverage() ? " [PARTIAL COVERAGE]" : "");
        for (ModuleDependencyDiff m : summary.modules()) {
            if (m.status() != ModuleStatus.ANALYZED || m.diff() == null) {
                System.out.printf("  [%s] %s (%s) — %s%n", m.status(), m.moduleId(), m.relativeModulePath(), m.error());
            } else {
                System.out.printf("  [ANALYZED] %s (%s) — %d changed, %d added, %d removed%n",
                        m.moduleId(), m.relativeModulePath(),
                        m.diff().changed().size(), m.diff().added().size(), m.diff().removed().size());
                for (var c : m.diff().changed()) {
                    System.out.printf("      %s: %s -> %s (%s)%n",
                            c.gaKey(), c.previousVersion(), c.newVersion(), c.direct() ? "direct" : "transitive");
                }
            }
        }
    }

    static void printDependencySummary(DependencyDiff diff) {
        System.out.println("Changed   : " + diff.changed().size()
                + " (" + diff.directChangedCount() + " direct, " + diff.transitiveChangedCount() + " transitive)");
        for (var c : diff.changed()) {
            System.out.printf("  [%s] %s: %s -> %s (depth %d->%d) via %s%n",
                    c.direct() ? "DIRECT" : "TRANSITIVE", c.gaKey(), c.previousVersion(), c.newVersion(),
                    c.previousDepth(), c.newDepth(), String.join(" -> ", c.postPath()));
        }
        System.out.println("Added     : " + diff.added().size());
        for (DependencyEntry e : diff.added()) {
            System.out.printf("  [ADDED %s] %s (%s) via %s%n",
                    e.direct() ? "DIRECT" : "TRANSITIVE", e.coord().gav(), e.coord().scope(),
                    String.join(" -> ", e.path()));
        }
        System.out.println("Removed   : " + diff.removed().size());
        for (DependencyEntry e : diff.removed()) {
            System.out.printf("  [REMOVED %s] %s (%s) previously via %s%n",
                    e.direct() ? "DIRECT" : "TRANSITIVE", e.coord().gav(), e.coord().scope(),
                    String.join(" -> ", e.path()));
        }
    }

    private static MavenTreeResolver buildResolver(Path javaHome) {
        return buildResolver(javaHome, false, MavenTreeResolver.DEFAULT_TIMEOUT_SECONDS, null);
    }

    private static MavenTreeResolver buildResolver(Path javaHome, boolean offline, long timeoutSeconds, Path explicitRepo) {
        Path m2 = explicitRepo != null ? explicitRepo : Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path jh = javaHome != null ? javaHome
                : Path.of(Optional.ofNullable(System.getenv("JAVA_HOME")).filter(s -> !s.isBlank())
                .orElse(System.getProperty("java.home")));
        return new MavenTreeResolver(m2, "mvn", jh, offline, timeoutSeconds, explicitRepo);
    }
}
