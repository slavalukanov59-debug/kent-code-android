package ai.kent.code;

import java.util.regex.Pattern;

/** Redaction for known application credentials and common credential-bearing fields. */
final class SensitiveData {
    private static final String MASK = "[секрет скрыт]";
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?im)-----BEGIN [^\\r\\n-]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [^\\r\\n-]*PRIVATE KEY-----|\\z)"
            + "|\\b(?:sk-(?:proj-|or-v1-)?|gh[pousr]_|github_pat_|AIza)[a-z0-9_\\-]{12,}"
            + "|\\b(?:bearer|basic)[ \\t]+[a-z0-9._~+/%=-]{8,}"
            + "|(?:^|(?<=[\\s?&{,\\\"']))(?:x-api-key|x-goog-api-key|api[_-]?key|access[_-]?token|"
            + "refresh[_-]?token|client[_-]?secret|password|authorization|key(?==))"
            + "[\\\"']?\\s*[:=](?!\\s*\\[секрет скрыт\\])\\s*(?:\\\"[^\\\"\\r\\n]+\\\"|'[^'\\r\\n]+'|[^\\s&\\\"',;}]+)");

    // Files routinely contain source expressions such as key=value. A file-wide exclusion needs
    // stronger evidence than masking a field in a diagnostic header or a URL.
    private static final Pattern FILE_CREDENTIAL = Pattern.compile(
            "(?i)-----BEGIN [^\\r\\n-]*PRIVATE KEY-----|\\b(?:sk-(?:proj-|or-v1-)?|gh[pousr]_|github_pat_|AIza)[a-z0-9_\\-]{16,}"
            + "|\\bBearer[ \\t]+[a-z0-9._~+/%=-]{16,}"
            + "|\\b(?:api[_-]?key|client[_-]?secret|access[_-]?token|password)[\\\"']?\\s*[:=]\\s*[\\\"'][a-z0-9._~+/%=-]{16,}[\\\"']");

    private SensitiveData() {}

    static boolean containsCredential(String text, String... known) {
        if (FILE_CREDENTIAL.matcher(text).find()) return true;
        for (String value : known) if (value != null && !value.isEmpty() && text.contains(value)) return true;
        return false;
    }

    static String redact(String text) {
        return CREDENTIAL.matcher(text).replaceAll(MASK);
    }

    static String redact(String text, String activeKey) {
        if (activeKey != null && activeKey.length() >= 4) text = text.replace(activeKey, MASK);
        return redact(text);
    }

    /** Hide a known token that is still arriving across multiple stream chunks. */
    static String partial(String text, String key) {
        if (key != null && key.length() >= 4) {
            for (int n = Math.min(key.length() - 1, text.length()); n > 0; n--) {
                if (text.regionMatches(text.length() - n, key, 0, n)) {
                    text = text.substring(0, text.length() - n) + MASK;
                    break;
                }
            }
        }
        return redact(text, key);
    }
}
