package com.example.multibuild.build;

import com.example.multibuild.maven.XmlUtils;
import com.example.multibuild.model.Artifact;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.w3c.dom.NodeList;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Component
@EnableConfigurationProperties(LightspeedProperties.class)
public class MavenRepositoryClient {

    private static final Logger log = LoggerFactory.getLogger(MavenRepositoryClient.class);

    private final LightspeedProperties.MavenRepo mavenRepo;
    private final RestTemplate restTemplate;

    public MavenRepositoryClient(LightspeedProperties props, RestTemplate restTemplate) {
        this.mavenRepo = props.getMavenRepo();
        this.restTemplate = restTemplate;
    }

    public boolean isReleasesConfigured() {
        return !mavenRepo.getReleasesUrl().isBlank();
    }

    /** HEAD request to the release POM. Returns true if the artifact exists (HTTP 200). */
    public boolean isReleasePublished(Artifact a) {
        String url = releasePomUrl(a);
        try {
            ResponseEntity<Void> resp = restTemplate.exchange(
                    URI.create(url), HttpMethod.HEAD, new HttpEntity<>(mavenHeaders()), Void.class);
            if (resp.getStatusCode().value() == 200) return true;
            if (resp.getStatusCode().value() == 404) return false;
            log.warn("Unexpected status {} from {}", resp.getStatusCode().value(), url);
            return false;
        } catch (Exception e) {
            log.warn("Could not reach Maven repository at {}: {}", url, e.getMessage());
            return false;
        }
    }

    /**
     * Like {@link #isReleasePublished}, but throws instead of returning false when the repository
     * gives no definite answer (unreachable, auth failure, 5xx). Use where a false negative would
     * cause a version to be reused.
     */
    public boolean releaseExists(Artifact a) {
        String url = releasePomUrl(a);
        int status;
        try {
            status = restTemplate.exchange(
                    URI.create(url), HttpMethod.HEAD, new HttpEntity<>(mavenHeaders()), Void.class)
                    .getStatusCode().value();
        } catch (Exception e) {
            throw new RuntimeException("Could not reach Maven repository at " + url + ": " + e.getMessage(), e);
        }
        if (status == 200) return true;
        if (status == 404) return false;
        throw new RuntimeException("Unexpected status " + status + " from " + url);
    }

    /** Versions listed in the artifact's release maven-metadata.xml; empty if none or unreachable. */
    public List<String> releasedVersions(String groupId, String artifactId) {
        String url = mavenRepo.getReleasesUrl().stripTrailing() + "/" +
                groupPath(groupId) + "/" + artifactId + "/maven-metadata.xml";
        String xml = fetchXml(url);
        List<String> versions = new ArrayList<>();
        if (xml == null) return versions;
        try {
            NodeList nodes = XmlUtils.parseXml(xml).getElementsByTagName("version");
            for (int i = 0; i < nodes.getLength(); i++) {
                versions.add(nodes.item(i).getTextContent().trim());
            }
        } catch (Exception e) {
            log.warn("Could not parse {}: {}", url, e.getMessage());
        }
        return versions;
    }

    /**
     * Like {@link #releasedVersions}, but fails instead of returning nothing when the repository gives no definite
     * answer (unreachable, auth failure, 5xx). A missing maven-metadata.xml (404) means no release yet: empty list.
     * Use where an empty answer would start the versioning over (e.g. 1.0.0).
     */
    public List<String> releasedVersionsStrict(String groupId, String artifactId) {
        String url = mavenRepo.getReleasesUrl().stripTrailing() + "/" +
                groupPath(groupId) + "/" + artifactId + "/maven-metadata.xml";
        ResponseEntity<String> resp;
        try {
            resp = restTemplate.exchange(URI.create(url), HttpMethod.GET, new HttpEntity<>(mavenHeaders()), String.class);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return List.of();
        } catch (Exception e) {
            throw new RuntimeException("Could not read released versions from " + url + ": " + e.getMessage(), e);
        }
        int status = resp.getStatusCode().value();
        if (status == 404) return List.of();
        if (status >= 300) throw new RuntimeException("Unexpected status " + status + " from " + url);
        List<String> versions = new ArrayList<>();
        String xml = resp.getBody();
        if (xml == null || xml.isBlank()) return versions;
        try {
            NodeList nodes = XmlUtils.parseXml(xml).getElementsByTagName("version");
            for (int i = 0; i < nodes.getLength(); i++) {
                versions.add(nodes.item(i).getTextContent().trim());
            }
        } catch (Exception e) {
            throw new RuntimeException("Could not parse " + url + ": " + e.getMessage(), e);
        }
        return versions;
    }

    public String releasePomUrl(Artifact a) {
        return mavenRepo.getReleasesUrl().stripTrailing() + "/" +
                groupPath(a.getGroupId()) + "/" + a.getArtifactId() + "/" +
                a.getVersion() + "/" + a.getArtifactId() + "-" + a.getVersion() + ".pom";
    }

    /** GET request; returns the response body, or null on 404 or error. */
    public String fetchXml(String url) {
        try {
            ResponseEntity<String> resp = restTemplate.exchange(
                    URI.create(url), HttpMethod.GET, new HttpEntity<>(mavenHeaders()), String.class);
            if (resp.getStatusCode().value() == 404) return null;
            if (resp.getStatusCode().value() >= 300) {
                log.warn("Unexpected status {} from {}", resp.getStatusCode().value(), url);
                return null;
            }
            return resp.getBody();
        } catch (Exception e) {
            log.warn("Failed to fetch {}", url, e);
            return null;
        }
    }

    private HttpHeaders mavenHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/xml");
        String user = mavenRepo.getUsername();
        if (!user.isBlank()) {
            String creds = Base64.getEncoder().encodeToString(
                    (user + ":" + mavenRepo.getPassword()).getBytes(StandardCharsets.UTF_8));
            headers.set("Authorization", "Basic " + creds);
        }
        return headers;
    }

    public static String groupPath(String groupId) {
        return groupId.replace('.', '/');
    }
}
