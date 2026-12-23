package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Validation at the edge and errors as problem details. */
class ApiTest extends IntegrationTest {

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> control(String body) throws Exception {
        return send(request("/api/control").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    @Test
    void describesTheRegistryWithoutSayingAnythingAboutFaults() throws Exception {
        HttpResponse<String> response = send(request("/api/city"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"meters\":" + city.meterCount(), "\"districts\"")
                .doesNotContain("fault");
    }

    @Test
    void refusesExperimentSettingsOutOfBounds() throws Exception {
        for (String body : new String[] { "{\"speed\":0}", "{\"speed\":1000000}", "{\"speed\":\"fast\"}", "nonsense" }) {
            HttpResponse<String> response = control(body);
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(response.headers().firstValue("content-type").orElse("")).contains("application/problem+json");
        }
        assertThat(control("{\"speed\":180}").statusCode()).isEqualTo(202);
    }

    @Test
    void boundsWhatAReadingsQueryMayAskFor() throws Exception {
        assertThat(send(request("/api/devices/999999/readings?from=0&to=1")).statusCode()).isEqualTo(404);
        assertThat(send(request("/api/devices/1/readings?from=0&to=999999999999")).statusCode()).isEqualTo(400);
        assertThat(send(request("/api/devices/1/readings?from=2&to=1")).statusCode()).isEqualTo(400);
        assertThat(send(request("/api/devices/x/readings?from=0&to=1")).statusCode()).isEqualTo(400);
        assertThat(send(request("/api/devices/1/readings?from=0&to=1000")).body()).isEqualTo("[]");
        assertThat(send(request("/api/alarms?after=-1")).statusCode()).isEqualTo(400);
    }

    @Test
    void exposesHealthAndMetricsOnly() throws Exception {
        assertThat(send(request("/actuator/health")).body()).contains("UP");
        assertThat(send(request("/actuator/env")).statusCode()).isEqualTo(404);
    }
}
