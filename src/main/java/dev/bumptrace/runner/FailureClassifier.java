package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies Maven build logs into BUMP-aligned failure categories while separating
 * environment/infrastructure errors from genuine reproducible failures.
 */
public final class FailureClassifier {

    public record Classification(
            Status status,
            FailureCategory category,
            List<String> signatures,
            String excerpt
    ) {}

    private static final Pattern COMPILER_ERROR = Pattern.compile("^\\[ERROR\\]\\s+(/[^:]+\\.java:\\[\\d+,\\d+\\].*)$");
    private static final Pattern ENFORCER_RULE = Pattern.compile("(?:Rule \\d+:.*failed.*|Found Banned Dependency:.*|Dependency convergence error.*|requireUpperBoundDeps.*|bannedDependencies.*)$");
    private static final Pattern TEST_FAIL_LINE = Pattern.compile("^\\[ERROR\\]\\s+([A-Za-z0-9_$.#]+\\s+Time elapsed:.*|.*<<< (?:FAILURE|ERROR)!|Tests run:.*(?:Failures: [1-9]|Errors: [1-9]).*)$");
    private static final Pattern DEP_RESOLUTION = Pattern.compile("(Could not find artifact .*|Could not resolve dependencies for project .*|Non-resolvable parent POM.*)");
    private static final Pattern FAILED_GOAL = Pattern.compile("^\\[ERROR\\]\\s+Failed to execute goal\\s+([^\\s]+):([^\\s:]+):[^\\s]+:[^\\s]+");
    private static final Pattern ENV_NETWORK_LINE = Pattern.compile(".*(UnknownHostException|Connection refused|Connection reset|SocketTimeoutException|Read timed out|SSLException|SSLHandshakeException|status code:\\s*50[234]|502 Bad Gateway|503 Service Unavailable|504 Gateway Timeout|Temporary failure in name resolution|Network is unreachable|PKIX path building failed).*");
    private static final Pattern ENV_HARD_LINE = Pattern.compile(".*(Unsupported class file major version|invalid target release:|No compiler is provided in this environment|permission denied while trying to connect to the docker API|unable to create native thread|Cannot allocate memory).*");

    public Classification classify(int exitCode, boolean timedOut, String output) {
        String safe = (output == null) ? "" : output;
        if (timedOut) {
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    List.of("BUILD_TIMEOUT"),
                    tailExcerpt(safe, 30)
            );
        }
        if (exitCode == 0) {
            return new Classification(
                    Status.PASS,
                    FailureCategory.NONE,
                    List.of(),
                    tailExcerpt(safe, 15)
            );
        }

