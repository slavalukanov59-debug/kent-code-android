package ai.kent.code;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Inert inline formatting. Text from a model cannot open a URL or run a command. */
final class ChatMarkdown {
    private static final Pattern MARK = Pattern.compile("\\*\\*([^*\\n]+)\\*\\*|`([^`\\n]+)`");

    static CharSequence format(String source) {
        SpannableStringBuilder result = new SpannableStringBuilder();
        for (String line : source.split("\n", -1)) {
            if (result.length() > 0) result.append('\n');
            int heading = 0;
            while (heading < line.length() && heading < 6 && line.charAt(heading) == '#') heading++;
            boolean title = heading > 0 && heading < line.length() && line.charAt(heading) == ' ';
            if (title) line = line.substring(heading + 1);
            else if (line.startsWith("- ") || line.startsWith("* ")) line = "• " + line.substring(2);
            int start = result.length(), from = 0;
            Matcher match = MARK.matcher(line);
            while (match.find()) {
                result.append(line, from, match.start());
                boolean bold = match.group(1) != null;
                int at = result.length();
                result.append(match.group(bold ? 1 : 2));
                Object style = bold ? new StyleSpan(Typeface.BOLD) : new TypefaceSpan("monospace");
                result.setSpan(style, at, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                from = match.end();
            }
            result.append(line, from, line.length());
            if (title && result.length() > start) result.setSpan(new StyleSpan(Typeface.BOLD), start,
                    result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return result;
    }

    private ChatMarkdown() {}
}
