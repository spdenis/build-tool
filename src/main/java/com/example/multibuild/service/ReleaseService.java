package com.example.multibuild.service;

import com.example.multibuild.build.BuildFailedException;
import com.example.multibuild.build.BuildService;
import com.example.multibuild.build.MavenRepositoryClient;
import com.example.multibuild.git.GitService;
import com.example.multibuild.buildsystem.BuildSystem;
import com.example.multibuild.buildsystem.DependencyUpdater;
import com.example.multibuild.buildsystem.VersionUpdater;
import com.example.multibuild.gradle.ExternalVersion;
import com.example.multibuild.model.Artifact;
import com.example.multibuild.model.BuildServiceType;
import com.example.multibuild.model.Module;
import com.example.multibuild.model.ReleaseBump;
import com.example.multibuild.model.RepoConfig;
import com.example.multibuild.model.ResumeState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

@Service
public class ReleaseService {

    private static final Logger log = LoggerFactory.getLogger(ReleaseService.class);

    @Value("${dry.mode:false}")
    private boolean dryMode;

    // build.service.force, when set, overrides build.service (and every per-repo buildService, see Main.loadRepos);
    // blank values fall through, so `build.service.force=` keeps build.service and `build.service=` means local
    private BuildServiceType defaultBuildService;

    @org.springframework.beans.factory.annotation.Autowired
    void setDefaultBuildService(@Value("${build.service.force:}") String force,
                               @Value("${build.service:}") String service) {
        this.defaultBuildService = BuildServiceType.defaultOf(force, service);
    }

    // Release of an externally versioned Gradle repo (see ExternalVersion): the next version after the latest one
    // in the Maven release repository (see ReleaseVersions), raising release.bump — "minor" (default) or "major",
    // overridable per repo with "releaseBump" in repos.json; release.version.initial when nothing is released yet.
    @Value("${release.bump:minor}")
    private String releaseBump = "minor";

    @Value("${release.version.suffix-pattern:" + ReleaseVersions.DEFAULT_SUFFIX_PATTERN + "}")
    private String releaseSuffixPattern = ReleaseVersions.DEFAULT_SUFFIX_PATTERN;

    @Value("${release.version.initial:1.0.0}")
    private String initialReleaseVersion = "1.0.0";

    private ExternalVersion externalVersion = ExternalVersion.DISABLED;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExternalVersion(ExternalVersion externalVersion) {
        this.externalVersion = externalVersion != null ? externalVersion : ExternalVersion.DISABLED;
    }

    private final VersionUpdater pomVersionUpdater;
    private final DependencyUpdater dependencyVersionUpdater;
    private final GitService gitService;
    private final BuildService buildService;
    private final MavenRepositoryClient mavenClient;

    public ReleaseService(VersionUpdater pomVersionUpdater,
                          DependencyUpdater dependencyVersionUpdater,
                          GitService gitService,
                          BuildService buildService,
                          MavenRepositoryClient mavenClient) {
        this.pomVersionUpdater = pomVersionUpdater;
        this.dependencyVersionUpdater = dependencyVersionUpdater;
        this.gitService = gitService;
        this.buildService = buildService;
        this.mavenClient = mavenClient;
    }

