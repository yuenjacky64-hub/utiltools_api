package com.example.utiltools.text.controller;

import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.text.dto.TextDiffRequest;
import com.example.utiltools.text.dto.TextDiffResponse;
import com.example.utiltools.text.dto.TextHtmlEntitiesRequest;
import com.example.utiltools.text.dto.TextHtmlEntitiesResponse;
import com.example.utiltools.text.dto.TextLinesRequest;
import com.example.utiltools.text.dto.TextLinesResponse;
import com.example.utiltools.text.dto.TextMatchRequest;
import com.example.utiltools.text.dto.TextMatchResponse;
import com.example.utiltools.text.dto.TextReplaceRequest;
import com.example.utiltools.text.dto.TextReplaceResponse;
import com.example.utiltools.text.dto.TextNormalizeRequest;
import com.example.utiltools.text.dto.TextNormalizeResponse;
import com.example.utiltools.text.dto.TextPadRequest;
import com.example.utiltools.text.dto.TextPadResponse;
import com.example.utiltools.text.dto.TextSimilarityRequest;
import com.example.utiltools.text.dto.TextSimilarityResponse;
import com.example.utiltools.text.dto.TextStatsRequest;
import com.example.utiltools.text.dto.TextStatsResponse;
import com.example.utiltools.text.dto.TextTransformRequest;
import com.example.utiltools.text.dto.TextTransformResponse;
import com.example.utiltools.text.dto.TextTruncateRequest;
import com.example.utiltools.text.dto.TextTruncateResponse;
import com.example.utiltools.text.dto.TextWrapRequest;
import com.example.utiltools.text.dto.TextWrapResponse;
import com.example.utiltools.text.dto.TextWordFrequencyRequest;
import com.example.utiltools.text.dto.TextWordFrequencyResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/utils/text")
@Tag(name = "Text Transformation & Statistics Utility", description = "Endpoints for deterministic case/format conversion, find-and-replace, HTML entity coding and text statistics")
public class TextController {

    private final AuditedOperations auditedOperations;

    public TextController(AuditedOperations auditedOperations) {
        this.auditedOperations = auditedOperations;
    }

    @PostMapping("/transform")
    @Operation(summary = "Transform text case and format",
            description = "Applies one deterministic operation to the supplied text: UPPER, LOWER, TITLE, CAMEL, SNAKE, KEBAB, SLUG, SENTENCE_CASE, REVERSE or TOGGLE_CASE. "
                    + "The response echoes the normalised operation plus the result, whether it changed, and the code-point length of the result. "
                    + "A transformed result that would exceed the 1000000-character bound is rejected with "
                    + "400 BAD_REQUEST and message 'transformed result exceeds 1000000 characters'. "
                    + "Every call is journalled as TEXT_TRANSFORM and can be replayed.")
    public ApiResponse<TextTransformResponse> transform(@Valid @RequestBody TextTransformRequest request) {
        TextTransformResponse result = auditedOperations.transform(request);
        return ApiResponse.success(result, "Text transformed successfully");
    }

    @PostMapping("/normalize")
    @Operation(summary = "Normalize Unicode text (NFC, NFD, NFKC, NFKD)",
            description = "Applies java.text.Normalizer to the supplied text using the requested normalization form "
                    + "(matched case-insensitively). The response echoes the form upper-cased plus the result, whether it "
                    + "changed, and the code-point length of the result. A normalized result that would exceed the "
                    + "1000000-character bound is rejected with 400 BAD_REQUEST. Every call is journalled as "
                    + "TEXT_NORMALIZE and can be replayed.")
    public ApiResponse<TextNormalizeResponse> normalize(@Valid @RequestBody TextNormalizeRequest request) {
        TextNormalizeResponse result = auditedOperations.normalize(request);
        return ApiResponse.success(result, "Text normalized successfully");
    }

