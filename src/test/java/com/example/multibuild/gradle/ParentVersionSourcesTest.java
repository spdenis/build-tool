package com.example.multibuild.gradle;

import com.example.multibuild.model.Dependency;
import com.example.multibuild.model.Module;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.example.multibuild.testutil.Fixtures.read;
import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

// The versions a migrated child repo depends on (the parent repo's bom, catalog and build-logic plugin markers,
// sibling repos' modules) kept in gradle/libs.versions.toml or in gradle.properties: the build is parsed with the
// current versions and the release / dependency update rewrites every place consistently.
class ParentVersionSourcesTest {

    @TempDir
    Path workspace;

    private final GradleDependencyUpdater updater = new GradleDependencyUpdater();
    private final GradleParser parser = new GradleParser();

    // what the run pushes: the parent repo's bom (its only module) and a sibling repo's module
    private static final Map<String, String> BUMP = Map.of(
            "com.dummy.parent:bom", "1.0.2-SNAPSHOT",
            "com.dummy.module0:lib0", "2.0.1-SNAPSHOT");

    private String parsedVersion(Path repo, String key) {
        for (Module m : parser.parse(repo).getModules())
            for (Dependency d : m.getDependencies())
                if (d.getArtifact().key().equals(key)) return d.getArtifact().getVersion();
        return null;
    }

