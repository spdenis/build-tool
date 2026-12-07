package com.example.multibuild.gradle;

import com.example.multibuild.buildsystem.BuildSystem;
import com.example.multibuild.buildsystem.DependencyUpdater;
import com.example.multibuild.gradle.GradleDeclarations.DependencyRef;
import com.example.multibuild.model.Module;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

// Updates versions of in-scope dependencies in Gradle builds — the Gradle counterpart of the Maven
// DependencyVersionUpdater. A version may live in any of the places a Gradle build keeps one, and is rewritten
// where it is defined, once even when several declarations share it:
//   - a literal in a project script, a convention plugin (build-logic / buildSrc) or build-logic's own build script;
//   - a property reference ($libVersion, ${property('libVersion')}, `val libVersion: String by project`, ...)
//     followed to its definition: the script's ext/def/val, then gradle.properties. A convention plugin runs in
//     the projects applying it, so it sees the root build's gradle.properties; build-logic's build script is a
//     build of its own and sees build-logic/gradle.properties only;
//   - gradle/libs.versions.toml: a library's version or the [versions] entry it references;
//   - a version catalog imported in settings (from("g:a:v") — the parent repo's published catalog), literal or a
//     reference to the root gradle.properties.
// A parent repo publishes, besides its modules, its build-logic (plugin markers <id>:<id>.gradle.plugin) and its
// catalog (<group>:<rootProject.name>-catalog), at the version of its modules. Those are no modules, so their new
// version is the one of the modules of the workspace repo publishing them (a sibling of the repo updated).
@Component
public class GradleDependencyUpdater implements DependencyUpdater {

    private static final Logger log = LoggerFactory.getLogger(GradleDependencyUpdater.class);

    // from("g:a:v") / Groovy from 'g:a:v' in settings; v is a literal or a reference ($x, ${x},
    // ${providers.gradleProperty("x").get()}, ${extra["x"]})
    private static final Pattern CATALOG_IMPORT = Pattern.compile(
            "\\bfrom\\s*\\(?\\s*[\"']([^:\"'\\s$]+):([^:\"'\\s$]+):(\\$\\{[^}\\n]*\\}|[^:\"'\\s)]+)[\"']");
    // from("g:a:" + v): v a variable or a property lookup
    private static final Pattern CATALOG_IMPORT_CONCAT = Pattern.compile(
            "\\bfrom\\s*\\(?\\s*[\"']([^:\"'\\s$]+):([^:\"'\\s$]+):[\"']\\s*\\+\\s*"
                    + "((?:providers\\.gradleProperty|(?:find)?[Pp]roperty)\\(\\s*[\"'][^\"']+[\"']\\s*\\)(?:\\.get\\(\\)|\\.orNull)?"
                    + "|(?:settings\\.)?extra\\[\\s*[\"'][^\"']+[\"']\\s*\\]|[A-Za-z_]\\w*)");
    // a settings / build-logic variable holding a Gradle property: val v = providers.gradleProperty("x").get(), ...
    private static final String PROPERTY_LOOKUP =
            "(?:providers\\.gradleProperty|(?:find)?[Pp]roperty)\\(\\s*[\"']([^\"']+)[\"']\\s*\\)"
                    + "|(?:settings\\.)?extra\\[\\s*[\"']([^\"']+)[\"']\\s*\\]";

    private ExternalVersion externalVersion = ExternalVersion.DISABLED;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExternalVersion(ExternalVersion externalVersion) {
        this.externalVersion = externalVersion != null ? externalVersion : ExternalVersion.DISABLED;
    }

    @Override
    public Set<Path> update(List<Path> repoRoots, Map<String, String> versionByKey) {
        // modules of builds declaring no version / group (convention plugin) need the derived ones
        GradleParser parser = new GradleParser();
        parser.setExternalVersion(externalVersion);
        Set<Path> modified = new LinkedHashSet<>();
        Map<Path, Map<String, String>> publishedByWorkspace = new HashMap<>();
        for (Path repoRoot : repoRoots) {
            try {
                Map<String, String> versions = new HashMap<>(versionByKey);
                Path workspace = repoRoot.toAbsolutePath().getParent();
                if (workspace != null) {
                    publishedByWorkspace.computeIfAbsent(workspace, w -> publishedBuildLogic(w, versionByKey, parser))
                            .forEach(versions::putIfAbsent);
                }
                if (new RepoUpdate(repoRoot, versions).run()) modified.add(repoRoot);
            } catch (RuntimeException e) {
                log.error("Failed to update dependency versions in {}: {}", repoRoot, e.getMessage());
            }
        }
        return modified;
    }

