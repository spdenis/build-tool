package com.example.multibuild.version;

import com.example.multibuild.gradle.ExternalVersion;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BranchVersionMapperTest {

    @Test
    void strategiesByName() {
        assertThat(BranchVersionMappers.of("lower").map("FEATURE/Abc-1")).isEqualTo("feature/abc-1");
        assertThat(BranchVersionMappers.of(" UPPER ").map("feature/abc")).isEqualTo("FEATURE/ABC");
        assertThat(BranchVersionMappers.of("keep").map("Feature/Abc")).isEqualTo("Feature/Abc");
        assertThat(BranchVersionMappers.of("").map("Feature")).isEqualTo("Feature");
        assertThat(BranchVersionMappers.of(null).map("Feature")).isEqualTo("Feature");
    }

    @Test
    void versionText_alwaysReplacesSlashes_evenWithACustomStrategy() {
        assertThat(BranchVersionMapper.versionText("feature/ABC/x", BranchVersionMapper.LOWER)).isEqualTo("feature-abc-x");
        assertThat(BranchVersionMapper.versionText("feature/ABC", null)).isEqualTo("feature-ABC");
        // a custom strategy sees the real name and cannot bring a '/' back
        assertThat(BranchVersionMapper.versionText("feature/ABC-1", b -> b.replaceFirst("^feature/", "") + "/x"))
                .isEqualTo("ABC-1-x");
    }

    @Test
    void lower_ignoresTheDefaultLocale() {
        java.util.Locale previous = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"));
            assertThat(BranchVersionMapper.LOWER.map("INTEGRATION")).isEqualTo("integration");
        } finally {
            java.util.Locale.setDefault(previous);
        }
    }

    @Test
    void unknownStrategy_isRejected() {
        assertThatThrownBy(() -> BranchVersionMappers.of("camel"))
                .hasMessageContaining("snapshot.version.branch-case").hasMessageContaining("lower");
    }

    @Test
    void andThen_composes() {
        BranchVersionMapper slashes = b -> b.replace('/', '_');
        assertThat(BranchVersionMapper.LOWER.andThen(slashes).map("FEATURE/X")).isEqualTo("feature_x");
    }

    @Test
    void externalVersion_usesTheMapper() {
        ExternalVersion external = new ExternalVersion(true, "version", "FEATURE/ABC-12");
        assertThat(external.snapshotVersion()).isEqualTo("FEATURE-ABC-12-SNAPSHOT");
        external.setBranchVersionMapper(BranchVersionMapper.LOWER);
        assertThat(external.snapshotVersion()).isEqualTo("feature-abc-12-SNAPSHOT");
    }
}