        // 1. Unambiguous build-host / toolchain / Docker environment failures.
        if (containsAny(safe,
                "invalid target release:",
                "No compiler is provided in this environment",
                "permission denied while trying to connect to the docker API",
                "unable to create native thread",
                "Cannot allocate memory")) {
            List<String> envSigs = extractMatchingLines(safe, ENV_HARD_LINE);
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    envSigs.isEmpty() ? List.of("ENVIRONMENT_ERROR") : envSigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // Inspect the terminal "[ERROR] Failed to execute goal ..." line if present so earlier passing plugin banners
        // (e.g., a passing maven-enforcer-plugin run before a failing surefire test) never hijack classification.
        String terminalGoalArtifact = extractTerminalFailedGoalArtifact(safe);
        boolean isTestPhaseFailure = "maven-surefire-plugin".equals(terminalGoalArtifact)
                || "maven-failsafe-plugin".equals(terminalGoalArtifact)
                || (terminalGoalArtifact == null && hasTestFailureMarkers(safe));
        boolean isCompilerPhaseFailure = "maven-compiler-plugin".equals(terminalGoalArtifact)
                || (terminalGoalArtifact == null && hasCompilationFailureMarkers(safe));
        boolean isMavenTransportFailure = containsAny(safe,
                "Could not transfer artifact",
                "Could not transfer metadata",
                "PluginResolutionException",
                "Non-resolvable parent POM",
                "repo.maven.apache.org",
                "repo1.maven.org");

        // Contextualize "Unsupported class file major version": a dependency JAR can introduce newer bytecode
        // incompatible with the project's configured toolchain/plugin, so do NOT blindly discard compiler/test/plugin
        // failures as host ENVIRONMENT_ERROR.
        if (safe.contains("Unsupported class file major version")) {
            List<String> sigs = extractMatchingLines(safe, ENV_HARD_LINE);
            if ("maven-compiler-plugin".equals(terminalGoalArtifact)) {
                return new Classification(
                        Status.REPRODUCED_FAILURE,
                        FailureCategory.COMPILATION_FAILURE,
                        sigs.isEmpty() ? List.of("Unsupported class file major version") : sigs,
                        relevantExcerpt(safe, 35)
                );
            }
            if (isTestPhaseFailure) {
                return new Classification(
                        Status.REPRODUCED_FAILURE,
                        FailureCategory.TEST_FAILURE,
                        sigs.isEmpty() ? List.of("Unsupported class file major version") : sigs,
                        relevantExcerpt(safe, 35)
                );
            }
            if (terminalGoalArtifact != null && !terminalGoalArtifact.isBlank()) {
                return new Classification(
                        Status.REPRODUCED_FAILURE,
                        FailureCategory.OTHER_BUILD_FAILURE,
                        sigs.isEmpty() ? List.of("Unsupported class file major version") : sigs,
                        relevantExcerpt(safe, 35)
                );
            }
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    sigs.isEmpty() ? List.of("Unsupported class file major version") : sigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // 1b. Offline missing-plugin / offline missing-artifact resolution errors are ENVIRONMENT_ERROR,
        // not breaking dependency-update failures.
        if (containsAny(safe, "Cannot access ") && containsAny(safe, "in offline mode")) {
            List<String> envSigs = extractErrorLines(safe, 8);
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    envSigs.isEmpty() ? List.of("OFFLINE_ARTIFACT_MISSING") : envSigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // 2. Network/TLS/HTTP-5xx errors are ENVIRONMENT_ERROR only when NOT simply an exception/literal in compilation or tests.
        if (hasNetworkEnvironmentError(safe) && (isMavenTransportFailure || (!isTestPhaseFailure && !isCompilerPhaseFailure))) {
            List<String> envSigs = extractMatchingLines(safe, ENV_NETWORK_LINE);
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    envSigs.isEmpty() ? List.of("ENVIRONMENT_ERROR") : envSigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // 2b. Conservative OutOfMemoryError handling: do NOT blanket-classify all OOMs as environmental.
        // If clearly inside Surefire/Failsafe tests, classify as TEST_FAILURE; otherwise INCONCLUSIVE.
        if (safe.contains("java.lang.OutOfMemoryError")) {
            if (isTestPhaseFailure) {
                return testClassification(safe);
            }
            List<String> sigs = extractErrorLines(safe, 8);
            return new Classification(
                    Status.INCONCLUSIVE,
                    FailureCategory.OTHER_BUILD_FAILURE,
                    sigs.isEmpty() ? List.of("java.lang.OutOfMemoryError") : sigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // 3. Trust the terminal failed Maven plugin goal first.
        if ("maven-enforcer-plugin".equals(terminalGoalArtifact)) {
            return enforcerClassification(safe);
        }
        if ("maven-compiler-plugin".equals(terminalGoalArtifact)) {
            return compilationClassification(safe);
        }
        if ("maven-surefire-plugin".equals(terminalGoalArtifact)
                || "maven-failsafe-plugin".equals(terminalGoalArtifact)) {
            return testClassification(safe);
        }

        // 4. Fallback marker-based classification (only explicit failure markers, never bare plugin names).
        if (hasEnforcerFailureMarkers(safe)) {
            return enforcerClassification(safe);
        }
        if (hasCompilationFailureMarkers(safe)) {
            return compilationClassification(safe);
        }
        if (hasTestFailureMarkers(safe)) {
            return testClassification(safe);
        }
        if (containsAny(safe, "dependency-lock", "lockfile", "locked dependencies")) {
            return new Classification(
                    Status.REPRODUCED_FAILURE,
                    FailureCategory.DEPENDENCY_LOCK_FAILURE,
                    extractErrorLines(safe, 8),
                    relevantExcerpt(safe, 35)
            );
        }
        if (containsAny(safe, "Could not resolve dependencies", "Could not find artifact", "Non-resolvable parent POM")) {
            List<String> sigs = extractMatchingLines(safe, DEP_RESOLUTION);
            return new Classification(
                    Status.REPRODUCED_FAILURE,
                    FailureCategory.DEPENDENCY_RESOLUTION_FAILURE,
                    sigs.isEmpty() ? extractErrorLines(safe, 8) : sigs,
                    relevantExcerpt(safe, 35)
            );
        }

        return new Classification(
                Status.REPRODUCED_FAILURE,
                FailureCategory.OTHER_BUILD_FAILURE,
                extractErrorLines(safe, 8),
                relevantExcerpt(safe, 35)
        );
    }

    private Classification enforcerClassification(String safe) {
        List<String> sigs = extractMatchingLines(safe, ENFORCER_RULE);
        if (sigs.isEmpty()) {
            sigs = extractErrorLines(safe, 8);
        }
        return new Classification(
                Status.REPRODUCED_FAILURE,
                FailureCategory.ENFORCER_FAILURE,
                sigs,
                relevantExcerpt(safe, 40)
        );
    }

    private Classification compilationClassification(String safe) {
        List<String> sigs = extractCompilerSignatures(safe);
        return new Classification(
                Status.REPRODUCED_FAILURE,
                FailureCategory.COMPILATION_FAILURE,
                sigs.isEmpty() ? extractErrorLines(safe, 8) : sigs,
                relevantExcerpt(safe, 40)
        );
    }

    private Classification testClassification(String safe) {
        List<String> sigs = extractMatchingLines(safe, TEST_FAIL_LINE);
        if (sigs.isEmpty()) {
            sigs = extractErrorLines(safe, 8);
        }
        return new Classification(
                Status.REPRODUCED_FAILURE,
                FailureCategory.TEST_FAILURE,
                sigs,
                relevantExcerpt(safe, 40)
        );
    }

    private static String extractTerminalFailedGoalArtifact(String output) {
        String lastArtifact = null;
        for (String line : output.split("\\R")) {
            Matcher m = FAILED_GOAL.matcher(line.trim());
            if (m.find()) {
                lastArtifact = m.group(2);
            }
        }
        return lastArtifact;
    }

    private static boolean hasNetworkEnvironmentError(String safe) {
        return containsAny(safe,
                "UnknownHostException",
                "Connection refused",
                "Connection reset",
                "SocketTimeoutException",
                "Read timed out",
                "SSLException",
                "SSLHandshakeException",
                "status code: 502",
                "status code: 503",
                "status code: 504",
                "502 Bad Gateway",
                "503 Service Unavailable",
                "504 Gateway Timeout",
                "Temporary failure in name resolution",
                "Network is unreachable",
                "PKIX path building failed");
    }

    private static boolean hasEnforcerFailureMarkers(String safe) {
        return containsAny(safe,
                "Some Enforcer rules have failed",
                "Found Banned Dependency:",
                "Dependency convergence error",
                "failed with message:");
    }

    private static boolean hasCompilationFailureMarkers(String safe) {
        return containsAny(safe,
                "COMPILATION ERROR",
                "Compilation failure",
                "cannot find symbol");
    }

    private static boolean hasTestFailureMarkers(String safe) {
        return containsAny(safe,
                "There are test failures",
                "<<< FAILURE!",
                "<<< ERROR!");
    }

    private List<String> extractCompilerSignatures(String output) {
        Set<String> sigs = new LinkedHashSet<>();
        String[] lines = output.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            Matcher m = COMPILER_ERROR.matcher(line);
            if (m.matches()) {
                String sig = m.group(1);
                for (int j = i + 1; j < Math.min(lines.length, i + 4); j++) {
                    String next = lines[j].trim();
                    if (next.startsWith("symbol:") || next.startsWith("required:")
                            || next.startsWith("found:") || next.startsWith("reason:")) {
                        sig += " | " + next;
                    } else if (next.startsWith("[ERROR]")) {
                        break;
                    }
                }
                sigs.add(sig);
            }
            if (sigs.size() >= 10) {
                break;
            }
        }
        return new ArrayList<>(sigs);
    }

    private List<String> extractMatchingLines(String output, Pattern pattern) {
        Set<String> matches = new LinkedHashSet<>();
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            Matcher m = pattern.matcher(trimmed);
            if (m.find()) {
                matches.add(m.group(0).replace("[ERROR] ", "").trim());
                if (matches.size() >= 10) {
                    break;
                }
            }
        }
        return new ArrayList<>(matches);
    }

    private List<String> extractErrorLines(String output, int limit) {
        List<String> errors = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[ERROR]") && trimmed.length() > 8) {
                errors.add(trimmed.substring(7).trim());
                if (errors.size() >= limit) {
                    break;
                }
            }
        }
        return errors;
    }

    private String relevantExcerpt(String output, int maxLines) {
        String[] lines = output.split("\\R");
        List<String> errorBlock = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith("[ERROR]") || line.contains("<<< FAILURE!") || line.contains("<<< ERROR!")
                    || line.contains("Rule ") || line.contains("Found Banned Dependency:")
                    || line.contains("Dependency convergence")) {
                errorBlock.add(line);
            }
        }
        if (errorBlock.isEmpty()) {
            return tailExcerpt(output, maxLines);
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(errorBlock.size(), maxLines);
        for (int i = 0; i < limit; i++) {
            sb.append(errorBlock.get(i)).append('\n');
        }
        return sb.toString().trim();
    }

    private String tailExcerpt(String output, int maxLines) {
        String[] lines = output.split("\\R");
        int start = Math.max(0, lines.length - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString().trim();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }
}
