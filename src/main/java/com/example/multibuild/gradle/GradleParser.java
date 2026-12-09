package com.example.multibuild.gradle;

import com.example.multibuild.buildsystem.ProjectParser;
import com.example.multibuild.gradle.GradleDeclarations.DependencyRef;
import com.example.multibuild.model.Artifact;
import com.example.multibuild.model.Dependency;
import com.example.multibuild.model.Module;
import com.example.multibuild.model.RepositoryProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Parses a Gradle build (Groovy or Kotlin DSL) into the artifacts it publishes and their dependencies.
//
// Dependencies are read from the project's script, the root script's shared blocks and the convention plugins
// (build-logic/ or buildSrc/ precompiled script plugins) the project applies, transitively. Version catalog
// references (libs.x.y, findLibrary("x-y")) are resolved through gradle/libs.versions.toml.
//
// Coordinates: group/version come from the project's build script, the root script's
// allprojects/subprojects blocks, or gradle.properties (project dir, then root). The artifactId is the
// publication's artifactId / archivesName when set, otherwise the project name.
//
// A single-project build is always one module. In a multi-project build a subproject is a module when it
// applies a JVM/publishing plugin (directly or via the root's subprojects/allprojects/configure(...) block), has
// src/main, or declares dependencies; the root is a module only if it applies such a plugin itself.
//
// An externally versioned repo (see ExternalVersion) declares no version: its modules get the computed one.
@Component
public class GradleParser implements ProjectParser {

    private static final Logger log = LoggerFactory.getLogger(GradleParser.class);

    private static final Set<String> ARTIFACT_PLUGINS = Set.of(
            "java", "java-library", "war", "java-platform", "application", "groovy", "scala",
            "maven-publish", "org.jetbrains.kotlin.jvm", "kotlin");

    private ExternalVersion externalVersion = ExternalVersion.DISABLED;

    @Autowired(required = false)
    public void setExternalVersion(ExternalVersion externalVersion) {
        this.externalVersion = externalVersion != null ? externalVersion : ExternalVersion.DISABLED;
    }

