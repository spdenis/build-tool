package com.example.multibuild.gradle;

import com.example.multibuild.model.Dependency;
import com.example.multibuild.model.Module;
import com.example.multibuild.model.RepoConfig;
import com.example.multibuild.model.VersionSource;
import com.example.multibuild.testutil.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.example.multibuild.testutil.Fixtures.read;
import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

// Gradle repos whose version is set by -P<property> (gradle.version.external): computed, never read from the repo.
class ExternalVersionTest {

    @TempDir
    Path workspace;

    private static final String BRANCH = "feature/abc";
    private final ExternalVersion external = new ExternalVersion(true, "projVersion", BRANCH);

    @Test
    void snapshotVersion_isTheBranchWithSlashesReplaced() {
        assertThat(external.snapshotVersion()).isEqualTo("feature-abc-SNAPSHOT");
        assertThat(ExternalVersion.snapshotVersion("integration")).isEqualTo("integration-SNAPSHOT");
    }

    @Test
    void buildVersion_isTheReleaseTagWhenGiven() {
        Path repo = workspace.resolve("r");
        assertThat(external.buildVersion(repo, Map.of())).isEqualTo("feature-abc-SNAPSHOT");
        assertThat(external.buildVersion(repo, Map.of(repo, "1.3.0"))).isEqualTo("1.3.0");
        assertThat(external.gradleArgs("1.3.0")).containsExactly("-PprojVersion=1.3.0");
    }

    @Test
    void onlyGradleRepos_andVersionSourceOverridesTheGlobalSetting() {
        Path gradle = write(workspace.resolve("g/settings.gradle.kts"), "rootProject.name = \"g\"\n").getParent();
        Path maven = Fixtures.copy("repo-a", workspace);

        assertThat(external.isExternal(gradle)).isTrue();
        assertThat(external.isExternal(maven)).isFalse();
        assertThat(ExternalVersion.DISABLED.isExternal(gradle)).isFalse();

        RepoConfig file = new RepoConfig();
        file.setVersionSource(VersionSource.FILE);
        RepoConfig property = new RepoConfig();
        property.setVersionSource(VersionSource.PROPERTY);
        assertThat(external.isExternal(gradle, file)).isFalse();
        assertThat(ExternalVersion.DISABLED.isExternal(gradle, property)).isTrue();
        assertThat(ExternalVersion.DISABLED.isExternal(maven, property)).isFalse();

        // registered overrides apply to callers without the config (the parser)
        ExternalVersion registry = new ExternalVersion(false, "version", BRANCH);
        registry.register(Map.of(gradle, property));
        assertThat(registry.isExternal(gradle)).isTrue();
    }

