package com.example.multibuild.functional;

import com.example.multibuild.build.LightspeedProperties;
import com.example.multibuild.build.MavenRepositoryClient;
import com.example.multibuild.buildsystem.ProjectVersionUpdater;
import com.example.multibuild.git.JGitService;
import com.example.multibuild.gradle.ExternalVersion;
import com.example.multibuild.gradle.GradleParser;
import com.example.multibuild.gradle.GradleVersionUpdater;
import com.example.multibuild.maven.DependencyVersionUpdater;
import com.example.multibuild.maven.PomVersionUpdater;
import com.example.multibuild.model.BuildMode;
import com.example.multibuild.model.BuildServiceType;
import com.example.multibuild.model.ReleaseBump;
import com.example.multibuild.model.RepoConfig;
import com.example.multibuild.service.BranchService;
import com.example.multibuild.service.CommitMessageFormatter;
import com.example.multibuild.service.PatchVersionResolver;
import com.example.multibuild.service.ReleaseService;
import com.example.multibuild.testutil.TestGit;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.example.multibuild.testutil.Fixtures.read;
import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Branch step and release version of a Gradle repo whose version is set by -P (gradle.version.external).
class ExternalVersionFunctionalTest {

    @TempDir
    Path tempDir;

    private static final String BRANCH = "feature/abc";

    private JGitService git;
    private ExternalVersion external;
    private GradleParser parser;
    private ProjectVersionUpdater versionUpdater;
    private BranchService branchService;

    @BeforeEach
    void setUp() {
        git = TestGit.jgit();
        external = new ExternalVersion(true, "projVersion", BRANCH);
        parser = new GradleParser();
        parser.setExternalVersion(external);
        versionUpdater = new ProjectVersionUpdater(new PomVersionUpdater(), new GradleVersionUpdater(parser));
        CommitMessageFormatter formatter = new CommitMessageFormatter();
        ReflectionTestUtils.setField(formatter, "prefix", "");
        branchService = new BranchService(git, versionUpdater, formatter,
                new PatchVersionResolver(versionUpdater, new MavenRepositoryClient(new LightspeedProperties(), new RestTemplate())));
        ReflectionTestUtils.setField(branchService, "integrationBranch", BRANCH);
        ReflectionTestUtils.setField(branchService, "dryMode", false);
        ReflectionTestUtils.setField(branchService, "defaultBuildService", BuildServiceType.LOCAL);
        ReflectionTestUtils.setField(branchService, "versionMismatchMode", "fail");
        ReflectionTestUtils.setField(branchService, "buildMode", BuildMode.SNAPSHOT);
        branchService.setExternalVersion(external);
    }

    // A Gradle repo committed on 'main' of a local remote, cloned into work/.
    private Path gradleRepo(String gradleProperties) throws Exception {
        Path remote = tempDir.resolve("remotes/lib");
        write(remote.resolve("settings.gradle.kts"), "rootProject.name = \"lib\"\ninclude(\"core\")\n");
        write(remote.resolve("gradle.properties"), gradleProperties);
        write(remote.resolve("core/build.gradle.kts"), "plugins { `java-library`\n `maven-publish` }\n");
        try (Git g = Git.init().setDirectory(remote.toFile()).setInitialBranch("main").call()) {
            g.add().addFilepattern(".").call();
            g.commit().setMessage("initial commit").call();
        }
        return git.cloneRepo(remote.toUri().toString(), tempDir.resolve("work/lib"));
    }

    private String head(Path repo) throws Exception {
        try (Git g = Git.open(repo.toFile())) {
            return g.log().setMaxCount(1).call().iterator().next().getFullMessage();
        }
    }

    @Test
    void newBranch_commitsNoVersion() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");

        branchService.apply(repo, "main", new RepoConfig());

