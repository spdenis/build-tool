package com.example.multibuild.build;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "teamcity")
public class TeamCityProperties {

    private String url = "";
    private String token = "";
    /** Pattern for resolving the TeamCity build config ID from an artifact.
     *  Placeholders: {groupId}, {artifactId}, {version} */
    private String buildConfigPattern = "{artifactId}";
    private long pollIntervalMs = 5000;
    private long timeoutMs = 600_000;
    /** Extra build parameters sent with every triggered build.
     *  teamcity.build-parameters.system.myParam=value */
    private Map<String, String> buildParameters = new LinkedHashMap<>();
    private int maxRetries = 2;
    /** Build parameter of the TeamCity template holding extra Gradle command-line arguments: gets -P<version property>
     *  (externally versioned repos) and gradleSkipTestsArgs (build.skip.tests). Blank = not sent. */
    private String gradleCommandParametersParam = "template.additional.gradle.command.parameters";
    /** Gradle arguments added to gradleCommandParametersParam when build.skip.tests=true. */
    private String gradleSkipTestsArgs = "-x test";

    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url; }

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }

    public String getBuildConfigPattern() { return buildConfigPattern; }
    public void setBuildConfigPattern(String buildConfigPattern) { this.buildConfigPattern = buildConfigPattern; }

    public long getPollIntervalMs() { return pollIntervalMs; }
    public void setPollIntervalMs(long pollIntervalMs) { this.pollIntervalMs = pollIntervalMs; }

    public long getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }

    public Map<String, String> getBuildParameters() { return buildParameters; }
    public void setBuildParameters(Map<String, String> buildParameters) { this.buildParameters = buildParameters; }

    public String getGradleCommandParametersParam() { return gradleCommandParametersParam; }
    public void setGradleCommandParametersParam(String v) { this.gradleCommandParametersParam = v; }

    public String getGradleSkipTestsArgs() { return gradleSkipTestsArgs; }
    public void setGradleSkipTestsArgs(String v) { this.gradleSkipTestsArgs = v; }

    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
}
