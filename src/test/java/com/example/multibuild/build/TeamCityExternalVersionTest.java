package com.example.multibuild.build;

import com.example.multibuild.gradle.ExternalVersion;
import com.example.multibuild.model.BuildMode;
import com.example.multibuild.model.RepoConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

// TeamCity builds of an externally versioned Gradle repo get the version as a build parameter.
class TeamCityExternalVersionTest {

    @TempDir
    Path tempDir;

    private void build(Map<Path, String> buildBranchByRepo, String expectedVersion) {
        build(buildBranchByRepo, expectedVersion, false, "-PprojVersion=" + expectedVersion);
    }

    private void build(Map<Path, String> buildBranchByRepo, String expectedVersion, boolean skipTests,
                       String expectedGradleArgs) {
        Path repo = write(tempDir.resolve("g/settings.gradle.kts"), "rootProject.name = \"g\"\n").getParent();
        TeamCityProperties props = new TeamCityProperties();
        props.setUrl("http://tc");
        props.setPollIntervalMs(1);
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
        TeamCityBuildService service = new TeamCityBuildService(props, new ObjectMapper(), rest);
        ReflectionTestUtils.setField(service, "buildMode", BuildMode.SNAPSHOT);
        ReflectionTestUtils.setField(service, "integrationBranch", "feature/x");
        ReflectionTestUtils.setField(service, "skipTests", skipTests);
        ExternalVersion external = new ExternalVersion(true, "projVersion", "feature/x");
        ReflectionTestUtils.setField(external, "teamCityParameter", "system.projVersion");
        service.setExternalVersion(external);

        server.expect(requestTo("http://tc/app/rest/buildQueue")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.properties.property[?(@.name == 'system.projVersion')].value")
                        .value(expectedVersion))
                .andExpect(jsonPath("$.properties.property[?(@.name == 'template.additional.gradle.command.parameters')].value")
                        .value(expectedGradleArgs))
                .andRespond(withSuccess("{\"id\":\"42\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://tc/app/rest/builds/id:42?fields=state,status"))
                .andRespond(withSuccess("{\"state\":\"finished\",\"status\":\"SUCCESS\"}", MediaType.APPLICATION_JSON));

        RepoConfig config = new RepoConfig();
        config.setTeamcitySnapshotConfigId("Cfg");
        config.setTeamcityReleaseConfigId("Cfg");
        service.buildAll(List.of(List.of(repo)), Map.of(), Map.of(repo, config), Set.of(),
                buildBranchByRepo.isEmpty() ? Map.of() : Map.of(repo, buildBranchByRepo.values().iterator().next()),
                (r, e) -> {});
        server.verify();
    }

    @Test
    void snapshot_passesTheBranchSnapshotVersion() {
        build(Map.of(), "feature-x-SNAPSHOT");
    }

    @Test
    void release_passesTheReleaseVersion() {
        build(Map.of(tempDir, "1.3.0"), "1.3.0");
    }

    @Test
    void skipTests_addsTheSkipArgsToTheGradleCommandParameters() {
        build(Map.of(), "feature-x-SNAPSHOT", true, "-PprojVersion=feature-x-SNAPSHOT -x test");
    }

    // ── buildParameters ──────────────────────────────────────────────────────

    private TeamCityBuildService service(TeamCityProperties props, boolean external, boolean skipTests) {
        TeamCityBuildService service = new TeamCityBuildService(props, new ObjectMapper(), new RestTemplate());
        ReflectionTestUtils.setField(service, "skipTests", skipTests);
        service.setExternalVersion(new ExternalVersion(external, "projVersion", "feature/x"));
        return service;
    }

    private Path gradleRepo() {
        return write(tempDir.resolve("g/settings.gradle.kts"), "rootProject.name = \"g\"\n").getParent();
    }

    @Test
    void buildParameters_skipTestsWithoutExternalVersion() {
        assertThat(service(new TeamCityProperties(), false, true).buildParameters(gradleRepo(), new RepoConfig(), Map.of()))
                .containsExactly(Map.entry("template.additional.gradle.command.parameters", "-x test"));
    }

    @Test
    void buildParameters_nothingToPass_noParameter() {
        assertThat(service(new TeamCityProperties(), false, false).buildParameters(gradleRepo(), new RepoConfig(), Map.of()))
                .isEmpty();
    }

    @Test
    void buildParameters_mavenRepo_untouched() {
        Path maven = write(tempDir.resolve("m/pom.xml"), "<project/>").getParent();
        assertThat(service(new TeamCityProperties(), true, true).buildParameters(maven, new RepoConfig(), Map.of()))
                .isEmpty();
    }

    @Test
    void buildParameters_perRepoSkipTestsArgs() {
        TeamCityBuildService service = service(new TeamCityProperties(), true, true);
        RepoConfig noTests = new RepoConfig();
        noTests.setGradleSkipTestsArgs("");
        assertThat(service.buildParameters(gradleRepo(), noTests, Map.of()))
                .containsEntry("template.additional.gradle.command.parameters", "-PprojVersion=feature-x-SNAPSHOT");

        RepoConfig custom = new RepoConfig();
        custom.setGradleSkipTestsArgs("-x integrationTest");
        assertThat(service.buildParameters(gradleRepo(), custom, Map.of()))
                .containsEntry("template.additional.gradle.command.parameters",
                        "-PprojVersion=feature-x-SNAPSHOT -x integrationTest");

        // not external, no tests: nothing to pass at all
        assertThat(service(new TeamCityProperties(), false, true).buildParameters(gradleRepo(), noTests, Map.of()))
                .isEmpty();
    }

    @Test
    void repoConfig_readsGradleSkipTestsArgsFromJson() throws Exception {
        RepoConfig config = new ObjectMapper().readValue("{\"gradleSkipTestsArgs\": \"\"}", RepoConfig.class);
        assertThat(config.getGradleSkipTestsArgs()).isEmpty();
        assertThat(new ObjectMapper().readValue("{}", RepoConfig.class).getGradleSkipTestsArgs()).isNull();
    }

    @Test
    void buildParameters_keepsAConfiguredValueAndCustomNames() {
        TeamCityProperties props = new TeamCityProperties();
        props.setGradleCommandParametersParam("gradle.args");
        props.setGradleSkipTestsArgs("-PskipTests=true");
        props.setBuildParameters(new java.util.LinkedHashMap<>(Map.of("gradle.args", "--info")));

        assertThat(service(props, true, true).buildParameters(gradleRepo(), new RepoConfig(), Map.of()))
                .containsEntry("gradle.args", "--info -PprojVersion=feature-x-SNAPSHOT -PskipTests=true");
    }
}