    // outOfScopeDeps: repos the release scope depends on but which are not released in this run
    // (build.target). Dependencies on them are pinned to an existing release of each.
    public void execute(List<List<Path>> buildLayers, Map<Artifact, Module> moduleMap,
                        List<Path> repoRoots, Collection<Path> outOfScopeDeps,
                        Map<Path, RepoConfig> repoConfigs, ResumeState resumeState) {

        // ── Release Phase 1: pin versions, tag, push ────────────────
        log.info("── Release Phase 1: pin versions, tag & push ({} repo(s)) ──", repoRoots.size());
        long phase1Start = System.currentTimeMillis();

        Map<String, String> releaseVersionByKey = new LinkedHashMap<>();
        Map<Path, String> releaseVersionByRepo = new LinkedHashMap<>();

        for (Path repoRoot : repoRoots) {
            if (isExternal(repoRoot, repoConfigs)) {
                // planned by an interrupted run: the Maven repository may already hold it, don't compute past it
                String release = resumeState.getPlannedReleaseVersion(repoRoot);
                if (release == null) {
                    if (resumeState.isReleasePhase1Complete()) continue;   // resolved below from the resume state
                    release = nextExternalRelease(repoRoot, repoConfigs.get(repoRoot));
                    resumeState.setPlannedReleaseVersion(repoRoot, release);
                }
                releaseVersionByRepo.put(repoRoot, release);
                log.info("  [{}] version set by -P{} → {}", repoRoot.getFileName(), externalVersion.property(), release);
                continue;
            }
            String current = pomVersionUpdater.getRootVersion(repoRoot);
            if (current == null) {
                RepoConfig config = repoConfigs.get(repoRoot);
                if (config != null && config.hasVersionOverride()) {
                    String release = config.getVersion();
                    releaseVersionByRepo.put(repoRoot, release);
                    log.info("  [{}] No build file — using version override {} as release version",
                            repoRoot.getFileName(), release);
                } else {
                    log.warn("  [{}] No build file and no version override — skipping release", repoRoot.getFileName());
                }
                continue;
            }
            String release = baseVersion(current);
            if (release.isEmpty() || !Character.isDigit(release.charAt(0))) {
                // e.g. a branch-only version (integration-SNAPSHOT, snapshot.version.branch-only=true)
                throw new RuntimeException("Cannot release " + repoRoot.getFileName() + ": version '" + current
                        + "' has no numeric part — set a numeric version (or a version override) first");
            }
            releaseVersionByRepo.put(repoRoot, release);
            log.info("  [{}] {} → {}", repoRoot.getFileName(), current, release);
        }

        for (Map.Entry<Artifact, Module> entry : moduleMap.entrySet()) {
            String rv = releaseVersionByRepo.get(entry.getValue().getRepoRoot());
            if (rv != null) releaseVersionByKey.put(entry.getKey().key(), rv);
        }

        Map<Path, String> outOfScopeVersions = resolveOutOfScopeReleases(outOfScopeDeps, resumeState, repoConfigs);
        for (Map.Entry<Artifact, Module> entry : moduleMap.entrySet()) {
            String rv = outOfScopeVersions.get(entry.getValue().getRepoRoot());
            if (rv != null) releaseVersionByKey.putIfAbsent(entry.getKey().key(), rv);
        }

        if (mavenClient.isReleasesConfigured() && !resumeState.isReleasePhase1Complete()) {
            checkVersionsNotAlreadyReleased(repoRoots, releaseVersionByRepo, moduleMap, repoConfigs);
        }

        if (!resumeState.isReleasePhase1Complete()) {
            log.info("  Setting release versions in build files...");
            for (Path repoRoot : repoRoots) {
                String release = releaseVersionByRepo.get(repoRoot);
                if (release == null || isExternal(repoRoot, repoConfigs)) continue;   // external: no version in files
                pomVersionUpdater.setVersions(repoRoot, release);
            }

            log.info("  Updating cross-repo dependency versions...");
            dependencyVersionUpdater.update(repoRoots, releaseVersionByKey);

            for (Path repoRoot : repoRoots) {
                String release = releaseVersionByRepo.get(repoRoot);
                if (release == null) continue;
                String tagName = release;
                gitService.deleteTagIfExists(repoRoot, tagName);
                if (BuildSystem.hasBuildFile(repoRoot)) {
                    boolean committed = gitService.commitAllIfDirty(repoRoot, "chore: release " + release);
                    if (committed) {
                        log.info("  [{}] Committed release version, tagging {}", repoRoot.getFileName(), tagName);
                    } else {
                        log.info("  [{}] Nothing to commit (already at release version), tagging {} on HEAD",
                                repoRoot.getFileName(), tagName);
                    }
                } else {
                    log.info("  [{}] No build file — tagging {} directly on HEAD", repoRoot.getFileName(), tagName);
                }
                // Tag is created locally here but pushed in Phase 2, just before each layer's
                // build is triggered. Pushing all tags upfront would cause Jenkins to start
                // building downstream repos before their upstream dependencies are available.
                gitService.createTag(repoRoot, tagName, "Release " + release);
                if (isDryRun(repoConfigs.get(repoRoot))) {
                    log.info("  [{}] Dry mode — skipping push", repoRoot.getFileName());
                } else {
                    gitService.push(repoRoot);
                    log.info("  [{}] Pushed release branch at {}", repoRoot.getFileName(), tagName);
                }
            }
            resumeState.setReleasePhase1Complete(true);
            log.info("── Release Phase 1 complete in {} ──────────────────────", elapsed(phase1Start));
        } else {
            log.info("  Skipping — already completed in a previous run, re-deriving versions from build files");
            // For repos already built in Phase 2, use the exact version recorded in the state
            // file. Reading from the pom would give the next-snapshot version (e.g. 1.0.1-SNAPSHOT
            // after a 1.0.0 release build), and baseVersion() would yield 1.0.1 instead of 1.0.0.
            Map<Path, String> completedVersions = resumeState.getCompletedVersionsByRepo(repoRoots);
            for (Path repoRoot : repoRoots) {
                String stateVersion = completedVersions.get(repoRoot);
                if (stateVersion != null) {
                    releaseVersionByRepo.put(repoRoot, stateVersion);
                    log.info("  [{}] Resumed — using built version {}", repoRoot.getFileName(), stateVersion);
                    continue;
                }
                if (isExternal(repoRoot, repoConfigs)) {
                    String planned = resumeState.getPlannedReleaseVersion(repoRoot);
                    if (planned == null) {
                        throw new RuntimeException("Cannot resume the release of " + repoRoot.getFileName()
                                + ": its release version is not in the resume state (plannedReleaseVersions)");
                    }
                    releaseVersionByRepo.put(repoRoot, planned);
                    log.info("  [{}] Resumed at planned version {}", repoRoot.getFileName(), planned);
                    continue;
                }
                String v = pomVersionUpdater.getRootVersion(repoRoot);
                if (v != null) {
                    // baseVersion strips any -SNAPSHOT/-branch-SNAPSHOT suffix that may remain if the repo
                    // was not yet processed by Phase 1 when the previous run crashed.
                    String release = baseVersion(v);
                    releaseVersionByRepo.put(repoRoot, release);
                    log.info("  [{}] Resumed at version {}", repoRoot.getFileName(), release);
                } else {
                    RepoConfig config = repoConfigs.get(repoRoot);
                    if (config != null && config.hasVersionOverride()) {
                        releaseVersionByRepo.put(repoRoot, config.getVersion());
                        log.info("  [{}] No build file — using version override {} on resume",
                                repoRoot.getFileName(), config.getVersion());
                    }
                }
            }
            releaseVersionByKey.clear();
            for (Map.Entry<Artifact, Module> entry : moduleMap.entrySet()) {
                String rv = releaseVersionByRepo.get(entry.getValue().getRepoRoot());
                if (rv != null) releaseVersionByKey.put(entry.getKey().key(), rv);
            }
        }

        // ── Release Phase 2: build layers, bump to next SNAPSHOT ────
        log.info("── Release Phase 2: build & bump ({} layer(s)) ──────────", buildLayers.size());
        long phase2Start = System.currentTimeMillis();

        Map<Path, String> tagByRepo = new LinkedHashMap<>(releaseVersionByRepo);
        int layerNum = 0;

        for (List<Path> layer : buildLayers) {
            layerNum++;

            // Exclude repos that have no release tag determined by Phase 1. This happens for repos
            // without pom.xml that also have no 'version' set in repos.json. Building them with
            // the integration branch instead of a release tag would produce a SNAPSHOT artifact.
            List<Path> layerRepos = new ArrayList<>();
            for (Path r : layer) {
                if (resumeState.isCompleted(r) || tagByRepo.containsKey(r)) {
                    layerRepos.add(r);
                } else {
                    log.warn("  [{}] Skipping in release build — no build file and no 'version' in repos.json",
                            r.getFileName());
                }
            }

            boolean allSkipped = layerRepos.stream().allMatch(resumeState::isCompleted);
            if (allSkipped) {
                log.info("  Layer {}/{}: all {} repo(s) already completed — skipping",
                        layerNum, buildLayers.size(), layerRepos.size());
                continue;
            }

            String repoNames = layerRepos.stream()
                    .map(p -> p.getFileName().toString())
                    .collect(Collectors.joining(", "));
            log.info("  Layer {}/{}: building {} repo(s): {}",
                    layerNum, buildLayers.size(), layerRepos.size(), repoNames);

            // Sync cross-repo dep versions for not-yet-built repos before tagging and building.
            // On a fresh run this is a no-op — Phase 1 just set them. On resume it picks up
            // any version overrides added manually to the resume state file (e.g., a repo marked
            // SUCCESS with a version that differs from what Phase 1 originally computed).
            List<Path> layerNotYetBuilt = layerRepos.stream()
                    .filter(r -> !resumeState.isCompleted(r))
                    .toList();
            Set<Path> depsModified = dependencyVersionUpdater.update(layerNotYetBuilt, releaseVersionByKey);
            for (Path repoRoot : depsModified) {
                boolean committed = gitService.commitAllIfDirty(repoRoot, "chore: sync release dep versions");
                if (committed) {
                    log.info("  [{}] Committed dep version sync", repoRoot.getFileName());
                }
            }

            // Push release tags for this layer's repos just before triggering their builds.
            // Doing this per-layer (not all upfront in Phase 1) ensures Jenkins never starts
            // building a repo before its upstream dependencies' artifacts are published.
            // Force-push handles resume runs where a tag was already pushed before a crash.
            for (Path repoRoot : layerRepos) {
                if (resumeState.isCompleted(repoRoot) || isDryRun(repoConfigs.get(repoRoot))) continue;
                String tagName = tagByRepo.get(repoRoot);
                if (tagName == null) continue;
                // Recreate local tag in case the repo was freshly cloned for this resume run
                // (Phase 1 only created tags locally, never pushed them to remote).
                gitService.deleteTagIfExists(repoRoot, tagName);
                gitService.createTag(repoRoot, tagName, "Release " + tagName);
                gitService.pushTagForce(repoRoot, tagName);
                log.info("  [{}] Pushed release tag {} — Jenkins build will start shortly",
                        repoRoot.getFileName(), tagName);
            }

            // For release builds, failure is tracked immediately via callback; success is tracked
            // below after the version bump (markCompleted triggers auto-save via onUpdate).
            BiConsumer<Path, String> buildCallback = (repoRoot, error) -> {
                if (error != null) resumeState.markFailed(repoRoot, error);
            };

            Set<Path> newlyBuilt;
            BuildFailedException buildError = null;
            long layerStart = System.currentTimeMillis();
            try {
                buildService.buildAll(List.of(layerRepos), moduleMap, repoConfigs,
                        resumeState.getCompletedRepoNames(), tagByRepo, buildCallback);
                newlyBuilt = layerRepos.stream()
                        .filter(r -> !resumeState.isCompleted(r))
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                log.info("  Layer {}/{}: all builds succeeded in {}",
                        layerNum, buildLayers.size(), elapsed(layerStart));
            } catch (BuildFailedException e) {
                newlyBuilt = e.getSucceeded();
                buildError = e;
                log.warn("  Layer {}/{}: {} succeeded, continuing with version bump before re-throwing",
                        layerNum, buildLayers.size(), newlyBuilt.size());
            }

            for (Path repoRoot : newlyBuilt) {
                String release = releaseVersionByRepo.get(repoRoot);
                if (release == null) continue;
                if (isExternal(repoRoot, repoConfigs)) {
                    log.info("  [{}] Released {} — version set by -P{}, no next development version to commit",
                            repoRoot.getFileName(), release, externalVersion.property());
                    resumeState.markCompleted(repoRoot, release);
                    continue;
                }
                if (!BuildSystem.hasBuildFile(repoRoot)) {
                    log.info("  [{}] No build file — skipping version bump", repoRoot.getFileName());
                    resumeState.markCompleted(repoRoot, release);
                    continue;
                }
                String nextSnapshot = incrementPatch(release) + "-SNAPSHOT";
                log.info("  [{}] Bumping {} → {}", repoRoot.getFileName(), release, nextSnapshot);

                pomVersionUpdater.setVersions(repoRoot, nextSnapshot);
                gitService.commitAll(repoRoot, "chore: prepare next development version " + nextSnapshot);
                if (isDryRun(repoConfigs.get(repoRoot))) {
                    log.info("  [{}] Dry mode — skipping push", repoRoot.getFileName());
                } else {
                    gitService.push(repoRoot);
                    log.info("  [{}] Pushed next dev version {}", repoRoot.getFileName(), nextSnapshot);
                }
                resumeState.markCompleted(repoRoot, release);
            }

            if (buildError != null) throw buildError;
        }

        log.info("── Release Phase 2 complete in {} ──────────────────────", elapsed(phase2Start));
    }

