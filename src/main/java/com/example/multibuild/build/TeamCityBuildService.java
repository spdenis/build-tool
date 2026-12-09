package com.example.multibuild.build;

import com.example.multibuild.model.Artifact;
import com.example.multibuild.model.BuildMode;
import com.example.multibuild.model.Module;
import com.example.multibuild.model.RepoConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import com.example.multibuild.gradle.ExternalVersion;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

@Service
@Qualifier("teamcity")
@EnableConfigurationProperties(TeamCityProperties.class)
public class TeamCityBuildService implements BuildService {

    private static final Logger log = LoggerFactory.getLogger(TeamCityBuildService.class);

    @Value("${build.mode:SNAPSHOT}")
    private BuildMode buildMode;

    @Value("${integration.branch:}")
    private String integrationBranch;

    // as for local builds: Gradle repos get teamcity.gradle-skip-tests-args in the Gradle command parameters
    @Value("${build.skip.tests:false}")
    private boolean skipTests;

    private ExternalVersion externalVersion = ExternalVersion.DISABLED;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExternalVersion(ExternalVersion externalVersion) {
        this.externalVersion = externalVersion != null ? externalVersion : ExternalVersion.DISABLED;
    }

    private final TeamCityProperties props;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;

    public TeamCityBuildService(TeamCityProperties props, ObjectMapper objectMapper, RestTemplate restTemplate) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.restTemplate = restTemplate;
    }

    @Override
    public void buildAll(List<List<Path>> layers, Map<Artifact, Module> moduleMap,
                         Map<Path, RepoConfig> repoConfigs, Set<String> completedRepoNames,
                         Map<Path, String> buildBranchByRepo,
                         BiConsumer<Path, String> onRepoComplete) {
        // Build reverse lookup: repo root → first artifact (for build-config-pattern fallback)
        Map<Path, Artifact> representativeByRepo = new LinkedHashMap<>();
        for (Map.Entry<Artifact, Module> e : moduleMap.entrySet()) {
            representativeByRepo.putIfAbsent(e.getValue().getRepoRoot(), e.getKey());
        }

        Set<Path> overallSucceeded = new LinkedHashSet<>();

        for (List<Path> layer : layers) {
            record QueuedBuild(String buildId, String configId, Path repoRoot, String branch, Map<String, String> params) {}

            List<Path> repos = layer.stream()
                    .filter(p -> !completedRepoNames.contains(p.getFileName().toString()))
                    .toList();
            if (repos.isEmpty()) continue;

            List<QueuedBuild> queued = new ArrayList<>();
            for (Path repoRoot : repos) {
                Artifact representative = representativeByRepo.get(repoRoot);
                String configId = resolveConfigId(representative, repoConfigs.get(repoRoot));
                String branch = buildBranchByRepo.getOrDefault(repoRoot, integrationBranch);
                // an externally versioned Gradle repo gets its version as a build parameter (→ -P<property>)
                Map<String, String> params = buildParameters(repoRoot, repoConfigs.get(repoRoot), buildBranchByRepo);
                log.info("Triggering TeamCity build config {} for {} on branch/tag {}{}",
                        configId, repoRoot.getFileName(), branch, params.isEmpty() ? "" : " with " + params);
                String buildId = triggerBuild(configId, branch, null, params);
                log.info("Build queued: id={} repo={}", buildId, repoRoot.getFileName());
                queued.add(new QueuedBuild(buildId, configId, repoRoot, branch, params));
            }

            List<String> failures = new ArrayList<>();
            for (QueuedBuild b : queued) {
                try {
                    waitForCompletionWithRetry(b.buildId(), b.configId(), b.repoRoot(), b.branch(), b.params());
                    onRepoComplete.accept(b.repoRoot(), null);
                    overallSucceeded.add(b.repoRoot());
                } catch (RuntimeException e) {
                    String msg = "Build failed in repository: " + b.repoRoot() + "\n" +
                            "  Config ID : " + b.configId() + "\n" +
                            "  Reason    : " + e.getMessage();
                    onRepoComplete.accept(b.repoRoot(), msg);
                    failures.add(msg);
                }
            }

            if (!failures.isEmpty()) {
                throw new BuildFailedException(
                        failures.size() + " build(s) failed in parallel layer:\n" +
                        String.join("\n---\n", failures),
                        overallSucceeded);
            }
        }
    }

    private void waitForCompletionWithRetry(String buildId, String configId, Path repoRoot, String branch,
                                            Map<String, String> params) {
        int maxAttempts = props.getMaxRetries() + 1;
        String repoName = repoRoot.getFileName().toString();
        String currentBuildId = buildId;
        Set<Integer> excludedAgentIds = new LinkedHashSet<>();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                waitForCompletion(currentBuildId, repoName);
                return;
            } catch (RuntimeException e) {
                if (attempt == maxAttempts) throw e;
                Integer failedAgentId = getAgentId(currentBuildId);
                if (failedAgentId != null) {
                    excludedAgentIds.add(failedAgentId);
                    log.warn("  [TC] Build {} for {} failed on agent id={} (attempt {}/{}): {}",
                            currentBuildId, repoName, failedAgentId, attempt, maxAttempts, e.getMessage());
                } else {
                    log.warn("  [TC] Build {} for {} failed (attempt {}/{}): {}",
                            currentBuildId, repoName, attempt, maxAttempts, e.getMessage());
                }
                Integer alternativeAgentId = pickAlternativeAgent(configId, excludedAgentIds);
                if (alternativeAgentId != null) {
                    log.info("  [TC] Retriggering build config {} for {} (attempt {}) on agent id={}",
                            configId, repoName, attempt + 1, alternativeAgentId);
                } else {
                    log.info("  [TC] Retriggering build config {} for {} (attempt {}) — no alternative agent found, letting TC decide",
                            configId, repoName, attempt + 1);
                }
                currentBuildId = triggerBuild(configId, branch, alternativeAgentId, params);
                log.info("  [TC] Retry build queued: id={} repo={}", currentBuildId, repoName);
            }
        }
    }

    private Integer getAgentId(String buildId) {
        try {
            String url = props.getUrl() + "/app/rest/builds/id:" + buildId + "?fields=agent(id,name)";
            ResponseEntity<String> response = restTemplate.exchange(
                    URI.create(url), HttpMethod.GET, new HttpEntity<>(tcHeaders()), String.class);
            if (response.getStatusCode().value() >= 300) return null;
            JsonNode agentNode = objectMapper.readTree(response.getBody()).path("agent");
            if (agentNode.isMissingNode()) return null;
            log.debug("Failed build {} ran on agent id={} name={}",
                    buildId, agentNode.path("id").asInt(), agentNode.path("name").asText());
            return agentNode.path("id").asInt();
        } catch (Exception e) {
            log.debug("Could not retrieve agent id for build {}: {}", buildId, e.getMessage());
            return null;
        }
    }

    private Integer pickAlternativeAgent(String configId, Set<Integer> excludedAgentIds) {
        try {
            String url = props.getUrl() + "/app/rest/agents" +
                    "?locator=compatible:(buildType:(id:" + configId + ")),enabled:true,connected:true,authorized:true" +
                    "&fields=agent(id,name)";
            ResponseEntity<String> response = restTemplate.exchange(
                    URI.create(url), HttpMethod.GET, new HttpEntity<>(tcHeaders()), String.class);
            if (response.getStatusCode().value() >= 300) {
                log.debug("Could not fetch compatible agents for {}: HTTP {}", configId, response.getStatusCode().value());
                return null;
            }
            JsonNode agents = objectMapper.readTree(response.getBody()).path("agent");
            if (!agents.isArray()) return null;
            for (JsonNode agent : agents) {
                int id = agent.path("id").asInt();
                if (!excludedAgentIds.contains(id)) {
                    log.debug("Selected alternative agent id={} name={}", id, agent.path("name").asText());
                    return id;
                }
            }
            log.debug("No compatible agent available outside excluded set {} for {}", excludedAgentIds, configId);
            return null;
        } catch (Exception e) {
            log.debug("Could not pick alternative agent for {}: {}", configId, e.getMessage());
            return null;
        }
    }

    private String resolveConfigId(Artifact artifact, RepoConfig repoConfig) {
        if (repoConfig != null) {
            boolean release = buildMode == BuildMode.RELEASE;
            String explicit = release
                    ? repoConfig.getTeamcityReleaseConfigId()
                    : repoConfig.getTeamcitySnapshotConfigId();
            if (explicit != null && !explicit.isBlank()) {
                return explicit;
            }
        }
        if (artifact != null) {
            return props.getBuildConfigPattern()
                    .replace("{groupId}", artifact.getGroupId())
                    .replace("{artifactId}", artifact.getArtifactId())
                    .replace("{version}", artifact.getVersion());
        }
        throw new RuntimeException("Cannot resolve TeamCity config ID: no RepoConfig and no artifacts found for repo");
    }

    // Per-repo build parameters. An externally versioned Gradle repo gets its version as
    // teamcity.gradle.version-param; every Gradle repo gets, in the template's Gradle command parameters, the
    // arguments a local build would add: -P<property>=<version> and, with build.skip.tests, the skip-tests args.
    // A value configured for that parameter in teamcity.build-parameters comes first.
    Map<String, String> buildParameters(Path repoRoot, RepoConfig config, Map<Path, String> buildBranchByRepo) {
        Map<String, String> params = new LinkedHashMap<>();
        if (com.example.multibuild.buildsystem.BuildSystem.detect(repoRoot)
                != com.example.multibuild.buildsystem.BuildSystem.GRADLE) {
            return params;
        }
        List<String> gradleArgs = new ArrayList<>();
        if (externalVersion.isExternal(repoRoot, config)) {
            String version = externalVersion.buildVersion(repoRoot, buildBranchByRepo);
            params.put(externalVersion.teamCityParameter(), version);
            gradleArgs.addAll(externalVersion.gradleArgs(version));
        }
        // per repo (repos.json "gradleSkipTestsArgs") first: "" for a repo without tests
        String skipArgs = config != null && config.getGradleSkipTestsArgs() != null
                ? config.getGradleSkipTestsArgs() : props.getGradleSkipTestsArgs();
        if (skipTests && skipArgs != null && !skipArgs.isBlank()) gradleArgs.add(skipArgs.trim());
        String name = props.getGradleCommandParametersParam();
        if (name != null && !name.isBlank() && !gradleArgs.isEmpty()) {
            String configured = props.getBuildParameters().get(name.trim());
            if (configured != null && !configured.isBlank()) gradleArgs.add(0, configured.trim());
            params.put(name.trim(), String.join(" ", gradleArgs));
        }
        return params;
    }

    private String triggerBuild(String configId, String branchName, Integer pinnedAgentId,
                                Map<String, String> extraParams) {
        if (props.getUrl().isBlank()) {
            throw new RuntimeException("TeamCity is not configured: set teamcity.url and teamcity.token");
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("buildType", Map.of("id", configId));
            if (!branchName.isBlank()) {
                payload.put("branchName", branchName);
            }
            if (pinnedAgentId != null) {
                payload.put("agent", Map.of("id", pinnedAgentId));
            }
            List<Map<String, String>> buildProps = new ArrayList<>();
            buildProps.add(Map.of("name", "system.skipTests", "value", "true"));
            // a per-repo parameter replaces the global one of the same name (never sent twice)
            Map<String, String> parameters = new LinkedHashMap<>(props.getBuildParameters());
            parameters.putAll(extraParams);
            parameters.forEach((k, v) -> buildProps.add(Map.of("name", k, "value", v)));
            payload.put("properties", Map.of("property", buildProps));
            String body = objectMapper.writeValueAsString(payload);

            HttpHeaders headers = tcHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> response = restTemplate.exchange(
                    URI.create(props.getUrl() + "/app/rest/buildQueue"),
                    HttpMethod.POST, new HttpEntity<>(body, headers), String.class);

            assertSuccess(response, "trigger build " + configId);
            return objectMapper.readTree(response.getBody()).get("id").asText();
        } catch (RestClientException e) {
            throw new RuntimeException("Failed to trigger TeamCity build for " + configId, e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to trigger TeamCity build for " + configId, e);
        }
    }

    private void waitForCompletion(String buildId, String repoName) {
        long startMs = System.currentTimeMillis();
        long deadline = startMs + props.getTimeoutMs();
        String url = props.getUrl() + "/app/rest/builds/id:" + buildId + "?fields=state,status";

        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(props.getPollIntervalMs());

                ResponseEntity<String> response = restTemplate.exchange(
                        URI.create(url), HttpMethod.GET, new HttpEntity<>(tcHeaders()), String.class);

                assertSuccess(response, "poll build " + buildId);
                JsonNode json = objectMapper.readTree(response.getBody());
                String state = json.path("state").asText();
                String status = json.path("status").asText();

                log.info("  [TC] Build {} ({}) state={} status={} elapsed={}",
                        buildId, repoName, state, status, elapsed(startMs));

                if ("finished".equalsIgnoreCase(state)) {
                    if (!"SUCCESS".equalsIgnoreCase(status)) {
                        throw new RuntimeException(
                                "TeamCity build " + buildId + " for " + repoName + " finished with status: " + status);
                    }
                    log.info("  [TC] Build {} for {} succeeded in {}", buildId, repoName, elapsed(startMs));
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for build " + buildId, e);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Error polling build {}", buildId, e);
            }
        }
        throw new RuntimeException("Timeout waiting for TeamCity build " + buildId + " (" + repoName + ")");
    }

    private static String elapsed(long startMs) {
        long s = (System.currentTimeMillis() - startMs) / 1000;
        return String.format("%d:%02d", s / 60, s % 60);
    }

    private HttpHeaders tcHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + props.getToken());
        headers.set("Accept", "application/json");
        return headers;
    }

    private void assertSuccess(ResponseEntity<String> response, String operation) {
        if (response.getStatusCode().value() >= 300) {
            throw new RuntimeException("TeamCity " + operation + " failed (" +
                    response.getStatusCode().value() + "): " + response.getBody());
        }
    }
}
