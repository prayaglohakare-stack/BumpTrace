package dev.bumptrace.runner;

import java.util.regex.Pattern;

/**
 * Redacts common secret/token/credential patterns from captured subprocess output and job logs.
 */
public final class LogSanitizer {

    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern TOKEN_HEADER = Pattern.compile("(?i)(X-BumpTrace-Token\\s*[:=]\\s*)\\S+");
    private static final Pattern URL_CREDS = Pattern.compile("(https?://)[^/@\\s:]+:[^/@\\s]+@");
    private static final Pattern GH_TOKEN = Pattern.compile("\\b(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\\b");
    private static final Pattern GENERIC_KEYS = Pattern.compile("\\b(AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{30,}|sk-[A-Za-z0-9]{20,})\\b");
    private static final Pattern SECRET_ASSIGN = Pattern.compile("(?i)((?:password|passwd|api[_-]?key|secret|access[_-]?token)\\s*[:=]\\s*)(?!<REDACTED>)[^\\s,;\"']{6,}");

    private LogSanitizer() {}

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String s = text;
        s = BEARER.matcher(s).replaceAll("$1<REDACTED>");
        s = TOKEN_HEADER.matcher(s).replaceAll("$1<REDACTED>");
        s = URL_CREDS.matcher(s).replaceAll("$1<REDACTED>@");
        s = GH_TOKEN.matcher(s).replaceAll("<REDACTED>");
        s = GENERIC_KEYS.matcher(s).replaceAll("<REDACTED>");
        s = SECRET_ASSIGN.matcher(s).replaceAll("$1<REDACTED>");
        return s;
    }
}
