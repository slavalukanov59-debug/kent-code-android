package ai.kent.code;

import java.io.IOException;
import java.util.Objects;

/** A bounded unified-diff hunk, retaining three complete lines of context at each end. */
final class WorkDiff {
    private static final int MAX_PREVIEW_CHARS = 24_000;
    private static final int CONTEXT_LINES = 3;

    private WorkDiff() {}

    static String between(String path, String before, String after) throws IOException {
        return between(path, before, after, false);
    }

    static String preview(String path, String before, String after) throws IOException {
        return between(path, before, after, true);
    }

    private static String between(String path, String before, String after, boolean truncate) throws IOException {
        Page page = page(path, before, after, 0, MAX_PREVIEW_CHARS);
        if (!page.more()) return page.text();
        if (!truncate) throw new IOException("Изменение слишком велико для проверки. Разбейте его на части.");
        return page.text().substring(0, MAX_PREVIEW_CHARS - 50) + "\n[Показана часть изменения]\n";
    }

    record Page(String text, int nextOffset, boolean more) {}

    static Page page(String path, String before, String after, int offset, int limit) throws IOException {
        if (offset < 0 || limit < 1 || limit > MAX_PREVIEW_CHARS) throw new IOException("Недопустимый диапазон diff");
        Slice diff = new Slice(offset, limit);
        if (Objects.equals(before, after)) return diff.page();
        String oldText = before == null ? "" : before, newText = after == null ? "" : after;
        int prefix = 0;
        while (prefix < oldText.length() && prefix < newText.length() &&
                oldText.charAt(prefix) == newText.charAt(prefix)) prefix++;
        prefix = oldText.lastIndexOf('\n', prefix - 1) + 1;

        int oldEnd = oldText.length(), newEnd = newText.length();
        while (oldEnd > prefix && newEnd > prefix && oldText.charAt(oldEnd - 1) == newText.charAt(newEnd - 1)) {
            oldEnd--;
            newEnd--;
        }
        // Only complete equal lines belong in trailing context.
        if (oldEnd < oldText.length() && (oldEnd > 0 && oldText.charAt(oldEnd - 1) != '\n' ||
                newEnd > 0 && newText.charAt(newEnd - 1) != '\n')) {
            int length = nextLine(oldText, oldEnd) - oldEnd;
            oldEnd += length;
            newEnd += length;
        }

        int start = prefix;
        for (int i = 0; i < CONTEXT_LINES && start > 0; i++) start = oldText.lastIndexOf('\n', start - 2) + 1;
        int tail = oldEnd;
        for (int i = 0; i < CONTEXT_LINES && tail < oldText.length(); i++) tail = nextLine(oldText, tail);
        int startLine = lines(oldText, 0, start);
        int oldCount = lines(oldText, start, tail);
        int newCount = lines(newText, start, newEnd + (tail - oldEnd));

        String header = "--- " + (before == null ? "/dev/null" : "a/" + path) + "\n+++ " +
                (after == null ? "/dev/null" : "b/" + path) + "\n@@ -" +
                (oldCount == 0 ? startLine : startLine + 1) + "," + oldCount + " +" +
                (newCount == 0 ? startLine : startLine + 1) + "," + newCount + " @@\n";
        diff.add(header, 0, header.length());
        append(diff, " ", oldText, start, prefix);
        append(diff, "-", oldText, prefix, oldEnd);
        append(diff, "+", newText, prefix, newEnd);
        append(diff, " ", oldText, oldEnd, tail);
        return diff.page();
    }

    private static final class Slice {
        final StringBuilder text = new StringBuilder();
        final int offset, limit;
        int position;
        boolean more;
        Slice(int offset, int limit) { this.offset = offset; this.limit = limit; }

        void add(String source, int start, int end) {
            if (more) return;
            int length = end - start;
            int skip = Math.min(length, Math.max(0, offset - position));
            int take = Math.min(length - skip, limit - text.length());
            text.append(source, start + skip, start + skip + take);
            more = length - skip > take;
            position += length;
        }

        Page page() throws IOException {
            if (position < offset) throw new IOException("Смещение выходит за пределы diff");
            return new Page(text.toString(), offset + text.length(), more);
        }
    }

    private static int nextLine(String text, int start) {
        int newline = text.indexOf('\n', start);
        return newline < 0 ? text.length() : newline + 1;
    }

    private static int lines(String text, int start, int end) {
        if (start >= end) return 0;
        int count = 0;
        for (int i = start; i < end; i++) if (text.charAt(i) == '\n') count++;
        return count + (text.charAt(end - 1) == '\n' ? 0 : 1);
    }

    private static void append(Slice out, String marker, String text, int start, int end) {
        final String noNewline = "\n\\ No newline at end of file\n";
        while (start < end && !out.more) {
            int next = Math.min(end, nextLine(text, start));
            out.add(marker, 0, 1);
            out.add(text, start, next);
            if (text.charAt(next - 1) != '\n') out.add(noNewline, 0, noNewline.length());
            start = next;
        }
    }
}
