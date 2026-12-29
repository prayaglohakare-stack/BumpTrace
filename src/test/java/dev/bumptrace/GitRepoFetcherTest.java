package dev.bumptrace;

import dev.bumptrace.server.GitRepoFetcher;
import dev.bumptrace.server.GitRepoFetcher.InvalidGitInputException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GitRepoFetcherTest {

    private final GitRepoFetcher fetcher = new GitRepoFetcher();

    @Test
    void acceptsValidHttpsRepoAndRefs() throws Exception {
        var req = fetcher.validate(
                "https://github.com/assertj/assertj-guava",
                "5705970602ede90f3dc8c001d0d749461c20d56f",
                "0968864d08e0fce1e5e1caaf89afddd2cc1b2569"
        );
        assertEquals("https://github.com/assertj/assertj-guava", req.normalizedUrl());
        assertEquals("5705970602ede90f3dc8c001d0d749461c20d56f", req.preRef());
    }

    @Test
    void rejectsUnsafeSchemesCredentialsOptionInjectionAndBadRefs() {
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("http://github.com/org/repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("file:///etc/passwd", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("ext::sh -c id", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://user:token@github.com/org/repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("--upload-pack=evil", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/repo", "--flag", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/repo", "main..evil", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/repo", "main", "main"));
    }

    @Test
    void restrictsHostToGithubAndRejectsPortsQueriesFragmentsAndTraversal() {
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://gitlab.com/org/repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://evil.example/org/repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com:8443/org/repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/repo?ref=main", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/repo#frag", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://github.com/org/../repo", "main", "dev"));
        assertThrows(InvalidGitInputException.class,
                () -> fetcher.validate("https://127.0.0.1/org/repo", "main", "dev"));
    }
}
