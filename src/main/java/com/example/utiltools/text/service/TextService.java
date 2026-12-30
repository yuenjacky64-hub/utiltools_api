package com.example.utiltools.text.service;

import com.example.utiltools.text.dto.TextDiffDetail;
import com.example.utiltools.text.dto.TextDiffRequest;
import com.example.utiltools.text.dto.TextDiffResponse;
import com.example.utiltools.text.dto.TextReplaceRequest;
import com.example.utiltools.text.dto.TextSimilarityRequest;
import com.example.utiltools.text.dto.TextSimilarityResponse;
import com.example.utiltools.text.dto.TextReplaceResponse;
import com.example.utiltools.text.dto.TextHtmlEntitiesRequest;
import com.example.utiltools.text.dto.TextHtmlEntitiesResponse;
import com.example.utiltools.text.dto.TextMatchDetail;
import com.example.utiltools.text.dto.TextMatchRequest;
import com.example.utiltools.text.dto.TextLinesRequest;
import com.example.utiltools.text.dto.TextLinesResponse;
import com.example.utiltools.text.dto.TextMatchResponse;
import com.example.utiltools.text.dto.TextNormalizeRequest;
import com.example.utiltools.text.dto.TextNormalizeResponse;
import com.example.utiltools.text.dto.TextPadRequest;
import com.example.utiltools.text.dto.TextPadResponse;
import com.example.utiltools.text.dto.TextStatsRequest;
import com.example.utiltools.text.dto.TextStatsResponse;
import com.example.utiltools.text.dto.TextTransformRequest;
import com.example.utiltools.text.dto.TextTransformResponse;
import com.example.utiltools.text.dto.TextTruncateRequest;
import com.example.utiltools.text.dto.TextTruncateResponse;
import com.example.utiltools.text.dto.TextWrapRequest;
import com.example.utiltools.text.dto.TextWrapResponse;
import com.example.utiltools.text.dto.TokenizerScheme;
import com.example.utiltools.text.dto.TextWordFrequencyRequest;
import com.example.utiltools.text.dto.TextWordFrequencyResponse;
import com.example.utiltools.text.exception.RegexTimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import java.time.Clock;

/**
 * Deterministic text transformation, find-and-replace and statistics.
 *
 * <p>Every operation is a pure function of the request body: only {@link Locale#ROOT} case
 * mapping is used and no locale or random source is read, so a journalled result always matches
 * its replay. The injected {@link Clock} is used only to bound {@link #replace} regex evaluation
 * time (one shared deadline per request); it never feeds any result value, so a completed,
 * journalled result still replays exactly. Word tokenization is the single {@link #tokenize(String)}
 * method: a token is a maximal run of code points for which {@link Character#isLetterOrDigit(int)}
 * is true.</p>
 */
@Service
public class TextService {

    private static final int DEFAULT_REGEX_TIMEOUT_MS = 200;

    private static final String ALLOWED_OPERATIONS = "UPPER, LOWER, TITLE, CAMEL, SNAKE, KEBAB, SLUG, SENTENCE_CASE, REVERSE, TOGGLE_CASE";

    private static final String ALLOWED_FORMS = "NFC, NFD, NFKC, NFKD";

    private static final Pattern SENTENCE_SEPARATORS = Pattern.compile("[.!?]+");

    private static final int MAX_RESULT_CHARS = 1_000_000;

    /** Hard bound on each {@link #similarity(TextSimilarityRequest)} input, in code points. */
    public static final int MAX_SIMILARITY_CODE_POINTS = 2000;

    /**
     * Hard bound on each {@link #diff(TextDiffRequest)} input, in code points. Equal to
     * {@link #MAX_SIMILARITY_CODE_POINTS} on purpose: the two routes read the same request shapes, so a
     * payload accepted by one is accepted by the other.
     */
    public static final int MAX_TEXT_DIFF_CODE_POINTS = 2000;

    /**
     * Hard bound on the token-pair matrix {@link #diff(TextDiffRequest)} builds, i.e. on
     * {@code (leftTokens + 1) × (rightTokens + 1)}. At 2000 code points an input can hold 2000
     * single-code-point tokens, so the widest reachable matrix is 4_004_001 pairs; this bound is what
     * keeps the longest-common-subsequence table (one byte per cell) inside a few megabytes.
     */
    public static final int MAX_TEXT_DIFF_CELLS = 1_000_000;

    /** Hard bound on the change entries {@link #diff(TextDiffRequest)} may report. */
    public static final int MAX_TEXT_DIFF_CHANGES = 1000;

    /** Default report bound of {@link #matches(TextMatchRequest)} when the request omits {@code limit}. */
    private static final int DEFAULT_MATCH_LIMIT = 100;

    /** REQ-03: the documented {@code text} budget for {@link #truncate(TextTruncateRequest)}, in code points. */
    public static final int MAX_TRUNCATE_CODE_POINTS = 1_000_000;

    /** REQ-01: the documented {@code text} budget for {@link #wrap(TextWrapRequest)}, in code points. */
    public static final int MAX_WRAP_CODE_POINTS = 1_000_000;

    /** REQ-01: the documented upper bound of {@code maxLineLength} for {@link #wrap(TextWrapRequest)}. */
    public static final int MAX_WRAP_LINE_LENGTH = 1_000_000;

    /** REQ-01: the documented {@code text} budget for {@link #lines(TextLinesRequest)}, in code points. */
    public static final int MAX_TEXT_LINES_CODE_POINTS = 1_000_000;

    /** REQ-01: the documented {@code text} budget for {@link #pad(TextPadRequest)}, in code points. */
    public static final int MAX_TEXT_PAD_CODE_POINTS = 1_000_000;

    /**
     * REQ-02: the documented {@code text} budget of {@link #stats(TextStatsRequest)} and
     * {@link #htmlEntities(TextHtmlEntitiesRequest)}, measured in UTF-16 characters
     * ({@link String#length()}) so it matches the {@code @Size(max = 1000000)} DTO bounds.
     */
    public static final int MAX_TEXT_CHARS = 1_000_000;

    /** REQ-03: the closed set of line operations accepted by {@link #lines(TextLinesRequest)}. */
    private static final String LINES_TRIM = "TRIM";

    private static final String LINES_REMOVE_EMPTY = "REMOVE_EMPTY";

    private static final String LINES_DEDUPE = "DEDUPE";

    private static final String LINES_SORT_ASC = "SORT_ASC";

    private static final String LINES_SORT_DESC = "SORT_DESC";

    private static final String ALLOWED_LINE_OPERATIONS =
            "TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC";

    /** REQ-02: the closed set of alignments accepted by {@link #pad(TextPadRequest)}. */
    private static final String ALLOWED_ALIGNMENTS = "LEFT, RIGHT, CENTER";

    private static final String PAD_LEFT = "LEFT";

    private static final String PAD_RIGHT = "RIGHT";

    private static final String PAD_CENTER = "CENTER";

    /** The documented {@code padCharacter} default when the request omits one. */
    private static final String DEFAULT_PAD_CHARACTER = " ";

    private static final String ALLOWED_ACTIONS = "ENCODE, DECODE";

    private static final String ENCODE = "ENCODE";

    private static final String DECODE = "DECODE";

    /** Longest character reference body accepted by {@link #decodeReference(String, int)}: {@code #9999999}. */
    private static final int MAX_REFERENCE_BODY = 8;

    private static final String UPPER = "UPPER";
    private static final String LOWER = "LOWER";
    private static final String TITLE = "TITLE";
    private static final String CAMEL = "CAMEL";
    private static final String SNAKE = "SNAKE";
    private static final String KEBAB = "KEBAB";
    private static final String SLUG = "SLUG";
    private static final String SENTENCE_CASE = "SENTENCE_CASE";
    private static final String REVERSE = "REVERSE";
    private static final String TOGGLE_CASE = "TOGGLE_CASE";

    /** Wall-clock budget (ms) shared by both regex passes of {@link #replace}. */
    private final int regexTimeoutMs;

    /** Bounds regex evaluation time only; never contributes to a result value. */
    private final Clock clock;

    /** Defaults to system UTC and the standard 200 ms budget, so direct construction keeps its existing behaviour. */
    public TextService() {
        this(DEFAULT_REGEX_TIMEOUT_MS, Clock.systemUTC());
    }

    public TextService(@Value("${utiltools.text.regex-timeout-ms:200}") int regexTimeoutMs, Clock clock) {
        if (regexTimeoutMs < 1 || regexTimeoutMs > 60_000) {
            throw new IllegalArgumentException(
                    "utiltools.text.regex-timeout-ms must be in 1..60000, got " + regexTimeoutMs);
        }
        this.regexTimeoutMs = regexTimeoutMs;
        this.clock = clock;
    }

    public TextTransformResponse transform(TextTransformRequest request) {
        String text = request.text();
        String operation = request.operation().trim().toUpperCase(Locale.ROOT);
        String result = switch (operation) {
            case UPPER -> text.toUpperCase(Locale.ROOT);
            case LOWER -> text.toLowerCase(Locale.ROOT);
            case TITLE -> joinTransformed(text, " ", TextService::titleCase);
            case CAMEL -> camelCase(text);
            case SNAKE -> joinTransformed(text, "_", TextService::lowerCase);
            case KEBAB -> joinTransformed(text, "-", TextService::lowerCase);
            case SLUG -> slug(text);
            case SENTENCE_CASE -> sentenceCase(text);
            case REVERSE -> reverseByCodePoints(text);
            case TOGGLE_CASE -> toggleCase(text);
            default -> throw new IllegalArgumentException("Unsupported operation '" + request.operation()
                    + "'. Allowed values: " + ALLOWED_OPERATIONS);
        };
        if (result.length() > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("transformed result exceeds " + MAX_RESULT_CHARS + " characters");
        }
        boolean changed = !result.equals(text);
        int length = result.codePointCount(0, result.length());
        return new TextTransformResponse(operation, result, changed, length);
    }

