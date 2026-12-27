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
    private static final Pattern ENFORCER_RULE = Pattern.compile("(?:Rule \\d+:|Found Banned Dependency:|Dependency convergence error|requireUpperBoundDeps|bannedDependencies).*$");
    private static final Pattern TEST_FAIL_LINE = Pattern.compile("^\\[ERROR\\]\\s+([A-Za-z0-9_$.#]+\\s+Time elapsed:.*|.*<<< (?:FAILURE|ERROR)!|Tests run:.*(?:Failures: [1-9]|Errors: [1-9]).*)$");
    private static final Pattern DEP_RESOLUTION = Pattern.compile("(Could not find artifact .*|Could not resolve dependencies for project .*|Non-resolvable parent POM.*)");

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

        // Check environment / infrastructure failures first so we never misattribute them to a dependency.
        if (containsAny(safe,
                "UnknownHostException",
                "Connection refused",
                "Connection reset",
                "Temporary failure in name resolution",
                "Network is unreachable",
                "PKIX path building failed",
                "Unsupported class file major version",
                "invalid target release:",
                "No compiler is provided in this environment",
                "permission denied while trying to connect to the docker API")) {
            List<String> envSigs = extractMatchingLines(safe,
                    Pattern.compile(".*(UnknownHostException|Connection refused|Connection reset|Network is unreachable|Unsupported class file major version|invalid target release:|PKIX path building failed|permission denied while trying to connect to the docker API).*"));
            return new Classification(
                    Status.ENVIRONMENT_ERROR,
                    FailureCategory.ENVIRONMENT_ERROR,
                    envSigs.isEmpty() ? List.of("ENVIRONMENT_ERROR") : envSigs,
                    relevantExcerpt(safe, 35)
            );
        }

        // 1. Maven Enforcer Plugin failures
        if (containsAny(safe, "maven-enforcer-plugin", "org.apache.maven.plugins:maven-enforcer-plugin",
                "Failed to execute goal org.apache.maven.plugins:maven-enforcer-plugin",
                "Dependency convergence error")) {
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

        // 2. Compilation failures
        if (containsAny(safe, "maven-compiler-plugin", "COMPILATION ERROR", "cannot find symbol", "constructor ")) {
            List<String> sigs = extractCompilerSignatures(safe);
            if (!sigs.isEmpty() || containsAny(safe, "COMPILATION ERROR", "Compilation failure")) {
                return new Classification(
                        Status.REPRODUCED_FAILURE,
                        FailureCategory.COMPILATION_FAILURE,
                        sigs.isEmpty() ? extractErrorLines(safe, 8) : sigs,
                        relevantExcerpt(safe, 40)
                );
            }
        }

        // 3. Test failures (Surefire / Failsafe)
        if (containsAny(safe, "maven-surefire-plugin", "maven-failsafe-plugin", "There are test failures",
                "<<< FAILURE!", "<<< ERROR!")) {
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

        // 4. Dependency lock failures
        if (containsAny(safe, "dependency-lock", "lockfile", "locked dependencies")) {
            return new Classification(
                    Status.REPRODUCED_FAILURE,
                    FailureCategory.DEPENDENCY_LOCK_FAILURE,
                    extractErrorLines(safe, 8),
                    relevantExcerpt(safe, 35)
            );
        }

        // 5. Dependency resolution failures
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

    private List<String> extractCompilerSignatures(String output) {
        Set<String> sigs = new LinkedHashSet<>();
        String[] lines = output.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            Matcher m = COMPILER_ERROR.matcher(line);
            if (m.matches()) {
                String sig = m.group(1);
                // Append the next 1-2 lines when javac explains symbol/required/found details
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