    @PostMapping("/replace")
    @Operation(summary = "Replace text occurrences",
            description = "Replaces every (or, with all=false, the first) occurrence of a literal or regular-expression pattern. "
                    + "Literal mode quotes the pattern and the replacement; regex mode supports $n group references. "
                    + "The response reports the result, the number of replacements, whether it changed and the code-point length. "
                    + "The optional timeoutMs tightens the regex wall-clock budget (0 or absent means the configured budget) "
                    + "— it can only shorten the budget, never raise it — and an exhausted budget returns 422 "
                    + "REGEX_TIMEOUT with details.timeoutMs. "
                    + "Every call is journalled as TEXT_REPLACE and can be replayed.")
    public ApiResponse<TextReplaceResponse> replace(@Valid @RequestBody TextReplaceRequest request) {
        return ApiResponse.success(auditedOperations.replace(request), "Text replaced successfully");
    }

    @PostMapping("/html-entities")
    @Operation(summary = "Encode or decode HTML entities",
            description = "ENCODE escapes & first, then <, >, \" and ' to &amp; &lt; &gt; &quot; &#39;. "
                    + "DECODE resolves those five named entities plus decimal (&#NN;) and hexadecimal (&#xHH;) "
                    + "numeric references; unknown or malformed references are preserved verbatim. "
                    + "text is required, non-blank and at most 1000000 characters; a longer value is rejected with "
                    + "400 VALIDATION_ERROR. "
                    + "The response echoes the action plus the result, whether it changed and the code-point length. "
                    + "Every call is journalled as TEXT_HTML_ENTITIES and can be replayed.")
    public ApiResponse<TextHtmlEntitiesResponse> htmlEntities(@Valid @RequestBody TextHtmlEntitiesRequest request) {
        return ApiResponse.success(auditedOperations.htmlEntities(request), "HTML entities processed successfully");
    }

    @PostMapping("/stats")
    @Operation(summary = "Compute text statistics",
            description = "Counts Unicode code points (with and without whitespace), words (letter/digit runs), lines and sentences "
                    + "for the supplied text. text is required, non-blank and at most 1000000 characters; a longer value "
                    + "is rejected with 400 VALIDATION_ERROR. Every call is journalled as TEXT_STATS and can be replayed.")
    public ApiResponse<TextStatsResponse> stats(@Valid @RequestBody TextStatsRequest request) {
        TextStatsResponse result = auditedOperations.stats(request);
        return ApiResponse.success(result, "Text statistics computed successfully");
    }

    @PostMapping("/truncate")
    @Operation(summary = "Truncate text to a maximum length",
            description = "Bounds the text to at most maxLength code points. When the text is longer, the result is the "
                    + "truncated prefix plus the ellipsis and is guaranteed never to exceed maxLength code points nor split a "
                    + "surrogate pair. A null ellipsis defaults to '…'; an empty ellipsis uses no marker. wordBoundary=true "
                    + "cuts at the last whitespace before the limit and trims trailing space (falling back to a hard cut when "
                    + "no word boundary fits); wordBoundary=false hard-cuts. wordBoundary is required and a missing or null "
                    + "value is rejected with VALIDATION_ERROR. Every call is journalled as "
                    + "TEXT_TRUNCATE and can be replayed.")
    public ApiResponse<TextTruncateResponse> truncate(@Valid @RequestBody TextTruncateRequest request) {
        return ApiResponse.success(auditedOperations.truncate(request), "Text truncated successfully");
    }

    @PostMapping("/word-frequency")
    @Operation(summary = "Compute word frequency",
            description = "Counts tokens with the /stats tokenizer. When caseSensitive is false (the default), tokens and "
                    + "ignoreWords are folded with Locale.ROOT; ignored words are excluded before counting, and the response "
                    + "returns totalWords, distinctWords and a bounded topWords list ordered by count descending, then word "
                    + "ascending, so a journalled result always replays exactly. Every call is journalled as "
                    + "TEXT_WORD_FREQUENCY and can be replayed.")
    public ApiResponse<TextWordFrequencyResponse> wordFrequency(@Valid @RequestBody TextWordFrequencyRequest request) {
        return ApiResponse.success(auditedOperations.wordFrequency(request), "Word frequency computed successfully");
    }

