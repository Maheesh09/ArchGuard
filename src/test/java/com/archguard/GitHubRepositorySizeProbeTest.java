package com.archguard;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GitHubRepositorySizeProbeTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://api.github.com");
    private final MockRestServiceServer server =
            MockRestServiceServer.bindTo(builder).build();
    private final GitHubRepositorySizeProbe probe = new GitHubRepositorySizeProbe(builder.build());

    @Test
    void readsTheSizeFieldInKilobytes() {
        server.expect(requestTo("https://api.github.com/repos/owner/repo"))
                .andRespond(withSuccess("{\"size\": 2048}", MediaType.APPLICATION_JSON));

        assertThat(probe.sizeKilobytes("https://github.com/owner/repo.git")).hasValue(2048);
    }

    @Test
    void apiErrorsAndRateLimitsAreNotFatal() {
        server.expect(requestTo("https://api.github.com/repos/owner/repo"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThat(probe.sizeKilobytes("https://github.com/owner/repo.git")).isEmpty();
    }

    @Test
    void nonGitHubUrlsAreNotLookedUp() {
        assertThat(probe.sizeKilobytes("file:///etc")).isEmpty();
        server.verify(); // no request was made
    }
}
