package com.example.utiltools.text;

import com.example.utiltools.text.dto.TextTruncateRequest;
import com.example.utiltools.text.dto.TextTruncateResponse;
import com.example.utiltools.text.service.TextService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the code-point bounds of {@link TextTruncateRequest} in isolation, without a Spring context, and
 * proves that {@link TextService#truncate(TextTruncateRequest)} enforces the same {@code text} bound for
 * callers that never pass through bean validation.
 *
 * <p>Every case pairs an astral value (a supplementary code point is two UTF-16 units) with a BMP value of
 * the same length, so a regression back to {@code @Size}-style UTF-16 counting fails here.</p>
 */
class TextTruncateRequestValidationTest {

    /** U+1F44D THUMBS UP SIGN: one code point, two UTF-16 units. */
    private static final String ASTRAL = "\uD83D\uDC4D";

    private static final String TEXT_BOUND_MESSAGE = "text must be at most 1000000 code points";

    private static final String ELLIPSIS_BOUND_MESSAGE = "ellipsis must be at most 16 code points";

    @Test
    @DisplayName("text is bounded in code points: 500001 emoji pass, 1000001 code points are rejected, null stays @NotBlank-only")
    void shouldBoundTextInCodePoints() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            // 500001 astral code points are 1000002 UTF-16 units: exactly one unit over the old @Size cap,
            // and half of the documented code-point budget.
            String astralText = ASTRAL.repeat(500_001);
            assertThat(astralText.length())
                    .as("500001 astral code points must be 1000002 UTF-16 units")
                    .isEqualTo(1_000_002);
            assertThat(astralText.codePointCount(0, astralText.length())).isEqualTo(500_001);

            assertThat(validator.validate(new TextTruncateRequest(astralText, 1_000_000, null, false)))
                    .as("500001 astral code points (1000002 UTF-16 units) are inside the 1000000-code-point budget")
                    .isEmpty();

            assertThat(validator.validate(new TextTruncateRequest("a".repeat(1_000_000), 10, null, false)))
                    .as("exactly 1000000 code points must be accepted (the bound is inclusive)")
                    .isEmpty();

            Set<ConstraintViolation<TextTruncateRequest>> overBound =
                    validator.validate(new TextTruncateRequest("a".repeat(1_000_001), 10, null, false));

            assertThat(overBound).hasSize(1);
            assertThat(overBound).extracting(ConstraintViolation::getMessage)
                    .containsExactly(TEXT_BOUND_MESSAGE);
            assertThat(overBound).extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly("textWithinCodePointBound");

            // The derived property is null-safe, so @NotBlank stays the sole message for a null text.
            assertThat(validator.validate(new TextTruncateRequest(null, 10, null, false)))
                    .as("@AssertTrue must not add a second violation to a null text")
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly("text is required");
        }
    }

    @Test
    @DisplayName("ellipsis is bounded in code points: 9 emoji pass, 17 code points are rejected, null is allowed")
    void shouldBoundEllipsisInCodePoints() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            String astralEllipsis = ASTRAL.repeat(9);
            assertThat(astralEllipsis.length())
                    .as("9 astral code points must be 18 UTF-16 units")
                    .isEqualTo(18);
            assertThat(astralEllipsis.codePointCount(0, astralEllipsis.length())).isEqualTo(9);

            assertThat(validator.validate(new TextTruncateRequest("hello", 10, astralEllipsis, false)))
                    .as("9 astral code points (18 UTF-16 units) are inside the 16-code-point budget")
                    .isEmpty();

            assertThat(validator.validate(new TextTruncateRequest("hello", 10, "a".repeat(16), false)))
                    .as("exactly 16 code points must be accepted (the bound is inclusive)")
                    .isEmpty();

            Set<ConstraintViolation<TextTruncateRequest>> overBound =
                    validator.validate(new TextTruncateRequest("hello", 10, "a".repeat(17), false));

            assertThat(overBound).hasSize(1);
            assertThat(overBound).extracting(ConstraintViolation::getMessage)
                    .containsExactly(ELLIPSIS_BOUND_MESSAGE);
            assertThat(overBound).extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly("ellipsisWithinCodePointBound");

            assertThat(validator.validate(new TextTruncateRequest("hello", 10, null, false)))
                    .as("a null ellipsis means 'use the default marker' and must not violate the bound")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("TextService.truncate rejects text over 1000000 code points and serves astral text inside the bound")
    void shouldRejectOverBoundTextInService() {
        TextService service = new TextService();

        assertThatThrownBy(() -> service.truncate(new TextTruncateRequest("a".repeat(1_000_001), 10, null, false)))
                .as("a direct caller must get the same 400 BAD_REQUEST message bean validation produces")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(TEXT_BOUND_MESSAGE);

        // 500001 astral code points with maxLength = 1000000: inside the bound, so the response echoes the
        // text unchanged, which proves the guard counts code points rather than UTF-16 units.
        String astralText = ASTRAL.repeat(500_001);
        TextTruncateResponse response =
                service.truncate(new TextTruncateRequest(astralText, 1_000_000, null, false));

        assertThat(response.truncated()).isFalse();
        assertThat(response.originalLength()).isEqualTo(500_001);
        assertThat(response.length()).isEqualTo(500_001);
        assertThat(response.result()).isEqualTo(astralText);
    }

    @Test
    @DisplayName("TextService.truncate enforces the bound above the 'nothing to truncate' early return")
    void shouldRejectOverBoundTextAboveEarlyReturn() {
        TextService service = new TextService();

        // The only input shape that can reach the early return with an out-of-contract text: an over-bound
        // text whose maxLength covers it, which no HTTP caller can build because @Max caps maxLength at
        // 1000000. If the guard were moved below `if (total <= maxLength)`, this call would return the
        // 1000001-code-point text verbatim instead of throwing, so this case fails on that regression.
        assertThatThrownBy(() -> service.truncate(new TextTruncateRequest("a".repeat(1_000_001), 2_000_000, null, false)))
                .as("an over-bound text must be refused even when maxLength covers it")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(TEXT_BOUND_MESSAGE);

        // Control on the same shape, one code point inside the bound: the guard lets it through to the early
        // return, so the pair fails if either the guard predicate or its position changes.
        String atBound = "a".repeat(1_000_000);
        TextTruncateResponse response = service.truncate(new TextTruncateRequest(atBound, 2_000_000, null, false));

        assertThat(response.truncated()).isFalse();
        assertThat(response.originalLength()).isEqualTo(1_000_000);
        assertThat(response.result()).isEqualTo(atBound);
    }
}