    // Repos outside the release scope are not released in this run, but in-scope repos may depend
    // on them, and a release must not depend on a snapshot. Each one is pinned to the version
    // recorded in the resume state (released earlier in this flow), otherwise to the latest
    // release in the Maven repository that is not newer than the repo's current version.
    private Map<Path, String> resolveOutOfScopeReleases(Collection<Path> repos, ResumeState resumeState,
                                                        Map<Path, RepoConfig> repoConfigs) {
        Map<Path, String> result = new LinkedHashMap<>();
        if (repos.isEmpty()) return result;
        log.info("  Resolving released versions of {} dependency repo(s) outside the build target...", repos.size());
        Map<Path, String> completed = resumeState.getCompletedVersionsByRepo(repos);
        List<String> unresolved = new ArrayList<>();
        for (Path repo : repos) {
            String version = completed.get(repo);
            String source = "resume state";
            if (version == null || version.endsWith("-SNAPSHOT")) {
                Artifact root = pomVersionUpdater.getRootArtifact(repo);
                boolean found = root != null && mavenClient.isReleasesConfigured();
                // an externally versioned repo carries no version to bound the search: its latest release
                version = !found ? null
                        : isExternal(repo, repoConfigs) ? latestExternalRelease(root).orElse(null)
                        : latestReleaseUpTo(root);
                source = "Maven repository";
            }
            if (version == null) {
                unresolved.add(repo.getFileName().toString());
                continue;
            }
            log.info("  [{}] outside build target — dependencies pinned to {} (from {})",
                    repo.getFileName(), version, source);
            result.put(repo, version);
        }
        if (!unresolved.isEmpty()) {
            throw new RuntimeException("Build target depends on repo(s) with no known release: "
                    + String.join(", ", unresolved)
                    + ". Release them first, include them in the build, or set build.target.update-deps=false.");
        }
        return result;
    }

