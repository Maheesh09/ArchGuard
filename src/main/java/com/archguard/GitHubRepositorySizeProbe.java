package com.archguard;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks the GitHub API how big a repository is before we clone it. This is only a fast, early
 * check: any failure (rate limit, network, unknown repository) returns empty and the job goes
 * on, because the size check after cloning is the real guard.
 */
@Component
public class GitHubRepositorySizeProbe {

    private static final Logger log = LoggerFactory.getLogger(GitHubRepositorySizeProbe.class);
    private static final Pattern GITHUB_URL = Pattern.compile("^https://github\\.com/([^/]+)/([^/]+?)(?:\\.git)?$");

    private final RestClient client;

    @Autowired
    public GitHubRepositorySizeProbe(RestClient.Builder builder) {
        this(builder.baseUrl("https://api.github.com")
                .requestFactory(timeouts())
                .build());
    }

    GitHubRepositorySizeProbe(RestClient client) {
        this.client = client;
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(10_000);
        return factory;
    }

    /** The repository size in kilobytes as reported by GitHub, or empty if it is unknown. */
    public OptionalLong sizeKilobytes(String cloneUrl) {
        Matcher m = GITHUB_URL.matcher(cloneUrl == null ? "" : cloneUrl);
        if (!m.matches()) {
            return OptionalLong.empty();
        }
        try {
            JsonNode repo = client.get()
                    .uri("/repos/{owner}/{repo}", m.group(1), m.group(2))
                    .header("Accept", "application/vnd.github+json")
                    .retrieve()
                    .body(JsonNode.class);
            if (repo != null && repo.path("size").canConvertToLong()) {
                return OptionalLong.of(repo.path("size").asLong());
            }
        } catch (RestClientException e) {
            log.info("[GIT] Could not read the size of {} from the GitHub API: {}", cloneUrl, e.getMessage());
        }
        return OptionalLong.empty();
    }
}