    @PostMapping("/similarity")
    @Operation(summary = "Compare two texts by edit distance",
            description = "Computes the code-point Levenshtein distance between left and right with a two-row dynamic "
                    + "programme, plus maxLength and similarity = 1 - distance/maxLength rounded to 6 decimals. "
                    + "caseSensitive defaults to false, in which case both inputs are folded with Locale.ROOT first. "
                    + "Each input is bounded at 2000 code points; a longer one returns 400 BAD_REQUEST. "
                    + "pattern is optional and only used by tokenizer=regex; for that scheme it is at most 512 "
                    + "characters (a longer one returns 400 VALIDATION_ERROR), while a pattern sent with a predefined "
                    + "tokenizer is ignored whatever its length. The optional timeoutMs tightens the regex wall-clock budget (0 or absent "
                    + "means the configured budget); an exhausted budget returns 422 REGEX_TIMEOUT. "
                    + "Every call is journalled as TEXT_SIMILARITY and can be replayed.")
    public ApiResponse<TextSimilarityResponse> similarity(@Valid @RequestBody TextSimilarityRequest request) {
        return ApiResponse.success(auditedOperations.similarity(request), "Text similarity computed successfully");
    }

    @PostMapping("/diff")
    @Operation(summary = "Report the token-level text-diff of two texts",
            description = "Compares left and right token by token and reports the added, removed and changed tokens, the "
                    + "structural path of every change (line[L].token[T]) and its half-open code-point span. Tokens are "
                    + "selected with tokenizer (letter, the default, or digit, alphanum, whitespace, regex); caseSensitive "
                    + "defaults to false, in which case every token is folded with Locale.ROOT before it is compared, so "
                    + "positions always index the caller's own text. Each input is bounded at 2000 code points and the "
                    + "token-pair matrix at 1000000 cells; a longer side returns 400 BAD_REQUEST, and so does a diff that "
                    + "would report more than 1000 changes. pattern is optional, at most 512 characters (a longer one "
                    + "returns 400 VALIDATION_ERROR) and only used by tokenizer=regex. The optional timeoutMs tightens the "
                    + "regex wall-clock budget (0 or absent means the configured budget); an exhausted budget returns 422 "
                    + "REGEX_TIMEOUT. Every call is journalled as TEXT_DIFF and can be replayed.")
    public ApiResponse<TextDiffResponse> diff(@Valid @RequestBody TextDiffRequest request) {
        return ApiResponse.success(auditedOperations.textDiff(request), "Text diff computed successfully");
    }

    @PostMapping("/matches")
    @Operation(summary = "Report the matches of a regex in a text",
            description = "Compiles pattern and reports its non-empty matches in text, in input order, with the matched "
                    + "value and its half-open code-point span (startCodePoint inclusive, endCodePoint exclusive), so a "
                    + "client can slice the caller's own text by them even when it contains supplementary characters. "
                    + "Zero-width matches are skipped: they are neither reported nor counted, so 'a*' over 'bbb' returns "
                    + "totalMatches=0. Every other match is counted into totalMatches, while at most limit details are "
                    + "reported (default 100, at most 1000); truncated is true exactly when the count is larger than the "
                    + "report. caseInsensitive is optional: true matches without regard to case (Pattern.CASE_INSENSITIVE "
                    + "with Pattern.UNICODE_CASE, so folding is locale-independent and offsets still index the original "
                    + "text), while absent or false matches case-sensitively and is echoed as caseSensitive=true. text is "
                    + "at most 100000 characters and pattern at most 512, both non-blank (400 VALIDATION_ERROR otherwise); a "
                    + "pattern that does not compile returns 400 BAD_REQUEST. The optional timeoutMs tightens the regex "
                    + "wall-clock budget (0 or absent means the configured budget); an exhausted budget returns 422 "
                    + "REGEX_TIMEOUT with details.timeoutMs. Every call, including a rejected pattern, is journalled as "
                    + "TEXT_REGEX_MATCHES and can be replayed.")
    public ApiResponse<TextMatchResponse> matches(@Valid @RequestBody TextMatchRequest request) {
        return ApiResponse.success(auditedOperations.matches(request), "Text matches extracted successfully");
    }

