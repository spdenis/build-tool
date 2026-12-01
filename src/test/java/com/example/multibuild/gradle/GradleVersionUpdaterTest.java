package com.example.multibuild.gradle;

import com.example.multibuild.model.Artifact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static com.example.multibuild.testutil.Fixtures.read;
import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

class GradleVersionUpdaterTest {

    @TempDir
    Path repo;

    private final GradleVersionUpdater updater = new GradleVersionUpdater(new GradleParser());

    private void multiProject() {
        write(repo.resolve("settings.gradle"), "rootProject.name = 'agg'\ninclude 'core'\ninclude 'web'\n");
        write(repo.resolve("gradle.properties"), "# comment kept\ngroup=com.acme\nversion = 1.4.2-SNAPSHOT\nother=x\n");
        write(repo.resolve("build.gradle"), "allprojects { repositories { mavenCentral() } }\n");
        write(repo.resolve("core/build.gradle"), "plugins { id 'java-library' }\n");
        write(repo.resolve("web/build.gradle"), """
                plugins { id 'java-library' }
                version = '1.4.2-SNAPSHOT'
                dependencies {
                    implementation(group: 'x', name: 'y', version: '1.4.2-SNAPSHOT')
                }
                """);
    }

    @Test
    void rootVersion_comesFromGradleProperties() {
        multiProject();
        assertThat(updater.getRootVersion(repo)).isEqualTo("1.4.2-SNAPSHOT");
    }

    @Test
    void rootVersion_fallsBackToBuildScript() {
        write(repo.resolve("build.gradle.kts"), "plugins { java }\ngroup = \"g\"\nversion = \"0.9.0\"\n");
        assertThat(updater.getRootVersion(repo)).isEqualTo("0.9.0");
    }

    @Test
    void updateVersions_appendsBranchAndRewritesEveryDeclarationOfTheRootVersion() {
        multiProject();

        String newVersion = updater.updateVersions(repo, "feature-x");

        assertThat(newVersion).isEqualTo("1.4.2-feature-x-SNAPSHOT");
        assertThat(read(repo.resolve("gradle.properties")))
                .isEqualTo("# comment kept\ngroup=com.acme\nversion = 1.4.2-feature-x-SNAPSHOT\nother=x\n");
        assertThat(read(repo.resolve("web/build.gradle")))
                .contains("version = '1.4.2-feature-x-SNAPSHOT'")
                // dependency versions are not project versions
                .contains("version: '1.4.2-SNAPSHOT'");
        assertThat(new GradleParser().parse(repo).getModules())
                .allMatch(m -> m.getArtifact().getVersion().equals("1.4.2-feature-x-SNAPSHOT"));
    }

    @Test
    void updateVersionsBare_dropsQualifier() {
        multiProject();
        updater.setVersions(repo, "1.4.2-feature-x-SNAPSHOT");

        assertThat(updater.updateVersionsBare(repo)).isEqualTo("1.4.2-SNAPSHOT");
        assertThat(updater.getRootVersion(repo)).isEqualTo("1.4.2-SNAPSHOT");
    }

    @Test
    void setVersions_kotlinScriptVersion() {
        write(repo.resolve("build.gradle.kts"), """
                plugins { `java-library` }
                group = "g"
                version = "2.0.0-SNAPSHOT"
                """);

        updater.setVersions(repo, "2.0.0");

        assertThat(read(repo.resolve("build.gradle.kts"))).contains("version = \"2.0.0\"\n");
        assertThat(updater.getRootVersion(repo)).isEqualTo("2.0.0");
    }

    @Test
    void rootArtifact_isFirstPublishedModule() {
        multiProject();
        Artifact root = updater.getRootArtifact(repo);
        assertThat(root).isEqualTo(new Artifact("com.acme", "core", "1.4.2-SNAPSHOT"));
    }

    @Test
    void noVersion_returnsNullAndSetIsNoOp() {
        write(repo.resolve("build.gradle"), "plugins { id 'java' }\n");
        assertThat(updater.getRootVersion(repo)).isNull();
        updater.setVersions(repo, "1.0");
        assertThat(read(repo.resolve("build.gradle"))).isEqualTo("plugins { id 'java' }\n");
    }

    // Windows line endings, a byte order mark, "key value" / "key: value": the entry is updated in place,
    // never appended a second time.
    @Test
    void setVersions_updatesTheEntryInPlace_whateverTheFileFormat() {
        write(repo.resolve("settings.gradle.kts"), "rootProject.name = \"a\"\n");
        write(repo.resolve("build.gradle.kts"), "plugins { java }\n");
        for (String props : new String[]{
                "group=g\r\nversion=1.0.0-SNAPSHOT\r\nparentVersion=2.0.0\r\n",
                "group=g\rversion=1.0.0-SNAPSHOT\rother=x\r",
                "group=g\nversion=1.0.0-SNAPSHOT\r\nother=x\n",
                "\uFEFFversion=1.0.0-SNAPSHOT\ngroup=g\n",
                "group=g\nversion 1.0.0-SNAPSHOT\n",
                "group=g\nversion: 1.0.0-SNAPSHOT   \n"}) {
            write(repo.resolve("gradle.properties"), props);
            assertThat(updater.getRootVersion(repo)).isEqualTo("1.0.0-SNAPSHOT");

            updater.setVersions(repo, "1.0.1-SNAPSHOT");

            String expected = props.replaceFirst("1\\.0\\.0-SNAPSHOT *", "1.0.1-SNAPSHOT");
            assertThat(read(repo.resolve("gradle.properties"))).isEqualTo(expected);
            assertThat(updater.getRootVersion(repo)).isEqualTo("1.0.1-SNAPSHOT");
        }
    }

    @Test
    void newEntry_usesTheFilesLineEnding() {
        assertThat(GradleProperties.set("group=g\r\n", "version", "1")).isEqualTo("group=g\r\nversion=1\r\n");
        assertThat(GradleProperties.set("group=g", "version", "1")).isEqualTo("group=g\nversion=1\n");
        assertThat(GradleProperties.set("versionCode=3\n#version=0\n", "version", "1"))
                .as("other keys and comments are no match").isEqualTo("versionCode=3\n#version=0\nversion=1\n");
    }
}
