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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

// TeamCity builds of an externally versioned Gradle repo get the version as a build parameter.
class TeamCityExternalVersionTest {

    @TempDir
    Path tempDir;

    private void build(Map<Path, String> buildBranchByRepo, String expectedVersion) {
        Path repo = write(tempDir.resolve("g/settings.gradle.kts"), "rootProject.name = \"g\"\n").getParent();
        TeamCityProperties props = new TeamCityProperties();
        props.setUrl("http://tc");
        props.setPollIntervalMs(1);
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
        TeamCityBuildService service = new TeamCityBuildService(props, new ObjectMapper(), rest);
        ReflectionTestUtils.setField(service, "buildMode", BuildMode.SNAPSHOT);
        ReflectionTestUtils.setField(service, "integrationBranch", "feature/x");
        ExternalVersion external = new ExternalVersion(true, "projVersion", "feature/x");
        ReflectionTestUtils.setField(external, "teamCityParameter", "system.projVersion");
        service.setExternalVersion(external);

        server.expect(requestTo("http://tc/app/rest/buildQueue")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.properties.property[?(@.name == 'system.projVersion')].value")
                        .value(expectedVersion))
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
}
