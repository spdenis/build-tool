package com.example.multibuild.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class RepoConfig {

    private String url;
    private String sourceBranch;
    private String version;
    private BuildServiceType buildService;
    private String teamcitySnapshotConfigId;
    private String teamcityReleaseConfigId;
    private boolean dryRun;
    private boolean preserveVersion;
    // Gradle only: where the version comes from, overriding gradle.version.external ("property" or "file").
    private VersionSource versionSource;
    // Release of an externally versioned Gradle repo: "minor" or "major", overriding release.bump.
    private ReleaseBump releaseBump;
    // Gradle + TeamCity only: the arguments skipping tests when build.skip.tests=true, overriding
    // teamcity.gradle-skip-tests-args; "" passes none (a repo with no test task, where `-x test` would fail).
    private String gradleSkipTestsArgs;
    // Gradle only: the group of a build declaring none (set by a convention plugin), overriding gradle.group.pattern.
    private String group;
    // Artifact coordinates (groupId:artifactId) to poll in the Maven release repo after a release build.
    // Required for repos without pom.xml / Gradle build; ignored for repos that have one (modules are discovered automatically).
    private List<String> releaseArtifacts;

    // uDeploy component name for this repository. When set, the update-snapshot command will
    // update the snapshot to point to the latest matching version of this component.
    private String udeployComponent;

    // Overrides the global udeploy.application property for this repository.
    private String udeployApplication;

    // Overrides the global udeploy.url property for this repository.
    private String udeployUrl;

    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url; }

    public String getSourceBranch() { return sourceBranch; }
    public void setSourceBranch(String sourceBranch) { this.sourceBranch = sourceBranch; }

    public String getEffectiveSourceBranch(String defaultBranch) {
        return sourceBranch != null && !sourceBranch.isBlank() ? sourceBranch : defaultBranch;
    }

    // When set, overrides the version read from pom.xml / gradle.properties for all modules in this repo.
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public boolean hasVersionOverride() {
        return version != null && !version.isBlank();
    }

    // Per-repo build service override. When absent, the global build.service property is used.
    public BuildServiceType getBuildService() { return buildService; }
    public void setBuildService(BuildServiceType buildService) { this.buildService = buildService; }

    public String getTeamcitySnapshotConfigId() { return teamcitySnapshotConfigId; }
    public void setTeamcitySnapshotConfigId(String id) { this.teamcitySnapshotConfigId = id; }

    public String getTeamcityReleaseConfigId() { return teamcityReleaseConfigId; }
    public void setTeamcityReleaseConfigId(String id) { this.teamcityReleaseConfigId = id; }

    public boolean isDryRun() { return dryRun; }
    public void setDryRun(boolean dryRun) { this.dryRun = dryRun; }

    public boolean isPreserveVersion() { return preserveVersion; }
    public void setPreserveVersion(boolean preserveVersion) { this.preserveVersion = preserveVersion; }

    public VersionSource getVersionSource() { return versionSource; }
    public void setVersionSource(VersionSource versionSource) { this.versionSource = versionSource; }

    public String getGroup() { return group; }
    public void setGroup(String group) { this.group = group; }

    public ReleaseBump getReleaseBump() { return releaseBump; }
    public void setReleaseBump(ReleaseBump releaseBump) { this.releaseBump = releaseBump; }

    public String getGradleSkipTestsArgs() { return gradleSkipTestsArgs; }
    public void setGradleSkipTestsArgs(String gradleSkipTestsArgs) { this.gradleSkipTestsArgs = gradleSkipTestsArgs; }

    public List<String> getReleaseArtifacts() { return releaseArtifacts != null ? releaseArtifacts : List.of(); }
    public void setReleaseArtifacts(List<String> releaseArtifacts) { this.releaseArtifacts = releaseArtifacts; }

    public String getUdeployComponent() { return udeployComponent; }
    public void setUdeployComponent(String udeployComponent) { this.udeployComponent = udeployComponent; }

    public String getUdeployApplication() { return udeployApplication; }
    public void setUdeployApplication(String udeployApplication) { this.udeployApplication = udeployApplication; }

    public String getUdeployUrl() { return udeployUrl; }
    public void setUdeployUrl(String udeployUrl) { this.udeployUrl = udeployUrl; }
}
