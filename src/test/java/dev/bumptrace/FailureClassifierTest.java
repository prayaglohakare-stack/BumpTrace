package dev.bumptrace;

import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.runner.FailureClassifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FailureClassifierTest {

    private final FailureClassifier classifier = new FailureClassifier();

    @Test
    void classifiesCleanPass() {
        var res = classifier.classify(0, false, "[INFO] BUILD SUCCESS");
        assertEquals(Status.PASS, res.status());
        assertEquals(FailureCategory.NONE, res.category());
    }

    @Test
    void classifiesCompilationFailureAndExtractsSignature() {
        String log = """
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.8.1:compile (default-compile) on project simplelocalize-cli: Compilation failure
                [ERROR] /workspace/src/main/java/io/simplelocalize/YamlReader.java:[24,35] constructor Constructor in class org.yaml.snakeyaml.constructor.Constructor cannot be applied to given types;
                  required: org.yaml.snakeyaml.LoaderOptions
                  found:    no arguments
                  reason: actual and formal argument lists differ in length
                """;
        var res = classifier.classify(1, false, log);
        assertEquals(Status.REPRODUCED_FAILURE, res.status());
        assertEquals(FailureCategory.COMPILATION_FAILURE, res.category());
        assertFalse(res.signatures().isEmpty());
        assertTrue(res.signatures().get(0).contains("YamlReader.java:[24,35]"));
    }

    @Test
    void classifiesEnforcerFailure() {
        String log = """
                [WARNING] Rule 0: org.apache.maven.plugins.enforcer.BannedDependencies failed with message:
                Found Banned Dependency: net.bytebuddy:byte-buddy:jar:1.12.10
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-enforcer-plugin:3.0.0:enforce (enforce-java-and-dependencies) on project assertj-guava
                """;
        var res = classifier.classify(1, false, log);
        assertEquals(Status.REPRODUCED_FAILURE, res.status());
        assertEquals(FailureCategory.ENFORCER_FAILURE, res.category());
        assertTrue(res.signatures().stream().anyMatch(s -> s.contains("Found Banned Dependency: net.bytebuddy:byte-buddy:jar:1.12.10")));
    }

    @Test
    void classifiesEnvironmentErrorsSeparatelyFromDependencyFailures() {
        String networkLog = "[ERROR] UnknownHostException: repo1.maven.org";
        var net = classifier.classify(1, false, networkLog);
        assertEquals(Status.ENVIRONMENT_ERROR, net.status());
        assertEquals(FailureCategory.ENVIRONMENT_ERROR, net.category());

        var timeout = classifier.classify(-1, true, "still downloading...");
        assertEquals(Status.ENVIRONMENT_ERROR, timeout.status());
        assertEquals("BUILD_TIMEOUT", timeout.signatures().get(0));
    }

    @Test
    void passingEnforcerBannerDoesNotMaskSubsequentTestFailure() {
        String log = """
                [INFO] --- maven-enforcer-plugin:3.0.0:enforce (enforce-rules) @ demo ---
                [INFO] --- maven-surefire-plugin:3.2.5:test (default-test) @ demo ---
                [ERROR] Tests run: 5, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.123 s <<< FAILURE!
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test (default-test) on project demo: There are test failures.
                """;
        var res = classifier.classify(1, false, log);
        assertEquals(Status.REPRODUCED_FAILURE, res.status());
        assertEquals(FailureCategory.TEST_FAILURE, res.category());
    }

    @Test
    void distinguishesTestConnectionRefusedFromMavenTransportEnvironmentError() {
        String testFailureLog = """
                [INFO] --- maven-surefire-plugin:3.2.5:test (default-test) @ demo ---
                [ERROR] com.example.ClientTest.retriesOnFailure  Time elapsed: 0.042 s  <<< ERROR!
                java.net.ConnectException: Connection refused
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test (default-test) on project demo: There are test failures.
                """;
        var testRes = classifier.classify(1, false, testFailureLog);
        assertEquals(Status.REPRODUCED_FAILURE, testRes.status());
        assertEquals(FailureCategory.TEST_FAILURE, testRes.category());

        String infraFailureLog = """
                [INFO] Downloading from central: https://repo.maven.apache.org/maven2/org/example/lib/1.0/lib-1.0.jar
                [ERROR] Failed to execute goal on project demo: Could not transfer artifact org.example:lib:jar:1.0 from/to central: Connection refused
                """;
        var infraRes = classifier.classify(1, false, infraFailureLog);
        assertEquals(Status.ENVIRONMENT_ERROR, infraRes.status());
        assertEquals(FailureCategory.ENVIRONMENT_ERROR, infraRes.category());
    }
}
