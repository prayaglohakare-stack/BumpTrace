package dev.bumptrace.runner;

import java.util.regex.Pattern;

/**
 * Redacts common secret/token/credential patterns from captured subprocess output,
 * persistent job logs, and diagnostic reports without mangling ordinary build text.
 */
public final class LogSanitizer {

    // Authorization headers (Bearer, Basic, Token, Digest, etc.)
    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern AUTH_HEADER = Pattern.compile("(?i)((?:Proxy-)?Authorization\\s*:\\s*(?:Basic|Token|Digest|Negotiate)\\s+)[A-Za-z0-9._~+/=-]{6,}");
    private static final Pattern TOKEN_HEADER = Pattern.compile("(?i)(X-BumpTrace-Token\\s*[:=]\\s*)\\S+");

    // Embedded HTTP(S)/Git URL credentials: https://user:pass@host
    private static final Pattern URL_CREDS = Pattern.compile("((?:https?|git|ssh)://)[^/@\\s:]+:[^/@\\s]+@");

    // Well-known token prefixes
    private static final Pattern GH_TOKEN = Pattern.compile("\\b(gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\\b");
    private static final Pattern GENERIC_KEYS = Pattern.compile("\\b(AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{30,}|sk-[A-Za-z0-9_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,})\\b");

    // Common environment-variable assignments (e.g. AWS_SECRET_ACCESS_KEY=..., GITHUB_TOKEN=..., BUMPTRACE_API_TOKEN=...)
    private static final Pattern ENV_SECRET_ASSIGN = Pattern.compile(
            "(?i)\\b((?:AWS_SECRET_ACCESS_KEY|AWS_SESSION_TOKEN|GITHUB_TOKEN|GH_TOKEN|GITLAB_TOKEN|"
                    + "BUMPTRACE_API_TOKEN|OPENAI_API_KEY|GEMINI_API_KEY|GOOGLE_API_KEY|NPM_TOKEN|"
                    + "MAVEN_PASSWORD|SONATYPE_PASSWORD|GPG_PASSPHRASE|AZURE_CLIENT_SECRET|SLACK_TOKEN|"
                    + "PRIVATE_KEY)\\s*[=:]\\s*)(?!<REDACTED>)[^\\s,;\"']+");

    // XML credential elements (e.g., Maven settings.xml / settings-security.xml)
    private static final Pattern XML_SECRET = Pattern.compile(
            "(?i)(<(?:password|passphrase|privateKey|master|secret|apiKey|accessToken|token)>)(?!<REDACTED>)([^<]+)(</(?:password|passphrase|privateKey|master|secret|apiKey|accessToken|token)>)");

    // JSON credential fields (e.g., "password": "...", "access_token": "...")
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:password|passwd|passphrase|secret|client_secret|api[_-]?key|access[_-]?token|refresh[_-]?token|id_token|token|authorization)\"\\s*:\\s*\")(?!<REDACTED>)([^\"]+)(\")");

    // Generic key=value / key: value assignments
    private static final Pattern SECRET_ASSIGN = Pattern.compile(
            "(?i)\\b((?:password|passwd|passphrase|api[_-]?key|secret|access[_-]?token|client[_-]?secret)\\s*[:=]\\s*)(?!<REDACTED>)[^\\s,;\"']{6,}");

    private LogSanitizer() {}

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String s = text;
        s = BEARER.matcher(s).replaceAll("$1<REDACTED>");
        s = AUTH_HEADER.matcher(s).replaceAll("$1<REDACTED>");
        s = TOKEN_HEADER.matcher(s).replaceAll("$1<REDACTED>");
        s = URL_CREDS.matcher(s).replaceAll("$1<REDACTED>@");
        s = GH_TOKEN.matcher(s).replaceAll("<REDACTED>");
        s = GENERIC_KEYS.matcher(s).replaceAll("<REDACTED>");
        s = ENV_SECRET_ASSIGN.matcher(s).replaceAll("$1<REDACTED>");
        s = XML_SECRET.matcher(s).replaceAll("$1<REDACTED>$3");
        s = JSON_SECRET.matcher(s).replaceAll("$1<REDACTED>$3");
        s = SECRET_ASSIGN.matcher(s).replaceAll("$1<REDACTED>");
        return s;
    }
}
