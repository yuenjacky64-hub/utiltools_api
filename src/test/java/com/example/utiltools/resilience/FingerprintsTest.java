package com.example.utiltools.resilience;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link Fingerprints#requireWellFormed(String)} (REQ-02): the strict counterpart of
 * {@link Fingerprints#normalize(String)} used by the operator reset, which must never fall back to
 * {@link Fingerprints#DEFAULT}, and the unchanged soft dialect of every other surface.
 */
class FingerprintsTest {

    @Test
    @DisplayName("requireWellFormed trims and enforces [A-Za-z0-9_.:-]{1,64} without a default fallback")
    void shouldRequireAWellFormedHeaderWithoutDefaultFallback() {
        assertThat(Fingerprints.requireWellFormed("fp-a")).isEqualTo("fp-a");
        assertThat(Fingerprints.requireWellFormed("  fp-a  ")).isEqualTo("fp-a");
        assertThat(Fingerprints.requireWellFormed(Fingerprints.DEFAULT)).isEqualTo(Fingerprints.DEFAULT);
        assertThat(Fingerprints.requireWellFormed("tenant:eu-west.1_x-2")).isEqualTo("tenant:eu-west.1_x-2");
        String sixtyFour = "a".repeat(64);
        assertThat(Fingerprints.requireWellFormed(sixtyFour)).isEqualTo(sixtyFour);

        for (String malformed : new String[]{null, "", "   ", "a".repeat(65), "fp a", "fp/a", "fp+a",
                "fp\u00e9", "fp\ta", "fp;drop"}) {
            assertThatThrownBy(() -> Fingerprints.requireWellFormed(malformed))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(Fingerprints.HEADER);
        }
    }

    @Test
    @DisplayName("normalize keeps its soft default fallback for every other surface")
    void shouldKeepTheSoftDialectOfNormalize() {
        assertThat(Fingerprints.normalize(null)).isEqualTo(Fingerprints.DEFAULT);
        assertThat(Fingerprints.normalize("   ")).isEqualTo(Fingerprints.DEFAULT);
        assertThat(Fingerprints.normalize("bad key")).isEqualTo(Fingerprints.DEFAULT);
        assertThat(Fingerprints.normalize(" fp-a ")).isEqualTo("fp-a");
        assertThat(Fingerprints.normalize(Fingerprints.DEFAULT)).isEqualTo(Fingerprints.DEFAULT);
    }
}
