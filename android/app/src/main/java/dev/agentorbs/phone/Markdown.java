package dev.agentorbs.phone;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineBackgroundSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The written reply as it reads on the laptop: Markdown turned into styled
 * text for a TextView, with nothing beyond Android. Headings, bold, italics,
 * strikethrough, inline code and code blocks, lists (nested, numbered, task
 * boxes), quotes, rules and links; a table becomes one short block per row
 * ("Column: value"), which reads better on a narrow screen than a grid.
 */
final class Markdown {
    private static final int EXCL = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*?)\\s*#*\\s*$");
    private static final Pattern RULE = Pattern.compile("^([-*_])(\\s*\\1){2,}$");
    private static final Pattern BULLET = Pattern.compile("^(\\s*)[-*+]\\s+(.*)$");
    private static final Pattern NUMBERED = Pattern.compile("^(\\s*)(\\d{1,4})[.)]\\s+(.*)$");
    private static final Pattern TASK = Pattern.compile("^\\[([ xX])]\\s+(.*)$");
    private static final Pattern TABLE_RULE = Pattern.compile("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$");

    private final float density;
    private final int accent;
    private final int soft;
    private final int codeBg;
    private final int codeText;

    private Markdown(float density, int accent, int soft, int codeBg, int codeText) {
        this.density = density;
        this.accent = accent;
        this.soft = soft;
        this.codeBg = codeBg;
        this.codeText = codeText;
    }

    /** Styled text for this Markdown in the appearance in use; accent colours links. */
    static CharSequence render(android.content.Context c, String md, int accent) {
        return new Markdown(c.getResources().getDisplayMetrics().density, accent, Look.color(c, R.attr.oSoft),
                Look.color(c, R.attr.oCodeBg), Look.color(c, R.attr.oCodeText)).blocks(md == null ? "" : md);
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    // blocks ------------------------------------------------------------------------------
    private CharSequence blocks(String md) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = md.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        boolean gap = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.trim();
            if (t.isEmpty()) {
                gap = out.length() > 0;
                continue;
            }
            if (out.length() > 0) {
                newline(out, gap);
            }
            gap = false;
            boolean inlineCode = t.startsWith("```") && t.length() > 6 && t.endsWith("```");
            if (!inlineCode && (t.startsWith("```") || t.startsWith("~~~"))) { // a code block, to its closing fence
                char mark = t.charAt(0);
                int len = 0;
                while (len < t.length() && t.charAt(len) == mark) {
                    len++;
                }
                String fence = t.substring(0, len); // closed by the same mark, as long or longer, alone on its line
                List<String> code = new ArrayList<>();
                int j = i + 1;
                while (j < lines.length && !(lines[j].trim().startsWith(fence)
                        && lines[j].trim().replace(String.valueOf(mark), "").isEmpty())) {
                    code.add(lines[j]);
                    j++;
                }
                codeBlock(out, code);
                i = j; // the closing fence (or the end)
                gap = true;
                continue;
            }
            Matcher m = HEADING.matcher(t);
            if (m.matches()) {
                int level = m.group(1).length();
                int start = out.length();
                inline(out, m.group(2));
                float[] sizes = {1.35f, 1.25f, 1.15f, 1.08f, 1.0f, 1.0f};
                out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), EXCL);
                out.setSpan(new RelativeSizeSpan(sizes[level - 1]), start, out.length(), EXCL);
                gap = true;
                continue;
            }
            if (RULE.matcher(t).matches()) {
                int start = out.length();
                out.append("────────────");
                out.setSpan(new ForegroundColorSpan(soft), start, out.length(), EXCL);
                gap = true;
                continue;
            }
            if (t.startsWith("|") && i + 1 < lines.length && TABLE_RULE.matcher(lines[i + 1].trim()).matches()) {
                List<String[]> rows = new ArrayList<>();
                String[] header = cells(t);
                int j = i + 2;
                while (j < lines.length && lines[j].trim().startsWith("|")) {
                    rows.add(cells(lines[j].trim()));
                    j++;
                }
                table(out, header, rows);
                i = j - 1;
                gap = true;
                continue;
            }
            if (t.startsWith(">")) {
                int start = out.length();
                inline(out, t.replaceFirst("^>+\\s?", ""));
                out.setSpan(new QuoteSpan(soft), start, out.length(), EXCL);
                out.setSpan(new ForegroundColorSpan(soft), start, out.length(), EXCL);
                continue;
            }
            m = BULLET.matcher(line);
            if (m.matches()) {
                int level = Math.min(3, indent(m.group(1)) / 2);
                String item = m.group(2);
                Matcher task = TASK.matcher(item);
                String mark = level == 0 ? "•" : "◦";
                if (task.matches()) {
                    mark = task.group(1).trim().isEmpty() ? "☐" : "☑";
                    item = task.group(2);
                }
                listItem(out, level, mark, task.matches() ? 22 : 16, item);
                continue;
            }
            m = NUMBERED.matcher(line);
            if (m.matches()) {
                listItem(out, Math.min(3, indent(m.group(1)) / 2), m.group(2) + ".", 24, m.group(3));
                continue;
            }
            inline(out, t);
        }
        return out;
    }

    /** A new line; after a blank one in the Markdown, a half line of space too. */
    private static void newline(SpannableStringBuilder out, boolean gap) {
        out.append('\n');
        if (gap) {
            int start = out.length();
            out.append('\n');
            out.setSpan(new RelativeSizeSpan(0.5f), start, start + 1, EXCL);
        }
    }

    private static int indent(String spaces) {
        int n = 0;
        for (char c : spaces.toCharArray()) {
            n += c == '\t' ? 4 : 1;
        }
        return n;
    }

    /** The mark drawn in the margin, so every line of the item starts at the same place. */
    private void listItem(SpannableStringBuilder out, int level, String mark, int markDp, String item) {
        int start = out.length();
        inline(out, item);
        if (out.length() == start) {
            out.append(' ');
        }
        out.setSpan(new Mark(mark, dp(4 + level * 18), dp(markDp), soft), start, out.length(), EXCL);
    }

    private void codeBlock(SpannableStringBuilder out, List<String> code) {
        int start = out.length();
        out.append(String.join("\n", code).isEmpty() ? " " : String.join("\n", code));
        int end = out.length();
        out.setSpan(new TypefaceSpan("monospace"), start, end, EXCL);
        out.setSpan(new RelativeSizeSpan(0.88f), start, end, EXCL);
        out.setSpan(new ForegroundColorSpan(codeText), start, end, EXCL);
        out.setSpan(new Block(codeBg), start, end, EXCL);
        out.setSpan(new LeadingMarginSpan.Standard(dp(8)), start, end, EXCL);
    }

    private static String[] cells(String row) {
        String inner = row.trim();
        if (inner.startsWith("|")) {
            inner = inner.substring(1);
        }
        if (inner.endsWith("|") && !inner.endsWith("\\|")) {
            inner = inner.substring(0, inner.length() - 1);
        }
        String[] parts = inner.split("(?<!\\\\)\\|", -1);
        for (int k = 0; k < parts.length; k++) {
            parts[k] = parts[k].trim().replace("\\|", "|");
        }
        return parts;
    }

    /** Each row as a short block: its first cell in bold, then "Column: value" lines. */
    private void table(SpannableStringBuilder out, String[] header, List<String[]> rows) {
        for (int r = 0; r < rows.size(); r++) {
            String[] row = rows.get(r);
            if (r > 0) {
                newline(out, true);
            }
            int start = out.length();
            inline(out, row.length > 0 ? row[0] : "");
            out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), EXCL);
            for (int c = 1; c < row.length; c++) {
                if (row[c].isEmpty()) {
                    continue;
                }
                out.append('\n');
                int label = out.length();
                out.append(c < header.length && !header[c].isEmpty() ? header[c] + ": " : "");
                out.setSpan(new ForegroundColorSpan(soft), label, out.length(), EXCL);
                inline(out, row[c]);
            }
        }
    }

    // inline ------------------------------------------------------------------------------
    private void inline(SpannableStringBuilder out, String s) {
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n && "\\`*_{}[]()#+-.!|~<>".indexOf(s.charAt(i + 1)) >= 0) {
                out.append(s.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '`') {
                int ticks = 1;
                while (i + ticks < n && s.charAt(i + ticks) == '`') {
                    ticks++;
                }
                String fence = s.substring(i, i + ticks);
                int end = s.indexOf(fence, i + ticks);
                if (end > i) {
                    int start = out.length();
                    out.append(s.substring(i + ticks, end).trim());
                    out.setSpan(new TypefaceSpan("monospace"), start, out.length(), EXCL);
                    out.setSpan(new BackgroundColorSpan(codeBg), start, out.length(), EXCL);
                    out.setSpan(new ForegroundColorSpan(codeText), start, out.length(), EXCL);
                    i = end + ticks;
                    continue;
                }
            }
            if ((s.startsWith("**", i) || s.startsWith("__", i)) && i + 2 < n && !Character.isWhitespace(s.charAt(i + 2))) {
                int end = s.indexOf(s.substring(i, i + 2), i + 2);
                if (end > i + 2) {
                    int start = out.length();
                    inline(out, s.substring(i + 2, end));
                    out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), EXCL);
                    i = end + 2;
                    continue;
                }
            }
            if (s.startsWith("~~", i)) {
                int end = s.indexOf("~~", i + 2);
                if (end > i + 2) {
                    int start = out.length();
                    inline(out, s.substring(i + 2, end));
                    out.setSpan(new StrikethroughSpan(), start, out.length(), EXCL);
                    i = end + 2;
                    continue;
                }
            }
            if ((c == '*' || c == '_') && i + 1 < n && !Character.isWhitespace(s.charAt(i + 1))
                    && (c == '*' || i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1)))) {
                int end = s.indexOf(c, i + 1);
                while (end > 0 && (Character.isWhitespace(s.charAt(end - 1))
                        || (c == '_' && end + 1 < n && Character.isLetterOrDigit(s.charAt(end + 1))))) {
                    end = s.indexOf(c, end + 1); // a closing mark right against its word
                }
                if (end > i + 1) {
                    int start = out.length();
                    inline(out, s.substring(i + 1, end));
                    out.setSpan(new StyleSpan(Typeface.ITALIC), start, out.length(), EXCL);
                    i = end + 1;
                    continue;
                }
            }
            if (c == '[') {
                int close = s.indexOf("](", i + 1);
                int paren = close > i ? s.indexOf(')', close + 2) : -1;
                if (close > i && paren > close) {
                    String url = s.substring(close + 2, paren).trim();
                    int start = out.length();
                    inline(out, s.substring(i + 1, close));
                    link(out, start, url);
                    i = paren + 1;
                    continue;
                }
            }
            if (c == '<' && (s.startsWith("<http://", i) || s.startsWith("<https://", i))) {
                int end = s.indexOf('>', i);
                if (end > i) {
                    String url = s.substring(i + 1, end);
                    int start = out.length();
                    out.append(url);
                    link(out, start, url);
                    i = end + 1;
                    continue;
                }
            }
            if ((s.startsWith("http://", i) || s.startsWith("https://", i))
                    && (i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1)))) {
                int end = i;
                while (end < n && !Character.isWhitespace(s.charAt(end)) && s.charAt(end) != ')') {
                    end++;
                }
                while (end > i && ".,;:!?'\"".indexOf(s.charAt(end - 1)) >= 0) {
                    end--;
                }
                String url = s.substring(i, end);
                int start = out.length();
                out.append(url);
                link(out, start, url);
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
    }

    /** A web address opens; a file path (from the laptop) only shows in the link colour. */
    private void link(SpannableStringBuilder out, int start, String url) {
        if (out.length() <= start) {
            return;
        }
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("mailto:")) {
            out.setSpan(new URLSpan(url), start, out.length(), EXCL);
        }
        out.setSpan(new ForegroundColorSpan(accent), start, out.length(), EXCL);
    }

    /** A list item's bullet, number or box, in the margin before its first line. */
    private static final class Mark implements LeadingMarginSpan {
        private final String mark;
        private final int indent;
        private final int width;
        private final int color;

        Mark(String mark, int indent, int width, int color) {
            this.mark = mark;
            this.indent = indent;
            this.width = width;
            this.color = color;
        }

        @Override
        public int getLeadingMargin(boolean first) {
            return indent + width;
        }

        @Override
        public void drawLeadingMargin(Canvas canvas, Paint paint, int x, int dir, int top, int baseline, int bottom,
                                      CharSequence text, int start, int end, boolean first, Layout layout) {
            if (!first || !(text instanceof Spanned) || ((Spanned) text).getSpanStart(this) != start) {
                return;
            }
            int before = paint.getColor();
            paint.setColor(color);
            canvas.drawText(mark, x + dir * indent, baseline, paint);
            paint.setColor(before);
        }
    }

    /** A code block's dark band, line by line. */
    private static final class Block implements LineBackgroundSpan {
        private final int color;

        Block(int color) {
            this.color = color;
        }

        @Override
        public void drawBackground(Canvas canvas, Paint paint, int left, int right, int top, int baseline,
                                   int bottom, CharSequence text, int start, int end, int lineNumber) {
            int before = paint.getColor();
            paint.setColor(color);
            canvas.drawRect(left, top, right, bottom, paint);
            paint.setColor(before);
        }
    }
}
