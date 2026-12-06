package com.example.utiltools.text;

import com.example.utiltools.text.dto.TextMatchDetail;
import com.example.utiltools.text.dto.TextMatchRequest;
import com.example.utiltools.text.dto.TextMatchResponse;
import com.example.utiltools.text.exception.RegexTimeoutException;
import com.example.utiltools.text.service.TextService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Service-level contract of {@code TextService.matches} (REQ-03): ordering, case handling, half-open
 * code-point spans, the {@code limit} report bound, zero-width skipping and both failure modes.
 */
class TextMatchServiceTest {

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
            return Instant.ofEpochMilli(nowMs);
        }

        @Override
        public long millis() {
            long current = nowMs;
            nowMs += stepMs;
            return current;
        }
    }

    private static List<String> values(TextMatchResponse response) {
        List<String> values = new ArrayList<>();
        for (TextMatchDetail detail : response.matches()) {
            values.add(detail.value());
        }
        return values;
    }

    @Test
    @DisplayName("matches - reports matches in input order and honours the effective case sensitivity (REQ-03, DOD-07)")
    void shouldReturnOrderedMatchesAndRespectCaseSensitivity() {
        // Absent flag: case-sensitive, and the effective flag is echoed as true.
        TextMatchResponse sensitive = service.matches(
                new TextMatchRequest("foo Foo FOO", "foo", null, null, null));
        assertThat(values(sensitive)).containsExactly("foo");
        assertThat(sensitive.totalMatches()).isEqualTo(1);
        assertThat(sensitive.truncated()).isFalse();
        assertThat(sensitive.caseSensitive()).isTrue();

        // caseInsensitive=true folds inside the matcher and reports every occurrence in input order.
        TextMatchResponse insensitive = service.matches(
                new TextMatchRequest("foo Foo FOO", "foo", true, null, null));
        assertThat(values(insensitive)).containsExactly("foo", "Foo", "FOO");
        assertThat(insensitive.totalMatches()).isEqualTo(3);
        assertThat(insensitive.caseSensitive()).isFalse();

        // D-1: the fold is Unicode-aware, so the Kelvin sign (U+212A) matches an ASCII 'k'...
        TextMatchResponse unicodeFold = service.matches(
                new TextMatchRequest("k \u212A", "k", true, null, null));
        assertThat(unicodeFold.totalMatches()).isEqualTo(2);
        // ...while the case-sensitive path only sees the ASCII one.
        TextMatchResponse unicodeStrict = service.matches(
                new TextMatchRequest("k \u212A", "k", false, null, null));
        assertThat(unicodeStrict.totalMatches()).isEqualTo(1);
        assertThat(unicodeStrict.caseSensitive()).isTrue();
    }

    @Test
    @DisplayName("matches - half-open code-point spans slice the original astral text (REQ-03, DOD-02)")
    void shouldReturnCodePointSpansThatSliceAstralText() {
        String text = "a\uD83D\uDE00b\uD83D\uDE00";
        TextMatchResponse response = service.matches(
                new TextMatchRequest(text, "\\x{1F600}", null, null, null));

        assertThat(response.totalMatches()).isEqualTo(2);
        assertThat(response.truncated()).isFalse();
        assertThat(response.matches()).containsExactly(
                new TextMatchDetail("\uD83D\uDE00", 1, 2),
                new TextMatchDetail("\uD83D\uDE00", 3, 4));

        // The reported span must re-slice the ORIGINAL text to the reported value, in code points.
        List<Integer> codePoints = text.codePoints().boxed().toList();
        for (TextMatchDetail detail : response.matches()) {
            int[] slice = codePoints.subList(detail.startCodePoint(), detail.endCodePoint())
                    .stream().mapToInt(Integer::intValue).toArray();
            assertThat(new String(slice, 0, slice.length)).isEqualTo(detail.value());
            assertThat(detail.value().codePointCount(0, detail.value().length()))
                    .isEqualTo(detail.endCodePoint() - detail.startCodePoint());
        }
    }

    @Test
    @DisplayName("matches - a limit below the match count reports exactly limit entries with the full total (REQ-03, DOD-03)")
    void shouldTruncateToLimitAndKeepFullTotal() {
        TextMatchResponse response = service.matches(
                new TextMatchRequest("1 2 3 4 5", "\\d", null, 3, null));

        assertThat(values(response)).containsExactly("1", "2", "3");
        assertThat(response.matches()).hasSize(3);
        assertThat(response.totalMatches()).isEqualTo(5);
        assertThat(response.truncated()).isTrue();
        assertThat(response.matches().get(2).startCodePoint()).isEqualTo(4);
        assertThat(response.matches().get(2).endCodePoint()).isEqualTo(5);

        // An explicit limit above the match count is not truncation.
        TextMatchResponse roomy = service.matches(
                new TextMatchRequest("1 2 3 4 5", "\\d", null, 1000, null));
        assertThat(roomy.matches()).hasSize(5);
        assertThat(roomy.totalMatches()).isEqualTo(5);
        assertThat(roomy.truncated()).isFalse();

        // Absent limit defaults to 100: 150 matches report 100 and stay truthful about the total.
        TextMatchResponse defaulted = service.matches(
                new TextMatchRequest("x".repeat(150), "x", null, null, null));
        assertThat(defaulted.matches()).hasSize(100);
        assertThat(defaulted.totalMatches()).isEqualTo(150);
        assertThat(defaulted.truncated()).isTrue();
    }

    @Test
    @DisplayName("matches - zero-width matches are neither reported nor counted (REQ-07, DOD-08)")
    void shouldSkipZeroWidthMatches() {
        TextMatchResponse response = service.matches(
                new TextMatchRequest("bbb", "a*", null, null, null));

        assertThat(response.matches()).isEmpty();
        assertThat(response.totalMatches()).isZero();
        assertThat(response.truncated()).isFalse();

        // A pattern that alternates empty and non-empty matches only reports the non-empty ones.
        TextMatchResponse mixed = service.matches(
                new TextMatchRequest("a ab", "a*", null, null, null));
        assertThat(values(mixed)).containsExactly("a", "a");
        assertThat(mixed.totalMatches()).isEqualTo(2);
    }

    @Test
    @DisplayName("matches - a non-compiling pattern is an IllegalArgumentException, not a timeout (REQ-03)")
    void shouldRejectInvalidPattern() {
        assertThatThrownBy(() -> service.matches(new TextMatchRequest("abc", "a(", null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid regex pattern 'a('");
    }

    @Test
    @DisplayName("matches - an exhausted budget throws RegexTimeoutException naming the effective budget (REQ-03)")
    void shouldTimeOutWithTheEffectiveBudget() {
        // The configured ceiling is the budget when the request does not tighten it.
        TextService configured = new TextService(200, new SteppingClock(0L, 1L));
        assertThatThrownBy(() -> configured.matches(
                new TextMatchRequest("a".repeat(500) + "b", "(a+)+$", null, null, null)))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessageContaining("timed out after 200 ms");

        // A smaller timeoutMs only tightens the ceiling, and that tightened budget is what is reported.
        TextService tightened = new TextService(200, new SteppingClock(0L, 1L));
        assertThatThrownBy(() -> tightened.matches(
                new TextMatchRequest("a".repeat(500) + "b", "(a+)+$", null, null, 1)))
                .isInstanceOf(RegexTimeoutException.class)
                .hasMessageContaining("timed out after 1 ms");
    }
}