    @Override
    public RepositoryProject parse(Path repoDir) {
        GradleBuild build = GradleBuild.load(repoDir);
        GradleScript rootScript = GradleScript.read(build.rootProject().buildFile());
        VersionCatalog catalog = VersionCatalog.read(repoDir);
        ConventionPlugins conventions = ConventionPlugins.load(repoDir);
        String externalModuleVersion = externalVersion.isExternal(repoDir) ? externalVersion.snapshotVersion() : null;

        // Configuration the root script applies to other projects.
        List<int[]> subBlocks = rootScript != null ? rootScript.blocks("subprojects") : List.of();
        List<int[]> allBlocks = rootScript != null ? rootScript.blocks("allprojects") : List.of();
        List<GradleScript.TargetedBlock> configureBlocks = rootScript != null ? rootScript.configureBlocks() : List.of();
        List<int[]> sharedBlocks = new ArrayList<>(subBlocks);
        sharedBlocks.addAll(allBlocks);
        List<int[]> otherProjects = new ArrayList<>(sharedBlocks);
        configureBlocks.forEach(b -> otherProjects.add(b.range()));
        List<int[]> rootOnly = rootScript != null ? rootScript.complementOf(otherProjects) : List.of();

        Set<String> subPlugins = new LinkedHashSet<>();
        List<DependencyRef> subDeps = new ArrayList<>();
        Set<String> allPlugins = new LinkedHashSet<>();
        List<DependencyRef> allDeps = new ArrayList<>();
        String sharedGroup = null;
        String sharedVersion = null;
        if (rootScript != null) {
            if (!subBlocks.isEmpty()) {
                subPlugins.addAll(GradleDeclarations.plugins(rootScript, subBlocks));
                subDeps.addAll(dependencies(rootScript, subBlocks, catalog));
            }
            if (!allBlocks.isEmpty()) {
                allPlugins.addAll(GradleDeclarations.plugins(rootScript, allBlocks));
                allDeps.addAll(dependencies(rootScript, allBlocks, catalog));
            }
            sharedGroup = GradleDeclarations.group(rootScript, sharedBlocks.isEmpty() ? List.of() : sharedBlocks);
            sharedVersion = GradleDeclarations.version(rootScript, sharedBlocks.isEmpty() ? List.of() : sharedBlocks);
        }

        if (log.isDebugEnabled()) {
            log.debug("[{}] Gradle build: root project '{}', {} project(s) from settings: {}{}", repoDir.getFileName(),
                    build.rootName, build.projects.size(),
                    build.projects.stream().map(GradleBuild.Project::path).toList(),
                    build.isMultiProject() ? "" : " — single-project build: the root project is the only module");
        }

        List<Module> modules = new ArrayList<>();
        for (GradleBuild.Project project : build.projects) {
            boolean root = project.isRoot();
            GradleScript script = root ? rootScript : GradleScript.read(project.buildFile());
            List<int[]> own = root ? rootOnly : null;

            Set<String> plugins = new LinkedHashSet<>(allPlugins);
            if (!root) plugins.addAll(subPlugins);
            List<DependencyRef> deps = new ArrayList<>(allDeps);
            if (!root) deps.addAll(subDeps);
            for (GradleScript.TargetedBlock block : configureBlocks) {
                if (!block.paths().contains(project.path())) continue;
                plugins.addAll(GradleDeclarations.plugins(rootScript, List.of(block.range())));
                deps.addAll(dependencies(rootScript, List.of(block.range()), catalog));
            }
            if (script != null) {
                plugins.addAll(GradleDeclarations.plugins(script, own));
                deps.addAll(dependencies(script, own, catalog));
            }

            // convention plugins (build-logic / buildSrc) the project applies, with the plugins they apply
            for (GradleScript convention : conventions.reachable(plugins)) {
                deps.addAll(dependencies(convention, null, catalog));
            }
            plugins = conventions.pluginsOf(plugins);

            if (!isModule(build, project, plugins, deps)) {
                log.debug("[{}] {}: not a module (no java/library/publish-like plugin{}) — plugins {}",
                        repoDir.getFileName(), project.path(), project.isRoot() ? "" : ", no dependency, no src/main",
                        plugins);
                continue;
            }

            Map<String, String> props = GradlePropertyResolver.projectProperties(build, project);
            String scriptGroup = script != null ? GradleDeclarations.group(script, own) : null;
            String group = firstNonNull(scriptGroup, sharedGroup, props.get("group"));
            String groupSource = scriptGroup != null ? "group = in " + script.file.getFileName()
                    : sharedGroup != null ? "group = in allprojects/subprojects of the root build script"
                    : props.get("group") != null ? "group in gradle.properties"
                    : "derived (gradle.group.pattern / repos.json \"group\")";
            // set by a convention plugin: derived (gradle.group.pattern / repos.json "group")
            if (group == null) group = externalVersion.derivedGroup(repoDir, build.rootName, project.name(), props);
            String version = externalModuleVersion != null ? externalModuleVersion
                    : firstNonNull(script != null ? GradleDeclarations.version(script, own) : null,
                            sharedVersion, props.get("version"));
            String artifactId = script != null ? GradleDeclarations.artifactId(script) : null;
            if (artifactId == null) artifactId = project.name();
            if (group == null) {
                log.warn("Skipping Gradle project {} in {}: no group declared (set gradle.group.pattern or the repo's"
                        + " \"group\" in repos.json when a convention plugin sets it)", project.path(), repoDir.getFileName());
                continue;
            }

            GradlePropertyResolver resolver = new GradlePropertyResolver(build, project, script, rootScript);
            List<Dependency> dependencies = new ArrayList<>();
            for (DependencyRef ref : deps) {
                String v = !ref.hasVersion() ? "unknown"
                        : ref.isReference() ? resolver.resolveOr(ref.version(), ref.version())
                        : ref.version();
                dependencies.add(new Dependency(new Artifact(ref.group(), ref.artifact(), v)));
            }
            modules.add(new Module(new Artifact(group, artifactId, version != null ? version : "unknown"),
                    dependencies, project.dir(), repoDir));
            if (log.isDebugEnabled()) {
                log.debug("[{}] {}: module {}:{}:{} — group from {}; {} dependency(ies){}", repoDir.getFileName(),
                        project.path(), group, artifactId, version, groupSource, dependencies.size(),
                        dependencies.isEmpty() ? "" : ": " + dependencies.stream()
                                .map(d -> d.getArtifact().key() + ":" + d.getArtifact().getVersion()).toList());
            }
        }
        return new RepositoryProject(repoDir.getFileName().toString(), repoDir, modules, List.of());
    }

    // String coordinates plus version catalog references.
    // groupId:artifactId of the dependencies declared by any convention plugin of the build, also those no
    // project of it applies (e.g. the convention of a parent pom, published for the repos inheriting it).
    static Set<String> conventionDependencyKeys(Path repoDir) {
        VersionCatalog catalog = VersionCatalog.read(repoDir);
        Set<String> keys = new LinkedHashSet<>();
        for (GradleScript convention : ConventionPlugins.load(repoDir).byId.values()) {
            for (DependencyRef ref : dependencies(convention, null, catalog)) keys.add(ref.group() + ":" + ref.artifact());
        }
        return keys;
    }

    private static List<DependencyRef> dependencies(GradleScript script, List<int[]> include, VersionCatalog catalog) {
        List<DependencyRef> result = new ArrayList<>(GradleDeclarations.dependencies(script, include));
        result.addAll(GradleDeclarations.catalogDependencies(script, include, catalog));
        return result;
    }

    private static boolean isModule(GradleBuild build, GradleBuild.Project project,
                                    Set<String> plugins, List<DependencyRef> deps) {
        if (!build.isMultiProject()) return true;
        boolean artifactPlugin = plugins.stream().anyMatch(GradleParser::isArtifactPlugin);
        if (project.isRoot()) return artifactPlugin;
        return artifactPlugin || !deps.isEmpty() || Files.isDirectory(project.dir().resolve("src/main"));
    }

    // Core JVM/publishing plugins, plus convention plugins that conventionally wrap them
    // (e.g. "acme.java-library-conventions").
    private static boolean isArtifactPlugin(String id) {
        if (ARTIFACT_PLUGINS.contains(id)) return true;
        String lower = id.toLowerCase();
        return lower.contains("java") || lower.contains("kotlin") || lower.contains("library")
                || lower.contains("conventions") || lower.contains("publish");
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) if (v != null) return v;
        return null;
    }
}
