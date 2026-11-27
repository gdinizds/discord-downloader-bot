package dev.gdiniz.discorddownloaderbot.health;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Component("cobalt")
public class CobaltHealthIndicator implements HealthIndicator {

    private final DownloaderProperties properties;
    private final HttpClient httpClient;
    private final CachedHealth cache = new CachedHealth(Duration.ofMinutes(5));

    public CobaltHealthIndicator(DownloaderProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public Health health() {
        return cache.get(this::check);
    }

    private Health check() {
        try {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(properties.cobaltUrl() + "/"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            var response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 200 && response.statusCode() < 400) {
                return Health.up()
                        .withDetail("cobaltUrl", properties.cobaltUrl())
                        .withDetail("statusCode", response.statusCode())
                        .build();
            }
            return Health.down()
                    .withDetail("cobaltUrl", properties.cobaltUrl())
                    .withDetail("statusCode", response.statusCode())
                    .build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Health.down(e).build();
        } catch (Exception e) {
            return Health.down(e).build();
        }
    }
}
