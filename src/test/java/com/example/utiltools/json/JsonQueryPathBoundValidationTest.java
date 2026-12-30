package com.example.utiltools.json;

import com.example.utiltools.json.dto.JsonQueryRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bean-validation proof for the 4096-character {@code jsonPath} bound on
 * {@code JsonQueryRequest}: exactly 4096 characters is accepted, 4097 characters fails with the
 * bound message, and the pre-existing blank-path message still fires alone.
 */
@DisplayName("JSON query jsonPath - 4096-character path bound")
class JsonQueryPathBoundValidationTest {

    private static final int CAP = 4096;
    private static final String OVER_MESSAGE = "jsonPath must be at most 4096 characters";
    private static final String BLANK_MESSAGE =
            "jsonPath expression is required (e.g. $.store.books[*].title)";

    /** A path-shaped string of exactly {@code length} characters (a length beacon, not evaluated). */
    private static String jsonPath(int length) {
        return "$." + "a".repeat(length - 2);
    }

    @Test
    @DisplayName("shouldAcceptJsonPathOfExactly4096Characters")
    void shouldAcceptJsonPathOfExactly4096Characters() {
        String path = jsonPath(CAP);
        assertThat(path).hasSize(CAP);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new JsonQueryRequest("{\"k\":1}", path)))
                    .as("jsonPath accepts exactly 4096 characters")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("shouldRejectJsonPathOf4097CharactersWithTheBoundMessage")
    void shouldRejectJsonPathOf4097CharactersWithTheBoundMessage() {
        String path = jsonPath(CAP + 1);
        assertThat(path).hasSize(CAP + 1);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            Set<ConstraintViolation<JsonQueryRequest>> violations =
                    validator.validate(new JsonQueryRequest("{\"k\":1}", path));
            assertThat(violations)
                    .as("jsonPath rejects 4097 characters")
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly(OVER_MESSAGE);
            assertThat(violations)
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly("jsonPath");
        }
    }

    @Test
    @DisplayName("shouldKeepExistingBlankJsonPathMessage")
    void shouldKeepExistingBlankJsonPathMessage() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new JsonQueryRequest("{\"k\":1}", "   ")))
                    .as("a blank jsonPath still reports only the @NotBlank message")
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly(BLANK_MESSAGE);
        }
    }
}
