package com.example.utiltools.json;

import com.example.utiltools.json.dto.JsonFlattenRequest;
import com.example.utiltools.json.dto.JsonUnflattenRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bean-validation proof for the optional {@code separator} bounds on {@code JsonFlattenRequest}
 * and {@code JsonUnflattenRequest}: an omitted/null separator and every separator of 1..8
 * characters are accepted, a blank/whitespace-only separator fails with
 * {@code separator must not be blank}, a 9-character separator fails with
 * {@code separator must be at most 8 characters}, and the derived validation accessors stay out of
 * the serialized request document so journalled payloads are unchanged.
 */
@DisplayName("JSON flatten/unflatten separator - request-bound validation")
class JsonSeparatorBoundValidationTest {

    private static final String BLANK_MESSAGE = "separator must not be blank";
    private static final String OVER_MESSAGE = "separator must be at most 8 characters";
    private static final String DOC = "{\"a\":{\"b\":1}}";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("shouldAcceptOmittedOrNullSeparatorOnBothRequestDtos")
    void shouldAcceptOmittedOrNullSeparatorOnBothRequestDtos() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new JsonFlattenRequest(DOC, null)))
                    .as("JsonFlattenRequest accepts a null separator")
                    .isEmpty();
            assertThat(validator.validate(new JsonUnflattenRequest(DOC, null)))
                    .as("JsonUnflattenRequest accepts a null separator")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("shouldAcceptEverySeparatorLengthBetweenOneAndEightOnBothRequestDtos")
    void shouldAcceptEverySeparatorLengthBetweenOneAndEightOnBothRequestDtos() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            for (int length = 1; length <= 8; length++) {
                String separator = "abcdefgh".substring(0, length);
                assertThat(validator.validate(new JsonFlattenRequest(DOC, separator)))
                        .as("JsonFlattenRequest accepts a %d-character separator", length)
                        .isEmpty();
                assertThat(validator.validate(new JsonUnflattenRequest(DOC, separator)))
                        .as("JsonUnflattenRequest accepts a %d-character separator", length)
                        .isEmpty();
            }

            assertThat(validator.validate(new JsonFlattenRequest(DOC, "/")))
                    .as("a single-character separator is accepted")
                    .isEmpty();
            assertThat(validator.validate(new JsonUnflattenRequest(DOC, "::")))
                    .as("a multi-character separator is accepted")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("shouldRejectBlankSeparatorWithTheServiceMessageOnBothRequestDtos")
    void shouldRejectBlankSeparatorWithTheServiceMessageOnBothRequestDtos() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            for (String separator : new String[] {"", "   ", "\t\n"}) {
                Set<ConstraintViolation<JsonFlattenRequest>> flatten =
                        validator.validate(new JsonFlattenRequest(DOC, separator));
                assertThat(flatten)
                        .as("JsonFlattenRequest rejects the blank separator %s", separator)
                        .extracting(ConstraintViolation::getMessage)
                        .containsExactly(BLANK_MESSAGE);

                Set<ConstraintViolation<JsonUnflattenRequest>> unflatten =
                        validator.validate(new JsonUnflattenRequest(DOC, separator));
                assertThat(unflatten)
                        .as("JsonUnflattenRequest rejects the blank separator %s", separator)
                        .extracting(ConstraintViolation::getMessage)
                        .containsExactly(BLANK_MESSAGE);
            }
        }
    }

    @Test
    @DisplayName("shouldRejectNineCharacterSeparatorWithTheServiceMessageOnBothRequestDtos")
    void shouldRejectNineCharacterSeparatorWithTheServiceMessageOnBothRequestDtos() {
        String over = "abcdefghi";
        assertThat(over).hasSize(9);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertThat(validator.validate(new JsonFlattenRequest(DOC, over)))
                    .as("JsonFlattenRequest rejects a 9-character separator")
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly(OVER_MESSAGE);
            assertThat(validator.validate(new JsonUnflattenRequest(DOC, over)))
                    .as("JsonUnflattenRequest rejects a 9-character separator")
                    .extracting(ConstraintViolation::getMessage)
                    .containsExactly(OVER_MESSAGE);
        }
    }

    @Test
    @DisplayName("shouldOmitDerivedValidationAccessorsFromTheSerializedRequestPayload")
    void shouldOmitDerivedValidationAccessorsFromTheSerializedRequestPayload() throws Exception {
        for (Object request : new Object[] {
                new JsonFlattenRequest(DOC, "::"),
                new JsonUnflattenRequest(DOC, "::")}) {

            JsonNode tree = MAPPER.readTree(MAPPER.writeValueAsString(request));
            List<String> members = new ArrayList<>();
            tree.fieldNames().forEachRemaining(members::add);

            assertThat(members)
                    .as("%s keeps exactly json and separator in its serialized payload",
                            request.getClass().getSimpleName())
                    .containsExactlyInAnyOrder("json", "separator");
            assertThat(MAPPER.writeValueAsString(request))
                    .as("%s hides its derived validation accessors", request.getClass().getSimpleName())
                    .doesNotContain("separatorNotBlank")
                    .doesNotContain("separatorWithinLengthBound");
        }
    }
}