    public TextNormalizeResponse normalize(TextNormalizeRequest request) {
        String text = request.text();
        String form = request.form().trim().toUpperCase(Locale.ROOT);
        String result = switch (form) {
            case "NFC" -> Normalizer.normalize(text, Normalizer.Form.NFC);
            case "NFD" -> Normalizer.normalize(text, Normalizer.Form.NFD);
            case "NFKC" -> Normalizer.normalize(text, Normalizer.Form.NFKC);
            case "NFKD" -> Normalizer.normalize(text, Normalizer.Form.NFKD);
            default -> throw new IllegalArgumentException("Unsupported form '" + request.form()
                    + "'. Allowed values: " + ALLOWED_FORMS);
        };
        if (result.length() > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("normalized result exceeds " + MAX_RESULT_CHARS + " characters");
        }
        boolean changed = !result.equals(text);
        int length = result.codePointCount(0, result.length());
        return new TextNormalizeResponse(form, result, changed, length);
    }

    public TextReplaceResponse replace(TextReplaceRequest request) {
        String text = request.text();
        boolean all = request.all() == null || request.all();
        boolean literal = Boolean.TRUE.equals(request.literal());
        boolean caseInsensitive = Boolean.TRUE.equals(request.caseInsensitive());
        String source = literal ? Pattern.quote(request.pattern()) : request.pattern();
        Pattern compiled;
        try {
            // CASE_INSENSITIVE only: without UNICODE_CASE this folds ASCII letters only, which is
            // the documented (and plan-pinned) behaviour; UNICODE_CASE is out of scope.
            compiled = Pattern.compile(source, caseInsensitive ? Pattern.CASE_INSENSITIVE : 0);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regex pattern '" + request.pattern()
                    + "': " + e.getDescription());
        }
        // One request-scoped deadline bounds the combined count-plus-replace regex work (REQ-02);
        // the same guarded sequence is reused for the replacement pass below.
        // REQ-02/REQ-03: a request may tighten the configured regex budget, never raise it.
        Integer requestedTimeoutMs = request.timeoutMs();
        int budgetMs = requestedTimeoutMs != null && requestedTimeoutMs > 0
                ? Math.min(requestedTimeoutMs, regexTimeoutMs)
                : regexTimeoutMs;
        long deadlineMs = clock.millis() + budgetMs;
        BudgetedCharSequence guarded = new BudgetedCharSequence(text, clock, deadlineMs, budgetMs);
        Matcher counter = compiled.matcher(guarded);
        int matches = 0;
        while (counter.find()) {
            matches++;
        }
        int replacements = all ? matches : Math.min(matches, 1);
        String replacement = literal
                ? Matcher.quoteReplacement(request.replacement())
                : request.replacement();
        // The result is accumulated match by match and every append is size-checked against the
        // exact expanded length of that match's replacement, so a `$n` group reference cannot
        // inflate the result past MAX_RESULT_CHARS before the check runs. The bound is therefore
        // enforced *instead of* materialising an oversized string.
        StringBuilder builder = new StringBuilder(Math.min(MAX_RESULT_CHARS, text.length() + 16));
        Matcher matcher = compiled.matcher(guarded);
        int appended = 0;
        int position = 0;
        while (appended < replacements && matcher.find()) {
            long expanded;
            try {
                expanded = expandedReplacementLength(matcher, replacement);
            } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
                throw invalidReplacement(request, e);
            }
            long projected = (long) builder.length() + (matcher.start() - position) + expanded;
            if (projected > MAX_RESULT_CHARS) {
                throw new IllegalArgumentException("replacement result exceeds " + MAX_RESULT_CHARS + " characters");
            }
            try {
                matcher.appendReplacement(builder, replacement);
            } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
                throw invalidReplacement(request, e);
            }
            position = matcher.end();
            appended++;
        }
        if ((long) builder.length() + (text.length() - position) > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("replacement result exceeds " + MAX_RESULT_CHARS + " characters");
        }
        matcher.appendTail(builder);
        String result = builder.toString();
        return new TextReplaceResponse(result, replacements, !result.equals(text),
                result.codePointCount(0, result.length()));
    }

    /**
     * Exact length the {@code template} contributes for the matcher's current match, following the
     * {@link Matcher#appendReplacement(StringBuilder, String)} group-reference rules ({@code $n},
     * {@code ${name}} and {@code \x} escapes; a group that did not participate contributes nothing).
     * Computed without building the expansion so the caller can enforce {@link #MAX_RESULT_CHARS}
     * before anything is allocated.
     */
    private static long expandedReplacementLength(Matcher matcher, String template) {
        long length = 0;
        int size = template.length();
        int cursor = 0;
        while (cursor < size) {
            char current = template.charAt(cursor);
            if (current == '\\') {
                if (cursor + 1 == size) {
                    throw new IllegalArgumentException("character to be escaped is missing");
                }
                length++;
                cursor += 2;
            } else if (current == '$') {
                cursor++;
                if (cursor == size) {
                    throw new IllegalArgumentException("Illegal group reference: group index is missing");
                }
                char next = template.charAt(cursor);
                if (next == '{') {
                    int close = template.indexOf('}', cursor);
                    if (close < 0) {
                        throw new IllegalArgumentException("named capturing group is missing trailing '}'");
                    }
                    String group = matcher.group(template.substring(cursor + 1, close));
                    length += group == null ? 0 : group.length();
                    cursor = close + 1;
                } else {
                    int groupNumber = next - '0';
                    if (groupNumber < 0 || groupNumber > 9) {
                        throw new IllegalArgumentException("Illegal group reference");
                    }
                    cursor++;
                    while (cursor < size) {
                        int digit = template.charAt(cursor) - '0';
                        if (digit < 0 || digit > 9) {
                            break;
                        }
                        int candidate = groupNumber * 10 + digit;
                        if (candidate > matcher.groupCount()) {
                            break;
                        }
                        groupNumber = candidate;
                        cursor++;
                    }
                    String group = matcher.group(groupNumber);
                    length += group == null ? 0 : group.length();
                }
            } else {
                length++;
                cursor++;
            }
        }
        return length;
    }

    private static IllegalArgumentException invalidReplacement(TextReplaceRequest request, Exception cause) {
        return new IllegalArgumentException("Invalid replacement '" + request.replacement()
                + "' for pattern '" + request.pattern() + "': " + cause.getMessage());
    }

    /**
     * Encodes or decodes HTML character references in a single left-to-right pass.
     *
     * <p>{@code ENCODE} escapes {@code &} first and then {@code <}, {@code >}, {@code "} and
     * {@code '} to {@code &amp;}, {@code &lt;}, {@code &gt;}, {@code &quot;} and {@code &#39;}.
     * {@code DECODE} resolves those five named entities plus decimal ({@code &#NN;}) and
     * hexadecimal ({@code &#xHH;}) numeric references; every other reference is preserved
     * verbatim, so decoding is total over its input. Produced text is never re-scanned, so
     * {@code &amp;lt;} decodes to the literal {@code &lt;}. The result is bounded by
     * {@link #MAX_RESULT_CHARS} and the bound is enforced before each append.</p>
     */
    public TextHtmlEntitiesResponse htmlEntities(TextHtmlEntitiesRequest request) {
        String text = request.text();
        if (text != null && text.length() > MAX_TEXT_CHARS) {
            throw new IllegalArgumentException("text must be at most 1000000 characters");
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        String result = switch (action) {
            case ENCODE -> encodeHtmlEntities(text);
            case DECODE -> decodeHtmlEntities(text);
            default -> throw new IllegalArgumentException("Unsupported action: " + request.action()
                    + ". Allowed values: " + ALLOWED_ACTIONS);
        };
        return new TextHtmlEntitiesResponse(request.action(), result, !result.equals(text),
                result.codePointCount(0, result.length()));
    }

    /** One left-to-right pass; {@code &} is escaped first and produced text is never re-scanned. */
    private static String encodeHtmlEntities(String text) {
        StringBuilder builder = new StringBuilder(Math.min(MAX_RESULT_CHARS, text.length() + 16));
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            String escape = switch (current) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                default -> null;
            };
            if (escape == null) {
                appendWithinBound(builder, current);
            } else {
                appendWithinBound(builder, escape);
            }
        }
        return builder.toString();
    }

    /** One left-to-right pass; unknown or malformed references are copied through verbatim. */
    private static String decodeHtmlEntities(String text) {
        StringBuilder builder = new StringBuilder(Math.min(MAX_RESULT_CHARS, text.length() + 16));
        int index = 0;
        while (index < text.length()) {
            if (text.charAt(index) != '&') {
                appendWithinBound(builder, text.charAt(index));
                index++;
                continue;
            }
            DecodedReference decoded = decodeReference(text, index);
            if (decoded == null) {
                appendWithinBound(builder, '&');
                index++;
            } else {
                appendWithinBound(builder, decoded.value());
                index = decoded.next();
            }
        }
        return builder.toString();
    }

    /**
     * Matches one character reference starting at {@code start} (which must hold {@code '&'}).
     * Returns {@code null} — meaning "copy the {@code &} verbatim and continue" — for an unknown
     * name, a missing {@code ;}, an invalid or out-of-range numeric value and every other
     * malformed reference, so decoding never throws on content.
     */
    private static DecodedReference decodeReference(String text, int start) {
        int limit = Math.min(text.length(), start + 2 + MAX_REFERENCE_BODY);
        int cursor = start + 1;
        while (cursor < limit && text.charAt(cursor) != ';') {
            char current = text.charAt(cursor);
            boolean digit = current >= '0' && current <= '9';
            boolean letter = (current >= 'a' && current <= 'z') || (current >= 'A' && current <= 'Z');
            boolean marker = current == '#' || (cursor == start + 2 && text.charAt(start + 1) == '#'
                    && (current == 'x' || current == 'X'));
            if (!digit && !letter && !marker) {
                return null;
            }
            cursor++;
        }
        if (cursor >= text.length() || text.charAt(cursor) != ';') {
            return null;
        }
        String body = text.substring(start + 1, cursor);
        String decoded = switch (body) {
            case "amp" -> "&";
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            default -> body.startsWith("#") ? decodeNumericReference(body) : null;
        };
        return decoded == null ? null : new DecodedReference(decoded, cursor + 1);
    }

    /** Decodes {@code #NN} / {@code #xHH} bodies, rejecting zero, surrogates and out-of-range values. */
    private static String decodeNumericReference(String body) {
        boolean hex = body.length() > 2 && (body.charAt(1) == 'x' || body.charAt(1) == 'X');
        String digits = body.substring(hex ? 2 : 1);
        if (digits.isEmpty() || digits.length() > (hex ? 6 : 7)) {
            return null;
        }
        int value;
        try {
            value = Integer.parseInt(digits, hex ? 16 : 10);
        } catch (NumberFormatException e) {
            return null;
        }
        if (value <= 0 || value > Character.MAX_CODE_POINT
                || (value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)) {
            return null;
        }
        return new String(Character.toChars(value));
    }

    /** Enforces {@link #MAX_RESULT_CHARS} before the append, so an oversized result is never built. */
    private static void appendWithinBound(StringBuilder builder, String chunk) {
        if ((long) builder.length() + chunk.length() > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("html-entity result exceeds " + MAX_RESULT_CHARS + " characters");
        }
        builder.append(chunk);
    }

    private static void appendWithinBound(StringBuilder builder, char character) {
        if (builder.length() + 1 > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("html-entity result exceeds " + MAX_RESULT_CHARS + " characters");
        }
        builder.append(character);
    }

    /** One matched character reference: the decoded text plus the index just past its {@code ';'}. */
    private record DecodedReference(String value, int next) {}

    public TextStatsResponse stats(TextStatsRequest request) {
        String text = request.text();
        if (text != null && text.length() > MAX_TEXT_CHARS) {
            throw new IllegalArgumentException("text must be at most 1000000 characters");
        }
        int characters = text.codePointCount(0, text.length());
        int charactersNoWhitespace = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            if (!Character.isWhitespace(codePoint)) {
                charactersNoWhitespace++;
            }
            index += Character.charCount(codePoint);
        }
        int words = tokenize(text).size();
        int lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1).length;
        int sentences = countSentences(text);
        return new TextStatsResponse(characters, charactersNoWhitespace, words, lines, sentences);
    }

    /**
     * Deterministic word frequency: tokens come from {@link #tokenize(String)}; when
     * {@code caseSensitive} is {@code false} or absent every token and every ignore word is folded
     * with {@link Locale#ROOT} lowercasing before counting and matching, so ignoring {@code "Foo"}
     * also drops {@code foo} and {@code FOO}. Ignored tokens are excluded before counting, so
     * {@code totalWords} and {@code distinctWords} cover analysed (non-ignored) tokens only, and
     * {@code topWords} is ordered by count descending, then word ascending via
     * {@link String#compareTo} — a journalled result always replays exactly. The method reads no
     * clock, so output is a pure function of the request.
     */
    public TextWordFrequencyResponse wordFrequency(TextWordFrequencyRequest request) {
        int limit = request.limit() == null ? 10 : request.limit();
        boolean caseSensitive = Boolean.TRUE.equals(request.caseSensitive());
        Set<String> ignored = new HashSet<>();
        if (request.ignoreWords() != null) {
            for (String word : request.ignoreWords()) {
                ignored.add(foldWord(word, caseSensitive));
            }
        }
        Map<String, Integer> counts = new HashMap<>();
        for (String token : tokenize(request.text())) {
            String folded = foldWord(token, caseSensitive);
            if (!ignored.contains(folded)) {
                counts.merge(folded, 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            return new TextWordFrequencyResponse(0, 0, List.of());
        }
        int totalWords = counts.values().stream().mapToInt(Integer::intValue).sum();
        List<TextWordFrequencyResponse.WordCount> topWords = counts.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, Integer> entry) -> entry.getValue())
                        .reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(limit)
                .map(entry -> new TextWordFrequencyResponse.WordCount(entry.getKey(), entry.getValue()))
                .toList();
        return new TextWordFrequencyResponse(totalWords, counts.size(), topWords);
    }

    /** Fold a token or ignore word with {@link Locale#ROOT} lowercasing unless counting is case-sensitive. */
    private static String foldWord(String word, boolean caseSensitive) {
        return caseSensitive ? word : word.toLowerCase(Locale.ROOT);
    }

    /**
     * Fold the caller's {@code ignoreWords} into the set the token filter compares against, using the
     * same folding as the compared inputs ({@link Locale#ROOT} lowercasing unless
     * {@code caseSensitive} is {@code true}). An absent list yields an empty set, and an empty set
     * makes the filter a no-op, so a request without ignore words keeps the pre-change behaviour.
     */
    private static Set<String> ignoredTokens(List<String> ignoreWords, boolean caseSensitive) {
        if (ignoreWords == null || ignoreWords.isEmpty()) {
            return Set.of();
        }
        Set<String> ignored = new HashSet<>();
        for (String word : ignoreWords) {
            ignored.add(foldWord(word, caseSensitive));
        }
        return ignored;
    }

    /**
     * Drop every token that is an ignored word from one already-selected token list, keeping the
     * surviving tokens in their original order: {@code O(tokens)} and no regular expression, so there
     * is no backtracking surface. The tokens are already folded exactly like the ignore set (and, for
     * {@code regex}, are the pattern's matches), so the containment test is the whole matching rule;
     * a dropped token is removed rather than replaced, so the joined sequence simply no longer
     * contains it. Pure function of the arguments — no clock, no default locale, no iteration order in
     * the output path.
     */
    private static List<String> withoutIgnoredTokens(List<String> tokens, Set<String> ignoredFolded) {
        if (ignoredFolded.isEmpty()) {
            return tokens;
        }
        tokens.removeIf(ignoredFolded::contains);
        return tokens;
    }

    /**
     * Deterministic edit-distance comparison: {@code distance} is the code-point Levenshtein distance
     * between {@code left} and {@code right}, computed with a two-row dynamic programme
     * ({@code O(min(n, m))} memory, never an {@code n × m} table); {@code maxLength} is the longer of
     * the two compared code-point lengths and {@code similarity} is
     * {@code 1 - distance / maxLength} rounded to six decimals, so a journalled result always replays
     * exactly.
     *
     * <p>When {@code caseSensitive} is {@code false} or absent, both inputs are folded with
     * {@link Locale#ROOT} lowercasing <em>first</em>, so {@code "Hello"} and {@code "hello"} have
     * distance {@code 0} and are reported identical. Each raw input is bounded at
     * {@value #MAX_SIMILARITY_CODE_POINTS} code points and a longer one is rejected with
     * {@link IllegalArgumentException} <em>before</em> tokenization or any allocation, so the API
     * answers {@code 400 BAD_REQUEST} and the attempt is journalled as {@code FAILED}. The bound
     * applies to the caller's input, not to the tokenized sequence.</p>
     *
     * <p>The optional {@link TokenizerScheme tokenizer} then <em>selects</em> tokens from each
     * <em>folded</em> input (fold-then-tokenize: one {@code Locale#ROOT} fold, then one token scan), so
     * each scheme alone decides which code points survive and every non-matching code point is
     * discarded. {@code letter} — the default when {@code tokenizer} is absent or {@code null} — is
     * exactly {@link #tokenize(String)}: the maximal runs of
     * {@link Character#isLetterOrDigit(int) letter-or-digit} code points, joined by one {@code U+0020},
     * so punctuation, whitespace and symbols between runs are discarded instead of compared (and
     * {@code "ab-cd"} and {@code "abcd"} join to different numbers of tokens). The other schemes also
     * discard unmatched code points: {@code digit} keeps
     * digit runs, {@code alphanum} keeps alphanumeric runs and splits them where letters meet digits,
     * {@code whitespace} keeps non-whitespace runs and {@code regex} takes the non-empty matches of
     * {@code pattern}. Their surviving tokens are joined by a single {@code U+0020}, so a token-count
     * difference costs one extra edit; the joined strings are the code-point arrays fed to
     * {@link #levenshteinDistance}, no separator is ever configurable and an empty match contributes
     * nothing. Because the distance is then measured
     * over the joined tokens, the worst-case memory stays {@code 2 × 4001} ints (two texts of 2000
     * code points, every code point its own token): tokenization cannot grow the compared sequences.
     * A {@code regex} request without a {@code pattern} or with an invalid one is rejected with
     * {@link IllegalArgumentException} ({@code 400 BAD_REQUEST}); every {@code pattern} evaluation runs
     * under one request-scoped wall-clock budget — the configured {@code utiltools.text.regex-timeout-ms}
     * ceiling, tightened to {@code request.timeoutMs()} when that optional value is positive (a request
     * can only shorten the budget, never raise it) — and raises {@link RegexTimeoutException} reporting
     * the <em>effective</em> budget, not the configured one, when exhausted. Every other scheme reads no
     * clock, and no step
     * reads the default locale, so the output stays a pure function of the request.</p>
     *
     * <p>Optional {@code ignoreWords} entries are removed from <em>both</em> inputs after the
     * tokenizer has selected the tokens and before the distance is measured, using the same folding
     * as the inputs ({@link Locale#ROOT} lowercasing unless {@code caseSensitive} is {@code true}), so
     * two documents that share only filler words are compared on their meaningful words. Each entry
     * is matched against a whole token — never a substring of one — and an ignored token is dropped
     * rather than replaced, so the surviving tokens are still joined by one {@code U+0020}. Filtering
     * is skipped entirely when the request carries no ignore words, so the absent/none case is
     * byte-for-byte the pre-change behaviour.</p>
     */
    public TextSimilarityResponse similarity(TextSimilarityRequest request) {
        boolean caseSensitive = Boolean.TRUE.equals(request.caseSensitive());
        TokenizerScheme scheme = request.tokenizer() == null ? TokenizerScheme.LETTER : request.tokenizer();
        String left = request.left();
        String right = request.right();
        Set<String> ignored = ignoredTokens(request.ignoreWords(), caseSensitive);
        // Bound check on the raw inputs, before folding, tokenizing and before any matrix row is allocated.
        if (left.codePointCount(0, left.length()) > MAX_SIMILARITY_CODE_POINTS) {
            throw new IllegalArgumentException("left must be at most 2000 code points");
        }
        if (right.codePointCount(0, right.length()) > MAX_SIMILARITY_CODE_POINTS) {
            throw new IllegalArgumentException("right must be at most 2000 code points");
        }
        Pattern custom = scheme == TokenizerScheme.REGEX ? compileCustomPattern(request.pattern()) : null;
        // Effective budget: a request may tighten the configured ceiling, never raise it. Computed once
        // so both inputs share one deadline and one reported budget.
        int requestedTimeoutMs = request.timeoutMs() == null ? 0 : request.timeoutMs();
        int budgetMs = requestedTimeoutMs > 0 ? Math.min(requestedTimeoutMs, regexTimeoutMs) : regexTimeoutMs;
        long deadlineMs = scheme == TokenizerScheme.REGEX ? clock.millis() + budgetMs : 0L;
        int[] comparison = comparisonSequence(left, scheme, custom, caseSensitive, deadlineMs, budgetMs, ignored);
        int[] reference = comparisonSequence(right, scheme, custom, caseSensitive, deadlineMs, budgetMs, ignored);
        int distance = levenshteinDistance(comparison, reference);
        int maxLength = Math.max(comparison.length, reference.length);
        // Both inputs empty is unreachable through the API (@NotBlank) unless every word is ignored,
        // but never divide by zero.
        double similarity = maxLength == 0
                ? 1.0
                : Math.min(1.0, Math.max(0.0,
                        Math.round((1.0 - (double) distance / maxLength) * 1_000_000.0) / 1_000_000.0));
        return new TextSimilarityResponse(distance, maxLength, similarity, distance == 0, caseSensitive);
    }

    /**
     * Fold, tokenize, filter and join one similarity input into the code-point array the distance is
     * measured over. Folding happens first so the token scan and the pattern matcher both see the same
     * fold; ignored words are then removed from the selected tokens (a no-op when the request carries
     * none) and the join is by a single {@code U+0020}.
     */
    private int[] comparisonSequence(String raw, TokenizerScheme scheme, Pattern custom,
            boolean caseSensitive, long deadlineMs, int budgetMs, Set<String> ignoredFolded) {
        String folded = foldWord(raw, caseSensitive);
        List<String> tokens = schemeTokens(folded, scheme, custom, deadlineMs, budgetMs);
        return String.join(" ", withoutIgnoredTokens(tokens, ignoredFolded)).codePoints().toArray();
    }

    /**
     * Select the tokens one scheme keeps from already-folded text. Never returns {@code null} and never
     * a {@code null} element; a {@code regex} pattern is evaluated under a
     * {@link BudgetedCharSequence} so a catastrophic match cannot stall the request.
     */
    private List<String> schemeTokens(String folded, TokenizerScheme scheme, Pattern custom, long deadlineMs,
            int budgetMs) {
        if (scheme == TokenizerScheme.LETTER) {
            // The default scheme is exactly {@link #tokenize(String)}: maximal letter/digit runs, which
            // String.join below re-joins with one U+0020, so punctuation, whitespace and symbols between
            // runs are dropped rather than counted.
            return tokenize(folded);
        }
        if (scheme == TokenizerScheme.REGEX) {
            return regexTokens(new BudgetedCharSequence(folded, clock, deadlineMs, budgetMs), custom);
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentKind = 0;
        for (int index = 0; index < folded.length(); ) {
            int codePoint = folded.codePointAt(index);
            if (isSchemeToken(scheme, codePoint)) {
                int kind = tokenKind(scheme, codePoint);
                if (current.length() > 0 && kind != currentKind) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                currentKind = kind;
                current.appendCodePoint(codePoint);
            } else if (current.length() > 0) {
                tokens.add(current.toString());
                current.setLength(0);
            }
            index += Character.charCount(codePoint);
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * Code points a predefined scheme keeps; {@code letter} (the fixed {@link #tokenize(String)} runs) and
     * {@code regex} never reach this method.
     */
    private static boolean isSchemeToken(TokenizerScheme scheme, int codePoint) {
        return switch (scheme) {
            case ALPHANUM -> Character.isLetterOrDigit(codePoint);
            case DIGIT -> Character.isDigit(codePoint);
            case WHITESPACE -> !Character.isWhitespace(codePoint);
            case LETTER, REGEX -> false;
        };
    }

    /**
     * Run kind used to split {@code alphanum} runs: {@code 1} for a letter, {@code 2} for a digit and
     * {@code 0} for every scheme that does not split, so the split test never fires for them.
     */
    private static int tokenKind(TokenizerScheme scheme, int codePoint) {
        if (scheme != TokenizerScheme.ALPHANUM) {
            return 0;
        }
        return Character.isDigit(codePoint) ? 2 : 1;
    }

    /** The non-empty matches of {@code pattern}, in order; unmatched text is discarded. */
    private static List<String> regexTokens(CharSequence subject, Pattern pattern) {
        List<String> tokens = new ArrayList<>();
        Matcher matcher = pattern.matcher(subject);
        while (matcher.find()) {
            String match = matcher.group();
            if (!match.isEmpty()) {
                tokens.add(match);
            }
        }
        return tokens;
    }

    /** A {@code regex} request needs a compilable pattern; anything else is a caller error. */
    private static Pattern compileCustomPattern(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("pattern is required when tokenizer is 'regex'");
        }
        // Measured in UTF-16 code units, exactly like the retired ^[\s\S]{1,512}$ constraint, and
        // checked before compilation so a rejected pattern can never be echoed back in full.
        if (pattern.length() > 512) {
            throw new IllegalArgumentException("pattern must be 1..512 characters");
        }
        try {
            return Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(
                    "Invalid regex pattern '" + pattern + "': " + e.getDescription());
        }
    }

    /**
     * Two-row Levenshtein distance over code-point arrays: the shorter array is the column axis, so
     * the largest allocation is {@code 2 × (min(n, m) + 1)} ints. Comparing {@code int} code points
     * rather than {@code char} units is what makes a supplementary pair count as one edit.
     */
    private static int levenshteinDistance(int[] left, int[] right) {
        int[] shortSide = left.length <= right.length ? left : right;
        int[] longSide = left.length <= right.length ? right : left;
        int[] previous = new int[shortSide.length + 1];
        int[] current = new int[shortSide.length + 1];
        for (int column = 0; column <= shortSide.length; column++) {
            previous[column] = column;
        }
        for (int row = 1; row <= longSide.length; row++) {
            current[0] = row;
            int codePoint = longSide[row - 1];
            for (int column = 1; column <= shortSide.length; column++) {
                int substitution = previous[column - 1] + (shortSide[column - 1] == codePoint ? 0 : 1);
                current[column] = Math.min(substitution,
                        Math.min(previous[column] + 1, current[column - 1] + 1));
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[shortSide.length];
    }

    /**
     * Report the added, removed and changed tokens between the request's {@code left} and
     * {@code right} text — the per-change companion of {@link #similarity(TextSimilarityRequest)}, and
     * the text-diff half of the {@code POST /api/v1/utils/text/diff} contract (REQ-04).
     *
     * <p><b>Tokenization.</b> The selected scheme (default {@code letter}, the project's
     * letter/digit run tokenizer) is applied to the <em>raw</em> input, so every token keeps its true
     * offset: folding for the comparison happens per token ({@link Locale#ROOT} lowercasing unless
     * {@code caseSensitive} is {@code true}) and never shifts a position. {@code regex} matches are read
     * through a {@link BudgetedCharSequence}, so a catastrophic pattern answers
     * {@link RegexTimeoutException} instead of stalling the request.</p>
     *
     * <p><b>Algorithm.</b> The longest common subsequence of the two token lists yields the edit script
     * in left-to-right order — two script entries with the same folded token match, so a repeated word
     * is never reported as a change. Unchanged prefixes and suffixes are trimmed before the
     * ({@value #MAX_TEXT_DIFF_CELLS} cell bounded) table is allocated, which is what keeps ordinary
     * "one word edited inside a sentence" requests at a handful of cells. Inside one maximal run of
     * removals followed by one maximal run of additions the pairing is index-wise: the first removed
     * token with the first added token, and so on; a pair is {@code CHANGED}, a surplus removal is
     * {@code REMOVED} and a surplus addition is {@code ADDED}. Runs are therefore paired only with the
     * run that replaces them.</p>
     *
     * <p><b>Positions.</b> Each token carries a {@code line[L].token[T]} address ({@code L} counts
     * {@code U+000A} separators, {@code T} counts the scheme's tokens earlier on that line) and a
     * half-open code-point span into the request's own raw string, so a supplementary character counts
     * as one code point. A detail whose side is untouched carries {@code -1}-{@code -1} and a
     * {@code null} token.</p>
     *
     * <p><b>Result.</b> {@code added} and {@code removed} are immutable lists in discovery order and
     * {@code changed} is a {@link LinkedHashMap} keyed by {@code path}, all holding a full
     * {@link TextDiffDetail}; {@code summary} is {@code "<a> added, <r> removed, <c> changed"} and
     * {@code identical} is true iff nothing changed. Nothing here depends on the wall clock, the locale
     * or the audit trail, so replaying the journalled request reproduces the same
     * {@link TextDiffResponse} and replay reports {@code VERIFIED}.</p>
     *
     * @throws IllegalArgumentException when a side is longer than
     *         {@value #MAX_TEXT_DIFF_CODE_POINTS} code points (<em>"left must be at most 2000 code
     *         points"</em>), when the matrix would exceed {@value #MAX_TEXT_DIFF_CELLS} cells
     *         (<em>"text diff exceeds the 1000000-token-pair budget"</em>), when more than
     *         {@value #MAX_TEXT_DIFF_CHANGES} changes would be reported (<em>"diff must not contain more
     *         than 1000 changes"</em>), or when a {@code regex} request carries no compilable pattern
     * @throws RegexTimeoutException when a {@code regex} token evaluation exhausts its budget
     */
    public TextDiffResponse diff(TextDiffRequest request) {
        boolean caseSensitive = Boolean.TRUE.equals(request.caseSensitive());
        TokenizerScheme scheme = request.tokenizer() == null ? TokenizerScheme.LETTER : request.tokenizer();
        String left = request.left();
        String right = request.right();
        // Bound check on the raw inputs, before folding, tokenizing and before any matrix row is allocated.
        if (left.codePointCount(0, left.length()) > MAX_TEXT_DIFF_CODE_POINTS) {
            throw new IllegalArgumentException("left must be at most 2000 code points");
        }
        if (right.codePointCount(0, right.length()) > MAX_TEXT_DIFF_CODE_POINTS) {
            throw new IllegalArgumentException("right must be at most 2000 code points");
        }
        Pattern custom = scheme == TokenizerScheme.REGEX ? compileCustomPattern(request.pattern()) : null;
        // Effective budget: a request may tighten the configured ceiling, never raise it. Computed once
        // so both inputs share one deadline and one reported budget.
        int requestedTimeoutMs = request.timeoutMs() == null ? 0 : request.timeoutMs();
        int budgetMs = requestedTimeoutMs > 0 ? Math.min(requestedTimeoutMs, regexTimeoutMs) : regexTimeoutMs;
        long deadlineMs = scheme == TokenizerScheme.REGEX ? clock.millis() + budgetMs : 0L;
        List<DiffToken> leftTokens = diffTokens(left, scheme, custom, caseSensitive, deadlineMs, budgetMs);
        List<DiffToken> rightTokens = diffTokens(right, scheme, custom, caseSensitive, deadlineMs, budgetMs);

        int prefix = commonPrefixLength(leftTokens, rightTokens);
        int suffix = commonSuffixLength(leftTokens, rightTokens, prefix);
        List<DiffToken> leftMiddle = leftTokens.subList(prefix, leftTokens.size() - suffix);
        List<DiffToken> rightMiddle = rightTokens.subList(prefix, rightTokens.size() - suffix);
        List<EditStep> script = editScript(leftMiddle, rightMiddle);

        List<TextDiffDetail> added = new ArrayList<>();
        List<TextDiffDetail> removed = new ArrayList<>();
        Map<String, TextDiffDetail> changed = new LinkedHashMap<>();
        int reported = 0;
        int index = 0;
        while (index < script.size()) {
            if (script.get(index).kind() == STEP_MATCH) {
                index++;
                continue;
            }
            // One run of consecutive non-matching steps. The backtracking script may emit the
            // insertions of a substitution before its removal, so the run is split by kind first and
            // the two lists are then paired positionally: old item i against new item i.
            int runStart = index;
            while (index < script.size() && script.get(index).kind() != STEP_MATCH) {
                index++;
            }
            List<DiffToken> runRemovals = new ArrayList<>();
            List<DiffToken> runAdditions = new ArrayList<>();
            for (int step = runStart; step < index; step++) {
                EditStep edit = script.get(step);
                if (edit.kind() == STEP_REMOVE) {
                    runRemovals.add(leftMiddle.get(edit.leftIndex()));
                } else {
                    runAdditions.add(rightMiddle.get(edit.rightIndex()));
                }
            }
            int paired = Math.min(runRemovals.size(), runAdditions.size());
            for (int pair = 0; pair < paired; pair++) {
                reported = requireChangeSlot(reported);
                DiffToken oldToken = runRemovals.get(pair);
                changed.put(oldToken.path(), changedDetail(oldToken, runAdditions.get(pair)));
            }
            for (int surplus = paired; surplus < runRemovals.size(); surplus++) {
                reported = requireChangeSlot(reported);
                removed.add(removedDetail(runRemovals.get(surplus)));
            }
            for (int surplus = paired; surplus < runAdditions.size(); surplus++) {
                reported = requireChangeSlot(reported);
                added.add(addedDetail(runAdditions.get(surplus)));
            }
        }
        boolean identical = added.isEmpty() && removed.isEmpty() && changed.isEmpty();
        String summary = identical
                ? "No differences found"
                : added.size() + " added, " + removed.size() + " removed, " + changed.size() + " changed";
        return new TextDiffResponse(List.copyOf(added), List.copyOf(removed),
                Collections.unmodifiableMap(changed), summary, identical, caseSensitive);
    }

    /**
     * Report the non-empty matches of the request's {@code pattern} in its {@code text} — the
     * extraction counterpart of {@link #replace(TextReplaceRequest)} and the
     * {@code POST /api/v1/utils/text/matches} contract (REQ-03).
     *
     * <p><b>Case handling (D-1).</b> The input text is never rewritten: folding is not
     * length-preserving ({@code "İ"}), so folding first would drift every reported offset. When
     * {@code caseInsensitive} is {@code true} the pattern is compiled with
     * {@link Pattern#CASE_INSENSITIVE} <em>and</em> {@link Pattern#UNICODE_CASE}, so the fold happens
     * inside the matcher, is locale-independent by construction and still indexes the caller's own
     * characters. An absent or {@code false} flag means case-sensitive matching and is echoed as
     * {@code caseSensitive=true}.</p>
     *
     * <p><b>Budget (D-2).</b> The pattern is compiled before any deadline is taken, so a
     * non-compiling pattern is a {@code 400}, never a {@code 422}. The effective budget is
     * {@code timeoutMs} clamped to the configured {@code utiltools.text.regex-timeout-ms} ceiling (a
     * request may tighten, never raise it); one {@link BudgetedCharSequence} bounded by that deadline
     * wraps the whole scan, and an exhausted budget throws {@link RegexTimeoutException} carrying the
     * budget that actually applied.</p>
     *
     * <p><b>Result (D-3).</b> Zero-width matches are skipped — neither counted nor reported — so
     * {@code a*} over {@code "bbb"} reports {@code totalMatches = 0}. Every other match is counted, so
     * {@code totalMatches} is complete, while at most {@code limit} (default {@value
     * #DEFAULT_MATCH_LIMIT}) details are reported in matcher order with half-open code-point spans;
     * {@code truncated} is true iff the report was cut short. Nothing here depends on the wall clock,
     * the locale or the audit trail, so a journalled result replays exactly.</p>
     *
     * @throws IllegalArgumentException when the pattern does not compile (<em>"Invalid regex pattern
     *         '…': …"</em>), answered {@code 400 BAD_REQUEST}
     * @throws RegexTimeoutException when the regex evaluation exhausts its budget
     */
    public TextMatchResponse matches(TextMatchRequest request) {
        String text = request.text();
        boolean caseInsensitive = Boolean.TRUE.equals(request.caseInsensitive());
        Pattern compiled;
        try {
            compiled = Pattern.compile(request.pattern(),
                    caseInsensitive ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regex pattern '" + request.pattern()
                    + "': " + e.getDescription());
        }
        int limit = request.limit() == null ? DEFAULT_MATCH_LIMIT : request.limit();
        // Effective budget, computed once: it both bounds the scan and is what an expired budget reports.
        int requestedTimeoutMs = request.timeoutMs() == null ? 0 : request.timeoutMs();
        int budgetMs = requestedTimeoutMs > 0 ? Math.min(requestedTimeoutMs, regexTimeoutMs) : regexTimeoutMs;
        long deadlineMs = clock.millis() + budgetMs;
        Matcher matcher = compiled.matcher(new BudgetedCharSequence(text, clock, deadlineMs, budgetMs));
        List<TextMatchDetail> matches = new ArrayList<>();
        int totalMatches = 0;
        while (matcher.find()) {
            // A zero-width match selects no text: skipping it is what makes `a*` on "bbb" report
            // nothing, and it also guarantees the loop advances.
            if (matcher.start() == matcher.end()) {
                continue;
            }
            totalMatches++;
            if (matches.size() < limit) {
                int startCodePoint = text.codePointCount(0, matcher.start());
                int endCodePoint = startCodePoint + text.codePointCount(matcher.start(), matcher.end());
                matches.add(new TextMatchDetail(text.substring(matcher.start(), matcher.end()),
                        startCodePoint, endCodePoint));
            }
        }
        return new TextMatchResponse(List.copyOf(matches), totalMatches, totalMatches > matches.size(),
                !caseInsensitive);
    }

    /** One token of a diff input: its text, its folded comparison form, its span and its address. */
    private record DiffToken(String raw, String folded, int startCodePoint, int endCodePoint, int line,
            int tokenIndex) {

        /** Structural address of this token, {@code line[L].token[T]}, both indexes zero-based. */
        String path() {
            return "line[" + line + "].token[" + tokenIndex + "]";
        }
    }

    /** One entry of the edit script: {@code STEP_MATCH}, {@code STEP_REMOVE} or {@code STEP_ADD}. */
    private record EditStep(byte kind, int leftIndex, int rightIndex) {
    }

    private static final byte STEP_MATCH = 0;

    private static final byte STEP_REMOVE = 1;

    private static final byte STEP_ADD = 2;

    /**
     * Tokenize one diff side into {@link DiffToken}s without folding the text itself, so every reported
     * position is a position in the caller's string. Line and per-line token counters are advanced over
     * the gaps and the token bodies in order, which is why the address of a token is the same whether
     * the {@code U+000A} it follows sits inside the previous token or between two tokens.
     */
    private List<DiffToken> diffTokens(String raw, TokenizerScheme scheme, Pattern custom, boolean caseSensitive,
            long deadlineMs, int budgetMs) {
        List<int[]> ranges = scheme == TokenizerScheme.REGEX
                ? regexTokenRanges(new BudgetedCharSequence(raw, clock, deadlineMs, budgetMs), custom)
                : schemeTokenRanges(raw, scheme);
        List<DiffToken> tokens = new ArrayList<>(ranges.size());
        int line = 0;
        int tokenIndexInLine = 0;
        int charCursor = 0;
        int codePointCursor = 0;
        for (int[] range : ranges) {
            int charStart = range[0];
            int charEnd = range[1];
            for (int index = charCursor; index < charStart; index++) {
                if (raw.charAt(index) == '\n') {
                    line++;
                    tokenIndexInLine = 0;
                }
            }
            int startCodePoint = codePointCursor + raw.codePointCount(charCursor, charStart);
            String token = raw.substring(charStart, charEnd);
            tokens.add(new DiffToken(token, foldWord(token, caseSensitive), startCodePoint,
                    startCodePoint + raw.codePointCount(charStart, charEnd), line, tokenIndexInLine));
            tokenIndexInLine++;
            for (int index = charStart; index < charEnd; index++) {
                if (raw.charAt(index) == '\n') {
                    line++;
                    tokenIndexInLine = 0;
                }
            }
            charCursor = charEnd;
            codePointCursor = tokens.get(tokens.size() - 1).endCodePoint();
        }
        return tokens;
    }

    /**
     * Char ranges of the tokens one predefined scheme keeps, in ascending order and never overlapping.
     * Unlike {@link #schemeTokens} this walks the raw text, so the ranges are usable offsets into the
     * caller's string; {@code letter} keeps the same letter/digit runs {@link #tokenize(String)} keeps.
     */
    private static List<int[]> schemeTokenRanges(String raw, TokenizerScheme scheme) {
        List<int[]> ranges = new ArrayList<>();
        int start = -1;
        int currentKind = 0;
        for (int index = 0; index < raw.length(); ) {
            int codePoint = raw.codePointAt(index);
            if (isDiffSchemeToken(scheme, codePoint)) {
                int kind = tokenKind(scheme, codePoint);
                if (start >= 0 && kind != currentKind) {
                    ranges.add(new int[] {start, index});
                    start = -1;
                }
                if (start < 0) {
                    start = index;
                }
                currentKind = kind;
            } else if (start >= 0) {
                ranges.add(new int[] {start, index});
                start = -1;
            }
            index += Character.charCount(codePoint);
        }
        if (start >= 0) {
            ranges.add(new int[] {start, raw.length()});
        }
        return ranges;
    }

    /**
     * Code points a predefined scheme keeps in the raw-text scan. {@code letter} is included here (it
     * keeps letter/digit runs) whereas {@link #isSchemeToken} returns false for it because that method
     * serves {@link #schemeTokens}, which handles {@code letter} with {@link #tokenize(String)}.
     */
    private static boolean isDiffSchemeToken(TokenizerScheme scheme, int codePoint) {
        return switch (scheme) {
            case LETTER, ALPHANUM -> Character.isLetterOrDigit(codePoint);
            case DIGIT -> Character.isDigit(codePoint);
            case WHITESPACE -> !Character.isWhitespace(codePoint);
            case REGEX -> false;
        };
    }

    /** Char ranges of the non-empty regex matches of {@code pattern}; the match order is ascending. */
    private static List<int[]> regexTokenRanges(CharSequence subject, Pattern pattern) {
        List<int[]> ranges = new ArrayList<>();
        Matcher matcher = pattern.matcher(subject);
        while (matcher.find()) {
            if (matcher.end() > matcher.start()) {
                ranges.add(new int[] {matcher.start(), matcher.end()});
            }
        }
        return ranges;
    }

    /** Length of the longest run of folded-equal tokens both sides start with. */
    private static int commonPrefixLength(List<DiffToken> left, List<DiffToken> right) {
        int limit = Math.min(left.size(), right.size());
        int prefix = 0;
        while (prefix < limit && left.get(prefix).folded().equals(right.get(prefix).folded())) {
            prefix++;
        }
        return prefix;
    }

    /** Length of the longest run of folded-equal tokens both sides end with, ignoring the prefix. */
    private static int commonSuffixLength(List<DiffToken> left, List<DiffToken> right, int prefix) {
        int limit = Math.min(left.size() - prefix, right.size() - prefix);
        int suffix = 0;
        while (suffix < limit
                && left.get(left.size() - 1 - suffix).folded()
                        .equals(right.get(right.size() - 1 - suffix).folded())) {
            suffix++;
        }
        return suffix;
    }

    /**
     * Longest-common-subsequence edit script of two token lists, in left-to-right order. One byte per
     * cell records the backtracking direction and two int rows carry the lengths, so the allocation is
     * {@code (n + 1) × (m + 1)} bytes plus {@code 2 × (m + 1)} ints — bounded up front by
     * {@link #MAX_TEXT_DIFF_CELLS}, checked before a single row is allocated.
     *
     * @throws IllegalArgumentException when the matrix would exceed the cell budget
     */
    private static List<EditStep> editScript(List<DiffToken> left, List<DiffToken> right) {
        int rows = left.size();
        int columns = right.size();
        int width = columns + 1;
        long cells = (long) (rows + 1) * width;
        if (cells > MAX_TEXT_DIFF_CELLS) {
            throw new IllegalArgumentException(
                    "text diff exceeds the " + MAX_TEXT_DIFF_CELLS + "-token-pair budget");
        }
        byte[] direction = new byte[(int) cells];
        int[] previous = new int[width];
        int[] current = new int[width];
        for (int row = 1; row <= rows; row++) {
            current[0] = 0;
            String token = left.get(row - 1).folded();
            for (int column = 1; column <= columns; column++) {
                if (token.equals(right.get(column - 1).folded())) {
                    current[column] = previous[column - 1] + 1;
                    direction[row * width + column] = STEP_MATCH;
                } else if (previous[column] >= current[column - 1]) {
                    current[column] = previous[column];
                    direction[row * width + column] = STEP_REMOVE;
                } else {
                    current[column] = current[column - 1];
                    direction[row * width + column] = STEP_ADD;
                }
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        List<EditStep> reversed = new ArrayList<>();
        int row = rows;
        int column = columns;
        while (row > 0 || column > 0) {
            byte step = direction[row * width + column];
            if (row > 0 && column > 0 && step == STEP_MATCH) {
                reversed.add(new EditStep(STEP_MATCH, row - 1, column - 1));
                row--;
                column--;
            } else if (row > 0 && (column == 0 || step == STEP_REMOVE)) {
                reversed.add(new EditStep(STEP_REMOVE, row - 1, -1));
                row--;
            } else {
                reversed.add(new EditStep(STEP_ADD, -1, column - 1));
                column--;
            }
        }
        Collections.reverse(reversed);
        return reversed;
    }

    /** Count one more reported change, failing before the {@value #MAX_TEXT_DIFF_CHANGES}th is emitted. */
    private static int requireChangeSlot(int reported) {
        if (reported >= MAX_TEXT_DIFF_CHANGES) {
            throw new IllegalArgumentException(
                    "diff must not contain more than " + MAX_TEXT_DIFF_CHANGES + " changes");
        }
        return reported + 1;
    }

    /** An {@code ADDED} detail: a token that exists only in {@code right}. */
    private static TextDiffDetail addedDetail(DiffToken token) {
        return new TextDiffDetail(token.path(), TextDiffDetail.ADDED, null, token.raw(),
                -1, -1, token.startCodePoint(), token.endCodePoint());
    }

    /** A {@code REMOVED} detail: a token that exists only in {@code left}. */
    private static TextDiffDetail removedDetail(DiffToken token) {
        return new TextDiffDetail(token.path(), TextDiffDetail.REMOVED, token.raw(), null,
                token.startCodePoint(), token.endCodePoint(), -1, -1);
    }

    /** A {@code CHANGED} detail: both tokens and both spans, addressed by the {@code left} token. */
    private static TextDiffDetail changedDetail(DiffToken oldToken, DiffToken newToken) {
        return new TextDiffDetail(oldToken.path(), TextDiffDetail.CHANGED, oldToken.raw(), newToken.raw(),
                oldToken.startCodePoint(), oldToken.endCodePoint(),
                newToken.startCodePoint(), newToken.endCodePoint());
    }

    public TextTruncateResponse truncate(TextTruncateRequest request) {
        String text = request.text();
        // Bound check on the raw input, before the code-point array of the whole text is allocated and
        // above the early return, so a caller that bypasses bean validation cannot serve an
        // out-of-contract text by also supplying a huge maxLength.
        if (text != null && text.codePointCount(0, text.length()) > MAX_TRUNCATE_CODE_POINTS) {
            throw new IllegalArgumentException("text must be at most 1000000 code points");
        }
        int total = text.codePointCount(0, text.length());
        int maxLength = request.maxLength();
        if (total <= maxLength) {
            return new TextTruncateResponse(text, false, total, total);
        }
        // A null ellipsis defaults to the single code point "…"; an empty one means no marker.
        String marker = request.ellipsis() == null ? "…" : request.ellipsis();
        int markerLength = marker.codePointCount(0, marker.length());
        if (maxLength <= markerLength) {
            // Content would remain after step 2, so the result could not hold any content: it would
            // exceed maxLength or consist of nothing but the marker.
            throw new IllegalArgumentException(
                    "maxLength must exceed the ellipsis length so the truncated result can contain content");
        }
        int available = maxLength - markerLength;
        // Whole-code-point slicing by construction: a code-point array slice can never split a
        // surrogate pair, and cut + markerLength <= maxLength keeps the result within the bound.
        int[] codePoints = text.codePoints().toArray();
        int cut = wordBoundaryCut(codePoints, available, Boolean.TRUE.equals(request.wordBoundary()));
        String result = new String(codePoints, 0, cut) + marker;
        return new TextTruncateResponse(result, true, total, result.codePointCount(0, result.length()));
    }

    /**
     * Index just past the prefix to keep. A hard cut at {@code available} unless word-boundary
     * mode finds the last whitespace code point at or before the limit; the trailing whitespace of
     * that cut is trimmed, and when no whitespace fits or the boundary cut would be empty the hard
     * cut is used instead.
     */
    private static int wordBoundaryCut(int[] codePoints, int available, boolean wordBoundary) {
        if (!wordBoundary) {
            return available;
        }
        int boundary = -1;
        for (int index = available - 1; index >= 0; index--) {
            if (Character.isWhitespace(codePoints[index])) {
                boundary = index;
                break;
            }
        }
        int cut = boundary + 1;
        while (cut > 0 && Character.isWhitespace(codePoints[cut - 1])) {
            cut--;
        }
        return cut > 0 ? cut : available;
    }

    /**
     * Reflows {@code text} into lines of at most {@code maxLineLength} <em>code points</em>.
     *
     * <p>{@link Character#isWhitespace(int)} code points are the only separators: a run of them
     * collapses to a single U+0020 between two words on the same line, output lines are joined with
     * a single U+000A, and a text that begins or ends with whitespace loses it. U+00A0 and U+2007 are
     * not {@code isWhitespace}, so they stay inside a token and never break a line.</p>
     *
     * <p>A token longer than {@code maxLineLength} is emitted intact on a line of its own when
     * {@code breakLongWords} is false; when it is true the token is hard-chunked at code-point
     * boundaries (never inside a surrogate pair) and never shares a line with a preceding word. The
     * result is bounded at {@link #MAX_RESULT_CHARS} code points, checked before every append.</p>
     *
     * <p>Pure and deterministic: nothing here reads a clock, a locale, a regex engine or a random
     * source, so a journalled result always replays exactly.</p>
     */
    public TextWrapResponse wrap(TextWrapRequest request) {
        String text = request.text();
        // Ordered guards first: an out-of-contract text is refused before its code-point array is
        // allocated, so a caller that bypasses bean validation cannot allocate past the bound.
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (text.codePointCount(0, text.length()) > MAX_WRAP_CODE_POINTS) {
            throw new IllegalArgumentException("text must be at most 1000000 code points");
        }
        Integer requestedLineLength = request.maxLineLength();
        if (requestedLineLength == null || requestedLineLength < 1 || requestedLineLength > MAX_WRAP_LINE_LENGTH) {
            throw new IllegalArgumentException("maxLineLength must be 1..1000000");
        }
        int maxLineLength = requestedLineLength;
        // A nullable Boolean is never unboxed blindly: absent or null means "keep long words intact".
        boolean breakLongWords = Boolean.TRUE.equals(request.breakLongWords());

        int[] codePoints = text.codePoints().toArray();
        StringBuilder result = new StringBuilder();
        long built = 0;
        int currentLineLength = 0;
        int lineCount = 0;
        int longestLineLength = 0;

        int index = 0;
        while (index < codePoints.length) {
            while (index < codePoints.length && Character.isWhitespace(codePoints[index])) {
                index++;
            }
            if (index >= codePoints.length) {
                break;
            }
            int tokenStart = index;
            while (index < codePoints.length && !Character.isWhitespace(codePoints[index])) {
                index++;
            }
            int tokenLength = index - tokenStart;
            boolean overlong = tokenLength > maxLineLength;

            if (currentLineLength > 0) {
                boolean fits = !(breakLongWords && overlong)
                        && currentLineLength + 1 + tokenLength <= maxLineLength;
                if (fits) {
                    built = appendWord(result, built, codePoints, tokenStart, tokenLength);
                    currentLineLength += 1 + tokenLength;
                    continue;
                }
                // The token does not fit: close the current line, then let the token open the next
                // one, so an overlong token never shares a line with a preceding word.
                lineCount++;
                longestLineLength = Math.max(longestLineLength, currentLineLength);
                currentLineLength = 0;
            }

            if (breakLongWords && overlong) {
                int offset = tokenStart;
                int remaining = tokenLength;
                while (remaining > 0) {
                    int chunk = Math.min(remaining, maxLineLength);
                    built = appendLine(result, built, codePoints, offset, chunk);
                    currentLineLength = chunk;
                    offset += chunk;
                    remaining -= chunk;
                    if (remaining > 0) {
                        lineCount++;
                        longestLineLength = Math.max(longestLineLength, currentLineLength);
                        currentLineLength = 0;
                    }
                }
            } else {
                built = appendLine(result, built, codePoints, tokenStart, tokenLength);
                currentLineLength = tokenLength;
            }
        }
        if (currentLineLength > 0) {
            lineCount++;
            longestLineLength = Math.max(longestLineLength, currentLineLength);
        }

        String wrapped = result.toString();
        return new TextWrapResponse(wrapped, lineCount, longestLineLength,
                !wrapped.equals(text), wrapped.codePointCount(0, wrapped.length()));
    }

    /**
     * REQ-03: applies one line-oriented operation to a text block and reports what it changed.
     *
     * <p>The block is first normalized to U+000A line breaks ({@code "\r\n"} before a lone
     * {@code '\r'}, so a CRLF is one break and never two), then split with a {@code -1} limit so a
     * trailing break stays a trailing empty line: {@code "a\nb\n"} is three input lines and
     * {@code "a\nb"} two. Exactly one operation runs over those lines, and the survivors are joined
     * with a single U+000A:</p>
     *
     * <ul>
     *   <li>{@code TRIM} replaces every line with its {@link String#strip()} form.</li>
     *   <li>{@code REMOVE_EMPTY} drops every line whose stripped form is empty, keeping the remaining
     *       lines verbatim.</li>
     *   <li>{@code DEDUPE} keeps the first occurrence of each line, comparing the
     *       {@code Locale.ROOT}-lowercased form unless {@code caseSensitive} is {@code true}, and
     *       keeps the first occurrence's original text.</li>
     *   <li>{@code SORT_ASC} / {@code SORT_DESC} sort by the same fold with a stable sort, so lines
     *       with equal keys keep their input order and are emitted with their original text.</li>
     * </ul>
     *
     * <p>The operations do not compose: {@code removedEmptyLines} is {@code 0} outside
     * {@code REMOVE_EMPTY} and {@code removedDuplicates} is {@code 0} outside {@code DEDUPE}. The
     * joined result is bounded at {@link #MAX_RESULT_CHARS} characters (UTF-16 units) and is refused
     * with {@code 400 BAD_REQUEST} before the string is allocated.</p>
     *
     * <p>Pure and deterministic: nothing here reads a clock, the default locale, a regex engine or a
     * random source, so a journalled result always replays exactly.</p>
     */
    public TextLinesResponse lines(TextLinesRequest request) {
        String text = request.text();
        // Ordered guards first: an out-of-contract text is refused before its line array is allocated,
        // so a caller that bypasses bean validation cannot allocate past the bound.
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (text.codePointCount(0, text.length()) > MAX_TEXT_LINES_CODE_POINTS) {
            throw new IllegalArgumentException("text must be at most 1000000 code points");
        }
        String requestedOperation = request.operation();
        String operation = requestedOperation == null ? "" : requestedOperation.trim().toUpperCase(Locale.ROOT);
        switch (operation) {
            case LINES_TRIM, LINES_REMOVE_EMPTY, LINES_DEDUPE, LINES_SORT_ASC, LINES_SORT_DESC -> {
                // Accepted: the closed set of line operations.
            }
            default -> throw new IllegalArgumentException("Unsupported operation: '" + requestedOperation
                    + "'. Allowed values: " + ALLOWED_LINE_OPERATIONS);
        }
        // A nullable Boolean is never unboxed blindly: absent or null means case-insensitive.
        boolean caseSensitive = Boolean.TRUE.equals(request.caseSensitive());

        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] parts = normalized.split("\n", -1);
        int inputLineCount = parts.length;

        List<String> lines = new ArrayList<>(parts.length);
        int removedEmptyLines = 0;
        int removedDuplicates = 0;
        switch (operation) {
            case LINES_TRIM -> {
                for (String part : parts) {
                    lines.add(part.strip());
                }
            }
            case LINES_REMOVE_EMPTY -> {
                for (String part : parts) {
                    if (part.strip().isEmpty()) {
                        removedEmptyLines++;
                    } else {
                        lines.add(part);
                    }
                }
            }
            case LINES_DEDUPE -> {
                Set<String> seen = new HashSet<>();
                for (String part : parts) {
                    if (seen.add(linesKey(part, caseSensitive))) {
                        lines.add(part);
                    } else {
                        removedDuplicates++;
                    }
                }
            }
            case LINES_SORT_ASC -> {
                Collections.addAll(lines, parts);
                lines.sort(Comparator.comparing((String line) -> linesKey(line, caseSensitive)));
            }
            case LINES_SORT_DESC -> {
                Collections.addAll(lines, parts);
                lines.sort(Comparator.comparing((String line) -> linesKey(line, caseSensitive)).reversed());
            }
            default -> throw new IllegalStateException("unreachable operation: " + operation);
        }

        long resultLength = 0;
        for (int index = 0; index < lines.size(); index++) {
            resultLength += lines.get(index).length() + (index == 0 ? 0 : 1);
        }
        if (resultLength > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("text-lines result exceeds 1000000 characters");
        }
        String result = String.join("\n", lines);
        return new TextLinesResponse(operation, result, inputLineCount, lines.size(), removedEmptyLines,
                removedDuplicates, !result.equals(text), result.codePointCount(0, result.length()));
    }

    /**
     * REQ-03: aligns a text to a target width, counted in <em>code points</em> and never in UTF-16
     * units.
     *
     * <p>{@code LEFT} appends the padding, {@code RIGHT} prepends it, and {@code CENTER} splits the
     * total with the extra pad character on the right (an odd {@code paddingAdded} therefore yields
     * one more pad character on the right than on the left). Because the pad character is exactly one
     * well-formed code point, {@link String#repeat(int)} can never split a surrogate pair, so the
     * result stays well-formed even for an astral pad character.</p>
     *
     * <p>A text already at least {@code targetLength} code points is returned verbatim with
     * {@code paddingAdded = 0} and {@code changed = false}: the fast path allocates nothing and skips
     * the result bound, so a 1000000-code-point astral input (2000000 UTF-16 units) is legal once it
     * already meets the width. Otherwise the padded result is bounded at {@link #MAX_RESULT_CHARS}
     * characters (UTF-16 units) and refused with {@code 400 BAD_REQUEST} <em>before</em> it is
     * allocated.</p>
     *
     * <p>The guards are ordered exactly like {@link #lines(TextLinesRequest)}: the out-of-contract
     * text is refused before any result string is built, so a caller that bypasses bean validation
     * cannot allocate past the bound. The U+0020 default is resolved here rather than in the DTO,
     * which is what lets a journalled request with a null {@code padCharacter} replay byte-identically.
     * Pure and deterministic: no clock, no regex, no shared mutable state.</p>
     */
    public TextPadResponse pad(TextPadRequest request) {
        String text = request.text();
        // Ordered guards first: an out-of-contract text is refused before its result is allocated.
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (text.codePointCount(0, text.length()) > MAX_TEXT_PAD_CODE_POINTS) {
            throw new IllegalArgumentException("text must be at most 1000000 code points");
        }
        Integer requestedLength = request.targetLength();
        if (requestedLength == null || requestedLength < 1 || requestedLength > 1_000_000) {
            throw new IllegalArgumentException("targetLength must be between 1 and 1000000");
        }
        String requestedAlignment = request.alignment();
        String alignment = requestedAlignment == null ? "" : requestedAlignment.trim().toUpperCase(Locale.ROOT);
        switch (alignment) {
            case PAD_LEFT, PAD_RIGHT, PAD_CENTER -> {
                // Accepted: the closed set of alignments.
            }
            default -> throw new IllegalArgumentException("Unsupported alignment: '" + requestedAlignment
                    + "'. Allowed values: " + ALLOWED_ALIGNMENTS);
        }
        String pad = request.padCharacter() == null ? DEFAULT_PAD_CHARACTER : request.padCharacter();
        if (!isSingleWellFormedCodePoint(pad)) {
            throw new IllegalArgumentException("padCharacter must be exactly one code point");
        }

        int targetLength = requestedLength;
        int textCodePoints = text.codePointCount(0, text.length());
        int paddingAdded = Math.max(0, targetLength - textCodePoints);
        if (paddingAdded == 0) {
            // Unchanged fast path: no allocation, no result-bound check.
            return new TextPadResponse(text, alignment, 0, false, textCodePoints);
        }
        long resultUnits = (long) text.length() + (long) paddingAdded * pad.length();
        if (resultUnits > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("padded result exceeds 1000000 characters");
        }
        String result = switch (alignment) {
            case PAD_RIGHT -> pad.repeat(paddingAdded) + text;
            case PAD_CENTER -> {
                int left = paddingAdded / 2;
                int right = paddingAdded - left;
                yield pad.repeat(left) + text + pad.repeat(right);
            }
            default -> text + pad.repeat(paddingAdded);
        };
        return new TextPadResponse(result, alignment, paddingAdded, true, result.codePointCount(0, result.length()));
    }

    /** {@code true} for a single, well-formed Unicode code point (no lone surrogate, no empty value). */
    private static boolean isSingleWellFormedCodePoint(String value) {
        if (value.codePointCount(0, value.length()) != 1) {
            return false;
        }
        if (value.length() == 1) {
            return !Character.isSurrogate(value.charAt(0));
        }
        return Character.isSurrogatePair(value.charAt(0), value.charAt(1));
    }

    /** The comparison key of a line: its {@code Locale.ROOT} lower-case form unless case-sensitive. */
    private static String linesKey(String line, boolean caseSensitive) {
        return caseSensitive ? line : line.toLowerCase(Locale.ROOT);
    }

    private static long appendLine(StringBuilder result, long built, int[] codePoints, int start, int length) {
        long separator = built == 0 ? 0 : 1;
        if (built + separator + length > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("wrapped result exceeds 1000000 characters");
        }
        if (separator == 1) {
            result.append('\n');
        }
        result.append(new String(codePoints, start, length));
        return built + separator + length;
    }

    private static long appendWord(StringBuilder result, long built, int[] codePoints, int start, int length) {
        if (built + 1 + length > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("wrapped result exceeds 1000000 characters");
        }
        result.append(' ').append(new String(codePoints, start, length));
        return built + 1 + length;
    }

    /** Maximal runs of {@link Character#isLetterOrDigit(int)} code points. */
    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            if (Character.isLetterOrDigit(codePoint)) {
                current.appendCodePoint(codePoint);
            } else if (current.length() > 0) {
                tokens.add(current.toString());
                current.setLength(0);
            }
            index += Character.charCount(codePoint);
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static int countSentences(String text) {
        int sentences = 0;
        for (String segment : SENTENCE_SEPARATORS.split(text, -1)) {
            if (!segment.isBlank()) {
                sentences++;
            }
        }
        return sentences;
    }

    private static String joinTransformed(String text, String separator,
                                          java.util.function.UnaryOperator<String> mapper) {
        List<String> parts = new ArrayList<>();
        for (String token : tokenize(text)) {
            parts.add(mapper.apply(token));
        }
        return String.join(separator, parts);
    }

    private static String camelCase(String text) {
        List<String> tokens = tokenize(text);
        if (tokens.isEmpty()) {
            return "";
        }
        StringBuilder result = new StringBuilder(lowerCase(tokens.get(0)));
        for (int index = 1; index < tokens.size(); index++) {
            result.append(capitalizeFirst(tokens.get(index)));
        }
        return result.toString();
    }

    private static String slug(String text) {
        List<String> parts = new ArrayList<>();
        for (String token : tokenize(text)) {
            String ascii = stripDiacritics(lowerCase(token));
            if (!ascii.isEmpty()) {
                parts.add(ascii);
            }
        }
        return String.join("-", parts);
    }

    private static String stripDiacritics(String token) {
        String decomposed = Normalizer.normalize(token, Normalizer.Form.NFD);
        StringBuilder stripped = new StringBuilder();
        for (int index = 0; index < decomposed.length(); ) {
            int codePoint = decomposed.codePointAt(index);
            if (!isCombiningMark(codePoint)) {
                stripped.appendCodePoint(codePoint);
            }
            index += Character.charCount(codePoint);
        }
        return stripped.toString();
    }

    private static boolean isCombiningMark(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    private static String titleCase(String token) {
        return capitalizeFirst(token);
    }

    private static String capitalizeFirst(String token) {
        if (token.isEmpty()) {
            return token;
        }
        int first = token.codePointAt(0);
        int rest = Character.charCount(first);
        return new String(Character.toChars(first)).toUpperCase(Locale.ROOT)
                + token.substring(rest).toLowerCase(Locale.ROOT);
    }

    private static String lowerCase(String token) {
        return token.toLowerCase(Locale.ROOT);
    }

    /**
     * Sentence case: the first letter of each sentence is upper-cased, every other letter in that
     * sentence is lower-cased, and every non-letter is copied through unchanged. A sentence ends at
     * each {@link #SENTENCE_SEPARATORS} match; word boundaries use the same predicate as
     * {@link #tokenize(String)}. Locale.ROOT only, so a journalled result always replays exactly.
     */
    private static String sentenceCase(String text) {
        StringBuilder result = new StringBuilder(text.length());
        Matcher separators = SENTENCE_SEPARATORS.matcher(text);
        boolean newSentence = true;
        int cursor = 0;
        while (true) {
            boolean found = separators.find();
            int end = found ? separators.start() : text.length();
            newSentence = appendSentenceSegment(result, text.substring(cursor, end), newSentence);
            if (!found) {
                return result.toString();
            }
            result.append(text, separators.start(), separators.end());
            newSentence = true;
            cursor = separators.end();
        }
    }

    /**
     * Reverses the input code point by code point so multi-byte characters (e.g. emoji) stay
     * intact instead of having their UTF-16 surrogate halves swapped. Locale.ROOT only, so a
     * journalled result always replays exactly.
     */
    private static String reverseByCodePoints(String text) {
        int[] codePoints = text.codePoints().toArray();
        StringBuilder reversed = new StringBuilder(text.length());
        for (int i = codePoints.length - 1; i >= 0; i--) {
            reversed.appendCodePoint(codePoints[i]);
        }
        return reversed.toString();
    }

    /**
     * Inverts the case of every lower- or upper-case code point; all other code points
     * (digits, punctuation, symbols, uncased letters, title-case code points, emoji) are
     * copied through in place. Character-level mapping only, so the result never depends
     * on the default locale and a journalled result always replays identically.
     */
    private static String toggleCase(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isUpperCase(cp)) {
                out.appendCodePoint(Character.toLowerCase(cp));
            } else if (Character.isLowerCase(cp)) {
                out.appendCodePoint(Character.toUpperCase(cp));
            } else {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    /** Copies one separator-free segment, upper-casing its first letter/digit when starting a sentence. */
    private static boolean appendSentenceSegment(StringBuilder result, String segment, boolean startSentence) {
        boolean newSentence = startSentence;
        for (int index = 0; index < segment.length(); ) {
            int codePoint = segment.codePointAt(index);
            String character = new String(Character.toChars(codePoint));
            if (Character.isLetterOrDigit(codePoint)) {
                result.append(newSentence ? character.toUpperCase(Locale.ROOT) : character.toLowerCase(Locale.ROOT));
                newSentence = false;
            } else {
                result.append(character);
            }
            index += Character.charCount(codePoint);
        }
        return newSentence;
    }
}
