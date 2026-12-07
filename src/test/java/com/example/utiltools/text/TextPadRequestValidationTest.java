package com.example.utiltools.text;

import com.example.utiltools.text.dto.TextPadRequest;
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
 * Pins the bean constraints of {@link TextPadRequest} in isolation, without a Spring context, and proves
 * that {@link TextService#pad(TextPadRequest)} repeats the same guards for callers that never pass through
 * bean validation.
 *
 * <p>The {@code text} bound is exercised with astral values, so a regression to {@code @Size}-style
 * UTF-16 counting fails here.</p>
 */
class TextPadRequestValidationTest {

    /** U+1F642 SLIGHTLY SMILING FACE: one code point, two UTF-16 units. */
    private static final String ASTRAL = "\uD83D\uDE42";

    private static TextPadRequest request(String text, Integer targetLength, String alignment, String padCharacter) {
        return new TextPadRequest(text, targetLength, alignment, padCharacter);
    }

    private static Set<ConstraintViolation<TextPadRequest>> validate(TextPadRequest request) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();
            return validator.validate(request);
        }
    }

    @Test
    @DisplayName("a minimal request and an astral padCharacter are valid, so the default stays optional")
    void shouldAcceptAValidRequest() {
        assertThat(validate(request("7", 4, "RIGHT", null)))
                .as("padCharacter is optional; null means the U+0020 default")
                .isEmpty();
        assertThat(validate(request("ab", 3, "center", ASTRAL)))
                .as("an astral padCharacter is one code point (two UTF-16 units)")
                .isEmpty();
        assertThat(validate(request("ab", 3, "center", "")))
                .as("only a present padCharacter is length-checked; the empty string is present and invalid")
                .hasSize(1);
    }

    @Test
    @DisplayName("text is bounded in code points: 500001 emoji pass, 1000001 code points are rejected")
    void shouldBoundTextInCodePoints() {
        String astralText = ASTRAL.repeat(500_001);
        assertThat(astralText.length()).isEqualTo(1_000_002);
        assertThat(validate(request(astralText, 4, "LEFT", null)))
                .as("500001 astral code points (1000002 UTF-16 units) are inside the code-point budget")
                .isEmpty();
        assertThat(validate(request("a".repeat(1_000_000), 4, "LEFT", null)))
                .as("exactly 1000000 code points must be accepted (the bound is inclusive)")
                .isEmpty();

        Set<ConstraintViolation<TextPadRequest>> overBound =
                validate(request("a".repeat(1_000_001), 4, "LEFT", null));
        assertThat(overBound).hasSize(1);
        assertThat(overBound).extracting(ConstraintViolation::getMessage)
                .containsExactly("text must be at most 1000000 code points");
        assertThat(overBound).extracting(violation -> violation.getPropertyPath().toString())
                .containsExactly("textWithinCodePointBound");

        assertThat(validate(request(null, 4, "LEFT", null)))
                .as("@NotBlank stays the sole message for a null text, the derived property is null-safe")
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("text is required");
        assertThat(validate(request("   ", 4, "LEFT", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("text is required");
    }

    @Test
    @DisplayName("targetLength is required and bounded at 1..1000000")
    void shouldBoundTargetLength() {
        assertThat(validate(request("7", null, "LEFT", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("targetLength is required");
        assertThat(validate(request("7", 0, "LEFT", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("targetLength must be between 1 and 1000000");
        assertThat(validate(request("7", -1, "LEFT", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("targetLength must be between 1 and 1000000");
        assertThat(validate(request("7", 1_000_001, "LEFT", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("targetLength must be between 1 and 1000000");
        assertThat(validate(request("7", 1, "LEFT", null))).isEmpty();
        assertThat(validate(request("7", 1_000_000, "LEFT", null))).isEmpty();
    }

    @Test
    @DisplayName("alignment is required, matched case-insensitively and closed to LEFT/RIGHT/CENTER")
    void shouldValidateAlignment() {
        assertThat(validate(request("7", 4, null, null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("alignment is required");
        assertThat(validate(request("7", 4, "  ", null)))
                .as("a blank alignment trips both @NotBlank and the closed-set @Pattern")
                .extracting(ConstraintViolation::getMessage)
                .containsExactlyInAnyOrder("alignment is required",
                        "Supported alignments: LEFT, RIGHT, CENTER");
        assertThat(validate(request("7", 4, "CENTERED", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("Supported alignments: LEFT, RIGHT, CENTER");
        assertThat(validate(request("7", 4, "MIDDLE", null)))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("Supported alignments: LEFT, RIGHT, CENTER");
        assertThat(validate(request("7", 4, "left", null))).isEmpty();
        assertThat(validate(request("7", 4, "Right", null))).isEmpty();
    }

    @Test
    @DisplayName("padCharacter must be exactly one well-formed code point when present")
    void shouldValidatePadCharacter() {
        assertThat(validate(request("7", 4, "LEFT", "")))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("padCharacter must be exactly one code point");
        assertThat(validate(request("7", 4, "LEFT", "ab")))
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("padCharacter must be exactly one code point");
        assertThat(validate(request("7", 4, "LEFT", "\uD83D")))
                .as("a lone high surrogate is one code point but not a well-formed one")
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("padCharacter must be exactly one code point");
        assertThat(validate(request("7", 4, "LEFT", "\uDE42")))
                .as("a lone low surrogate is one code point but not a well-formed one")
                .extracting(ConstraintViolation::getMessage)
                .containsExactly("padCharacter must be exactly one code point");
        assertThat(validate(request("7", 4, "LEFT", " "))).isEmpty();
        assertThat(validate(request("7", 4, "LEFT", "\u0000"))).isEmpty();
        assertThat(validate(request("7", 4, "LEFT", ASTRAL))).isEmpty();
    }

    @Test
    @DisplayName("TextService.pad repeats the request guards for callers that bypass bean validation")
    void shouldRepeatTheGuardsInTheService() {
        TextService service = new TextService();

        assertThatThrownBy(() -> service.pad(request("a".repeat(1_000_001), 4, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 code points");
        assertThatThrownBy(() -> service.pad(request("a", 0, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("targetLength must be between 1 and 1000000");
        assertThatThrownBy(() -> service.pad(request("a", 4, "MIDDLE", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported alignment: 'MIDDLE'. Allowed values: LEFT, RIGHT, CENTER");
        assertThatThrownBy(() -> service.pad(request("a", 4, "LEFT", "ab")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padCharacter must be exactly one code point");

        // The guard counts code points, so the same astral text that passes bean validation is served.
        String astralText = ASTRAL.repeat(400_000);
        assertThat(service.pad(request(astralText, 400_001, "LEFT", null)).paddingAdded()).isEqualTo(1);
    }
}
