package com.example.multibuild.service;

import com.example.multibuild.git.GitService;
import com.example.multibuild.buildsystem.BuildSystem;
import com.example.multibuild.buildsystem.VersionUpdater;
import com.example.multibuild.model.BuildMode;
import com.example.multibuild.model.BuildServiceType;
import com.example.multibuild.model.RepoConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class BranchService {

    private static final Logger log = LoggerFactory.getLogger(BranchService.class);

    @Value("${integration.branch:}")
    private String integrationBranch;

    @Value("${dry.mode:false}")
    private boolean dryMode;

    // build.service.force, when set, overrides build.service (and every per-repo buildService, see Main.loadRepos)
    @Value("${build.service.force:${build.service:LOCAL}}")
    private BuildServiceType defaultBuildService;

    @Value("${build.mode:SNAPSHOT}")
    private BuildMode buildMode;

    // "fail" (default) — abort if any repo version violates the guideline.
    // "fix"            — auto-correct the version, commit, and push.
    @Value("${snapshot.version.mismatch:fail}")
    private String versionMismatchMode;

    private final GitService gitService;
    private final VersionUpdater versionUpdater;
    private final CommitMessageFormatter commitFormatter;
    private final PatchVersionResolver patchVersionResolver;

    public BranchService(GitService gitService, VersionUpdater versionUpdater,
                         CommitMessageFormatter commitFormatter, PatchVersionResolver patchVersionResolver) {
        this.gitService = gitService;
        this.versionUpdater = versionUpdater;
        this.commitFormatter = commitFormatter;
        this.patchVersionResolver = patchVersionResolver;
    }

    public String getIntegrationBranch() {
        return integrationBranch;
    }

    // Enforces correct project versions (pom.xml or Gradle) for all repos on the integration branch.
    // Lightspeed repos must have bare -SNAPSHOT (e.g. 1.0.1-SNAPSHOT) because the
    // CI pipeline appends the branch name itself; all others must end with -<branch>-SNAPSHOT.
    // In patch mode the version must additionally be a patch version (e.g. 1.1.0.1-...).
    // Behaviour on mismatch controlled by snapshot.version.mismatch ("fail" or "fix").
    public void validateVersions(List<Path> repoDirs, Map<Path, RepoConfig> repoConfigByPath) {
        boolean fixMode = "fix".equalsIgnoreCase(versionMismatchMode);
        String requiredSuffix = "-" + integrationBranch + "-SNAPSHOT";
        List<String> violations = new ArrayList<>();

        for (Path repoDir : repoDirs) {
            RepoConfig config = repoConfigByPath.get(repoDir);
            if (config != null && config.isPreserveVersion()) {
                log.info("Skipping version validation for {} (preserveVersion=true)", repoDir.getFileName());
                continue;
            }
            if (!BuildSystem.hasBuildFile(repoDir)) {
                log.info("Skipping version validation for {} (no pom.xml or Gradle build)", repoDir.getFileName());
                continue;
            }

            String version = versionUpdater.getRootVersion(repoDir);
            if (version == null) {
                violations.add("  " + repoDir.getFileName() + ": could not read version");
                continue;
            }

            boolean lightspeed = isLightspeed(config);
            boolean valid = lightspeed
                    ? version.endsWith("-SNAPSHOT") && !version.endsWith(requiredSuffix)
                    : version.endsWith(requiredSuffix);
            boolean patchMismatch = buildMode == BuildMode.PATCH
                    && !PatchVersionResolver.isPatchVersion(PatchVersionResolver.baseVersion(version));
            if (valid && !patchMismatch) continue;

            if (fixMode) {
                if (patchMismatch) {
                    log.info("Fixing version in {} ('{}' is not a patch version)", repoDir.getFileName(), version);
                } else if (lightspeed) {
                    log.info("Fixing version in {} ('{}' must be bare -SNAPSHOT for Lightspeed)",
                            repoDir.getFileName(), version);
                } else {
                    log.info("Fixing version in {} ('{}' does not end with '{}')",
                            repoDir.getFileName(), version, requiredSuffix);
                }
                String newVersion = updateBranchVersions(repoDir, config);
                gitService.commitAll(repoDir, commitFormatter.format("chore: set version to " + newVersion));
                if (isDryRun(dryMode, repoConfigByPath.get(repoDir))) {
                    log.info("Dry mode — skipping push for {}", repoDir.getFileName());
                } else {
                    gitService.push(repoDir);
                }
            } else {
                if (patchMismatch) {
                    violations.add("  " + repoDir.getFileName() + ": version is '" + version +
                            "' (patch mode expects a patch version, e.g. '1.1.0.1" +
                            (lightspeed ? "" : "-" + integrationBranch) + "-SNAPSHOT')");
                } else if (lightspeed) {
                    violations.add("  " + repoDir.getFileName() + ": version is '" + version +
                            "' (Lightspeed repos must use bare -SNAPSHOT, e.g. '1.0.1-SNAPSHOT'" +
                            " — the pipeline appends the branch name)");
                } else {
                    violations.add("  " + repoDir.getFileName() + ": version is '" + version +
                            "' (expected suffix '" + requiredSuffix + "')");
                }
            }
        }

        if (!violations.isEmpty()) {
            throw new RuntimeException("Version guideline violation on branch '" + integrationBranch + "':\n" +
                    String.join("\n", violations));
        }
    }

    // Checks out the integration branch in the cloned repo.
    // If newly created: Lightspeed repos get a bare -SNAPSHOT version; others get -<branch>-SNAPSHOT.
    // In patch mode the numeric part is replaced by the next free patch version (see PatchVersionResolver).
    // sourceBranch is the start point when the integration branch doesn't exist yet.
    public void apply(Path repoDir, String sourceBranch, RepoConfig repoConfig) {
        boolean created = gitService.checkoutOrCreateBranch(repoDir, integrationBranch, sourceBranch);
        if (created) {
            if (repoConfig != null && repoConfig.isPreserveVersion()) {
                log.info("Created branch {} in {}, preserveVersion=true — skipping version update",
                        integrationBranch, repoDir.getFileName());
                if (isDryRun(dryMode, repoConfig)) {
                    log.info("Dry mode — skipping push for {}", repoDir.getFileName());
                } else {
                    gitService.push(repoDir);
                }
            } else if (!BuildSystem.hasBuildFile(repoDir)) {
                log.info("Created branch {} in {}, no pom.xml or Gradle build — skipping version update",
                        integrationBranch, repoDir.getFileName());
                if (isDryRun(dryMode, repoConfig)) {
                    log.info("Dry mode — skipping push for {}", repoDir.getFileName());
                } else {
                    gitService.push(repoDir);
                }
            } else {
                log.info("Created branch {} in {}, updating {} versions", integrationBranch, repoDir.getFileName(),
                        BuildSystem.detect(repoDir).name().toLowerCase());
                String newVersion = updateBranchVersions(repoDir, repoConfig);
                boolean committed = gitService.commitAllIfDirty(repoDir,
                        commitFormatter.format("chore: set version to " + newVersion));
                if (!committed) {
                    log.info("Version in {} already correct ({}) — skipping commit",
                            repoDir.getFileName(), newVersion);
                }
                if (isDryRun(dryMode, repoConfig)) {
                    log.info("Dry mode — skipping push for {}", repoDir.getFileName());
                } else {
                    gitService.push(repoDir);
                }
            }
        } else {
            gitService.pull(repoDir);
            if (!gitService.hasRemoteBranch(repoDir, integrationBranch)) {
                log.info("Branch {} not yet on remote in {}", integrationBranch, repoDir.getFileName());
                if (isDryRun(dryMode, repoConfig)) {
                    log.info("Dry mode — skipping push for {}", repoDir.getFileName());
                } else {
                    gitService.push(repoDir);
                }
            }
            log.info("Branch {} already exists in {}, keeping current versions", integrationBranch, repoDir.getFileName());
        }
    }

    // Rewrites all project versions for the integration branch according to build.mode and build service.
    // Returns the new version.
    private String updateBranchVersions(Path repoDir, RepoConfig config) {
        boolean lightspeed = isLightspeed(config);
        if (buildMode == BuildMode.PATCH) {
            String newVersion = patchVersionResolver.resolve(repoDir)
                    + (lightspeed ? "" : "-" + integrationBranch) + "-SNAPSHOT";
            versionUpdater.setVersions(repoDir, newVersion);
            return newVersion;
        }
        return lightspeed
                ? versionUpdater.updateVersionsBare(repoDir)
                : versionUpdater.updateVersions(repoDir, integrationBranch);
    }

    private boolean isLightspeed(RepoConfig config) {
        BuildServiceType type = (config != null && config.getBuildService() != null)
                ? config.getBuildService() : defaultBuildService;
        return type == BuildServiceType.LIGHTSPEED;
    }

    private static boolean isDryRun(boolean globalDryMode, RepoConfig config) {
        return globalDryMode || (config != null && config.isDryRun());
    }
}