    private boolean isExternal(Path repoRoot, Map<Path, RepoConfig> repoConfigs) {
        return externalVersion.isExternal(repoRoot, repoConfigs.get(repoRoot));
    }

    // The release version of an externally versioned Gradle repo: the next one after its latest release.
    String nextExternalRelease(Path repoRoot, RepoConfig config) {
        Artifact root = pomVersionUpdater.getRootArtifact(repoRoot);
        if (root == null) {
            throw new RuntimeException("Cannot compute the release version of " + repoRoot.getFileName()
                    + ": no published module found in its Gradle build");
        }
        if (!mavenClient.isReleasesConfigured()) {
            throw new RuntimeException("Releasing " + repoRoot.getFileName() + " (version set by -P"
                    + externalVersion.property() + ") requires lightspeed.maven-repo.releases-url"
                    + " to find its latest release");
        }
        ReleaseBump bump = config != null && config.getReleaseBump() != null
                ? config.getReleaseBump() : ReleaseBump.fromValue(releaseBump);
        if (bump == null) bump = ReleaseBump.MINOR;
        Optional<String> latest = latestExternalRelease(root);
        ReleaseVersions versions = new ReleaseVersions(releaseSuffixPattern);
        final ReleaseBump b = bump;
        String next = latest.map(l -> versions.next(l, b)).orElse(initialReleaseVersion);
        log.info("  [{}] latest release of {}: {} → {} release {}", repoRoot.getFileName(), root.key(),
                latest.orElse("none"), bump.name().toLowerCase(), next);
        return next;
    }

