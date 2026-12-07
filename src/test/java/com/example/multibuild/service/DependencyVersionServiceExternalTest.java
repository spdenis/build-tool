package com.example.multibuild.service;

import com.example.multibuild.gradle.ExternalVersion;
import com.example.multibuild.model.Artifact;
import com.example.multibuild.model.BuildServiceType;
import com.example.multibuild.model.Module;
import com.example.multibuild.model.RepoConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

// Dependencies on a Lightspeed repo get -<branch> inserted into its bare version — except for an externally
// versioned Gradle repo, whose modules already carry <branch>-SNAPSHOT.
class DependencyVersionServiceExternalTest {

    @TempDir
    Path tempDir;

    private Map<String, String> pushed(ExternalVersion external, Map<Path, String> builtVersions) {
        Path gradle = write(tempDir.resolve("g/settings.gradle.kts"), "rootProject.name = \"g\"\n").getParent();
        Path maven = write(tempDir.resolve("m/pom.xml"), "<project/>").getParent();
        Map<String, String> captured = new HashMap<>();
        DependencyVersionService service = new DependencyVersionService(
                (roots, versions) -> { captured.putAll(versions); return Set.of(); }, null, null);
        ReflectionTestUtils.setField(service, "integrationBranch", "feature/abc");
        ReflectionTestUtils.setField(service, "defaultBuildService", BuildServiceType.LIGHTSPEED);
        service.setExternalVersion(external);

        Map<Artifact, Module> modules = Map.of(
                new Artifact("g", "lib", "feature-abc-SNAPSHOT"),
                new Module(new Artifact("g", "lib", "feature-abc-SNAPSHOT"), List.of(), gradle, gradle),
                new Artifact("m", "app", "1.0.1-SNAPSHOT"),
                new Module(new Artifact("m", "app", "1.0.1-SNAPSHOT"), List.of(), maven, maven));
        service.apply(modules, List.of(gradle, maven), Map.of(gradle, new RepoConfig(), maven, new RepoConfig()),
                builtVersions);
        return captured;
    }

    @Test
    void externalRepo_keepsItsVersion_mavenLightspeedRepoIsExpanded() {
        Map<String, String> v = pushed(new ExternalVersion(true, "version", "feature/abc"), Map.of());
        assertThat(v).containsEntry("g:lib", "feature-abc-SNAPSHOT")
                .containsEntry("m:app", "1.0.1-feature/abc-SNAPSHOT");
    }

    @Test
    void externalRepo_resumeVersionIsNotExpandedEither() {
        Path gradle = tempDir.resolve("g");
        Map<String, String> v = pushed(new ExternalVersion(true, "version", "feature/abc"),
                Map.of(gradle, "feature-abc-SNAPSHOT"));
        assertThat(v).containsEntry("g:lib", "feature-abc-SNAPSHOT");
    }
}
