package com.example.utiltools.text;

import com.example.utiltools.text.dto.TextPadRequest;
import com.example.utiltools.text.dto.TextPadResponse;
import com.example.utiltools.text.service.TextService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the code-point semantics of {@link TextService#pad(TextPadRequest)}.
 *
 * <p>Every width assertion is made twice where it matters: once on {@link TextPadResponse#length()}
 * (the code-point count) and once on the UTF-16 shape of {@link TextPadResponse#result()}, so a
 * regression to {@link String#length()} arithmetic fails here rather than only at the HTTP layer.</p>
 */
class TextPadServiceTest {

    /** U+1F642 SLIGHTLY SMILING FACE: one code point, two UTF-16 units. */
    private static final String ASTRAL = "\uD83D\uDE42";

    private final TextService service = new TextService();

    private static TextPadRequest request(String text, Integer targetLength, String alignment, String padCharacter) {
        return new TextPadRequest(text, targetLength, alignment, padCharacter);
    }

    @Test
    @DisplayName("LEFT appends padding, RIGHT prepends it and CENTER splits it (DOD-02)")
    void shouldPlacePaddingPerAlignment() {
        TextPadResponse left = service.pad(request("7", 4, "LEFT", null));
        assertThat(left.result()).isEqualTo("7   ");
        assertThat(left.alignment()).isEqualTo("LEFT");
        assertThat(left.paddingAdded()).isEqualTo(3);
        assertThat(left.changed()).isTrue();
        assertThat(left.length()).isEqualTo(4);

        TextPadResponse right = service.pad(request("7", 4, "RIGHT", null));
        assertThat(right.result()).isEqualTo("   7");
        assertThat(right.alignment()).isEqualTo("RIGHT");
        assertThat(right.paddingAdded()).isEqualTo(3);
        assertThat(right.changed()).isTrue();
        assertThat(right.length()).isEqualTo(4);

        TextPadResponse center = service.pad(request("7", 4, "CENTER", null));
        assertThat(center.result()).as("3 pad characters split 1 left / 2 right").isEqualTo(" 7  ");
        assertThat(center.alignment()).isEqualTo("CENTER");
        assertThat(center.paddingAdded()).isEqualTo(3);
        assertThat(center.changed()).isTrue();
        assertThat(center.length()).isEqualTo(4);
    }

    @Test
    @DisplayName("CENTER puts the extra pad character on the right for an odd pad count (DOD-02)")
    void centerPutsTheExtraPadCharacterOnTheRight() {
        TextPadResponse five = service.pad(request("ab", 5, "CENTER", "-"));
        assertThat(five.paddingAdded()).isEqualTo(3);
        assertThat(five.result()).as("3 pad characters split 1 left / 2 right").isEqualTo("-ab--");
        assertThat(five.length()).isEqualTo(5);

        TextPadResponse four = service.pad(request("ab", 4, "CENTER", "-"));
        assertThat(four.paddingAdded()).isEqualTo(2);
        assertThat(four.result()).as("an even pad count splits evenly").isEqualTo("-ab-");

        TextPadResponse two = service.pad(request("ab", 3, "CENTER", "-"));
        assertThat(two.paddingAdded()).isEqualTo(1);
        assertThat(two.result()).as("a single pad character goes right, never left").isEqualTo("ab-");
    }

    @Test
    @DisplayName("text already at or past targetLength is returned unchanged with paddingAdded 0 (DOD-04)")
    void shouldReturnUnchangedTextAtOrPastTheTargetWidth() {
        TextPadResponse equal = service.pad(request("abcd", 4, "CENTEr", "x"));
        assertThat(equal.result()).isEqualTo("abcd");
        assertThat(equal.alignment()).as("alignment is canonicalised to upper case").isEqualTo("CENTER");
        assertThat(equal.paddingAdded()).isZero();
        assertThat(equal.changed()).isFalse();
        assertThat(equal.length()).isEqualTo(4);

        TextPadResponse longer = service.pad(request("abcdef", 4, "right", "x"));
        assertThat(longer.result()).isEqualTo("abcdef");
        assertThat(longer.alignment()).isEqualTo("RIGHT");
        assertThat(longer.paddingAdded()).isZero();
        assertThat(longer.changed()).isFalse();
        assertThat(longer.length()).isEqualTo(6);
    }

    @Test
    @DisplayName("an astral pad character pads by code point and keeps UTF-16 well formed (DOD-02)")
    void shouldPadWithAnAstralCharacter() {
        TextPadResponse response = service.pad(request("ab", 4, "RIGHT", ASTRAL));
        assertThat(response.paddingAdded()).as("padding is counted in code points, not UTF-16 units").isEqualTo(2);
        assertThat(response.length()).as("4 code points, never 6").isEqualTo(4);
        assertThat(response.result()).isEqualTo(ASTRAL + ASTRAL + "ab");
        assertThat(response.result().length()).as("two astral pad characters are 4 UTF-16 units").isEqualTo(6);
        assertThat(new String(response.result().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8))
                .as("the result survives a UTF-8 round trip, so no surrogate pair was split")
                .isEqualTo(response.result());
        assertThat(response.result().chars().filter(unit -> Character.isSurrogate((char) unit)).count() % 2)
                .as("surrogates must pair up")
                .isZero();
    }

    @Test
    @DisplayName("an astral text is measured in code points, so 400000 emoji at targetLength 400001 pads by 1")
    void shouldMeasureAstralTextInCodePoints() {
        String astralText = ASTRAL.repeat(400_000);
        TextPadResponse response = service.pad(request(astralText, 400_001, "LEFT", null));
        assertThat(response.paddingAdded()).isEqualTo(1);
        assertThat(response.length()).isEqualTo(400_001);
        assertThat(response.result()).isEqualTo(astralText + " ");
        assertThat(response.result().length()).as("800000 UTF-16 units of text plus one pad unit").isEqualTo(800_001);
    }

    @Test
    @DisplayName("a null padCharacter defaults to U+0020 so replay of an unset request is deterministic")
    void shouldDefaultThePadCharacterToSpace() {
        assertThat(service.pad(request("a", 3, "LEFT", null)).result())
                .isEqualTo(service.pad(request("a", 3, "LEFT", " ")).result())
                .isEqualTo("a  ");
    }

    @Test
    @DisplayName("the service repeats the request guards so a caller that bypasses bean validation fails closed")
    void shouldRepeatTheRequestGuards() {
        assertThatThrownBy(() -> service.pad(request(null, 4, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.pad(request("   ", 4, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must not be blank");
        assertThatThrownBy(() -> service.pad(request("a".repeat(1_000_001), 4, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text must be at most 1000000 code points");
        assertThatThrownBy(() -> service.pad(request("a", null, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("targetLength must be between 1 and 1000000");
        assertThatThrownBy(() -> service.pad(request("a", 0, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("targetLength must be between 1 and 1000000");
        assertThatThrownBy(() -> service.pad(request("a", 1_000_001, "LEFT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("targetLength must be between 1 and 1000000");
        assertThatThrownBy(() -> service.pad(request("a", 4, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported alignment: 'null'. Allowed values: LEFT, RIGHT, CENTER");
        assertThatThrownBy(() -> service.pad(request("a", 4, "CENTERED", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported alignment: 'CENTERED'. Allowed values: LEFT, RIGHT, CENTER");
        assertThatThrownBy(() -> service.pad(request("a", 4, "LEFT", "")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padCharacter must be exactly one code point");
        assertThatThrownBy(() -> service.pad(request("a", 4, "LEFT", "ab")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padCharacter must be exactly one code point");
        assertThatThrownBy(() -> service.pad(request("a", 4, "LEFT", "\uD83D")))
                .as("a lone high surrogate is one code point but not a well-formed one")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padCharacter must be exactly one code point");
        assertThatThrownBy(() -> service.pad(request("a", 4, "LEFT", "\uDE42")))
                .as("a lone low surrogate is one code point but not a well-formed one")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padCharacter must be exactly one code point");
    }

    @Test
    @DisplayName("a padded result past 1000000 characters is refused before the string is allocated (DOD-04)")
    void shouldRefuseAPaddedResultPastTheBound() {
        String astralText = ASTRAL.repeat(999_999);
        assertThatThrownBy(() -> service.pad(request(astralText, 1_000_000, "LEFT", ASTRAL)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("padded result exceeds 1000000 characters");

        // Control: the same text already at the target width takes the unchanged fast path, where the
        // result is the input and the bound does not apply (2000000 UTF-16 units, 1000000 code points).
        TextPadResponse unchanged = service.pad(request(astralText, 999_999, "LEFT", ASTRAL));
        assertThat(unchanged.paddingAdded()).isZero();
        assertThat(unchanged.changed()).isFalse();
        assertThat(unchanged.length()).isEqualTo(999_999);
        assertThat(unchanged.result()).isSameAs(astralText);

        // Control: one BMP pad character on a 999999-code-point BMP text lands exactly on the bound, so
        // the guard is exclusive and the boundary itself is accepted.
        TextPadResponse atBound = service.pad(request("a".repeat(999_999), 1_000_000, "LEFT", " "));
        assertThat(atBound.paddingAdded()).isEqualTo(1);
        assertThat(atBound.result().length()).isEqualTo(1_000_000);
        assertThat(atBound.length()).isEqualTo(1_000_000);
    }

    @Test
    @DisplayName("padding is pure: repeated calls on one request return equal results")
    void shouldBePureAndRepeatable() {
        TextPadRequest request = request("hi", 6, "center", "*");
        TextPadResponse first = service.pad(request);
        TextPadResponse second = service.pad(request);
        assertThat(second).isEqualTo(first);
        assertThat(first.result()).isEqualTo("**hi**");
    }
}