    @Test
    void derivedGroup_patternPlaceholdersAndPerRepoOverride() {
        Path repo = workspace.resolve("repo-x");
        ExternalVersion e = new ExternalVersion(true, "version", BRANCH);
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of())).isNull();

        e.setGroupPattern("com.acme.{rootProject}.{repo}.{project}");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of())).isEqualTo("com.acme.main1.repo-x.artifact1");

        // the convention plugin's rule: prefix + gradle.properties appId and projectName + rootProject.name
        e.setGroupPattern("com.acme.{appId}.{projectName}.{rootProject}");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of("appId", "app42", "projectName", "billing")))
                .isEqualTo("com.acme.app42.billing.main1");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of("appId", "app42"))).as("missing property").isNull();
        e.setGroupPattern("com.acme.{appId}.{projectName}.{rootProject.name}");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of("appId", "app42", "projectName", "billing")))
                .isEqualTo("com.acme.app42.billing.main1");

        RepoConfig config = new RepoConfig();
        config.setGroup("com.override");
        e.register(Map.of(repo, config));
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of())).isEqualTo("com.override");
    }

    // Neither version nor group in the repos (both set by the convention plugin): the group derived from the
    // pattern keeps the modules — and so the cross-repo graph — and the parent's catalog import is still updated.
    @Test
    void noGroupDeclared_derivedGroupKeepsModulesAndCatalogImportUpdate() {
        Path parent = workspace.resolve("parent");
        write(parent.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                rootProject.name = "parent"
                include("bom")
                """);
        write(parent.resolve("build-logic/settings.gradle.kts"), "");
        write(parent.resolve("build-logic/build.gradle.kts"), "plugins { `kotlin-dsl`\n `maven-publish` }\n");
        write(parent.resolve("build-logic/src/main/kotlin/parent.bom-conventions.gradle.kts"), "plugins { java }\n");
        write(parent.resolve("bom/build.gradle.kts"), "plugins { `java-platform`\n `maven-publish` }\n");
        Path child = workspace.resolve("child");
        write(child.resolve("settings.gradle.kts"), """
                dependencyResolutionManagement {
                    versionCatalogs { create("parentLibs") { from("com.dummy.app42.billing.parent:parent-catalog:1.0.1") } }
                }
                rootProject.name = "child"
                include("app")
                """);
        write(child.resolve("app/build.gradle.kts"), """
                plugins { `java-library` }
                dependencies { api(platform("com.dummy.app42.billing.parent:bom:1.0.1")) }
                """);

        GradleParser plain = new GradleParser();
        plain.setExternalVersion(external);
        assertThat(plain.parse(parent).getModules()).as("no group → skipped").isEmpty();

        write(parent.resolve("gradle.properties"), "appId=app42\nprojectName=billing\n");
        write(child.resolve("gradle.properties"), "appId=app42\nprojectName=billing\n");
        external.setGroupPattern("com.dummy.{appId}.{projectName}.{rootProject.name}");
        GradleParser parser = new GradleParser();
        parser.setExternalVersion(external);
        List<Module> parentModules = parser.parse(parent).getModules();
        assertThat(parentModules).extracting(m -> m.getArtifact().toString())
                .containsExactly(new com.example.multibuild.model.Artifact("com.dummy.app42.billing.parent", "bom", "feature-abc-SNAPSHOT").toString());
        com.example.multibuild.graph.DependencyGraph<Path> graph =
                new com.example.multibuild.service.ProjectAggregator(parser).buildGraph(
                        new com.example.multibuild.service.ProjectAggregator(parser).aggregate(List.of(parent, child)));
        assertThat(graph.topologicalLayers()).containsExactly(List.of(parent), List.of(child));

        Map<String, String> versionByKey = new HashMap<>();
        parentModules.forEach(m -> versionByKey.put(m.getArtifact().key(), m.getArtifact().getVersion()));
        GradleDependencyUpdater updater = new GradleDependencyUpdater();
        updater.setExternalVersion(external);
        assertThat(updater.update(List.of(child), versionByKey)).containsExactly(child);
        assertThat(read(child.resolve("settings.gradle.kts")))
                .contains("from(\"com.dummy.app42.billing.parent:parent-catalog:feature-abc-SNAPSHOT\")");
    }

    // Any placeholder: gradle.properties first, then a literal assignment in settings.gradle(.kts).
    @Test
    void derivedGroup_placeholdersFromGradlePropertiesOrSettings() {
        Path repo = workspace.resolve("repo-y");
        write(repo.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                rootProject.name = "main1"
                val appId = "fromSettings"
                extra["projectName"] = "billing"
                include("artifact1")
                """);
        ExternalVersion e = new ExternalVersion(true, "version", BRANCH);
        e.setGroupPattern("com.acme.{appId}.{projectName}.{rootProject.name}");

        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of())).isEqualTo("com.acme.fromSettings.billing.main1");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of("appId", "app42")))
                .as("gradle.properties wins").isEqualTo("com.acme.app42.billing.main1");
        e.setGroupPattern("com.acme.{missing}");
        assertThat(e.derivedGroup(repo, "main1", "artifact1", Map.of())).isNull();
    }

    @Test
    void filesDeclaringVersion_rootAndProjects() {
        Path repo = workspace.resolve("r");
        write(repo.resolve("settings.gradle"), "rootProject.name = 'r'\ninclude 'core'\ninclude 'web'\n");
        write(repo.resolve("gradle.properties"), "group=com.acme\nversion=1.0.0\n");
        write(repo.resolve("core/gradle.properties"), "version: 1.0.0\n");
        write(repo.resolve("web/gradle.properties"), "other=x\n");

        assertThat(ExternalVersion.filesDeclaringVersion(repo)).containsExactly(
                repo.resolve("gradle.properties"), repo.resolve("core/gradle.properties"));

        GradleProperties.remove(repo.resolve("gradle.properties"), "version");
        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo("group=com.acme\n");
    }

    @Test
    void removeProperty_keepsOtherEntriesAndDropsContinuationLines() {
        assertThat(GradleProperties.remove("a=1\r\nversion = 1.0 \\\r\n  .2\r\nversionX=3\r\n", "version"))
                .isEqualTo("a=1\r\nversionX=3\r\n");
        assertThat(GradleProperties.remove("# version=1\nversion\n", "version")).isEqualTo("# version=1\n");
    }

    // The parent repo carries no version: its modules get <branch>-SNAPSHOT, which the dependency update writes into
    // the child repo's import of the parent catalog and its libs.versions.toml, as for any version.
    @Test
    void parentWithoutVersion_childCatalogImportAndTomlGetTheBranchSnapshot() {
        Path parent = workspace.resolve("parent");
        write(parent.resolve("gradle.properties"), "group=com.dummy.parent\n");
        write(parent.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                rootProject.name = "parent"
                include("bom")
                """);
        write(parent.resolve("build-logic/settings.gradle.kts"), "");
        write(parent.resolve("build-logic/build.gradle.kts"), "plugins { `kotlin-dsl`\n `maven-publish` }\n");
        write(parent.resolve("build-logic/src/main/kotlin/parent.bom-conventions.gradle.kts"), "plugins { java }\n");
        write(parent.resolve("bom/build.gradle.kts"), "plugins { `java-platform`\n `maven-publish` }\n");

        Path child = workspace.resolve("child");
        write(child.resolve("gradle.properties"), "group=com.dummy.child\n");
        write(child.resolve("settings.gradle.kts"), """
                dependencyResolutionManagement {
                    versionCatalogs {
                        create("parentLibs") {
                            from("com.dummy.parent:parent-catalog:1.0.1")
                        }
                    }
                }
                rootProject.name = "child"
                include("app")
                """);
        write(child.resolve("gradle/libs.versions.toml"), """
                [versions]
                bom = "1.0.1"

                [libraries]
                bom = { module = "com.dummy.parent:bom", version.ref = "bom" }
                """);
        write(child.resolve("app/build.gradle.kts"), """
                plugins { `java-library` }
                dependencies { api(platform(libs.bom)) }
                """);

        GradleParser parser = new GradleParser();
        parser.setExternalVersion(external);
        List<Module> parentModules = parser.parse(parent).getModules();
        assertThat(parentModules).extracting(m -> m.getArtifact().getVersion()).containsOnly("feature-abc-SNAPSHOT");
        Module app = parser.parse(child).getModules().get(0);
        assertThat(app.getArtifact().getVersion()).isEqualTo("feature-abc-SNAPSHOT");
        assertThat(app.getDependencies()).extracting(Dependency::getArtifact)
                .anyMatch(a -> a.key().equals("com.dummy.parent:bom") && a.getVersion().equals("1.0.1"));

        // what DependencyVersionService pushes: the parsed module versions
        Map<String, String> versionByKey = new HashMap<>();
        parentModules.forEach(m -> versionByKey.put(m.getArtifact().key(), m.getArtifact().getVersion()));
        assertThat(new GradleDependencyUpdater().update(List.of(child), versionByKey)).containsExactly(child);

        assertThat(read(child.resolve("settings.gradle.kts")))
                .contains("from(\"com.dummy.parent:parent-catalog:feature-abc-SNAPSHOT\")");
        assertThat(read(child.resolve("gradle/libs.versions.toml"))).contains("bom = \"feature-abc-SNAPSHOT\"");
        assertThat(read(parent.resolve("gradle.properties"))).doesNotContain("version");

        // the version updater: no version in the files, the root artifact still found
        GradleVersionUpdater versions = new GradleVersionUpdater(parser);
        assertThat(versions.getRootVersion(parent)).isNull();
        assertThat(versions.getRootArtifact(parent).key()).isEqualTo("com.dummy.parent:bom");
    }

    @Test
    void settingsAssignment_ignoresCommentsAndTellsWhereTheValueComesFrom(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        java.nio.file.Files.writeString(dir.resolve("settings.gradle.kts"),
                "/*\nrootProject.name = \"old\"\n*/\n// rootProject.name = \"older\"\nrootProject.name = \"real\"\n");

        ExternalVersion.SettingsValue v = ExternalVersion.settingsAssignment(dir, "rootProject.name");

        org.assertj.core.api.Assertions.assertThat(v.value()).isEqualTo("real");
        org.assertj.core.api.Assertions.assertThat(v.where()).isEqualTo("settings.gradle.kts:5");
    }
}