        try (Git g = Git.open(repo.toFile())) {
            assertThat(g.getRepository().getBranch()).isEqualTo(BRANCH);
        }
        assertThat(head(repo)).isEqualTo("initial commit");
        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo("group=com.acme\n");
        assertThat(parser.parse(repo).getModules()).extracting(m -> m.getArtifact().getVersion())
                .containsOnly("feature-abc-SNAPSHOT");
        branchService.validateVersions(List.of(repo), Map.of(repo, new RepoConfig()));
    }

    @Test
    void validate_failsOnADeclaredVersion() throws Exception {
        Path repo = gradleRepo("group=com.acme\nversion=1.0.0-SNAPSHOT\n");
        branchService.apply(repo, "main", new RepoConfig());

        assertThatThrownBy(() -> branchService.validateVersions(List.of(repo), Map.of(repo, new RepoConfig())))
                .hasMessageContaining("version declared in gradle.properties")
                .hasMessageContaining("-PprojVersion");
    }

    @Test
    void validate_fixRemovesTheDeclaredVersion() throws Exception {
        Path repo = gradleRepo("group=com.acme\nversion=1.0.0-SNAPSHOT\n");
        branchService.apply(repo, "main", new RepoConfig());
        ReflectionTestUtils.setField(branchService, "versionMismatchMode", "fix");

        branchService.validateVersions(List.of(repo), Map.of(repo, new RepoConfig()));

        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo("group=com.acme\n");
        assertThat(head(repo)).startsWith("chore: remove version from gradle.properties");
    }

    @Test
    void versionSourceFile_keepsTheVersionInTheRepo() throws Exception {
        Path repo = gradleRepo("group=com.acme\nversion=1.0.0-SNAPSHOT\n");
        RepoConfig config = new RepoConfig();
        config.setVersionSource(com.example.multibuild.model.VersionSource.FILE);

        branchService.apply(repo, "main", config);

        assertThat(versionUpdater.getRootVersion(repo)).isEqualTo("1.0.0-feature/abc-SNAPSHOT");
    }

    // A Lightspeed repo follows the external model too: no bare <numeric>-SNAPSHOT in its files, the pipeline
    // sets the version from the branch / tag.
    @Test
    void lightspeedRepo_isExternalToo() throws Exception {
        ReflectionTestUtils.setField(branchService, "defaultBuildService", BuildServiceType.LIGHTSPEED);
        Path repo = gradleRepo("group=com.acme\n");
        RepoConfig config = new RepoConfig();
        config.setBuildService(BuildServiceType.LIGHTSPEED);

        branchService.apply(repo, "main", config);

        assertThat(head(repo)).isEqualTo("initial commit");
        assertThat(read(repo.resolve("gradle.properties"))).isEqualTo("group=com.acme\n");
        branchService.validateVersions(List.of(repo), Map.of(repo, config));
        assertThat(parser.parse(repo).getModules()).extracting(m -> m.getArtifact().getVersion())
                .containsOnly("feature-abc-SNAPSHOT");
    }

    @Test
    void lightspeedRepo_declaredVersionIsAnExternalViolation_notABareSnapshotOne() throws Exception {
        ReflectionTestUtils.setField(branchService, "defaultBuildService", BuildServiceType.LIGHTSPEED);
        Path repo = gradleRepo("group=com.acme\nversion=1.0.0-SNAPSHOT\n");
        RepoConfig config = new RepoConfig();
        config.setBuildService(BuildServiceType.LIGHTSPEED);
        branchService.apply(repo, "main", config);

        assertThatThrownBy(() -> branchService.validateVersions(List.of(repo), Map.of(repo, config)))
                .hasMessageContaining("version declared in gradle.properties")
                .hasMessageNotContaining("bare -SNAPSHOT");
    }

    // build.service.force=local: a repo configured for Lightspeed is built locally with the same external version,
    // passed as -P<property>.
    @Test
    void lightspeedRepoForcedLocal_keepsTheExternalVersion() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");
        RepoConfig config = new RepoConfig();
        config.setBuildService(BuildServiceType.LIGHTSPEED);
        List<RepoConfig> repos = List.of(config);
        ReflectionTestUtils.invokeMethod(com.example.multibuild.app.Main.class, "forceBuildService", repos, "local");
        assertThat(config.getBuildService()).isEqualTo(BuildServiceType.LOCAL);

        branchService.apply(repo, "main", config);

        assertThat(head(repo)).isEqualTo("initial commit");
        assertThat(external.isExternal(repo, config)).isTrue();
        assertThat(external.gradleArgs(external.buildVersion(repo, Map.of())))
                .containsExactly("-PprojVersion=feature-abc-SNAPSHOT");
    }

    // ── release version ──────────────────────────────────────────────────────

    private ReleaseService releaseService(List<String> released) {
        MavenRepositoryClient client = new MavenRepositoryClient(new LightspeedProperties(), new RestTemplate()) {
            @Override public boolean isReleasesConfigured() { return true; }
            @Override public List<String> releasedVersionsStrict(String groupId, String artifactId) {
                assertThat(groupId + ":" + artifactId).isEqualTo("com.acme:core");
                return released;
            }
        };
        ReleaseService service = new ReleaseService(versionUpdater, new DependencyVersionUpdater(), git, null, client);
        service.setExternalVersion(external);
        return service;
    }

    private String nextRelease(ReleaseService service, Path repo, RepoConfig config) {
        return ReflectionTestUtils.invokeMethod(service, "nextExternalRelease", repo, config);
    }

    @Test
    void release_minorAfterTheLatestRelease() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");
        ReleaseService service = releaseService(List.of("1.2.3", "1.2.10", "feature-abc-SNAPSHOT", "1.2.9"));

        assertThat(nextRelease(service, repo, new RepoConfig())).isEqualTo("1.3.0");
    }

    @Test
    void release_suffixedLatest_raisesTheSuffix() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");

        assertThat(nextRelease(releaseService(List.of("1.2.3", "1.2.3_A1")), repo, new RepoConfig()))
                .isEqualTo("1.2.3_A2");
    }

    @Test
    void release_majorGloballyOrPerRepo() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");
        ReleaseService service = releaseService(List.of("1.2.3_A5"));

        RepoConfig major = new RepoConfig();
        major.setReleaseBump(ReleaseBump.MAJOR);
        assertThat(nextRelease(service, repo, major)).isEqualTo("2.0.0");

        ReflectionTestUtils.setField(service, "releaseBump", "major");
        assertThat(nextRelease(service, repo, new RepoConfig())).isEqualTo("2.0.0");
        RepoConfig minor = new RepoConfig();
        minor.setReleaseBump(ReleaseBump.MINOR);
        assertThat(nextRelease(service, repo, minor)).isEqualTo("1.2.3_A6");
    }

    @Test
    void release_firstRelease() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");

        assertThat(nextRelease(releaseService(List.of()), repo, new RepoConfig())).isEqualTo("1.0.0");
    }

    @Test
    void release_requiresTheReleasesRepository() throws Exception {
        Path repo = gradleRepo("group=com.acme\n");
        ReleaseService service = new ReleaseService(versionUpdater, new DependencyVersionUpdater(), git, null,
                new MavenRepositoryClient(new LightspeedProperties(), new RestTemplate()));
        service.setExternalVersion(external);

        assertThatThrownBy(() -> nextRelease(service, repo, new RepoConfig())).hasMessageContaining("releases-url");
    }
}
