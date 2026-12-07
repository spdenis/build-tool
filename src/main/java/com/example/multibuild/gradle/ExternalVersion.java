package com.example.multibuild.gradle;

import com.example.multibuild.buildsystem.BuildSystem;
import com.example.multibuild.model.RepoConfig;
import com.example.multibuild.model.VersionSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Gradle repos versioned from outside the repo (gradle.version.external=true): a mandatory convention plugin forbids
// a version in gradle.properties and takes it from a project property, -P<gradle.version.property>=<version>.
// The tool never writes such a version to the repo; it computes it:
//   - snapshot: <integration branch, '/' replaced by '-'>-SNAPSHOT, e.g. feature/abc → feature-abc-SNAPSHOT
//     (the version Lightspeed derives from the branch when no -P is given);
//   - release:  the release version (the tag name), computed by ReleaseService from the latest release.
// A repo's "versionSource" in repos.json overrides the global setting: "property" (external) or "file".
// The group may be set by the convention plugin as well: a build declaring none gets the group derived from
// gradle.group.pattern, or the repo's "group" in repos.json (see derivedGroup).
// Maven repos are never external. The build service plays no part: a Lightspeed repo is external too (its pipeline
// sets the version from the branch / tag), also when build.service.force=local builds it locally with -P.
@Component
public class ExternalVersion {

    // A disabled instance, used where no Spring context provides one (e.g. tests building objects by hand).
    public static final ExternalVersion DISABLED = new ExternalVersion();

    @Value("${gradle.version.external:false}")
    private boolean enabled;

    @Value("${gradle.version.property:version}")
    private String property = "version";

    // TeamCity build parameter carrying the version; blank = the Gradle property name.
    @Value("${teamcity.gradle.version-param:}")
    private String teamCityParameter = "";

    @Value("${integration.branch:}")
    private String integrationBranch = "";

    // Group of a Gradle build declaring none, e.g. com.acme.{appId}.{projectName}.{rootProject}. Placeholders:
    // {rootProject} (rootProject.name), {repo} (the repo's directory name), {project} (the Gradle project's name);
    // any other {key} is the Gradle property key (the project's gradle.properties, then the root's).
    // Blank = no derived group.
    @Value("${gradle.group.pattern:}")
    private String groupPattern = "";

    // "group" of repos.json, by repo directory.
    private final Map<Path, String> groupOverrides = new ConcurrentHashMap<>();

    // versionSource overrides of repos.json, by repo directory, for callers without the repo's config.
    private final Map<Path, VersionSource> overrides = new ConcurrentHashMap<>();

    public ExternalVersion() {}

    // For tests.
    public ExternalVersion(boolean enabled, String property, String integrationBranch) {
        this.enabled = enabled;
        this.property = property;
        this.integrationBranch = integrationBranch;
    }

    // Records the versionSource of the cloned repos, for isExternal(Path).
    public void register(Map<Path, RepoConfig> configByPath) {
        configByPath.forEach((dir, config) -> {
            if (config != null && config.getVersionSource() != null) {
                overrides.put(key(dir), config.getVersionSource());
            }
            if (config != null && config.getGroup() != null && !config.getGroup().isBlank()) {
                groupOverrides.put(key(dir), config.getGroup().trim());
            }
        });
    }

    public boolean isExternal(Path repoDir) {
        return isExternal(repoDir, overrides.get(key(repoDir)));
    }

    public boolean isExternal(Path repoDir, RepoConfig config) {
        VersionSource source = config != null && config.getVersionSource() != null
                ? config.getVersionSource() : overrides.get(key(repoDir));
        return isExternal(repoDir, source);
    }

    private boolean isExternal(Path repoDir, VersionSource source) {
        if (BuildSystem.detect(repoDir) != BuildSystem.GRADLE) return false;
        return source != null ? source == VersionSource.PROPERTY : enabled;
    }

    // The group of a project of a Gradle build declaring none: the repo's "group" in repos.json, else
    // gradle.group.pattern; null when neither is set or a property of the pattern is missing.
    public String derivedGroup(Path repoDir, String rootProjectName, String projectName, Map<String, String> properties) {
        String override = groupOverrides.get(key(repoDir));
        if (override != null) return override;
        if (groupPattern == null || groupPattern.isBlank()) return null;
        java.util.regex.Matcher m = PLACEHOLDER.matcher(groupPattern.trim());
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value = switch (name) {
                case "rootProject" -> rootProjectName;
                case "repo" -> repoDir.getFileName().toString();
                case "project" -> projectName;
                default -> properties != null ? properties.get(name) : null;
            };
            if (value == null || value.isBlank()) {
                org.slf4j.LoggerFactory.getLogger(ExternalVersion.class).warn(
                        "No group for {} in {}: property '{}' of gradle.group.pattern is not set in gradle.properties",
                        projectName, repoDir.getFileName(), name);
                return null;
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(value.trim()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{([^{}]+)}");

    // For tests.
    public void setGroupPattern(String groupPattern) {
        this.groupPattern = groupPattern;
    }

    // The snapshot version of the integration branch.
    public String snapshotVersion() {
        return snapshotVersion(integrationBranch);
    }

    public static String snapshotVersion(String branch) {
        return branch.replace('/', '-') + "-SNAPSHOT";
    }

    // The version a build of repoRoot produces: the release version (tag) when the build is given one,
    // else the snapshot version.
    public String buildVersion(Path repoRoot, Map<Path, String> buildBranchByRepo) {
        String tag = buildBranchByRepo != null ? buildBranchByRepo.get(repoRoot) : null;
        return tag != null && !tag.isBlank() ? tag : snapshotVersion();
    }

    public String property() {
        return property;
    }

    public String teamCityParameter() {
        return teamCityParameter == null || teamCityParameter.isBlank() ? property : teamCityParameter.trim();
    }

    // Gradle command line arguments setting the version.
    public List<String> gradleArgs(String version) {
        return List.of("-P" + property + "=" + version);
    }

    // gradle.properties files of the build (root and projects) declaring a version, which an externally
    // versioned repo must not do.
    public static List<Path> filesDeclaringVersion(Path repoDir) {
        Set<Path> dirs = new LinkedHashSet<>();
        dirs.add(repoDir);
        for (GradleBuild.Project p : GradleBuild.load(repoDir).projects) dirs.add(p.dir());
        List<Path> result = new ArrayList<>();
        for (Path dir : dirs) {
            Path props = dir.resolve(GradleProperties.FILE_NAME);
            if (GradleProperties.read(props).containsKey("version")) result.add(props);
        }
        return result;
    }

    private static Path key(Path dir) {
        return dir.toAbsolutePath().normalize();
    }
}