    // Plugin markers and catalogs published by the Gradle repos of a workspace → the new version of the modules
    // of the repo publishing them (only repos with an in-scope module).
    static Map<String, String> publishedBuildLogic(Path workspace, Map<String, String> versionByKey, GradleParser parser) {
        Map<String, String> result = new LinkedHashMap<>();
        List<Path> repos;
        try (Stream<Path> s = Files.list(workspace)) {
            repos = s.filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            return result;
        }
        for (Path repo : repos) {
            if (!Files.isDirectory(repo.resolve("build-logic")) || BuildSystem.detect(repo) != BuildSystem.GRADLE) continue;
            String version = null;
            String moduleGroup = null;
            try {
                for (Module m : parser.parse(repo).getModules()) {
                    version = versionByKey.get(m.getArtifact().key());
                    if (version != null) {
                        moduleGroup = m.getArtifact().getGroupId();
                        break;
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Cannot parse {}: {}", repo, e.getMessage());
            }
            if (version == null) continue;
            for (String id : ConventionPlugins.load(repo).byId.keySet()) result.put(id + ":" + id + ".gradle.plugin", version);
            String group = GradleProperties.read(repo.resolve(GradleProperties.FILE_NAME)).get("group");
            if (group == null) group = moduleGroup;   // set by a convention plugin: the (derived) group of its modules
            String root = ParentBuildLogic.rootName(ParentBuildLogic.readOrNull(ParentBuildLogic.settingsFile(repo)));
            if (group != null && root != null) result.put(group + ":" + root + ParentBuildLogic.CATALOG_SUFFIX, version);
        }
        return result;
    }

    // The update of one repo: script edits and gradle.properties edits are collected, then written together.
    private static final class RepoUpdate {
        final Path repoRoot;
        final Map<String, String> versionByKey;
        final GradleBuild build;
        final GradleScript rootScript;
        final ScriptEdits edits = new ScriptEdits();
        final Map<Path, Map<String, String>> propertyEdits = new LinkedHashMap<>();
        final Set<String> handledProperties = new LinkedHashSet<>();

        RepoUpdate(Path repoRoot, Map<String, String> versionByKey) {
            this.repoRoot = repoRoot;
            this.versionByKey = versionByKey;
            this.build = GradleBuild.load(repoRoot);
            this.rootScript = GradleScript.read(build.rootProject().buildFile());
        }

        boolean run() {
            for (GradleBuild.Project project : build.projects) {
                GradleScript script = project.isRoot() ? rootScript : GradleScript.read(project.buildFile());
                if (script == null) continue;
                GradlePropertyResolver resolver = new GradlePropertyResolver(build, project, script, rootScript);
                updateScript(script, resolver::locate);
            }
            // convention plugins (build-logic / buildSrc): they run in the projects applying them
            for (GradleScript convention : ConventionPlugins.load(repoRoot).byId.values()) {
                GradlePropertyResolver resolver = new GradlePropertyResolver(build, build.rootProject(), convention, rootScript);
                updateScript(convention, resolver::locate);
            }
            // build-logic's own build script (e.g. the plugin markers of a parent repo's build-logic)
            for (String dir : List.of("build-logic", "buildSrc")) {
                for (String name : List.of("build.gradle.kts", "build.gradle")) {
                    GradleScript script = GradleScript.read(repoRoot.resolve(dir).resolve(name));
                    if (script != null) updateScript(script, ref -> locateIn(script, ref));
                }
            }
            boolean settingsChanged = updateCatalogImports();
            boolean catalogChanged = updateCatalog();

            boolean changed = !edits.isEmpty() || !propertyEdits.isEmpty() || catalogChanged || settingsChanged;
            edits.write();
            propertyEdits.forEach((file, props) -> props.forEach((k, v) -> GradleProperties.set(file, k, v)));
            return changed;
        }

        void updateScript(GradleScript script, java.util.function.Function<String, GradlePropertyResolver.Location> locate) {
            for (DependencyRef ref : GradleDeclarations.dependencies(script, null)) {
                String newVersion = versionByKey.get(ref.key());
                if (newVersion == null || !ref.hasVersion()) continue;
                if (!ref.isReference()) {
                    if (!newVersion.equals(ref.version())) {
                        log.info("  {} {} -> {} ({})", ref.key(), ref.version(), newVersion, repoRoot.relativize(script.file));
                        edits.replace(script, ref.versionStart(), ref.versionEnd(), newVersion);
                    }
                    continue;
                }
                GradlePropertyResolver.Location loc = locate.apply(ref.version());
                if (loc == null || "version".equals(loc.name())) {
                    log.warn("Property for version '{}' of {} not found for {}; skipping", ref.version(), ref.key(), script.file);
                    continue;
                }
                setProperty(loc, ref.key(), newVersion);
            }
        }

        void setProperty(GradlePropertyResolver.Location loc, String key, String newVersion) {
            if (!handledProperties.add(loc.id()) || newVersion.equals(loc.value())) return;
            Path file = loc.script() != null ? loc.script().file : loc.propertiesFile();
            log.info("  {} property {} {} -> {} ({})", key, loc.name(), loc.value(), newVersion, repoRoot.relativize(file));
            if (loc.script() != null) {
                edits.replace(loc.script(), loc.definition().valueStart(), loc.definition().valueEnd(), newVersion);
            } else {
                propertyEdits.computeIfAbsent(loc.propertiesFile(), k -> new LinkedHashMap<>()).put(loc.name(), newVersion);
            }
        }

        // A reference in a script of a build of its own (build-logic, settings): its definitions, then the
        // gradle.properties next to it.
        static GradlePropertyResolver.Location locateIn(GradleScript script, String reference) {
            String name = GradleDeclarations.referenceName(reference);
            if (name == null) return null;
            GradleDeclarations.Definition d = GradleDeclarations.definition(script, name);
            if (d != null) return new GradlePropertyResolver.Location(name, d.value(), script, d, null);
            Matcher alias = Pattern.compile("(?<![\\w.$])(?:val|var|def|String)\\s+" + Pattern.quote(name)
                    + "(?:\\s*:\\s*String\\??)?\\s*=\\s*(?:" + PROPERTY_LOOKUP + ")").matcher(script.text);
            while (alias.find()) {
                if (script.isCode(alias.start())) {
                    name = alias.group(1) != null ? alias.group(1) : alias.group(2);
                    break;
                }
            }
            Path props = script.file.resolveSibling(GradleProperties.FILE_NAME);
            String v = GradleProperties.read(props).get(name);
            return v != null ? new GradlePropertyResolver.Location(name, v, null, null, props) : null;
        }

        // Version catalogs imported in settings (from("g:a:v"), a parent repo's published catalog), the version
        // literal or a property (gradle.properties next to settings): its own key (the catalog published by a
        // workspace repo), else the new version of an in-scope dependency of the same group at the same current
        // version (the parent pom, platform(parent)) — in gradle/libs.versions.toml or any script of the build.
        boolean updateCatalogImports() {
            boolean changed = false;
            for (String name : List.of("settings.gradle.kts", "settings.gradle")) {
                GradleScript settings = GradleScript.read(repoRoot.resolve(name));
                if (settings == null) continue;
                for (Pattern pattern : List.of(CATALOG_IMPORT, CATALOG_IMPORT_CONCAT)) {
                    Matcher m = pattern.matcher(settings.text);
                    while (m.find()) {
                        if (!settings.isCode(m.start())) continue;
                        String group = m.group(1);
                        String key = group + ":" + m.group(2);
                        String version = pattern == CATALOG_IMPORT ? m.group(3) : "${" + m.group(3) + "}";
                        boolean reference = version.startsWith("$");
                        GradlePropertyResolver.Location loc = reference ? locateIn(settings, version) : null;
                        if (reference && loc == null) {
                            log.warn("Property for version '{}' of catalog {} not found in {}; skipping", m.group(3), key, name);
                            continue;
                        }
                        String old = reference ? loc.value() : version;
                        String next = versionByKey.containsKey(key) ? versionByKey.get(key) : sameGroupAndVersion(group, old);
                        if (next == null || next.equals(old)) continue;
                        changed = true;
                        if (reference) {
                            setProperty(loc, key, next);
                        } else {
                            log.info("  {} {} -> {} ({})", key, old, next, name);
                            edits.replace(settings, m.start(3), m.end(3), next);
                        }
                    }
                }
            }
            return changed;
        }

        // The new version of an in-scope dependency of the build with the given group and current version.
        String sameGroupAndVersion(String group, String current) {
            VersionCatalog catalog = VersionCatalog.read(repoRoot);
            if (catalog != null) {
                for (VersionCatalog.Library lib : catalog.libraries.values()) {
                    if (lib.group().equals(group) && current.equals(catalog.versionOf(lib)) && versionByKey.containsKey(lib.key())) {
                        return versionByKey.get(lib.key());
                    }
                }
            }
            try {
                for (Module module : new GradleParser().parse(repoRoot).getModules()) {
                    for (com.example.multibuild.model.Dependency d : module.getDependencies()) {
                        if (d.getArtifact().getGroupId().equals(group) && current.equals(d.getArtifact().getVersion())
                                && versionByKey.containsKey(d.getArtifact().key())) {
                            return versionByKey.get(d.getArtifact().key());
                        }
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Cannot parse {}: {}", repoRoot, e.getMessage());
            }
            return null;
        }

        // gradle/libs.versions.toml: a library's literal version, or the [versions] entry it references
        // (rewritten once even when several libraries share it).
        boolean updateCatalog() {
            VersionCatalog catalog = VersionCatalog.read(repoRoot);
            if (catalog == null) return false;
            String text = catalog.text;
            for (Map.Entry<String, String> e : versionByKey.entrySet()) {
                VersionCatalog current = VersionCatalog.parse(text);
                for (VersionCatalog.Library lib : current.libraries.values()) {
                    if (!lib.key().equals(e.getKey())) continue;
                    String old = current.versionOf(lib);
                    if (old != null && !old.equals(e.getValue())) {
                        log.info("  {} {} -> {} ({}{})", lib.key(), old, e.getValue(), VersionCatalog.FILE,
                                lib.versionRef() != null ? " [versions] " + lib.versionRef() : "");
                    }
                }
                text = current.withVersion(e.getKey(), e.getValue());
            }
            if (text.equals(catalog.text)) return false;
            try {
                Files.writeString(catalog.file, text, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new UncheckedIOException("Cannot write " + catalog.file, ex);
            }
            return true;
        }
    }
}