    @PostMapping("/wrap")
    @Operation(summary = "Wrap text into fixed-width lines",
            description = "Reflows text into lines of at most maxLineLength code points. Only Character.isWhitespace code "
                    + "points separate words: a run of them collapses to a single U+0020 between two words on the same line, "
                    + "output lines are joined with a single U+000A, and leading or trailing whitespace is dropped, so an "
                    + "already-wrapped text is a fixed point. A word longer than maxLineLength stays intact on a line of its "
                    + "own when breakLongWords is false; when it is true the word is hard-chunked at code-point "
                    + "boundaries without ever splitting a surrogate pair, and it never shares a line with a preceding word. "
                    + "breakLongWords is required and has no default. "
                    + "The response reports result, lineCount (at least 1), longestLineLength and changed. text is at most "
                    + "1000000 code points and maxLineLength must be 1..1000000 (400 VALIDATION_ERROR otherwise); a wrapped "
                    + "result over 1000000 code points returns 400 BAD_REQUEST. Every call is journalled as TEXT_WRAP and can "
                    + "be replayed.")
    public ApiResponse<TextWrapResponse> wrap(@Valid @RequestBody TextWrapRequest request) {
        return ApiResponse.success(auditedOperations.wrap(request), "Text wrapped successfully");
    }

    @PostMapping("/lines")
    @Operation(summary = "Apply a line-oriented operation to a text block",
            description = "Applies exactly one line-oriented operation to text: TRIM, REMOVE_EMPTY, DEDUPE, "
                    + "SORT_ASC or SORT_DESC. The block is first normalized to U+000A line breaks (a CRLF and a lone "
                    + "CR each become one U+000A, so a CRLF never counts as two breaks), then split on U+000A with a "
                    + "-1 limit so a trailing newline is a trailing empty line: 'a\\nb\\n' is three input lines and "
                    + "'a\\nb' two. TRIM replaces every line with its strip() form; REMOVE_EMPTY drops every line whose "
                    + "stripped form is empty and keeps the rest verbatim; DEDUPE keeps the first occurrence of each "
                    + "line, comparing the Locale.ROOT-lowercased form unless caseSensitive is true, and keeps that "
                    + "first occurrence's original text; SORT_ASC and SORT_DESC sort by the same fold with a stable "
                    + "sort, so lines with equal keys keep their input order and are emitted with their original text. "
                    + "caseSensitive is required and has no default. Operations do not compose: removedEmptyLines is "
                    + "0 outside REMOVE_EMPTY and removedDuplicates is 0 outside DEDUPE. The response reports operation "
                    + "(canonical upper-case), result (LF-joined), inputLineCount, outputLineCount, "
                    + "removedEmptyLines, removedDuplicates, changed (against the caller's original text) and the "
                    + "code-point length of result. text is at most 1000000 code points and operation is one of the "
                    + "five supported values (400 VALIDATION_ERROR otherwise); a result over 1000000 characters, "
                    + "measured in UTF-16 units, answers 400 BAD_REQUEST before the string is allocated. Every call is "
                    + "journalled as TEXT_LINES and can be replayed.")
    public ApiResponse<TextLinesResponse> lines(@Valid @RequestBody TextLinesRequest request) {
        return ApiResponse.success(auditedOperations.lines(request), "Text lines processed successfully");
    }

    @PostMapping("/pad")
    @Operation(summary = "Pad text to a target width",
            description = "Aligns text to targetLength code points by padding it with padCharacter: alignment "
                    + "LEFT appends the padding, RIGHT prepends it and CENTER splits it with the extra pad "
                    + "character on the right. alignment is required and case-insensitive (LEFT, RIGHT or CENTER) "
                    + "and padCharacter defaults to a single space (U+0020) when omitted; it must be exactly one "
                    + "Unicode code point. text is at most 1000000 code points and targetLength is between 1 and "
                    + "1000000; anything outside those bounds, or an empty or multi-code-point padCharacter, "
                    + "answers 400 VALIDATION_ERROR. Text already at least targetLength code points is returned "
                    + "unchanged with paddingAdded 0 and changed false; otherwise the padded result is measured in "
                    + "UTF-16 units and a result over 1000000 characters answers 400 BAD_REQUEST before the string "
                    + "is allocated. Padding counts code points, not UTF-16 units, so an astral padCharacter yields "
                    + "well-formed output. Every call is journalled as TEXT_PAD and can be replayed.")
    public ApiResponse<TextPadResponse> pad(@Valid @RequestBody TextPadRequest request) {
        return ApiResponse.success(auditedOperations.pad(request), "Text padded successfully");
    }
}
