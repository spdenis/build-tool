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
