package com.example.utiltools.text;

import com.example.utiltools.text.dto.TextDiffDetail;
import com.example.utiltools.text.dto.TextDiffRequest;
import com.example.utiltools.text.dto.TextDiffResponse;
import com.example.utiltools.text.dto.TextHtmlEntitiesRequest;
import com.example.utiltools.text.dto.TextHtmlEntitiesResponse;
import com.example.utiltools.text.dto.TextLinesRequest;
import com.example.utiltools.text.dto.TextLinesResponse;
import com.example.utiltools.text.dto.TextNormalizeRequest;
import com.example.utiltools.text.dto.TextNormalizeResponse;
import com.example.utiltools.text.dto.TextReplaceRequest;
import com.example.utiltools.text.dto.TextReplaceResponse;
import com.example.utiltools.text.dto.TextSimilarityRequest;
import com.example.utiltools.text.dto.TextSimilarityResponse;
import com.example.utiltools.text.dto.TextStatsRequest;
import com.example.utiltools.text.dto.TextStatsResponse;
import com.example.utiltools.text.dto.TextTransformRequest;
import com.example.utiltools.text.dto.TextTransformResponse;
import com.example.utiltools.text.dto.TextTruncateRequest;
import com.example.utiltools.text.dto.TextTruncateResponse;
import com.example.utiltools.text.dto.TextWordFrequencyRequest;
import com.example.utiltools.text.dto.TextWordFrequencyResponse;
import com.example.utiltools.text.dto.TextWrapRequest;
import com.example.utiltools.text.dto.TextWrapResponse;
import com.example.utiltools.text.dto.TokenizerScheme;
import com.example.utiltools.text.exception.RegexTimeoutException;
import com.example.utiltools.text.service.TextService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TextServiceTest {

    private final TextService service = new TextService();

    /** Clock that advances exactly one configured step on every {@code millis()} read. */
    private static final class SteppingClock extends Clock {
        private final long stepMs;
        private long nowMs;

        SteppingClock(long startMs, long stepMs) {
            this.nowMs = startMs;
            this.stepMs = stepMs;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis());
        }

        @Override
        public long millis() {
            long now = nowMs;
            nowMs += stepMs;
            return now;
        }
    }

    @Test
    @DisplayName("every allowed operation maps its documented input to its documented output")
    void shouldTransformEveryOperation() {
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "UPPER")))
                .isEqualTo(new TextTransformResponse("UPPER", "HELLO, WORLD!", true, 13));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "LOWER")))
                .isEqualTo(new TextTransformResponse("LOWER", "hello, world!", true, 13));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "TITLE")))
                .isEqualTo(new TextTransformResponse("TITLE", "Hello World", true, 11));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "CAMEL")))
                .isEqualTo(new TextTransformResponse("CAMEL", "helloWorld", true, 10));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "SNAKE")))
                .isEqualTo(new TextTransformResponse("SNAKE", "hello_world", true, 11));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "KEBAB")))
                .isEqualTo(new TextTransformResponse("KEBAB", "hello-world", true, 11));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "SLUG")))
                .isEqualTo(new TextTransformResponse("SLUG", "hello-world", true, 11));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "SENTENCE_CASE")))
                .isEqualTo(new TextTransformResponse("SENTENCE_CASE", "Hello, world!", true, 13));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "REVERSE")))
                .isEqualTo(new TextTransformResponse("REVERSE", "!dlroW ,olleH", true, 13));
        assertThat(service.transform(new TextTransformRequest("Hello, World!", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "hELLO, wORLD!", true, 13));

        // case-insensitive operation, echoed back upper-case
        assertThat(service.transform(new TextTransformRequest("Hello, World!", " snake ")))
                .isEqualTo(new TextTransformResponse("SNAKE", "hello_world", true, 11));

        // TITLE case-titles every token, so interior capitalisation is normalised
        assertThat(service.transform(new TextTransformRequest("hello wORLD", "TITLE")).result())
                .isEqualTo("Hello World");

        // UPPER/LOWER keep punctuation and spacing exactly as supplied
        assertThat(service.transform(new TextTransformRequest("  a  b  ", "UPPER")).result())
                .isEqualTo("  A  B  ");
    }

    @Test
    @DisplayName("SLUG strips diacritics via NFD and joins with a single hyphen")
    void shouldSlugDiacritics() {
        TextTransformResponse response = service.transform(new TextTransformRequest("Café déjà vu!", "SLUG"));

        assertThat(response.operation()).isEqualTo("SLUG");
        assertThat(response.result()).isEqualTo("cafe-deja-vu");
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(12);

        // combining marks never leave empty or doubled hyphens behind
        assertThat(service.transform(new TextTransformRequest("  Ünïcode — Tèst  ", "SLUG")).result())
                .isEqualTo("unicode-test");
    }

    @Test
    @DisplayName("NFC composes a base letter plus combining mark into the precomposed character")
    void shouldComposeCombiningCharacterUnderNFC() {
        // "e" + U+0301 combining acute accent -> single code point é (U+00E9)
        TextNormalizeResponse response = service.normalize(new TextNormalizeRequest("e\u0301", "NFC"));

        assertThat(response).isEqualTo(new TextNormalizeResponse("NFC", "\u00e9", true, 1));
    }

    @Test
    @DisplayName("NFD decomposes a precomposed character into base letter plus combining mark")
    void shouldDecomposePrecomposedCharacterUnderNFD() {
        TextNormalizeResponse response = service.normalize(new TextNormalizeRequest("\u00e9", "NFD"));

        assertThat(response).isEqualTo(new TextNormalizeResponse("NFD", "e\u0301", true, 2));
    }

    @Test
    @DisplayName("NFKC converts compatibility characters and ligatures to canonical form")
    void shouldConvertLigatureUnderNFKC() {
        // "ﬁle" (U+FB01 ligature) -> "file"
        TextNormalizeResponse response = service.normalize(new TextNormalizeRequest("\ufb01le", "NFKC"));

        assertThat(response).isEqualTo(new TextNormalizeResponse("NFKC", "file", true, 4));
    }

    @Test
    @DisplayName("NFKD decomposes full-width compatibility characters to ASCII code points")
    void shouldDecomposeFullWidthCharactersUnderNFKD() {
        // full-width "AB" (U+FF21 U+FF22) -> "AB"
        TextNormalizeResponse response = service.normalize(new TextNormalizeRequest("\uff21\uff22", "NFKD"));

        assertThat(response).isEqualTo(new TextNormalizeResponse("NFKD", "AB", true, 2));
    }

    @Test
    @DisplayName("the form is echoed upper-cased and already-normalized text reports changed=false")
    void shouldEchoFormUpperCasedAndReportNoChange() {
        assertThat(service.normalize(new TextNormalizeRequest("AB", "nfc")))
                .isEqualTo(new TextNormalizeResponse("NFC", "AB", false, 2));
        assertThat(service.normalize(new TextNormalizeRequest("plain text", "NFC")))
                .isEqualTo(new TextNormalizeResponse("NFC", "plain text", false, 10));
    }

    @Test
    @DisplayName("an unknown form fails at the service layer and echoes only the form value")
    void shouldRejectUnknownForm() {
        assertThatThrownBy(() -> service.normalize(new TextNormalizeRequest("secret body", "shout")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported form 'shout'. Allowed values: NFC, NFD, NFKC, NFKD")
                .hasMessageNotContaining("secret body");
    }

    @Test
    @DisplayName("a decomposed result that would exceed the result bound is rejected")
    void shouldRejectOversizedDecomposedResult() {
        // Each U+AC02 (Hangul syllable git) decomposes under NFD to three
        // jamo code points, so 333_334 of them expand past the 1_000_000-character bound.
        String text = "\uac02".repeat(333_334);

        assertThatThrownBy(() -> service.normalize(new TextNormalizeRequest(text, "NFD")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("normalized result exceeds 1000000 characters");
    }

    @Test
    @DisplayName("a transform result of exactly 1,000,000 UTF-16 units is accepted")
    void shouldAcceptTransformResultAtExactBound() {
        // Each U+00DF (sharp s) upper-cases to two ASCII characters, so 500_000 of them
        // produce exactly 1_000_000 UTF-16 units - the bound is inclusive.
        String text = "\u00df".repeat(500_000);

        TextTransformResponse response = service.transform(new TextTransformRequest(text, "UPPER"));

        assertThat(response.result()).hasSize(1_000_000);
        assertThat(response.result()).isEqualTo("SS".repeat(500_000));
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(1_000_000);
        assertThat(response.operation()).isEqualTo("UPPER");
    }

    @Test
    @DisplayName("a transform result past the bound is rejected and echoes no input text")
    void shouldRejectOversizedTransformResult() {
        // 500_001 U+00DF upper-case to 1_000_002 UTF-16 units, two past the bound.
        String text = "\u00df".repeat(500_001);

        assertThatThrownBy(() -> service.transform(new TextTransformRequest(text, "UPPER")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("transformed result exceeds 1000000 characters")
                .hasMessageNotContaining("\u00df");
    }

    @Test
    @DisplayName("blank text and an unknown form are rejected by the request contract")
    void shouldRejectBlankTextAndUnknownForm() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            Set<ConstraintViolation<TextNormalizeRequest>> textViolations =
                    validator.validate(new TextNormalizeRequest("   ", "NFC"));
            assertThat(textViolations).hasSize(1);
            assertThat(textViolations).extracting(ConstraintViolation::getMessage)
                    .contains("text is required");

            Set<ConstraintViolation<TextNormalizeRequest>> formViolations =
                    validator.validate(new TextNormalizeRequest("Hello", " "));
            assertThat(formViolations).extracting(ConstraintViolation::getMessage)
                    .containsExactlyInAnyOrder("form is required",
                            "Supported forms: NFC, NFD, NFKC, NFKD");

            Set<ConstraintViolation<TextNormalizeRequest>> unknownFormViolations =
                    validator.validate(new TextNormalizeRequest("Hello", "NFE"));
            assertThat(unknownFormViolations).extracting(ConstraintViolation::getMessage)
                    .containsExactly("Supported forms: NFC, NFD, NFKC, NFKD");
        }
    }

    @Test
    @DisplayName("stats count code points, including surrogate pairs, and split lines and sentences")
    void shouldCountMultilineEmojiStats() {
        TextStatsResponse response = service.stats(new TextStatsRequest("Line one.\nTwo 😀 lines! Bye?"));

        assertThat(response).isEqualTo(new TextStatsResponse(27, 22, 5, 2, 3));

        // an emoji is one code point (two UTF-16 chars) and zero words
        TextStatsResponse emoji = service.stats(new TextStatsRequest("😀"));
        assertThat(emoji.characters()).isEqualTo(1);
        assertThat(emoji.charactersNoWhitespace()).isEqualTo(1);
        assertThat(emoji.words()).isZero();
        assertThat(emoji.lines()).isEqualTo(1);
        assertThat(emoji.sentences()).isEqualTo(1);

        // CRLF and CR normalise to the same line count
        assertThat(service.stats(new TextStatsRequest("a\r\nb\rc")).lines()).isEqualTo(3);
    }

    @Test
    @DisplayName("stats - text at the 1,000,000-character bound is accepted")
    void shouldAcceptStatsTextAtExactlyOneMillionCharacters() {
        TextStatsResponse response = service.stats(new TextStatsRequest("a".repeat(TextService.MAX_TEXT_CHARS)));

        assertThat(response.characters()).isEqualTo(TextService.MAX_TEXT_CHARS);
        assertThat(response.charactersNoWhitespace()).isEqualTo(TextService.MAX_TEXT_CHARS);
        assertThat(response.words()).isEqualTo(1);
        assertThat(response.lines()).isEqualTo(1);
    }

    @Test
    @DisplayName("stats - text over the 1,000,000-character bound is rejected before tokenizing")
    void shouldRejectStatsTextOverOneMillionCharacters() {
        String oversized = "a".repeat(TextService.MAX_TEXT_CHARS + 1);

        assertThatThrownBy(() -> service.stats(new TextStatsRequest(oversized)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 characters");

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextStatsRequest(oversized)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("text must be at most 1000000 characters");

            assertThat(validator.validate(new TextStatsRequest("a".repeat(TextService.MAX_TEXT_CHARS))))
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("blank text is rejected by the request contract")
    void shouldRejectBlankText() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            Set<ConstraintViolation<TextTransformRequest>> transformViolations =
                    validator.validate(new TextTransformRequest("   ", "SNAKE"));
            assertThat(transformViolations).hasSize(1);
            assertThat(transformViolations).extracting(ConstraintViolation::getMessage)
                    .contains("text is required");

            Set<ConstraintViolation<TextTransformRequest>> operationViolations =
                    validator.validate(new TextTransformRequest("Hello", " "));
            assertThat(operationViolations).extracting(ConstraintViolation::getMessage)
                    .containsExactlyInAnyOrder("operation is required",
                            "Supported operations: UPPER, LOWER, TITLE, CAMEL, SNAKE, KEBAB, SLUG, SENTENCE_CASE, REVERSE, TOGGLE_CASE");

            Set<ConstraintViolation<TextStatsRequest>> statsViolations =
                    validator.validate(new TextStatsRequest(""));
            assertThat(statsViolations).extracting(ConstraintViolation::getMessage)
                    .containsExactly("text is required");
        }
    }

    @Test
    @DisplayName("an unknown operation still fails at the service layer and echoes only the operation value")
    void shouldRejectUnknownOperation() {
        assertThatThrownBy(() -> service.transform(new TextTransformRequest("secret body", "shout")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported operation 'shout'. Allowed values: UPPER, LOWER, TITLE, CAMEL, SNAKE, KEBAB, SLUG, SENTENCE_CASE, REVERSE, TOGGLE_CASE")
                .hasMessageNotContaining("secret body");
    }

    @Test
    @DisplayName("REVERSE reverses a simple ASCII string and an empty string unchanged")
    void shouldReverseSimpleAndEmptyText() {
        assertThat(service.transform(new TextTransformRequest("hello", "REVERSE")))
                .isEqualTo(new TextTransformResponse("REVERSE", "olleh", true, 5));

        assertThat(service.transform(new TextTransformRequest("", "REVERSE")))
                .isEqualTo(new TextTransformResponse("REVERSE", "", false, 0));

        // case-insensitive operation, echoed back upper-case
        assertThat(service.transform(new TextTransformRequest("abc", "reverse")).operation())
                .isEqualTo("REVERSE");
    }

    @Test
    @DisplayName("REVERSE reverses at code-point granularity without splitting emoji surrogate pairs")
    void shouldReversePreserveSurrogatePairs() {
        TextTransformResponse response = service.transform(new TextTransformRequest("Hello 🌍", "REVERSE"));

        assertThat(response.operation()).isEqualTo("REVERSE");
        assertThat(response.result()).isEqualTo("🌍 olleH");
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(7);

        // the emoji stays one intact code point (0x1F30D) leading the result: no isolated surrogates
        int[] codePoints = response.result().codePoints().toArray();
        assertThat(codePoints).containsExactly(0x1F30D, ' ', 'o', 'l', 'l', 'e', 'H');
    }

    @Test
    @DisplayName("TOGGLE_CASE inverts every letter of mixed-case, all-caps and all-lowercase input")
    void shouldToggleCaseInvertEachLetter() {
        assertThat(service.transform(new TextTransformRequest("Hello", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "hELLO", true, 5));

        assertThat(service.transform(new TextTransformRequest("ABC", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "abc", true, 3));

        assertThat(service.transform(new TextTransformRequest("abc", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "ABC", true, 3));

        assertThat(service.transform(new TextTransformRequest("MiXeD cAsE", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "mIxEd CaSe", true, 10));

        // case-insensitive operation, echoed back upper-case
        assertThat(service.transform(new TextTransformRequest("Hello", "toggle_case")).operation())
                .isEqualTo("TOGGLE_CASE");
    }

    @Test
    @DisplayName("TOGGLE_CASE leaves digits, punctuation, whitespace, symbols and emoji in place")
    void shouldToggleCaseLeaveNonCasedCodePointsInPlace() {
        assertThat(service.transform(new TextTransformRequest("ABC123", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "abc123", true, 6));

        assertThat(service.transform(new TextTransformRequest("a1!B 2?c", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "A1!b 2?C", true, 8));

        TextTransformResponse emoji = service.transform(new TextTransformRequest("Hi 🌍", "TOGGLE_CASE"));
        assertThat(emoji.result()).isEqualTo("hI 🌍");
        assertThat(emoji.changed()).isTrue();
        assertThat(emoji.length()).isEqualTo(4);
    }

    @Test
    @DisplayName("TOGGLE_CASE reports changed=false for letter-free input and copies title-case code points through")
    void shouldToggleCaseReportChangedOnlyWhenLettersInvert() {
        assertThat(service.transform(new TextTransformRequest("12345 !?", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "12345 !?", false, 8));

        // U+01C5 is a title-case code point: neither upper- nor lower-case, so it is copied as-is
        assertThat(service.transform(new TextTransformRequest("\u01C5", "TOGGLE_CASE")))
                .isEqualTo(new TextTransformResponse("TOGGLE_CASE", "\u01C5", false, 1));
    }

    @Test
    @DisplayName("SENTENCE_CASE upper-cases each sentence's first letter and preserves punctuation")
    void shouldSentenceCasePreservingPunctuation() {
        assertThat(service.transform(new TextTransformRequest("hello WORLD. bye world! third ONE?", "SENTENCE_CASE")))
                .isEqualTo(new TextTransformResponse("SENTENCE_CASE", "Hello world. Bye world! Third one?", true, 34));
    }

    @Test
    @DisplayName("SENTENCE_CASE is idempotent: canonical text and its own result are unchanged")
    void shouldSentenceCaseLeaveCanonicalTextUnchanged() {
        TextTransformResponse first = service.transform(
                new TextTransformRequest("Hello world. Another one!", "SENTENCE_CASE"));
        assertThat(first.result()).isEqualTo("Hello world. Another one!");
        assertThat(first.changed()).isFalse();

        TextTransformResponse second = service.transform(
                new TextTransformRequest(first.result(), "SENTENCE_CASE"));
        assertThat(second.result()).isEqualTo(first.result());
        assertThat(second.changed()).isFalse();
    }

    @Test
    @DisplayName("SENTENCE_CASE maps Unicode under Locale.ROOT and treats [.!?] runs as boundaries")
    void shouldSentenceCaseUnicodeAndSeparators() {
        assertThat(service.transform(new TextTransformRequest("ça va. ÉTÉ! \"quoted start", "SENTENCE_CASE")).result())
                .isEqualTo("Ça va. Été! \"Quoted start");
        assertThat(service.transform(new TextTransformRequest("hello...world", "SENTENCE_CASE")).result())
                .isEqualTo("Hello...World");
        assertThat(service.transform(new TextTransformRequest("hello\nworld", "SENTENCE_CASE")).result())
                .isEqualTo("Hello\nworld");
    }

    @Test
    @DisplayName("changed and length are computed against the result in code points")
    void shouldReportChangedAndLengthInCodePoints() {
        TextTransformResponse upper = service.transform(new TextTransformRequest("HELLO", "UPPER"));
        assertThat(upper.result()).isEqualTo("HELLO");
        assertThat(upper.changed()).isFalse();
        assertThat(upper.length()).isEqualTo(5);

        TextTransformResponse slug = service.transform(new TextTransformRequest("Café", "SLUG"));
        assertThat(slug.result()).isEqualTo("cafe");
        assertThat(slug.length()).isEqualTo(4);

        TextTransformResponse emoji = service.transform(new TextTransformRequest("😀 Hello", "SNAKE"));
        assertThat(emoji.result()).isEqualTo("hello");
        assertThat(emoji.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("regex mode expands $n group references for every match")
    void shouldReplaceRegexWithGroupReferences() {
        assertThat(service.replace(new TextReplaceRequest("a1 b2", "(\\w)(\\d)", "$2$1", null, null, null, null)))
                .isEqualTo(new TextReplaceResponse("1a 2b", 2, true, 5));
    }

    @Test
    @DisplayName("literal mode replaces regex metacharacters verbatim")
    void shouldReplaceLiteralMetacharacters() {
        assertThat(service.replace(new TextReplaceRequest("a.b", ".", "X", null, true, null, null)))
                .isEqualTo(new TextReplaceResponse("aXb", 1, true, 3));
    }

    @Test
    @DisplayName("all=false replaces only the first match")
    void shouldReplaceFirstMatchOnlyWhenAllFalse() {
        assertThat(service.replace(new TextReplaceRequest("aaa", "a", "b", false, null, null, null)))
                .isEqualTo(new TextReplaceResponse("baa", 1, true, 3));
    }

    @Test
    @DisplayName("caseInsensitive=true matches regardless of case")
    void shouldReplaceCaseInsensitively() {
        assertThat(service.replace(new TextReplaceRequest("Hello HELLO", "hello", "bye", null, null, true, null)))
                .isEqualTo(new TextReplaceResponse("bye bye", 2, true, 7));
    }

    @Test
    @DisplayName("a no-match request leaves the text unchanged")
    void shouldReportNoMatchUnchanged() {
        assertThat(service.replace(new TextReplaceRequest("xyz", "q", "b", null, null, null, null)))
                .isEqualTo(new TextReplaceResponse("xyz", 0, false, 3));
    }

    @Test
    @DisplayName("an invalid regex fails with a BAD_REQUEST-shaped message")
    void shouldRejectInvalidRegex() {
        assertThatThrownBy(() -> service.replace(new TextReplaceRequest("abc", "(", "x", null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Invalid regex pattern '('");
    }

    @Test
    @DisplayName("length measures code points of the result")
    void shouldMeasureCodePointLengthAfterReplace() {
        assertThat(service.replace(new TextReplaceRequest("\uD83D\uDE00a\uD83D\uDE00", "\uD83D\uDE00", "", null, null, null, null)))
                .isEqualTo(new TextReplaceResponse("a", 2, true, 1));
    }

    @Test
    @DisplayName("TextReplaceRequest constraint violations fire on every bound")
    void shouldValidateReplaceRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextReplaceRequest("   ", "a", "b", null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("text is required");

            assertThat(validator.validate(new TextReplaceRequest("abc", " ", "b", null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("pattern is required");

            assertThat(validator.validate(new TextReplaceRequest("abc", "a", null, null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("replacement is required");

            assertThat(validator.validate(new TextReplaceRequest("a".repeat(100001), "a", "b", null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("text must be at most 100000 characters");

            assertThat(validator.validate(new TextReplaceRequest("abc", "a".repeat(513), "b", null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("pattern must be at most 512 characters");

            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b".repeat(100001), null, null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("replacement must be at most 100000 characters");

            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, null))).isEmpty();
        }
    }

    @Test
    @DisplayName("replace - TextReplaceRequest timeoutMs validation: 0..60000 with exact messages (REQ-01, DOD-01)")
    void replaceRequestValidationIncludesTimeoutMsBounds() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, -1)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("timeoutMs must be at least 0");

            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, 60001)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("timeoutMs must be at most 60000");

            // absent/null, 0 and the maximum are all accepted: 0 is the documented "use the configured budget".
            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, null))).isEmpty();
            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, 0))).isEmpty();
            assertThat(validator.validate(new TextReplaceRequest("abc", "a", "b", null, null, null, 60000))).isEmpty();
        }
    }

    @Test
    @DisplayName("replace - absent and 0 timeoutMs keep the configured 200 ms budget (REQ-03, DOD-03)")
    void replaceUsesConfiguredBudgetWhenTimeoutMsIsNullOrZero() {
        String text = "a".repeat(500) + "b";
        for (Integer timeoutMs : new Integer[] {null, 0}) {
            TextService stepping = new TextService(200, new SteppingClock(0L, 1L));
            assertThatThrownBy(() -> stepping.replace(
                    new TextReplaceRequest(text, "(a+)+$", "X", null, null, null, timeoutMs)))
                    .isInstanceOf(RegexTimeoutException.class)
                    .hasMessageContaining("timed out after 200 ms")
                    .satisfies(thrown -> assertThat(((RegexTimeoutException) thrown).timeoutMs()).isEqualTo(200));
        }
    }

    @Test
    @DisplayName("replace - a smaller timeoutMs tightens the deadline to start + timeoutMs (REQ-03, DOD-04)")
    void replaceSmallerTimeoutMsTightensBudget() {
        // Identical work, identical 10 ms stepping clock: only the requested budget differs, so the
        // comparison is deterministic and never depends on elapsed wall time.
        String text = "a".repeat(3000);
        TextReplaceRequest tightened = new TextReplaceRequest(text, "a", "b", null, null, null, 50);
        TextReplaceRequest configured = new TextReplaceRequest(text, "a", "b", null, null, null, null);

        TextService tight = new TextService(200, new SteppingClock(0L, 10L));
        assertThatThrownBy(() -> tight.replace(tightened))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessageContaining("timed out after 50 ms")
                .satisfies(thrown -> assertThat(((RegexTimeoutException) thrown).timeoutMs()).isEqualTo(50));

        // The same work finishes under the configured 200 ms deadline, so the tight deadline was
        // start + 50 and not start + 200.
        TextService atCeiling = new TextService(200, new SteppingClock(0L, 10L));
        assertThat(atCeiling.replace(configured).replacements()).isEqualTo(3000);
    }

    @Test
    @DisplayName("replace - a timeoutMs above the configured ceiling is clamped, never raised (REQ-02, REQ-03, DOD-05)")
    void replaceTimeoutMsAboveConfiguredCeilingIsClamped() {
        TextService stepping = new TextService(200, new SteppingClock(0L, 1L));
        assertThatThrownBy(() -> stepping.replace(new TextReplaceRequest(
                "a".repeat(500) + "b", "(a+)+$", "X", null, null, null, 50000)))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessageContaining("timed out after 200 ms")
                .satisfies(thrown -> assertThat(((RegexTimeoutException) thrown).timeoutMs()).isEqualTo(200));
    }

    @Test
    @DisplayName("replace - exhaustion reports the effective (tightened) budget, not the configured one (REQ-03, DOD-06)")
    void replaceExhaustedTightenedBudgetReportsEffectiveTimeoutMs() {
        TextService stepping = new TextService(200, new SteppingClock(0L, 1L));
        assertThatThrownBy(() -> stepping.replace(new TextReplaceRequest(
                "a".repeat(500) + "b", "(a+)+$", "X", null, null, null, 50)))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessage("regex evaluation timed out after 50 ms")
                .satisfies(thrown -> assertThat(((RegexTimeoutException) thrown).timeoutMs()).isEqualTo(50));
    }

    @Test
    @DisplayName("an oversized replacement result is rejected before it is materialised")
    void shouldRejectOversizedReplacementResult() {
        assertThatThrownBy(() -> service.replace(
                new TextReplaceRequest("a".repeat(2000), "a", "b".repeat(2000), null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("replacement result exceeds 1000000 characters");
    }

    @Test
    @DisplayName("a group reference that would expand past the bound is rejected without expanding")
    void shouldRejectOversizedGroupReferenceExpansion() {
        String text = "a".repeat(100000);
        String pattern = "(a{100000})";
        String replacement = "$1".repeat(50000);

        assertThatThrownBy(() -> service.replace(new TextReplaceRequest(text, pattern, replacement, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("replacement result exceeds 1000000 characters");
    }

    @Test
    @DisplayName("all=false is bounded by the first match, not by every match")
    void shouldAcceptFirstMatchOnlyWithLargeReplacement() {
        TextReplaceResponse response = service.replace(
                new TextReplaceRequest("a".repeat(100000), "a", "b".repeat(11), false, null, null, null));

        assertThat(response.replacements()).isEqualTo(1);
        assertThat(response.changed()).isTrue();
        assertThat(response.result()).startsWith("b".repeat(11) + "a");
        assertThat(response.length()).isEqualTo(100010);
    }

    @Test
    @DisplayName("ENCODE escapes & first and then the remaining four HTML-significant characters")
    void shouldEncodeHtmlEntitiesAmpersandFirst() {
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", "<a href=\"x\">Fish & chips 'n' more</a>")))
                .isEqualTo(new TextHtmlEntitiesResponse("ENCODE",
                        "&lt;a href=&quot;x&quot;&gt;Fish &amp; chips &#39;n&#39; more&lt;/a&gt;", true, 71));

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", "&amp;")))
                .isEqualTo(new TextHtmlEntitiesResponse("ENCODE", "&amp;amp;", true, 9));

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", "plain text")))
                .isEqualTo(new TextHtmlEntitiesResponse("ENCODE", "plain text", false, 10));
    }

    @Test
    @DisplayName("DECODE resolves the five named entities plus decimal and hexadecimal numeric references")
    void shouldDecodeNamedAndNumericReferences() {
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE",
                "&amp; &lt; &gt; &quot; &#39;")))
                .isEqualTo(new TextHtmlEntitiesResponse("DECODE", "& < > \" '", true, 9));

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", "&#65;&#x42;&#X43;&#00071;")))
                .isEqualTo(new TextHtmlEntitiesResponse("DECODE", "ABCG", true, 4));

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", "&#x1F600;")))
                .isEqualTo(new TextHtmlEntitiesResponse("DECODE", "\uD83D\uDE00", true, 1));

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", "Caf&#233; &#x2014; ok")))
                .isEqualTo(new TextHtmlEntitiesResponse("DECODE", "Café — ok", true, 9));
    }

    @Test
    @DisplayName("DECODE preserves unknown and malformed references verbatim")
    void shouldPreserveUnknownAndMalformedReferences() {
        String text = "&nbsp; &AMP; &copy 5 & &#; &#x; &#0; &#xD800; &#9999999; &#xFFFFFF; bare & end";
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", text)))
                .isEqualTo(new TextHtmlEntitiesResponse("DECODE", text, false, text.length()));
    }

    @Test
    @DisplayName("decode(encode(text)) round-trips without double-decoding")
    void shouldRoundTripEncodeThenDecode() {
        String text = "<script>alert(\"it's & <fine>\");</script> 100% ✓";
        String encoded = service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", text)).result();

        assertThat(encoded).doesNotContain("<", ">", "\"", "'").contains("&amp;");
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", encoded)).result()).isEqualTo(text);
    }

    @Test
    @DisplayName("the action is matched case-insensitively, echoed verbatim and rejects anything else")
    void shouldMatchActionCaseInsensitivelyAndRejectUnknownActions() {
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest(" encode ", "&")))
                .isEqualTo(new TextHtmlEntitiesResponse(" encode ", "&amp;", true, 5));
        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("decode", "&amp;")))
                .isEqualTo(new TextHtmlEntitiesResponse("decode", "&", true, 1));

        assertThatThrownBy(() -> service.htmlEntities(new TextHtmlEntitiesRequest("STRIP", "<b>")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported action: STRIP. Allowed values: ENCODE, DECODE");
    }

    @Test
    @DisplayName("an html-entity result that would exceed the bound is rejected before it is built")
    void shouldRejectOversizedHtmlEntityResult() {
        assertThatThrownBy(() -> service.htmlEntities(
                new TextHtmlEntitiesRequest("ENCODE", "&".repeat(210_000))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("html-entity result exceeds 1000000 characters");

        assertThat(service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", "&".repeat(200_000))).length())
                .isEqualTo(1_000_000);
    }

    @Test
    @DisplayName("html-entities - text at the 1,000,000-character bound is accepted")
    void shouldAcceptHtmlEntitiesTextAtExactlyOneMillionCharacters() {
        TextHtmlEntitiesResponse response = service.htmlEntities(
                new TextHtmlEntitiesRequest("ENCODE", "a".repeat(TextService.MAX_TEXT_CHARS)));

        assertThat(response.length()).isEqualTo(TextService.MAX_TEXT_CHARS);
        assertThat(response.changed()).isFalse();
        assertThat(response.result()).hasSize(TextService.MAX_TEXT_CHARS);
    }

    @Test
    @DisplayName("html-entities - text over the 1,000,000-character bound is rejected before any work")
    void shouldRejectHtmlEntitiesTextOverOneMillionCharacters() {
        String oversized = "a".repeat(TextService.MAX_TEXT_CHARS + 1);

        assertThatThrownBy(() -> service.htmlEntities(new TextHtmlEntitiesRequest("ENCODE", oversized)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 characters");

        assertThatThrownBy(() -> service.htmlEntities(new TextHtmlEntitiesRequest("DECODE", oversized)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 characters");

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextHtmlEntitiesRequest("ENCODE", oversized)))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("text must be at most 1000000 characters");

            assertThat(validator.validate(
                    new TextHtmlEntitiesRequest("ENCODE", "a".repeat(TextService.MAX_TEXT_CHARS)))).isEmpty();
        }
    }

    @Test
    @DisplayName("the html-entities request validates action and text like the other text DTOs")
    void shouldValidateHtmlEntitiesRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextHtmlEntitiesRequest(" ", "abc")))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("action is required");

            assertThat(validator.validate(new TextHtmlEntitiesRequest("SHRUG", "abc")))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("action must be either ENCODE or DECODE");

            assertThat(validator.validate(new TextHtmlEntitiesRequest("encode", "   ")))
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("text is required");

            assertThat(validator.validate(new TextHtmlEntitiesRequest("Decode", "&amp;"))).isEmpty();
        }
    }

    @Test
    @DisplayName("truncate - text within maxLength is returned unchanged with truncated=false")
    void shouldReturnUnchangedWhenInputFits() {
        TextTruncateResponse response = service.truncate(new TextTruncateRequest("Hello", 10, null, null));

        assertThat(response.result()).isEqualTo("Hello");
        assertThat(response.truncated()).isFalse();
        assertThat(response.originalLength()).isEqualTo(5);
        assertThat(response.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("truncate - a fitting input is not rejected even when the ellipsis is longer than maxLength")
    void shouldNotValidateEllipsisWhenInputFits() {
        TextTruncateResponse response = service.truncate(new TextTruncateRequest("a", 1, "12345", null));

        assertThat(response.result()).isEqualTo("a");
        assertThat(response.truncated()).isFalse();
    }

    @Test
    @DisplayName("truncate - a hard cut with a null ellipsis defaults to '…'")
    void shouldHardCutWithDefaultEllipsis() {
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("abcdefghij", 5, null, Boolean.FALSE));

        assertThat(response.result()).isEqualTo("abcd…");
        assertThat(response.truncated()).isTrue();
        assertThat(response.originalLength()).isEqualTo(10);
        assertThat(response.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("truncate - a hard cut with a custom ellipsis")
    void shouldHardCutWithCustomEllipsis() {
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("abcdefghij", 5, "...", Boolean.FALSE));

        assertThat(response.result()).isEqualTo("ab...");
        assertThat(response.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("truncate - a word-boundary cut trims the trailing whitespace of the cut")
    void shouldCutAtWordBoundaryAndTrimTrailingWhitespace() {
        // "Hello  World" is 12 code points; available = 9 - 3 = 6, so the boundary at the
        // double space is kept and both spaces are trimmed from the cut.
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("Hello  World", 9, "...", Boolean.TRUE));

        assertThat(response.result()).isEqualTo("Hello...");
        assertThat(response.length()).isEqualTo(8);
    }

    @Test
    @DisplayName("truncate - a word-boundary cut picks the last whitespace at or before the limit")
    void shouldPickLastWhitespaceAtOrBeforeLimit() {
        // "aa bb cc dd" is 11 code points; the null ellipsis is '…' (1), so available = 8 - 1 = 7
        // and the last whitespace at or before index 7 sits at index 5.
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("aa bb cc dd", 8, null, Boolean.TRUE));

        assertThat(response.result()).isEqualTo("aa bb…");
        assertThat(response.originalLength()).isEqualTo(11);
        assertThat(response.length()).isEqualTo(6);
    }

    @Test
    @DisplayName("truncate - a word-boundary cut falls back to a hard cut when no whitespace fits")
    void shouldFallBackToHardCutWhenNoWhitespaceFits() {
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("abcdefghij", 5, "...", Boolean.TRUE));

        assertThat(response.result()).isEqualTo("ab...");
        assertThat(response.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("truncate - an empty ellipsis truncates without a marker")
    void shouldUseNoMarkerForEmptyEllipsis() {
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("abcdefghij", 5, "", Boolean.FALSE));

        assertThat(response.result()).isEqualTo("abcde");
        assertThat(response.truncated()).isTrue();
        assertThat(response.length()).isEqualTo(5);
    }

    @Test
    @DisplayName("truncate - a cut never splits a surrogate pair")
    void shouldKeepSurrogatePairsIntact() {
        // "ab😀cd😀ef" is 8 code points; maxLength 4 with the default ellipsis leaves 3 for content.
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest("ab😀cd😀ef", 4, null, null));

        assertThat(response.result()).isEqualTo("ab😀…");
        assertThat(response.originalLength()).isEqualTo(8);
        assertThat(response.length()).isEqualTo(4);
    }

    @Test
    @DisplayName("truncate - a maxLength that cannot hold content next to the ellipsis is rejected")
    void shouldRejectMaxLengthNotExceedingEllipsis() {
        assertThatThrownBy(() -> service.truncate(new TextTruncateRequest("abcdef", 1, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxLength must exceed the ellipsis length");

        assertThatThrownBy(() -> service.truncate(new TextTruncateRequest("abcdef", 5, "12345678", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxLength must exceed the ellipsis length");
    }

    @Test
    @DisplayName("word-frequency - ranks by count descending, then word ascending, and applies the limit")
    void shouldRankWordsDeterministically() {
        // counts: apple 3, pear 2, plum 2, fig 1 -> total 8, distinct 4
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest(
                        "apple pear plum apple pear plum apple fig", 4, null, null));

        assertThat(response.totalWords()).isEqualTo(8);
        assertThat(response.distinctWords()).isEqualTo(4);
        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word,
                TextWordFrequencyResponse.WordCount::count)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("apple", 3),
                        org.assertj.core.groups.Tuple.tuple("pear", 2),
                        org.assertj.core.groups.Tuple.tuple("plum", 2),
                        org.assertj.core.groups.Tuple.tuple("fig", 1));
    }

    @Test
    @DisplayName("word-frequency - tie on count is broken by word ascending")
    void shouldBreakTiesByWordAscending() {
        // zeta, beta, alpha all count 1 -> order alpha, beta, zeta
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest("zeta beta alpha", 3, null, null));

        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word)
                .containsExactly("alpha", "beta", "zeta");
    }

    @Test
    @DisplayName("word-frequency - limit truncates the top list while totals stay whole")
    void shouldTruncateTopWordsToLimit() {
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest("a b c d e", 2, null, null));

        assertThat(response.totalWords()).isEqualTo(5);
        assertThat(response.distinctWords()).isEqualTo(5);
        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word)
                .containsExactly("a", "b");
    }

    @Test
    @DisplayName("word-frequency - case-insensitive default folds tokens before counting")
    void shouldFoldTokensCaseInsensitivelyByDefault() {
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest("Apple apple APPLE", null, null, null));

        assertThat(response.totalWords()).isEqualTo(3);
        assertThat(response.distinctWords()).isEqualTo(1);
        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word,
                TextWordFrequencyResponse.WordCount::count)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("apple", 3));
    }

    @Test
    @DisplayName("word-frequency - caseSensitive=true keeps each spelling distinct")
    void shouldCountCaseSensitivelyWhenRequested() {
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest("Apple apple APPLE", null, true, null));

        assertThat(response.totalWords()).isEqualTo(3);
        assertThat(response.distinctWords()).isEqualTo(3);
        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word)
                .containsExactly("APPLE", "Apple", "apple");
    }

    @Test
    @DisplayName("word-frequency - ignoreWords are excluded from the totals and counts")
    void shouldExcludeIgnoreWordsFromTotals() {
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest(
                        "the cat and the dog and the cat", 10, null, List.of("the")));

        assertThat(response.totalWords()).isEqualTo(5);
        assertThat(response.distinctWords()).isEqualTo(3);
        assertThat(response.topWords()).extracting(TextWordFrequencyResponse.WordCount::word,
                TextWordFrequencyResponse.WordCount::count)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("and", 2),
                        org.assertj.core.groups.Tuple.tuple("cat", 2),
                        org.assertj.core.groups.Tuple.tuple("dog", 1));
    }

    @Test
    @DisplayName("word-frequency - ignoreWords use the same case folding as the tokens")
    void shouldFoldIgnoreWordsLikeTokens() {
        // ignoring "The" with the case-insensitive default also drops "the"
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest(
                        "the cat and the dog", 10, null, List.of("The")));

        assertThat(response.totalWords()).isEqualTo(3);
        assertThat(response.distinctWords()).isEqualTo(3);
    }

    @Test
    @DisplayName("word-frequency - no tokens yields zero totals and an empty list")
    void shouldReturnZeroTotalsWhenNoTokens() {
        TextWordFrequencyResponse response =
                service.wordFrequency(new TextWordFrequencyRequest("   ...  ", null, null, null));

        assertThat(response.totalWords()).isZero();
        assertThat(response.distinctWords()).isZero();
        assertThat(response.topWords()).isEmpty();
    }

    @Test
    @DisplayName("the word-frequency request validates limit, text bounds and ignoreWords shape")
    void shouldValidateWordFrequencyRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextWordFrequencyRequest(" ", null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("text is required");

            assertThat(validator.validate(new TextWordFrequencyRequest("abc", 0, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("limit must be at least 1");

            assertThat(validator.validate(new TextWordFrequencyRequest("abc", 101, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("limit must be at most 100");

            assertThat(validator.validate(new TextWordFrequencyRequest("abc", null, null, List.of("   "))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("ignoreWords entries must not be blank");

            // 1001 entries breaches the 1000-entry bound
            assertThat(validator.validate(new TextWordFrequencyRequest(
                    "abc", null, null, java.util.Collections.nCopies(1001, "x"))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("ignoreWords must contain at most 1000 entries");

            // an entry longer than 100 characters is rejected
            assertThat(validator.validate(new TextWordFrequencyRequest(
                    "abc", null, null, List.of("x".repeat(101)))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("each ignoreWords entry must be at most 100 characters");

            // a boundary-valid request passes
            assertThat(validator.validate(new TextWordFrequencyRequest(
                    "abc", 100, true, List.of("x".repeat(100))))).isEmpty();
        }
    }

    @Test
    @DisplayName("similarity - kitten/sitting has code-point distance 3 and similarity 0.571429")
    void shouldMeasureDistanceInCodePoints() {
        TextSimilarityResponse response =
                service.similarity(new TextSimilarityRequest("kitten", "sitting", null, null, null));

        assertThat(response.distance()).isEqualTo(3);
        assertThat(response.maxLength()).isEqualTo(7);
        assertThat(response.similarity()).isEqualTo(0.571429);
        assertThat(response.identical()).isFalse();
        assertThat(response.caseSensitive()).isFalse();
    }

    @Test
    @DisplayName("similarity - identical inputs have distance 0, similarity 1.0 and are identical")
    void shouldReportIdenticalInputsAsZeroDistance() {
        TextSimilarityResponse response =
                service.similarity(new TextSimilarityRequest("abc", "abc", null, null, null));

        assertThat(response.distance()).isZero();
        assertThat(response.maxLength()).isEqualTo(3);
        assertThat(response.similarity()).isEqualTo(1.0);
        assertThat(response.identical()).isTrue();
    }

    @Test
    @DisplayName("similarity - the default folds case with Locale.ROOT, caseSensitive=true does not")
    void shouldFoldCaseUnlessCaseSensitive() {
        TextSimilarityResponse folded =
                service.similarity(new TextSimilarityRequest("Hello", "hello", null, null, null));
        assertThat(folded.distance()).isZero();
        assertThat(folded.similarity()).isEqualTo(1.0);
        assertThat(folded.identical()).isTrue();
        assertThat(folded.caseSensitive()).isFalse();

        TextSimilarityResponse sensitive =
                service.similarity(new TextSimilarityRequest("Hello", "hello", true, null, null));
        assertThat(sensitive.distance()).isEqualTo(1);
        assertThat(sensitive.maxLength()).isEqualTo(5);
        assertThat(sensitive.similarity()).isEqualTo(0.8);
        assertThat(sensitive.identical()).isFalse();
        assertThat(sensitive.caseSensitive()).isTrue();
    }

    @Test
    @DisplayName("similarity - a supplementary code point counts as one edit, not two")
    void shouldCompareSupplementaryCodePoints() {
        // U+1F600 is a surrogate pair: two chars but one code point. The whitespace scheme is pinned so
        // the symbol stays inside the compared token (the default letter scheme drops code points that
        // are not letter-or-digit), keeping this a pure code-point-vs-char assertion.
        TextSimilarityResponse response =
                service.similarity(new TextSimilarityRequest("a\uD83D\uDE00b", "a\uD83D\uDE01b", null,
                        TokenizerScheme.WHITESPACE, null));

        assertThat(response.distance()).isEqualTo(1);
        assertThat(response.maxLength()).isEqualTo(3);
        assertThat(response.similarity()).isEqualTo(0.666667);
    }

    @Test
    @DisplayName("similarity - inputs at the 2000-code-point bound are accepted, one longer is rejected")
    void shouldRejectInputsOverTheCodePointBound() {
        String atBound = "a".repeat(TextService.MAX_SIMILARITY_CODE_POINTS);
        TextSimilarityResponse response =
                service.similarity(new TextSimilarityRequest(atBound, atBound, null, null, null));
        assertThat(response.distance()).isZero();
        assertThat(response.maxLength()).isEqualTo(2000);
        assertThat(response.identical()).isTrue();

        // 2001 supplementary code points are 4002 chars: the bound counts code points.
        String overBound = "\uD83D\uDE00".repeat(TextService.MAX_SIMILARITY_CODE_POINTS + 1);
        assertThatThrownBy(() -> service.similarity(new TextSimilarityRequest(overBound, "abc", null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("left must be at most 2000 code points");

        assertThatThrownBy(() -> service.similarity(new TextSimilarityRequest("abc", overBound, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("right must be at most 2000 code points");
    }

    @Test
    @DisplayName("similarity - the request validates both inputs and tolerates an absent caseSensitive")
    void shouldValidateSimilarityRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextSimilarityRequest(" ", "abc", null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("left is required");

            assertThat(validator.validate(new TextSimilarityRequest("abc", "   ", null, null, null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("right is required");

            assertThat(validator.validate(new TextSimilarityRequest("abc", "abd", null, null, null))).isEmpty();
        }
    }

    @Test
    @DisplayName("similarity - ignore words are removed from both inputs before the distance is measured")
    void similarityRemovesIgnoreWordsFromBothTexts() {
        TextSimilarityResponse filtered = service.similarity(new TextSimilarityRequest(
                "the cat sat", "the car sat", null, null, null, List.of("the")));
        TextSimilarityResponse baseline = service.similarity(
                new TextSimilarityRequest("cat sat", "car sat", null));

        // The dropped token is not replaced, so the default letter scheme joins "cat sat" and "car sat".
        assertThat(filtered.distance()).isEqualTo(1);
        assertThat(filtered.distance()).isEqualTo(baseline.distance());
        assertThat(filtered.maxLength()).isEqualTo(7);
        assertThat(filtered.similarity()).isEqualTo(0.857143);
        assertThat(filtered.identical()).isFalse();

        // Each entry matches a whole token, never a substring of one: "at" does not shorten "cat".
        TextSimilarityResponse tokenBoundary = service.similarity(new TextSimilarityRequest(
                "cat", "at", null, null, null, List.of("at")));
        assertThat(tokenBoundary.distance()).isEqualTo(3);
        assertThat(tokenBoundary.maxLength()).isEqualTo(3);
        assertThat(tokenBoundary.similarity()).isZero();
    }

    @Test
    @DisplayName("similarity - ignore words fold with Locale.ROOT when caseSensitive is absent or false")
    void similarityIgnoreWordsFoldCaseByDefault() {
        TextSimilarityResponse absentFlag = service.similarity(new TextSimilarityRequest(
                "the cat", "the car", null, null, null, List.of("THE")));
        assertThat(absentFlag.distance()).isEqualTo(1);
        assertThat(absentFlag.maxLength()).isEqualTo(3);
        assertThat(absentFlag.similarity()).isEqualTo(0.666667);
        assertThat(absentFlag.caseSensitive()).isFalse();

        TextSimilarityResponse falseFlag = service.similarity(new TextSimilarityRequest(
                "FOO cat", "foo car", false, null, null, List.of("foo")));
        assertThat(falseFlag.distance()).isEqualTo(1);
        assertThat(falseFlag.maxLength()).isEqualTo(3);
        assertThat(falseFlag.similarity()).isEqualTo(0.666667);
    }

    @Test
    @DisplayName("similarity - caseSensitive=true makes ignore word matching an exact comparison")
    void similarityIgnoreWordsAreExactWhenCaseSensitive() {
        TextSimilarityResponse notMatched = service.similarity(new TextSimilarityRequest(
                "the cat", "the car", true, null, null, List.of("THE")));
        assertThat(notMatched.distance()).isEqualTo(1);
        assertThat(notMatched.maxLength()).isEqualTo(7);
        assertThat(notMatched.similarity()).isEqualTo(0.857143);
        assertThat(notMatched.caseSensitive()).isTrue();

        TextSimilarityResponse matched = service.similarity(new TextSimilarityRequest(
                "THE cat", "THE car", true, null, null, List.of("THE")));
        assertThat(matched.distance()).isEqualTo(1);
        assertThat(matched.maxLength()).isEqualTo(3);
        assertThat(matched.similarity()).isEqualTo(0.666667);
    }

    @Test
    @DisplayName("similarity - distance, maxLength and similarity describe the filtered texts")
    void similarityReportsFilteredLengthAndScore() {
        TextSimilarityResponse response = service.similarity(new TextSimilarityRequest(
                "the cat sat on the mat", "the car sat on the log", null, null, null,
                List.of("the", "on")));
        assertThat(response.distance()).isEqualTo(4);
        assertThat(response.maxLength()).isEqualTo(11);
        assertThat(response.similarity()).isEqualTo(0.636364);
        assertThat(response.identical()).isFalse();

        // Every word ignored: both sides compare empty, so the maxLength == 0 guard reports 1.0.
        TextSimilarityResponse everythingIgnored = service.similarity(new TextSimilarityRequest(
                "the", "of", null, null, null, List.of("the", "of")));
        assertThat(everythingIgnored.distance()).isZero();
        assertThat(everythingIgnored.maxLength()).isZero();
        assertThat(everythingIgnored.similarity()).isEqualTo(1.0);
        assertThat(everythingIgnored.identical()).isTrue();
    }

    @Test
    @DisplayName("similarity - an absent or empty ignoreWords list reproduces the pre-change result")
    void similarityWithoutIgnoreWordsIsUnchanged() {
        TextSimilarityResponse implicit = service.similarity(
                new TextSimilarityRequest("kitten", "sitting", null));
        TextSimilarityResponse nullList = service.similarity(
                new TextSimilarityRequest("kitten", "sitting", null, null, null, null));
        TextSimilarityResponse emptyList = service.similarity(
                new TextSimilarityRequest("kitten", "sitting", null, null, null, List.of()));

        assertThat(implicit.distance()).isEqualTo(3);
        assertThat(implicit.maxLength()).isEqualTo(7);
        assertThat(implicit.similarity()).isEqualTo(0.571429);
        assertThat(nullList).isEqualTo(implicit);
        assertThat(emptyList).isEqualTo(implicit);
    }

    @Test
    @DisplayName("similarity - ignoreWords entries are capped and must not be blank")
    void shouldValidateSimilarityIgnoreWords() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextSimilarityRequest("abc", "abd", null, null, null, List.of("   "))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("ignoreWords entries must not be blank");

            assertThat(validator.validate(
                    new TextSimilarityRequest("abc", "abd", null, null, null, List.of("x".repeat(101)))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("each ignoreWords entry must be at most 100 characters");

            List<String> tooMany = new java.util.ArrayList<>();
            for (int index = 0; index < 1001; index++) {
                tooMany.add("w" + index);
            }
            assertThat(validator.validate(new TextSimilarityRequest("abc", "abd", null, null, null, tooMany)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("ignoreWords must contain at most 1000 entries");

            assertThat(validator.validate(new TextSimilarityRequest("abc", "abd", null, null, null, List.of("the"))))
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("diff - one replaced word is a single CHANGED token with a span on both sides (REQ-04, DOD-08)")
    void shouldPairRemovalAndAdditionAsOneChange() {
        TextDiffResponse response = service.diff(new TextDiffRequest("kitten", "sitting"));

        assertThat(response.identical()).isFalse();
        assertThat(response.caseSensitive()).isFalse();
        assertThat(response.added()).isEmpty();
        assertThat(response.removed()).isEmpty();
        assertThat(response.changed()).containsOnlyKeys("line[0].token[0]");
        TextDiffDetail detail = response.changed().get("line[0].token[0]");
        assertThat(detail.changeType()).isEqualTo(TextDiffDetail.CHANGED);
        assertThat(detail.oldToken()).isEqualTo("kitten");
        assertThat(detail.newToken()).isEqualTo("sitting");
        assertThat(detail.oldStartCodePoint()).isEqualTo(0);
        assertThat(detail.oldEndCodePoint()).isEqualTo(6);
        assertThat(detail.newStartCodePoint()).isEqualTo(0);
        assertThat(detail.newEndCodePoint()).isEqualTo(7);
        assertThat(response.summary()).isEqualTo("0 added, 0 removed, 1 changed");
    }

    @Test
    @DisplayName("diff - unchanged tokens are skipped and the addresses stay structural (REQ-04, DOD-08)")
    void shouldReportAddedAndRemovedTokens() {
        TextDiffResponse removal = service.diff(new TextDiffRequest("alpha beta gamma", "alpha beta"));

        assertThat(removal.changed()).isEmpty();
        assertThat(removal.added()).isEmpty();
        assertThat(removal.removed()).hasSize(1);
        TextDiffDetail detail = removal.removed().get(0);
        assertThat(detail.path()).isEqualTo("line[0].token[2]");
        assertThat(detail.changeType()).isEqualTo(TextDiffDetail.REMOVED);
        assertThat(detail.oldToken()).isEqualTo("gamma");
        assertThat(detail.newToken()).isNull();
        assertThat(detail.oldStartCodePoint()).isEqualTo(11);
        assertThat(detail.oldEndCodePoint()).isEqualTo(16);
        assertThat(detail.newStartCodePoint()).isEqualTo(-1);
        assertThat(detail.newEndCodePoint()).isEqualTo(-1);
        assertThat(removal.summary()).isEqualTo("0 added, 1 removed, 0 changed");

        TextDiffResponse addition = service.diff(new TextDiffRequest("alpha beta", "alpha beta gamma"));

        assertThat(addition.changed()).isEmpty();
        assertThat(addition.removed()).isEmpty();
        assertThat(addition.added()).hasSize(1);
        TextDiffDetail added = addition.added().get(0);
        assertThat(added.path()).isEqualTo("line[0].token[2]");
        assertThat(added.changeType()).isEqualTo(TextDiffDetail.ADDED);
        assertThat(added.oldToken()).isNull();
        assertThat(added.newToken()).isEqualTo("gamma");
        assertThat(added.oldStartCodePoint()).isEqualTo(-1);
        assertThat(added.oldEndCodePoint()).isEqualTo(-1);
        assertThat(added.newStartCodePoint()).isEqualTo(11);
        assertThat(added.newEndCodePoint()).isEqualTo(16);
        assertThat(addition.summary()).isEqualTo("1 added, 0 removed, 0 changed");
    }

    @Test
    @DisplayName("diff - identical inputs report no differences (REQ-04, DOD-02)")
    void shouldReportIdenticalInputs() {
        TextDiffResponse response = service.diff(new TextDiffRequest("Hello, World!", "Hello, World!"));

        assertThat(response.identical()).isTrue();
        assertThat(response.added()).isEmpty();
        assertThat(response.removed()).isEmpty();
        assertThat(response.changed()).isEmpty();
        assertThat(response.summary()).isEqualTo("No differences found");
    }

    @Test
    @DisplayName("diff - default folding makes Hello/hello identical, caseSensitive=true reports a change (REQ-04, DOD-02)")
    void shouldFoldDiffCaseUnlessCaseSensitive() {
        assertThat(service.diff(new TextDiffRequest("Hello", "hello")).identical()).isTrue();
        assertThat(service.diff(new TextDiffRequest("Hello", "hello", true)))
                .extracting(TextDiffResponse::identical, TextDiffResponse::caseSensitive)
                .containsExactly(false, true);
    }

    @Test
    @DisplayName("diff - tokens carry line/token paths and code-point-accurate spans (REQ-04, DOD-04)")
    void shouldDiffTokensWithCodePointAccuratePositions() {
        TextDiffResponse response = service.diff(new TextDiffRequest("\uD83D\uDC4D one", "\uD83D\uDC4D two"));

        // The emoji is not a LETTER token, so "one" is token 0 — but it starts at code point 2, not
        // at UTF-16 offset 3: the surrogate pair is a single position.
        assertThat(response.changed()).containsOnlyKeys("line[0].token[0]");
        TextDiffDetail detail = response.changed().get("line[0].token[0]");
        assertThat(detail.oldToken()).isEqualTo("one");
        assertThat(detail.oldStartCodePoint()).isEqualTo(2);
        assertThat(detail.oldEndCodePoint()).isEqualTo(5);
        assertThat(detail.newStartCodePoint()).isEqualTo(2);
        assertThat(detail.newEndCodePoint()).isEqualTo(5);
    }

    @Test
    @DisplayName("diff - line breaks advance the line index of the reported path (REQ-04, DOD-03)")
    void shouldAddressChangesPerLine() {
        TextDiffResponse response = service.diff(new TextDiffRequest("alpha\nbeta\ngamma", "alpha\nbeta\ndelta"));

        assertThat(response.changed()).containsOnlyKeys("line[2].token[0]");
        TextDiffDetail detail = response.changed().get("line[2].token[0]");
        assertThat(detail.oldStartCodePoint()).isEqualTo(11);
        assertThat(detail.oldEndCodePoint()).isEqualTo(16);
        assertThat(detail.newStartCodePoint()).isEqualTo(11);
        assertThat(detail.newEndCodePoint()).isEqualTo(16);
    }

    @Test
    @DisplayName("diff - an input over 2000 code points fails the code-point bound (REQ-01, DOD-04)")
    void shouldRejectDiffInputsOverTheCodePointBound() {
        assertThatThrownBy(() -> service.diff(new TextDiffRequest("a".repeat(2001), "abc")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("left must be at most 2000 code points");
        assertThatThrownBy(() -> service.diff(new TextDiffRequest("abc", "a".repeat(2001))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("right must be at most 2000 code points");

        // 2000 supplementary code points are 4000 UTF-16 units and still inside the code-point bound.
        assertThat(service.diff(new TextDiffRequest("\uD83D\uDC4D".repeat(2000), "\uD83D\uDC4D".repeat(2000)))
                .identical()).isTrue();
    }

    @Test
    @DisplayName("diff - TextDiffRequest validation: blank sides, code-point bound, pattern and timeoutMs (REQ-01, DOD-09)")
    void shouldValidateTextDiffRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new TextDiffRequest("  ", "abc")))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("left is required");

            assertThat(validator.validate(new TextDiffRequest("abc", "")))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("right is required");

            assertThat(validator.validate(new TextDiffRequest("a".repeat(2001), "abc")))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("left must be at most 2000 code points");

            // The bound counts code points: 2000 supplementary characters are 4000 UTF-16 units.
            assertThat(validator.validate(new TextDiffRequest("\uD83D\uDC4D".repeat(2000),
                    "\uD83D\uDC4D".repeat(2000)))).isEmpty();
            assertThat(validator.validate(new TextDiffRequest("abc", "\uD83D\uDC4D".repeat(2001))))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("right must be at most 2000 code points");

            assertThat(validator.validate(new TextDiffRequest("abc", "abd", null, null, "a".repeat(513), null)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("pattern must be at most 512 characters");

            assertThat(validator.validate(new TextDiffRequest("abc", "abd", null, null, null, -1)))
                    .extracting(ConstraintViolation::getMessage)
                    .contains("timeoutMs must be at least 0");

            assertThat(validator.validate(new TextDiffRequest("abc", "abd"))).isEmpty();
        }
    }

    @Test
    @DisplayName("diff - the same request always yields the same result, so a journal replay can verify it (REQ-04, DOD-05)")
    void shouldBeDeterministicForReplay() {
        TextDiffRequest request = new TextDiffRequest("the quick brown fox", "the quick red fox", null,
                TokenizerScheme.WHITESPACE, null, null);

        TextDiffResponse first = service.diff(request);
        TextDiffResponse second = service.diff(request);

        assertThat(second).isEqualTo(first);
        assertThat(first.changed()).containsOnlyKeys("line[0].token[2]");
        assertThat(first.changed().get("line[0].token[2]").oldToken()).isEqualTo("brown");
        assertThat(first.changed().get("line[0].token[2]").newToken()).isEqualTo("red");
    }

    @Test
    @DisplayName("diff - case folding, regex tokenization and the regex timeout all apply to diff (REQ-04, DOD-07)")
    void shouldApplyCaseAndTokenizerRulesToDiff() {
        // caseSensitive absent/false folds with Locale.ROOT, so both sides are the same tokens.
        assertThat(service.diff(new TextDiffRequest("Alpha Beta", "alpha beta")).identical()).isTrue();

        // caseSensitive=true makes token matching exact.
        TextDiffResponse exact = service.diff(new TextDiffRequest("Alpha Beta", "alpha beta", true));
        assertThat(exact.identical()).isFalse();
        assertThat(exact.changed()).containsOnlyKeys("line[0].token[0]", "line[0].token[1]");
        assertThat(exact.summary()).isEqualTo("0 added, 0 removed, 2 changed");

        // tokenizer=regex takes its tokens from the matches of the caller's pattern.
        TextDiffResponse regex = service.diff(new TextDiffRequest("abcABCdef", "abcXYZdef", null,
                TokenizerScheme.REGEX, "[A-Z]+", null));
        assertThat(regex.changed()).containsOnlyKeys("line[0].token[0]");
        TextDiffDetail changed = regex.changed().get("line[0].token[0]");
        assertThat(changed.oldToken()).isEqualTo("ABC");
        assertThat(changed.newToken()).isEqualTo("XYZ");
        assertThat(changed.oldStartCodePoint()).isEqualTo(3);
        assertThat(changed.oldEndCodePoint()).isEqualTo(6);
        assertThat(changed.newStartCodePoint()).isEqualTo(3);
        assertThat(changed.newEndCodePoint()).isEqualTo(6);

        // The regex token path reuses the budgeted char sequence: an exhausted budget surfaces as
        // RegexTimeoutException (HTTP 422 REGEX_TIMEOUT) naming the effective budget.
        TextService stepping = new TextService(200, new SteppingClock(0L, 1L));
        TextDiffRequest catastrophic = new TextDiffRequest("a".repeat(500) + "b", "plain", null,
                TokenizerScheme.REGEX, "(a+)+$", null);
        assertThatThrownBy(() -> stepping.diff(catastrophic))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessageContaining("timed out after 200 ms");
    }

    @Test
    @DisplayName("diff - the cell and change budgets fail fast instead of an OOM or an unbounded result (REQ-04, DOD-10)")
    void shouldRejectDiffExceedingCellAndChangeBudgets() {
        // 1000 regex tokens per side with no common prefix or suffix: (1001 x 1001) cells is over the
        // 1_000_000-token-pair budget and is refused before a single matrix row is allocated.
        TextDiffRequest tooManyCells = new TextDiffRequest("ab".repeat(500), "cd".repeat(500), null,
                TokenizerScheme.REGEX, "[a-z]", null);
        assertThatThrownBy(() -> service.diff(tooManyCells))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text diff exceeds the 1000000-token-pair budget");

        // 2000 removals and one addition: the 1001st reported change trips the change budget.
        TextDiffRequest tooManyChanges = new TextDiffRequest("ab".repeat(1000), "z", null,
                TokenizerScheme.REGEX, "[a-z]", null);
        assertThatThrownBy(() -> service.diff(tooManyChanges))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("diff must not contain more than 1000 changes");

        // The guards are not new limits on in-bound input: 999 details, one below the cap, are served.
        TextDiffResponse atBudget = service.diff(new TextDiffRequest("a".repeat(999), "z", null,
                TokenizerScheme.REGEX, "[a-z]", null));
        assertThat(atBudget.added().size() + atBudget.removed().size() + atBudget.changed().size())
                .as("in-bound diffs just under MAX_TEXT_DIFF_CHANGES are still reported")
                .isEqualTo(999);
    }

    @Test
    @DisplayName("wrap - greedy fill never exceeds maxLineLength code points and is a pure function")
    void shouldWrapGreedilyAtMaxLineLength() {
        TextWrapResponse response = service.wrap(new TextWrapRequest(
                "the quick brown fox jumps over the lazy dog", 11, null));

        // 11-code-point budget: "the quick" (9) is filled greedily, "brown fox" (9) next.
        assertThat(response.result()).isEqualTo("the quick\nbrown fox\njumps over\nthe lazy\ndog");
        assertThat(response.lineCount()).isEqualTo(5);
        assertThat(response.longestLineLength()).isEqualTo(10);
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(response.result().codePointCount(0, response.result().length()));

        // A word that exactly fills the budget is not split, and an already-wrapped text is a fixed
        // point: same input, same output, changed == false.
        TextWrapRequest exact = new TextWrapRequest("hello world", 11, null);
        assertThat(service.wrap(exact).result()).isEqualTo("hello world");
        assertThat(service.wrap(exact).changed()).isFalse();
        assertThat(service.wrap(exact)).isEqualTo(service.wrap(exact));
    }

    @Test
    @DisplayName("wrap - separator runs collapse to one U+0020 and lines join with U+000A (REQ-02, DOD-05)")
    void shouldCollapseWhitespaceRunsToSingleSpace() {
        TextWrapResponse response = service.wrap(new TextWrapRequest("  alpha \t\t beta \n\n gamma  ", 100, false));

        // Leading/trailing whitespace is dropped and every run becomes one space on one line.
        assertThat(response.result()).isEqualTo("alpha beta gamma");
        assertThat(response.lineCount()).isEqualTo(1);
        assertThat(response.longestLineLength()).isEqualTo(16);
        assertThat(response.changed()).isTrue();

        // U+00A0 and U+2007 are not Character.isWhitespace: they stay inside a token and never break.
        // The eight-code-point token is overlong at width 3, yet it is emitted whole on one line,
        // because neither no-break space is a separator.
        String noBreak = "aa\u00A0bb\u2007cc";
        TextWrapResponse unbroken = service.wrap(new TextWrapRequest(noBreak, 3, false));
        assertThat(unbroken.result()).isEqualTo(noBreak);
        assertThat(unbroken.changed()).isFalse();
        assertThat(unbroken.lineCount()).isEqualTo(1);
        assertThat(unbroken.longestLineLength()).isEqualTo(8);

        // With room for the whole token and chunking allowed, there is still no break opportunity.
        TextWrapResponse exactFit = service.wrap(new TextWrapRequest(noBreak, 8, true));
        assertThat(exactFit.result()).isEqualTo(noBreak);
        assertThat(exactFit.changed()).isFalse();
        assertThat(exactFit.lineCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("wrap - breakLongWords=false keeps an overlong word intact on its own line (REQ-02, DOD-02)")
    void shouldKeepOverlongWordIntactWhenBreakLongWordsFalse() {
        String text = "hi abcdefghijkl";
        // Absent and explicit false behave identically: the 12-code-point token stays whole.
        assertThat(service.wrap(new TextWrapRequest(text, 5, null)).result())
                .isEqualTo("hi\nabcdefghijkl");
        TextWrapResponse response = service.wrap(new TextWrapRequest(text, 5, false));
        assertThat(response.result()).isEqualTo("hi\nabcdefghijkl");
        assertThat(response.lineCount()).isEqualTo(2);
        assertThat(response.longestLineLength()).isEqualTo(12);
        assertThat(response.changed()).isTrue();
    }

    @Test
    @DisplayName("wrap - breakLongWords=true chunks at code-point boundaries, never splitting a surrogate pair (DOD-02)")
    void shouldChunkOverlongWordWithoutSplittingAstralPairs() {
        String astral = "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00";
        // Three supplementary code points (six chars) at a one-code-point budget: three lines.
        TextWrapResponse one = service.wrap(new TextWrapRequest(astral, 1, true));
        assertThat(one.result()).isEqualTo("\uD83D\uDE00\n\uD83D\uDE00\n\uD83D\uDE00");
        assertThat(one.lineCount()).isEqualTo(3);
        assertThat(one.longestLineLength()).isEqualTo(1);
        assertThat(one.length()).isEqualTo(5);

        // Two code points per line: one line of two code points (four chars) plus the remainder.
        TextWrapResponse two = service.wrap(new TextWrapRequest(astral, 2, true));
        assertThat(two.result()).isEqualTo("\uD83D\uDE00\uD83D\uDE00\n\uD83D\uDE00");
        assertThat(two.lineCount()).isEqualTo(2);
        assertThat(two.longestLineLength()).isEqualTo(2);

        // Every emitted line stays inside the budget and no line holds a lone surrogate.
        for (String line : two.result().split("\n", -1)) {
            assertThat(line.codePointCount(0, line.length())).isLessThanOrEqualTo(2);
            assertThat(Character.isHighSurrogate(line.charAt(line.length() - 1))).isFalse();
        }

        // An overlong token never shares a line with the preceding word, and mixing stays bounded.
        TextWrapResponse mixed = service.wrap(new TextWrapRequest("ab abcdefg cd", 4, true));
        assertThat(mixed.result()).isEqualTo("ab\nabcd\nefg\ncd");
        assertThat(mixed.lineCount()).isEqualTo(4);
        assertThat(mixed.longestLineLength()).isEqualTo(4);
    }

    @Test
    @DisplayName("wrap - out-of-contract input and oversized results are rejected by the service (REQ-02)")
    void shouldRejectInvalidWrapRequestsAndOversizedResult() {
        // Ordered guards: blank text, then the code-point text bound, then the width bound.
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("   ", 10, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest(null, 10, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("a".repeat(1_000_001), 10, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 code points");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("abc", 0, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxLineLength must be 1..1000000");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("abc", -1, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxLineLength must be 1..1000000");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("abc", 1_000_001, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxLineLength must be 1..1000000");
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("abc", null, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxLineLength must be 1..1000000");

        // The in-bound text budget alone is not enough: chunking at width 1 projects 1,000,001 code
        // points and trips the result bound before the builder would cross it.
        assertThatThrownBy(() -> service.wrap(new TextWrapRequest("a".repeat(500_001), 1, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("wrapped result exceeds 1000000 characters");

        // Just under the result bound is served: 499,999 code points fit into 1,000,000 with wide
        // lines, and the boundary case of exactly 1,000,000 code points is accepted.
        TextWrapResponse atBound = service.wrap(new TextWrapRequest("a".repeat(1_000_000), 1_000_000, false));
        assertThat(atBound.lineCount()).isEqualTo(1);
        assertThat(atBound.length()).isEqualTo(1_000_000);
        assertThat(atBound.changed()).isFalse();
    }

    @Test
    @DisplayName("lines TRIM strips every line and normalises CRLF and CR to LF, keeping a trailing empty line")
    void shouldNormalizeCrlfAndCrPreservingTrailingEmptyLine() {
        TextLinesResponse response = service.lines(
                new TextLinesRequest("  a  \r\n\tb\r c \n", "TRIM", null));

        // the trailing newline survives as an empty line, so the LF count is preserved
        assertThat(response.result()).isEqualTo("a\nb\nc\n");
        assertThat(response.operation()).isEqualTo("TRIM");
        assertThat(response.inputLineCount()).isEqualTo(4);
        assertThat(response.outputLineCount()).isEqualTo(4);
        assertThat(response.removedEmptyLines()).isZero();
        assertThat(response.removedDuplicates()).isZero();
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(6);

        // a lowercase operation is canonicalised in the echo, like every other text route
        assertThat(service.lines(new TextLinesRequest("x", "trim", false)).operation()).isEqualTo("TRIM");

        // every break flavour becomes LF, and only a trailing break keeps a trailing empty line
        TextLinesResponse mixedBreaks = service.lines(new TextLinesRequest("a\r\nb\rc\n", "TRIM", false));
        assertThat(mixedBreaks.result()).isEqualTo("a\nb\nc\n");
        assertThat(mixedBreaks.inputLineCount()).isEqualTo(4);
        assertThat(mixedBreaks.outputLineCount()).isEqualTo(4);

        TextLinesResponse noTrailingBreak = service.lines(new TextLinesRequest("a\r\nb", "TRIM", false));
        assertThat(noTrailingBreak.result()).isEqualTo("a\nb");
        assertThat(noTrailingBreak.inputLineCount()).isEqualTo(2);
        assertThat(noTrailingBreak.outputLineCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("lines REMOVE_EMPTY drops blank and whitespace-only lines and counts them")
    void shouldRemoveEmptyLinesAndCountThem() {
        TextLinesResponse response = service.lines(
                new TextLinesRequest("  a  \r\n\r\n\tb\n\n", "REMOVE_EMPTY", false));

        // kept lines keep their original text; only the blank ones are counted out
        assertThat(response.result()).isEqualTo("  a  \n\tb");
        assertThat(response.inputLineCount()).isEqualTo(5);
        assertThat(response.outputLineCount()).isEqualTo(2);
        assertThat(response.removedEmptyLines()).isEqualTo(3);
        assertThat(response.removedDuplicates()).isZero();
        assertThat(response.changed()).isTrue();
        assertThat(response.length()).isEqualTo(8);
    }

    @Test
    @DisplayName("lines DEDUPE and SORT fold case by default, keep the first occurrence verbatim and stay stable")
    void shouldDedupeAndSortCaseInsensitivelyKeepingFirstOccurrence() {
        String mixed = "Alpha\nalpha\nBETA\nbeta";

        TextLinesResponse folded = service.lines(new TextLinesRequest(mixed, "DEDUPE", null));

        // the folded keys are alpha, alpha, beta, beta: the first occurrence keeps its own casing
        assertThat(folded.result()).isEqualTo("Alpha\nBETA");
        assertThat(folded.inputLineCount()).isEqualTo(4);
        assertThat(folded.outputLineCount()).isEqualTo(2);
        assertThat(folded.removedDuplicates()).isEqualTo(2);
        assertThat(folded.removedEmptyLines()).isZero();
        assertThat(folded.changed()).isTrue();
        assertThat(folded.length()).isEqualTo(10);

        // caseSensitive=true makes differently-cased lines distinct, so nothing is removed
        TextLinesResponse exact = service.lines(new TextLinesRequest(mixed, "DEDUPE", true));

        assertThat(exact.result()).isEqualTo(mixed);
        assertThat(exact.removedDuplicates()).isZero();
        assertThat(exact.outputLineCount()).isEqualTo(4);
        assertThat(exact.changed()).isFalse();
        assertThat(exact.length()).isEqualTo(21);

        // equal folded keys keep their input order: ascending is already the input order
        TextLinesResponse ascending = service.lines(new TextLinesRequest(mixed, "SORT_ASC", false));

        assertThat(ascending.result()).isEqualTo(mixed);
        assertThat(ascending.inputLineCount()).isEqualTo(4);
        assertThat(ascending.outputLineCount()).isEqualTo(4);
        assertThat(ascending.changed()).isFalse();
        assertThat(ascending.length()).isEqualTo(21);

        TextLinesResponse descending = service.lines(new TextLinesRequest(mixed, "SORT_DESC", false));

        // the sort is stable in both directions: equal folded keys keep their input order
        assertThat(descending.result()).isEqualTo("BETA\nbeta\nAlpha\nalpha");
        assertThat(descending.changed()).isTrue();

        // caseSensitive=true falls back to a plain code-point order
        assertThat(service.lines(new TextLinesRequest(mixed, "SORT_ASC", true)).result())
                .isEqualTo("Alpha\nBETA\nalpha\nbeta");
        assertThat(service.lines(new TextLinesRequest(mixed, "SORT_DESC", true)).result())
                .isEqualTo("beta\nalpha\nBETA\nAlpha");
    }

    @Test
    @DisplayName("lines reports counters, changed and code-point length for every operation")
    void shouldApplyEveryLinesOperation() {
        TextLinesResponse dedupe = service.lines(new TextLinesRequest("b\na\nb", "DEDUPE", false));
        assertThat(dedupe.result()).isEqualTo("b\na");
        assertThat(dedupe.removedDuplicates()).isEqualTo(1);
        assertThat(dedupe.removedEmptyLines()).isZero();
        assertThat(dedupe.inputLineCount()).isEqualTo(3);
        assertThat(dedupe.outputLineCount()).isEqualTo(2);
        assertThat(dedupe.changed()).isTrue();
        assertThat(dedupe.length()).isEqualTo(3);

        TextLinesResponse removeEmpty = service.lines(new TextLinesRequest("a\n\n b \n", "REMOVE_EMPTY", false));
        assertThat(removeEmpty.result()).isEqualTo("a\n b ");
        assertThat(removeEmpty.removedEmptyLines()).isEqualTo(2);
        assertThat(removeEmpty.removedDuplicates()).isZero();
        assertThat(removeEmpty.inputLineCount()).isEqualTo(4);
        assertThat(removeEmpty.outputLineCount()).isEqualTo(2);
        assertThat(removeEmpty.changed()).isTrue();

        // unchanged results report changed=false and the untrimmed line count
        TextLinesResponse idle = service.lines(new TextLinesRequest("a\nb", "TRIM", false));
        assertThat(idle.result()).isEqualTo("a\nb");
        assertThat(idle.changed()).isFalse();
        assertThat(idle.length()).isEqualTo(3);

        // the trailing empty line is not silently dropped by TRIM
        TextLinesResponse trailing = service.lines(new TextLinesRequest("a\nb\n", "TRIM", false));
        assertThat(trailing.result()).isEqualTo("a\nb\n");
        assertThat(trailing.inputLineCount()).isEqualTo(3);
        assertThat(trailing.outputLineCount()).isEqualTo(3);
        assertThat(trailing.changed()).isFalse();

        TextLinesResponse sortedDescending = service.lines(new TextLinesRequest("b\na", "SORT_DESC", false));
        assertThat(sortedDescending.result()).isEqualTo("b\na");
        assertThat(sortedDescending.removedEmptyLines()).isZero();
        assertThat(sortedDescending.removedDuplicates()).isZero();
        assertThat(sortedDescending.changed()).isFalse();

        // length is measured in code points, not UTF-16 chars
        TextLinesResponse emoji = service.lines(new TextLinesRequest("😀\n😀", "SORT_ASC", false));
        assertThat(emoji.length()).isEqualTo(3);
        assertThat(emoji.changed()).isFalse();
    }

    @Test
    @DisplayName("lines rejects blank text, unknown operations, oversized input and oversized results")
    void shouldRejectOutOfContractLinesRequests() {
        assertThatThrownBy(() -> service.lines(new TextLinesRequest(null, "TRIM", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.lines(new TextLinesRequest("   ", "TRIM", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.lines(new TextLinesRequest("abc", "SHUFFLE", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported operation: 'SHUFFLE'. Allowed values: "
                        + "TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC");
        assertThatThrownBy(() -> service.lines(new TextLinesRequest("abc", null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported operation");
        assertThatThrownBy(() -> service.lines(new TextLinesRequest("a".repeat(1_000_001), "TRIM", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 code points");

        // 500_001 astral code points pass the input budget but join to 1_000_002 characters
        assertThatThrownBy(() -> service.lines(new TextLinesRequest("😀".repeat(500_001), "TRIM", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text-lines result exceeds 1000000 characters");

        // exactly at the result bound is accepted
        TextLinesResponse atBound = service.lines(new TextLinesRequest("😀".repeat(500_000), "TRIM", null));
        assertThat(atBound.length()).isEqualTo(500_000);
        assertThat(atBound.changed()).isFalse();
    }

    @Test
    @DisplayName("the lines request contract rejects blank text, an unknown operation and oversized text")
    void shouldValidateLinesRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            Set<ConstraintViolation<TextLinesRequest>> blankText =
                    validator.validate(new TextLinesRequest("   ", "TRIM", false));
            assertThat(blankText).extracting(ConstraintViolation::getMessage)
                    .containsExactly("text is required");

            Set<ConstraintViolation<TextLinesRequest>> unknownOperation =
                    validator.validate(new TextLinesRequest("abc", "SHUFFLE", null));
            assertThat(unknownOperation).extracting(ConstraintViolation::getMessage)
                    .contains("Supported operations: TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC");

            // the operation token is case-sensitive on the wire (plan §4.1), unlike TextTransformRequest
            Set<ConstraintViolation<TextLinesRequest>> lowercaseOperation =
                    validator.validate(new TextLinesRequest("abc", "sort_asc", false));
            assertThat(lowercaseOperation).extracting(ConstraintViolation::getMessage)
                    .containsExactly("Supported operations: TRIM, REMOVE_EMPTY, DEDUPE, SORT_ASC, SORT_DESC");

            Set<ConstraintViolation<TextLinesRequest>> oversized =
                    validator.validate(new TextLinesRequest("a".repeat(1_000_001), "TRIM", false));
            assertThat(oversized).extracting(ConstraintViolation::getMessage)
                    .containsExactly("text must be at most 1000000 code points");
        }
    }
}