    // The parent repo in the workspace: publishes the bom, its build-logic (parent.bom-conventions) and its catalog.
    private void parentRepo() {
        Path parent = workspace.resolve("parent");
        write(parent.resolve("gradle.properties"), "group=com.dummy.parent\nversion=1.0.1-SNAPSHOT\n");
        write(parent.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                rootProject.name = "parent"
                include("bom")
                """);
        write(parent.resolve("build-logic/settings.gradle.kts"), "");
        write(parent.resolve("build-logic/build.gradle.kts"), "plugins { `kotlin-dsl`\n `maven-publish`\n `version-catalog` }\n");
        write(parent.resolve("build-logic/src/main/kotlin/parent.bom-conventions.gradle.kts"), "plugins { java }\n");
        write(parent.resolve("bom/build.gradle.kts"), "plugins { `java-platform`\n `maven-publish` }\n");
    }

    private Path child(String name, String ext) {
        Path repo = workspace.resolve(name);
        write(repo.resolve("build-logic/settings.gradle" + ext), "");
        write(repo.resolve("artifact1/src/main/java/A.java"), "class A {}\n");
        return repo;
    }

    @Test
    void versionsInToml() {
        parentRepo();
        Path repo = child("toml", ".kts");
        write(repo.resolve("gradle.properties"), "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\n");
        write(repo.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                dependencyResolutionManagement {
                    versionCatalogs {
                        create("parentLibs") {
                            from("com.dummy.parent:parent-catalog:1.0.1-SNAPSHOT")
                        }
                    }
                }
                rootProject.name = "main1"
                include("artifact1")
                """);
        String toml = """
                [versions]
                bom = "1.0.1-SNAPSHOT"
                module0 = "2.0.0-SNAPSHOT"

                [libraries]
                guava = { module = "com.google.guava:guava" }
                lib0 = { module = "com.dummy.module0:lib0", version.ref = "module0" }
                bom = { module = "com.dummy.parent:bom", version.ref = "bom" }
                parent-bom-conventions-gradle-plugin = { module = "parent.bom-conventions:parent.bom-conventions.gradle.plugin", version.ref = "bom" }
                """;
        write(repo.resolve("gradle/libs.versions.toml"), toml);
        write(repo.resolve("build-logic/build.gradle.kts"), """
                plugins { `kotlin-dsl` }
                dependencies { implementation(libs.parent.bom.conventions.gradle.plugin) }
                """);
        write(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"), """
                plugins { `java-library` }
                apply(plugin = "parent.bom-conventions")
                val libs = the<VersionCatalogsExtension>().named("libs")
                dependencies {
                    "api"(platform(libs.findLibrary("bom").get()))
                }
                """);
        write(repo.resolve("artifact1/build.gradle.kts"), """
                plugins { id("module1.main1-conventions") }
                dependencies {
                    api(libs.guava)
                    api(libs.lib0)
                }
                """);

        assertThat(parsedVersion(repo, "com.dummy.parent:bom")).isEqualTo("1.0.1-SNAPSHOT");
        assertThat(parsedVersion(repo, "com.dummy.module0:lib0")).isEqualTo("2.0.0-SNAPSHOT");

        assertThat(updater.update(List.of(repo), BUMP)).containsExactly(repo);

        assertThat(read(repo.resolve("settings.gradle.kts"))).contains("from(\"com.dummy.parent:parent-catalog:1.0.2-SNAPSHOT\")");
        assertThat(read(repo.resolve("gradle/libs.versions.toml"))).isEqualTo(toml
                .replace("bom = \"1.0.1-SNAPSHOT\"", "bom = \"1.0.2-SNAPSHOT\"")
                .replace("module0 = \"2.0.0-SNAPSHOT\"", "module0 = \"2.0.1-SNAPSHOT\""));
        assertThat(parsedVersion(repo, "com.dummy.parent:bom")).isEqualTo("1.0.2-SNAPSHOT");
        assertThat(updater.update(List.of(repo), BUMP)).as("idempotent").isEmpty();
    }

    // The parent version in the root gradle.properties (settings and conventions see it); build-logic is a build
    // of its own that does not see it, so its plugin marker keeps a version of its own — in the toml here.
    @Test
    void parentVersionInGradleProperties_kotlin() {
        parentRepo();
        Path repo = child("props-kts", ".kts");
        write(repo.resolve("gradle.properties"),
                "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\nparentVersion=1.0.1-SNAPSHOT\nmodule0Version=2.0.0-SNAPSHOT\n");
        String settings = """
                pluginManagement { includeBuild("build-logic") }
                dependencyResolutionManagement {
                    versionCatalogs {
                        create("parentLibs") {
                            from("com.dummy.parent:parent-catalog:${providers.gradleProperty("parentVersion").get()}")
                        }
                    }
                }
                rootProject.name = "main1"
                include("artifact1")
                """;
        write(repo.resolve("settings.gradle.kts"), settings);
        String toml = """
                [versions]
                parent-conventions = "1.0.1-SNAPSHOT"

                [libraries]
                parent-bom-conventions-gradle-plugin = { module = "parent.bom-conventions:parent.bom-conventions.gradle.plugin", version.ref = "parent-conventions" }
                """;
        write(repo.resolve("gradle/libs.versions.toml"), toml);
        write(repo.resolve("build-logic/build.gradle.kts"), """
                plugins { `kotlin-dsl` }
                dependencies { implementation(libs.parent.bom.conventions.gradle.plugin) }
                """);
        String convention = """
                plugins { `java-library` }
                apply(plugin = "parent.bom-conventions")
                val parentVersion: String by project
                dependencies {
                    "api"(platform("com.dummy.parent:bom:$parentVersion"))
                }
                """;
        write(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"), convention);
        write(repo.resolve("artifact1/build.gradle.kts"), """
                plugins { id("module1.main1-conventions") }
                val module0Version: String by project
                dependencies {
                    api("com.google.guava:guava")
                    api("com.dummy.module0:lib0:$module0Version")
                }
                """);

        assertThat(parsedVersion(repo, "com.dummy.parent:bom")).isEqualTo("1.0.1-SNAPSHOT");
        assertThat(parsedVersion(repo, "com.dummy.module0:lib0")).isEqualTo("2.0.0-SNAPSHOT");

        assertThat(updater.update(List.of(repo), BUMP)).containsExactly(repo);

        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo(
                "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\nparentVersion=1.0.2-SNAPSHOT\nmodule0Version=2.0.1-SNAPSHOT\n");
        assertThat(read(repo.resolve("settings.gradle.kts"))).as("the reference is kept").isEqualTo(settings);
        assertThat(read(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"))).isEqualTo(convention);
        assertThat(read(repo.resolve("gradle/libs.versions.toml"))).as("the marker follows the parent repo")
                .isEqualTo(toml.replace("parent-conventions = \"1.0.1-SNAPSHOT\"", "parent-conventions = \"1.0.2-SNAPSHOT\""));
        assertThat(parsedVersion(repo, "com.dummy.parent:bom")).isEqualTo("1.0.2-SNAPSHOT");
        assertThat(updater.update(List.of(repo), BUMP)).as("idempotent").isEmpty();
    }

    // Groovy: settings and conventions use the root property directly; build-logic's build script reads its own
    // build-logic/gradle.properties.
    @Test
    void parentVersionInGradleProperties_groovy() {
        parentRepo();
        Path repo = child("props-groovy", "");
        write(repo.resolve("gradle.properties"),
                "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\nparentVersion=1.0.1-SNAPSHOT\nmodule0Version=2.0.0-SNAPSHOT\n");
        String settings = """
                pluginManagement { includeBuild 'build-logic' }
                dependencyResolutionManagement {
                    versionCatalogs {
                        parentLibs {
                            from("com.dummy.parent:parent-catalog:$parentVersion")
                        }
                    }
                }
                rootProject.name = 'main1'
                include 'artifact1'
                """;
        write(repo.resolve("settings.gradle"), settings);
        write(repo.resolve("build-logic/gradle.properties"), "parentVersion=1.0.1-SNAPSHOT\n");
        write(repo.resolve("build-logic/build.gradle"), """
                plugins { id 'groovy-gradle-plugin' }
                dependencies { implementation "parent.bom-conventions:parent.bom-conventions.gradle.plugin:${parentVersion}" }
                """);
        write(repo.resolve("build-logic/src/main/groovy/module1.main1-conventions.gradle"), """
                plugins { id 'java-library' }
                apply plugin: 'parent.bom-conventions'
                dependencies {
                    api platform("com.dummy.parent:bom:${parentVersion}")
                }
                """);
        write(repo.resolve("artifact1/build.gradle"), """
                plugins { id 'module1.main1-conventions' }
                dependencies {
                    api 'com.google.guava:guava'
                    api "com.dummy.module0:lib0:${module0Version}"
                }
                """);

        assertThat(parsedVersion(repo, "com.dummy.parent:bom")).isEqualTo("1.0.1-SNAPSHOT");

        assertThat(updater.update(List.of(repo), BUMP)).containsExactly(repo);

        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo(
                "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\nparentVersion=1.0.2-SNAPSHOT\nmodule0Version=2.0.1-SNAPSHOT\n");
        assertThat(read(repo.resolve("build-logic/gradle.properties"))).isEqualTo("parentVersion=1.0.2-SNAPSHOT\n");
        assertThat(read(repo.resolve("settings.gradle"))).isEqualTo(settings);
        assertThat(updater.update(List.of(repo), BUMP)).as("idempotent").isEmpty();
    }

    // Literal versions everywhere: the catalog import and the build-logic marker follow the parent repo too.
    @Test
    void literalCatalogImportAndMarker_followTheParentRepo() {
        parentRepo();
        Path repo = child("literal", ".kts");
        write(repo.resolve("gradle.properties"), "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\n");
        write(repo.resolve("settings.gradle.kts"), """
                pluginManagement { includeBuild("build-logic") }
                dependencyResolutionManagement {
                    versionCatalogs { create("parentLibs") { from("com.dummy.parent:parent-catalog:1.0.1-SNAPSHOT") } }
                }
                rootProject.name = "main1"
                include("artifact1")
                """);
        write(repo.resolve("build-logic/build.gradle.kts"), """
                plugins { `kotlin-dsl` }
                dependencies { implementation("parent.bom-conventions:parent.bom-conventions.gradle.plugin:1.0.1-SNAPSHOT") }
                """);
        write(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"), """
                plugins { `java-library` }
                apply(plugin = "parent.bom-conventions")
                dependencies { "api"(platform("com.dummy.parent:bom:1.0.1-SNAPSHOT")) }
                """);
        write(repo.resolve("artifact1/build.gradle.kts"), "plugins { id(\"module1.main1-conventions\") }\n");

        assertThat(updater.update(List.of(repo), BUMP)).containsExactly(repo);

        assertThat(read(repo.resolve("settings.gradle.kts"))).contains("parent-catalog:1.0.2-SNAPSHOT");
        assertThat(read(repo.resolve("build-logic/build.gradle.kts"))).contains("gradle.plugin:1.0.2-SNAPSHOT");
        assertThat(read(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"))).contains("bom:1.0.2-SNAPSHOT");
    }

    // A parent repo outside the run's scope keeps its markers and catalog where they are.
    @Test
    void parentRepoOutOfScope_leavesMarkerAlone() {
        parentRepo();
        Path repo = child("out", ".kts");
        write(repo.resolve("gradle.properties"), "group=com.dummy.module1\nversion=1.0.0-SNAPSHOT\n");
        write(repo.resolve("settings.gradle.kts"), "pluginManagement { includeBuild(\"build-logic\") }\nrootProject.name = \"main1\"\ninclude(\"artifact1\")\n");
        String buildLogic = """
                plugins { `kotlin-dsl` }
                dependencies { implementation("parent.bom-conventions:parent.bom-conventions.gradle.plugin:1.0.1-SNAPSHOT") }
                """;
        write(repo.resolve("build-logic/build.gradle.kts"), buildLogic);
        write(repo.resolve("artifact1/build.gradle.kts"), "plugins { `java-library` }\n");

        assertThat(updater.update(List.of(repo), Map.of("com.dummy.module0:lib0", "2.0.1-SNAPSHOT"))).isEmpty();
        assertThat(read(repo.resolve("build-logic/build.gradle.kts"))).isEqualTo(buildLogic);
    }

    // The parent catalog's version kept in gradle.properties (a property of its own, next to the project version)
    // and read by settings in any of the usual ways; the parent repo is not in the workspace, so the catalog
    // follows the parent's bom found in the build (platform(...) in a convention / the toml) at the same version.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "kts|from(\"com.dummy.parent:parent-catalog:${providers.gradleProperty(\"parentCatalogVersion\").get()}\")",
            "kts|from(\"com.dummy.parent:parent-catalog:${extra[\"parentCatalogVersion\"]}\")",
            "kts|from(\"com.dummy.parent:parent-catalog:\" + providers.gradleProperty(\"parentCatalogVersion\").get())",
            "kts|from(\"com.dummy.parent:parent-catalog:$parentCatalogVersion\")|val parentCatalogVersion: String by settings",
            "kts|from(\"com.dummy.parent:parent-catalog:$catalogVersion\")|val catalogVersion = providers.gradleProperty(\"parentCatalogVersion\").get()",
            "kts|from(\"com.dummy.parent:parent-catalog:\" + catalogVersion)|val catalogVersion: String = settings.extra[\"parentCatalogVersion\"] as String",
            "groovy|from(\"com.dummy.parent:parent-catalog:${parentCatalogVersion}\")",
            "groovy|from \"com.dummy.parent:parent-catalog:$parentCatalogVersion\"",
            "groovy|from \"com.dummy.parent:parent-catalog:${catalogVersion}\"|def catalogVersion = providers.gradleProperty('parentCatalogVersion').get()"})
    void catalogVersionInGradleProperties_isBumpedWithTheParent(String shape) {
        String[] parts = shape.split("\\|");
        boolean kts = parts[0].equals("kts");
        Path repo = child("catalog-" + Integer.toHexString(shape.hashCode()), kts ? ".kts" : "");
        String props = "group=com.dummy.module1\r\nversion=1.0.0-SNAPSHOT\r\nparentCatalogVersion=1.0.1-SNAPSHOT\r\n";
        write(repo.resolve("gradle.properties"), props);
        String settings = (kts ? "pluginManagement { includeBuild(\"build-logic\") }\n" : "pluginManagement { includeBuild 'build-logic' }\n")
                + (parts.length > 2 ? parts[2] + "\n" : "")
                + "dependencyResolutionManagement {\n    versionCatalogs {\n        "
                + (kts ? "create(\"parentLibs\")" : "parentLibs") + " {\n            " + parts[1] + "\n        }\n    }\n}\n"
                + (kts ? "rootProject.name = \"main1\"\ninclude(\"artifact1\")\n" : "rootProject.name = 'main1'\ninclude 'artifact1'\n");
        write(repo.resolve("settings.gradle" + (kts ? ".kts" : "")), settings);
        if (kts) {
            write(repo.resolve("build-logic/src/main/kotlin/module1.main1-conventions.gradle.kts"), """
                    plugins { `java-library` }
                    dependencies { "api"(platform("com.dummy.parent:bom:1.0.1-SNAPSHOT")) }
                    """);
            write(repo.resolve("artifact1/build.gradle.kts"), "plugins { id(\"module1.main1-conventions\") }\n");
        } else {
            write(repo.resolve("gradle/libs.versions.toml"), """
                    [versions]
                    bom = "1.0.1-SNAPSHOT"
                    [libraries]
                    bom = { module = "com.dummy.parent:bom", version.ref = "bom" }
                    """);
            write(repo.resolve("build-logic/src/main/groovy/module1.main1-conventions.gradle"), """
                    plugins { id 'java-library' }
                    dependencies { api platform(libs.bom) }
                    """);
            write(repo.resolve("artifact1/build.gradle"), "plugins { id 'module1.main1-conventions' }\n");
        }

        assertThat(updater.update(List.of(repo), BUMP)).containsExactly(repo);

        assertThat(read(repo.resolve("gradle.properties")))
                .isEqualTo(props.replace("parentCatalogVersion=1.0.1-SNAPSHOT", "parentCatalogVersion=1.0.2-SNAPSHOT"));
        assertThat(read(repo.resolve("settings.gradle" + (kts ? ".kts" : "")))).as("settings keep the reference").isEqualTo(settings);
        assertThat(updater.update(List.of(repo), BUMP)).as("idempotent").isEmpty();
    }
}
