package com.example.multibuild.service;

import com.example.multibuild.model.ReleaseBump;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReleaseVersionsTest {

    private final ReleaseVersions versions = new ReleaseVersions(ReleaseVersions.DEFAULT_SUFFIX_PATTERN);

    @Test
    void minor_raisesMinorAndResetsTheRest() {
        assertThat(versions.next("1.2.3", ReleaseBump.MINOR)).isEqualTo("1.3.0");
        assertThat(versions.next("1.9", ReleaseBump.MINOR)).isEqualTo("1.10");
        assertThat(versions.next("1.2.3.4", ReleaseBump.MINOR)).isEqualTo("1.3.0.0");
        assertThat(versions.next("3", ReleaseBump.MINOR)).isEqualTo("3.1");
    }

    @Test
    void minor_withSuffix_raisesOnlyTheSuffixNumber() {
        assertThat(versions.next("1.2.3_A1", ReleaseBump.MINOR)).isEqualTo("1.2.3_A2");
        assertThat(versions.next("1.2.3_A9", ReleaseBump.MINOR)).isEqualTo("1.2.3_A10");
        assertThat(versions.next("1.2.3_AB09", ReleaseBump.MINOR)).isEqualTo("1.2.3_AB10");
        assertThat(versions.next("1.2.3_A01", ReleaseBump.MINOR)).isEqualTo("1.2.3_A02");
    }

    @Test
    void major_raisesMajorAndDropsTheSuffix() {
        assertThat(versions.next("1.2.3", ReleaseBump.MAJOR)).isEqualTo("2.0.0");
        assertThat(versions.next("1.2.3_A5", ReleaseBump.MAJOR)).isEqualTo("2.0.0");
        assertThat(versions.next("9.4", ReleaseBump.MAJOR)).isEqualTo("10.0");
    }

    @Test
    void latest_ordersNumericallyWithSuffixesAfterTheirCore() {
        assertThat(versions.latest(List.of("1.2.3", "1.2.3_A9", "1.2.3_A10"))).hasValue("1.2.3_A10");
        assertThat(versions.latest(List.of("1.2.3_A5", "1.4.0", "1.10.0", "1.9.9"))).hasValue("1.10.0");
        assertThat(versions.latest(List.of("1.2.3", "1.2.3_A1"))).hasValue("1.2.3_A1");
    }

    @Test
    void latest_ignoresVersionsOfAnotherShape() {
        assertThat(versions.latest(List.of("1.2.3", "9.0.0-SNAPSHOT", "feature-abc", "2.0.0-RC1", " 1.3.0 ")))
                .hasValue("1.3.0");
        assertThat(versions.latest(List.of("feature-abc-SNAPSHOT"))).isEmpty();
        assertThat(versions.latest(List.of())).isEmpty();
    }

    @Test
    void customSuffixPattern() {
        ReleaseVersions dashed = new ReleaseVersions("-r\\d+");
        assertThat(dashed.next("1.2.3-r4", ReleaseBump.MINOR)).isEqualTo("1.2.3-r5");
        assertThat(dashed.matches("1.2.3_A1")).isFalse();
    }

    @Test
    void next_rejectsAVersionOfAnotherShape() {
        assertThatThrownBy(() -> versions.next("feature-abc-SNAPSHOT", ReleaseBump.MINOR))
                .hasMessageContaining("Not a release version");
    }
}