    private Optional<String> latestExternalRelease(Artifact root) {
        return new ReleaseVersions(releaseSuffixPattern)
                .latest(mavenClient.releasedVersionsStrict(root.getGroupId(), root.getArtifactId()));
    }

    private String latestReleaseUpTo(Artifact root) {
        String ceiling = baseVersion(root.getVersion());
        return mavenClient.releasedVersions(root.getGroupId(), root.getArtifactId()).stream()
                .filter(v -> v.matches("\\d+(\\.\\d+)*"))
                .filter(v -> compareVersions(v, ceiling) <= 0)
                .max(ReleaseService::compareVersions)
                .orElse(null);
    }

    // Numeric segment-wise comparison; missing segments count as 0 (1.1 == 1.1.0 < 1.1.0.1).
    public static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long xi = i < x.length ? parseSegment(x[i]) : 0;
            long yi = i < y.length ? parseSegment(y[i]) : 0;
            if (xi != yi) return Long.compare(xi, yi);
        }
        return 0;
    }

    private static long parseSegment(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void checkVersionsNotAlreadyReleased(List<Path> repoRoots,
                                                  Map<Path, String> releaseVersionByRepo,
                                                  Map<Artifact, Module> moduleMap,
                                                  Map<Path, RepoConfig> repoConfigs) {
        log.info("  Pre-flight: checking release versions are not already published in Maven...");

        Map<Path, List<Artifact>> artifactsByRepo = new LinkedHashMap<>();
        for (Map.Entry<Artifact, Module> e : moduleMap.entrySet()) {
            artifactsByRepo.computeIfAbsent(e.getValue().getRepoRoot(), k -> new ArrayList<>())
                           .add(e.getKey());
        }

        List<String> conflicts = new ArrayList<>();

        for (Path repoRoot : repoRoots) {
            String releaseVersion = releaseVersionByRepo.get(repoRoot);
            if (releaseVersion == null) continue;

            if (resolveBuildService(repoConfigs.get(repoRoot)) == BuildServiceType.DUMMY) {
                log.info("  [{}] Dummy build service — skipping already-released check", repoRoot.getFileName());
                continue;
            }

            List<Artifact> toCheck;
            if (BuildSystem.hasBuildFile(repoRoot)) {
                toCheck = artifactsByRepo.getOrDefault(repoRoot, List.of()).stream()
                        .map(a -> new Artifact(a.getGroupId(), a.getArtifactId(), releaseVersion))
                        .toList();
            } else {
                RepoConfig config = repoConfigs.get(repoRoot);
                List<String> coords = config != null ? config.getReleaseArtifacts() : List.of();
                toCheck = coords.stream()
                        .map(coord -> {
                            String[] parts = coord.split(":", 2);
                            if (parts.length != 2) return null;
                            return new Artifact(parts[0], parts[1], releaseVersion);
                        })
                        .filter(Objects::nonNull)
                        .toList();
            }

            for (Artifact a : toCheck) {
                if (mavenClient.isReleasePublished(a)) {
                    conflicts.add("  " + a + "  →  " + mavenClient.releasePomUrl(a));
                }
            }
        }

        if (!conflicts.isEmpty()) {
            throw new RuntimeException(
                    "Release build aborted — the following versions already exist in the Maven repository:\n" +
                    String.join("\n", conflicts) + "\n" +
                    "Update the project versions before starting a release build.");
        }

        log.info("  Pre-flight: all planned versions are available — proceeding");
    }

    // Mirrors DispatchingBuildService.resolveType: per-repo override, falling back to the global default.
    private BuildServiceType resolveBuildService(RepoConfig config) {
        return (config != null && config.getBuildService() != null)
                ? config.getBuildService()
                : defaultBuildService;
    }

    private String baseVersion(String version) {
        int idx = version.indexOf('-');
        return idx >= 0 ? version.substring(0, idx) : version;
    }

    private boolean isDryRun(RepoConfig config) {
        return dryMode || (config != null && config.isDryRun());
    }

    private String incrementPatch(String version) {
        String[] parts = version.split("\\.");
        if (parts.length == 0) return version;
        try {
            int last = Integer.parseInt(parts[parts.length - 1]);
            parts[parts.length - 1] = String.valueOf(last + 1);
        } catch (NumberFormatException e) {
            log.warn("Could not parse last segment of version '{}', appending .1", version);
            return version + ".1";
        }
        return String.join(".", parts);
    }

    private static String elapsed(long startMs) {
        long s = (System.currentTimeMillis() - startMs) / 1000;
        return String.format("%d:%02d", s / 60, s % 60);
    }
}
