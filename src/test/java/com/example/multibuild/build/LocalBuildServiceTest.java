package com.example.multibuild.build;

import com.example.multibuild.testutil.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

@DisabledOnOs(OS.WINDOWS)
class LocalBuildServiceTest {

    @TempDir
    Path tempDir;

    private LocalBuildService service(String gradleCommand) {
        LocalBuildService s = new LocalBuildService();
        ReflectionTestUtils.setField(s, "goals", "clean install");
        ReflectionTestUtils.setField(s, "gradleTasks", "clean build publishToMavenLocal");
        ReflectionTestUtils.setField(s, "gradleCommand", gradleCommand);
        return s;
    }

    @Test
    void mavenRepo_runsMavenGoals() {
        Path repo = Fixtures.copy("repo-a", tempDir);
        assertThat(service("").command(repo)).containsExactly("mvn", "clean", "install");
    }

    @Test
    void gradleRepoWithWrapper_runsWrapper() {
        Path repo = write(tempDir.resolve("g/build.gradle"), "").getParent();
        write(repo.resolve("gradlew"), "#!/bin/sh");

        assertThat(service("/opt/gradle/bin/gradle").command(repo)).containsExactly(
                repo.resolve("gradlew").toAbsolutePath().toString(), "clean", "build", "publishToMavenLocal");
    }

    @Test
    void gradleRepoWithoutWrapper_usesConfiguredOrPathGradle() {
        Path repo = write(tempDir.resolve("g/settings.gradle.kts"), "").getParent();

        assertThat(service("").command(repo)).containsExactly("gradle", "clean", "build", "publishToMavenLocal");
        assertThat(service("/opt/gradle/bin/gradle").command(repo).get(0)).isEqualTo("/opt/gradle/bin/gradle");
    }

    // An externally versioned Gradle repo gets its version as -P<gradle.version.property>; others don't.
    @Test
    void externallyVersionedGradleRepo_passesTheVersionProperty() {
        Path repo = write(tempDir.resolve("g/settings.gradle.kts"), "").getParent();
        LocalBuildService s = service("");
        s.setExternalVersion(new com.example.multibuild.gradle.ExternalVersion(true, "projVersion", "feature/x"));

        assertThat(s.command(repo, "feature-x-SNAPSHOT"))
                .containsExactly("gradle", "clean", "build", "publishToMavenLocal", "-PprojVersion=feature-x-SNAPSHOT");
        assertThat(s.command(repo)).doesNotContain("-PprojVersion=feature-x-SNAPSHOT");
    }

    // A migrated repo still carrying its pom.xml (migrate.keep.maven) builds with Gradle.
    @Test
    void repoWithPomAndGradleBuild_buildsWithGradle() {
        Path repo = Fixtures.copy("repo-a", tempDir);
        write(repo.resolve("settings.gradle.kts"), "rootProject.name = \"a\"\n");
        write(repo.resolve("gradlew"), "#!/bin/sh");

        assertThat(service("").command(repo)).containsExactly(
                repo.resolve("gradlew").toAbsolutePath().toString(), "clean", "build", "publishToMavenLocal");
    }

    @Test
    void skipTests_mavenGetsSkipTests_gradleGetsAnInitScriptDisablingTestTasks() throws Exception {
        LocalBuildService s = service("");
        ReflectionTestUtils.setField(s, "skipTests", true);
        Path maven = Fixtures.copy("repo-a", tempDir);
        Path gradle = write(tempDir.resolve("g/settings.gradle.kts"), "").getParent();

        assertThat(s.command(maven)).containsExactly("mvn", "clean", "install", "-DskipTests");
        java.util.List<String> cmd = s.command(gradle);
        assertThat(cmd.subList(0, 5)).containsExactly("gradle", "clean", "build", "publishToMavenLocal", "-I");
        assertThat(java.nio.file.Files.readString(Path.of(cmd.get(5)))).isEqualTo(LocalBuildService.SKIP_TESTS_INIT_SCRIPT);
        assertThat(s.command(gradle).get(5)).as("written once").isEqualTo(cmd.get(5));
    }
}
