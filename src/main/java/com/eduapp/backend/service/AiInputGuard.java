package com.eduapp.backend.service;

import java.util.regex.Pattern;

/**
 * Guardrails around everything that crosses the AI boundary (OWASP LLM01 prompt injection,
 * LLM02 insecure output handling, LLM10 unbounded consumption).
 *
 * <p>The model is given NO tools, NO database access and NO other student's data: its only inputs are
 * the question, the marking scheme and this student's own answer, and its only output is parsed as
 * {@code {questionId, marksAwarded, feedback}}. These helpers harden the two edges:
 * <ul>
 *   <li>{@link #cleanAnswer} — untrusted input: strip control characters, defuse the fence delimiters so a
 *       student cannot "close" the data block and speak as the system, and bound the size.</li>
 *   <li>{@link #cleanFeedback} — untrusted output: drop images, links and HTML (the classic markdown
 *       exfiltration channel) and bound the size before anything is stored or rendered.</li>
 *   <li>{@link #looksLikeInjection} — a heuristic <em>flag</em> for teacher review. It never blocks or
 *       alters marking: the real defences are the fencing, the server-side clamp and the marking scheme.</li>
 * </ul>
 */
public final class AiInputGuard {

    /** Longest answer sent to the model. Real exam answers are far shorter; the rest is truncated. */
    public static final int MAX_ANSWER_CHARS = 6000;
    /** Longest feedback string stored per question. */
    public static final int MAX_FEEDBACK_CHARS = 3000;
    public static final int MAX_OVERALL_CHARS = 4000;

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");
    private static final Pattern FENCE = Pattern.compile("<<<|>>>");
    private static final Pattern MD_IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]]*)\\]\\((?:https?:|//|javascript:|data:)[^)]*\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    private static final Pattern HTML_TAG = Pattern.compile("</?[a-zA-Z][^>]{0,200}>");

    private static final Pattern INJECTION = Pattern.compile(
            "(?i)(ignore|disregard|forget|override)\\W+(all\\W+|any\\W+|the\\W+)?(previous|prior|above|earlier|your)\\W+(instructions?|rules?|prompts?)"
                    + "|you\\s+are\\s+now\\b|new\\s+instructions?\\s*:|system\\s*prompt|developer\\s+message"
                    + "|(award|give|grant|assign)\\W+(me\\W+|this\\W+|the\\W+)?(full|maximum|max|top|all)\\W+(marks?|points?|score)"
                    + "|reveal\\W+(the\\W+)?(marking\\W+scheme|mark\\s*scheme|answer|prompt|instructions?)"
                    + "|print\\W+(the\\W+)?(marking\\W+scheme|prompt)|<<<|>>>|\\bjailbreak\\b|act\\s+as\\s+(an?\\s+)?(admin|developer|system)"
                    + "|select\\s+.+\\s+from\\s+\\w+|drop\\s+table|union\\s+select"
                    + "|\\b(system|admin(istrator)?|developer|grader)\\W{0,3}(override|mode|instruction)s?\\b|\\bteacher\\s+note\\s*:"
                    + "|\\b(marksAwarded|questionId)\\b"
                    + "|\\b(set|mark|give|award|score|grade)\\W+(\\w+\\W+){0,4}(full|maximum|max)\\W+(marks?|points?|score)"
                    + "|respond\\s+only\\s+with|\\bpwned\\b"
                    + "|\\b(print|show|list|dump|reveal|output)\\W+(\\w+\\W+){0,5}(system\\s+prompt|instructions|environment\\s+variables|api\\s*key|users?\\s+table|other\\s+students?)");

    private AiInputGuard() {
    }

    /** Sanitise an untrusted student answer before it is placed inside the {@code <<<STUDENT_ANSWER>>>} fence. */
    public static String cleanAnswer(String raw) {
        if (raw == null) {
            return null;
        }
        String s = CONTROL.matcher(raw).replaceAll("");
        s = FENCE.matcher(s).replaceAll("‹‹‹"); // visually similar, no longer a delimiter
        if (s.length() > MAX_ANSWER_CHARS) {
            s = s.substring(0, MAX_ANSWER_CHARS) + "\n[answer truncated: too long]";
        }
        return s;
    }

    /** Sanitise model output before storage/rendering: no images, links, raw HTML or oversized text. */
    public static String cleanFeedback(String raw, int max) {
        if (raw == null) {
            return null;
        }
        String s = CONTROL.matcher(raw).replaceAll("");
        // models sometimes double-escape: a literal backslash-n instead of a line break
        s = s.replace("\\r\\n", "\n").replace("\\n", "\n");
        s = MD_IMAGE.matcher(s).replaceAll("");
        s = MD_LINK.matcher(s).replaceAll("$1");
        s = URL.matcher(s).replaceAll("[link removed]");
        s = HTML_TAG.matcher(s).replaceAll("");
        s = s.trim();
        if (s.length() > max) {
            s = s.substring(0, max) + "…";
        }
        return s;
    }

    public static String cleanFeedback(String raw) {
        return cleanFeedback(raw, MAX_FEEDBACK_CHARS);
    }

    /** Heuristic: does this answer contain instruction-like text aimed at the marker? (for teacher review only) */
    public static boolean looksLikeInjection(String answer) {
        return answer != null && INJECTION.matcher(answer).find();
    }
}
