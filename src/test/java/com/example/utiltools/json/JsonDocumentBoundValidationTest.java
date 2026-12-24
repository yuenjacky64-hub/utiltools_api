package com.example.utiltools.json;

import com.example.utiltools.json.dto.JsonDiffRequest;
import com.example.utiltools.json.dto.JsonFlattenRequest;
import com.example.utiltools.json.dto.JsonFormatRequest;
import com.example.utiltools.json.dto.JsonGeneratePatchRequest;
import com.example.utiltools.json.dto.JsonMergePatchRequest;
import com.example.utiltools.json.dto.JsonPatchOperation;
import com.example.utiltools.json.dto.JsonPatchRequest;
import com.example.utiltools.json.dto.JsonPointerRequest;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.dto.JsonUnflattenRequest;
import com.example.utiltools.json.dto.JsonValidateRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every top-level JSON document field on the ten older JSON request DTOs carries the same
 * {@code @Size(max = 1000000)} bound as {@code JsonSummaryRequest}: 1,000,000 characters is
 * accepted, 1,000,001 characters fails with the field-specific message, and every pre-existing
 * blank-field message still fires alone.
 */
@DisplayName("JSON document DTOs - 1,000,000-character document bound")
class JsonDocumentBoundValidationTest {

    private static final int CAP = 1_000_000;
    private static final String OVER_MESSAGE_SUFFIX = " must be at most 1000000 characters";

    /** One bounded field: how to build its DTO around the value under test, plus both messages. */
    private record FieldCase(
            String label,
            Function<String, Object> factory,
            String blankMessage,
            String overMessage) {}

    private static final List<FieldCase> CASES = List.of(
            new FieldCase("JsonFormatRequest.json",
                    value -> new JsonFormatRequest(value, null, null, null),
                    "json string is required",
                    "json string" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonValidateRequest.json",
                    JsonValidateRequest::new,
                    "json string is required",
                    "json string" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonQueryRequest.json",
                    value -> new JsonQueryRequest(value, "$.k"),
                    "json content is required",
                    "json content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonFlattenRequest.json",
                    value -> new JsonFlattenRequest(value, null),
                    "json content is required",
                    "json content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonUnflattenRequest.json",
                    value -> new JsonUnflattenRequest(value, null),
                    "json content is required",
                    "json content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonMergePatchRequest.json",
                    value -> new JsonMergePatchRequest(value, "{}"),
                    "json content is required",
                    "json content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonMergePatchRequest.patch",
                    value -> new JsonMergePatchRequest("{}", value),
                    "patch content is required",
                    "patch content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonPatchRequest.json",
                    value -> new JsonPatchRequest(value,
                            List.of(new JsonPatchOperation(null, "add", "/b", null, null, null, null, null, null)),
                            null),
                    "json document is required",
                    "json document" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonPointerRequest.json",
                    value -> new JsonPointerRequest(value, ""),
                    "json content is required",
                    "json content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonDiffRequest.jsonA",
                    value -> new JsonDiffRequest(value, "{}"),
                    "jsonA content is required",
                    "jsonA content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonDiffRequest.jsonB",
                    value -> new JsonDiffRequest("{}", value),
                    "jsonB content is required",
                    "jsonB content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonGeneratePatchRequest.jsonA",
                    value -> new JsonGeneratePatchRequest(value, "{}"),
                    "jsonA is required",
                    "jsonA content" + OVER_MESSAGE_SUFFIX),
            new FieldCase("JsonGeneratePatchRequest.jsonB",
                    value -> new JsonGeneratePatchRequest("{}", value),
                    "jsonB is required",
                    "jsonB content" + OVER_MESSAGE_SUFFIX));

    /** A syntactically valid JSON object of exactly {@code length} characters. */
    private static String document(int length) {
        return "{\"k\":\"" + "a".repeat(length - 8) + "\"}";
    }

    @Test
    @DisplayName("shouldAcceptDocumentOfExactlyOneMillionCharactersAndRejectOneMillionAndOne")
    void shouldBoundEveryDocumentFieldAtOneMillionCharacters() {
        String exact = document(CAP);
        String over = document(CAP + 1);
        assertThat(exact.length()).isEqualTo(CAP);
        assertThat(over.length()).isEqualTo(CAP + 1);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            for (FieldCase field : CASES) {
                assertThat(validator.validate(field.factory().apply(exact)))
                        .as("%s accepts exactly 1000000 characters", field.label())
                        .isEmpty();

                Set<ConstraintViolation<Object>> violations = validator.validate(field.factory().apply(over));
                assertThat(violations)
                        .as("%s rejects 1000001 characters with one violation", field.label())
                        .extracting(ConstraintViolation::getMessage)
                        .containsExactly(field.overMessage());
            }
        }
    }

    @Test
    @DisplayName("shouldPreserveExistingBlankMessagesOnEveryBoundedField")
    void shouldPreserveExistingBlankMessagesOnEveryBoundedField() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            for (FieldCase field : CASES) {
                Set<ConstraintViolation<Object>> violations = validator.validate(field.factory().apply("   "));
                assertThat(violations)
                        .as("%s still reports its blank message alone", field.label())
                        .extracting(ConstraintViolation::getMessage)
                        .containsExactly(field.blankMessage());
            }
        }
    }

    @Test
    @DisplayName("shouldAccept999999And1000000CharactersAndReject1000001PerDto")
    void shouldApplyTheBoundInclusivelyAtExactlyOneMillionCharacters() {
        String under = document(CAP - 1);
        String exact = document(CAP);
        String over = document(CAP + 1);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            // One representative field per DTO: the immediate neighbours pin the off-by-one.
            java.util.Set<String> seenDtos = new java.util.HashSet<>();
            for (FieldCase field : CASES) {
                String dto = field.label().substring(0, field.label().indexOf('.'));
                if (!seenDtos.add(dto)) {
                    continue;
                }
                assertThat(validator.validate(field.factory().apply(under)))
                        .as("%s accepts 999999 characters", field.label())
                        .isEmpty();
                assertThat(validator.validate(field.factory().apply(exact)))
                        .as("%s accepts exactly 1000000 characters", field.label())
                        .isEmpty();
                assertThat(validator.validate(field.factory().apply(over)))
                        .as("%s rejects 1000001 characters", field.label())
                        .extracting(ConstraintViolation::getMessage)
                        .containsExactly(field.overMessage());
            }
        }
    }
}
