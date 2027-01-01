package com.example.utiltools.common;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Bean-validation constraint that an ISO-8601 instant <em>string</em> actually parses.
 *
 * <p>Request bodies that carry an instant are bound as a bounded {@code String}, never as a Jackson
 * {@code Instant}: an unreadable body answers {@code 400 BAD_REQUEST} through
 * {@code HttpMessageNotReadableException}, whereas a constraint violation stays on the
 * {@code MethodArgumentNotValidException} path and answers {@code 400 VALIDATION_ERROR}. This
 * constraint is what keeps a malformed instant on the validation path.</p>
 *
 * <p>The failure message is a fixed literal: {@code FieldError::getDefaultMessage} is echoed in the
 * error body, so caller-supplied text must never reach it. A {@code null} or blank value is
 * <em>valid</em> here so {@code @NotBlank} owns the missing case and reports its own message.</p>
 */
@Documented
@Constraint(validatedBy = IsoInstant.Validator.class)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER,
        ElementType.ANNOTATION_TYPE, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface IsoInstant {

    /** Fixed message; never interpolates the offending value. */
    String message() default "must be an ISO-8601 instant";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /** Accepts {@code null}/blank (owned by {@code @NotBlank}) and any text {@link Instant#parse} accepts. */
    class Validator implements ConstraintValidator<IsoInstant, String> {

        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            if (value == null || value.isBlank()) {
                return true;
            }
            try {
                Instant.parse(value);
                return true;
            } catch (DateTimeParseException e) {
                return false;
            }
        }
    }
}
