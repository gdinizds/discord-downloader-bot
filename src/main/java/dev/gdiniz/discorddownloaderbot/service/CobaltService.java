package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.dto.LiveContentException;
import dev.gdiniz.discorddownloaderbot.dto.PostText;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.opentelemetry.api.trace.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class CobaltService {

    private static final Logger log = LoggerFactory.getLogger(CobaltService.class);
    private static final int MAX_PICKER_ITEMS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<String> BLOCKED_ERROR_MARKERS = List.of(
            "rate_limit",
            "ratelimit",
            "auth",
            "login",
            "cookies",
            "youtube.api_error",
            "sign in",
            "429",
            "401",
            "403"
    );

    private static final List<String> UNAVAILABLE_ERROR_MARKERS = List.of(
            "unavailable",
            "not_found",
            "private",
            "unsupported",
            "link.invalid",
            "link.unsupported",
            "fetch.empty",
            "content.video.unavailable",
            "post.unavailable"
    );

    private final DownloaderProperties properties;
    private final DirectMediaDownloadService directDownloadService;
    private final HttpClient httpClient;

    @Autowired
    public CobaltService(DownloaderProperties properties, DirectMediaDownloadService directDownloadService) {
        this(properties, directDownloadService, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    CobaltService(DownloaderProperties properties, DirectMediaDownloadService directDownloadService, HttpClient httpClient) {
        this.properties = properties;
        this.directDownloadService = directDownloadService;
        this.httpClient = httpClient;
    }

    public DownloadResult execute(DownloadRequest request) throws DownloadException {
        return execute(request, properties.discordMaxFileBytes());
    }

    @CircuitBreaker(name = "cobalt", fallbackMethod = "cobaltFallback")
    @Retry(name = "cobaltRetry")
    @Bulkhead(name = "cobaltBulkhead")
    public DownloadResult execute(DownloadRequest request, long maxBytes) throws DownloadException {
        if (Thread.currentThread().isInterrupted()) {
            throw new DownloadInterruptedException("Cobalt skipped — processing timed out", null);
        }

        Path outputDir = Path.of(properties.tmpDir(), request.correlationId());
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new DownloadException("Failed to create download directory", e);
        }

        String cobaltEndpoint = properties.cobaltUrl() + "/";
        Span.current().setAttribute("cobalt.url", request.url());
        log.info("Requesting Cobalt extraction: correlationId={} url={} quality={}",
                request.correlationId(), request.url(), request.qualidade());

        long start = System.currentTimeMillis();
        JsonNode root = callCobaltApi(cobaltEndpoint, request);
        String status = root.path("status").asText("");

        return switch (status) {
            case "tunnel", "redirect" -> handleSingleMedia(root, request, outputDir, maxBytes, start);
            case "picker" -> handlePicker(root, request, outputDir, maxBytes, start);
            case "error" -> throw classifyCobaltError(root, 200);
            default -> throw new DownloadException("Unexpected Cobalt response status: " + status);
        };
    }

    private JsonNode callCobaltApi(String endpoint, DownloadRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("url", request.url());
        payload.put("videoQuality", mapVideoQuality(request.qualidade()));
        payload.put("filenameStyle", "basic");

        String body;
        try {
            body = JSON.writeValueAsString(payload);
        } catch (Exception e) {
            throw new DownloadException("Failed to serialize Cobalt request", e);
        }

        var builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(Math.max(10, properties.processingTimeoutSeconds())))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));

        if (!properties.cobaltApiKey().isBlank()) {
            builder.header("Authorization", "Api-Key " + properties.cobaltApiKey());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("Cobalt request interrupted", e);
        } catch (IOException e) {
            throw new DownloadException("Cobalt API connection failed: " + e.getMessage(), e);
        }

        JsonNode root;
        try {
            root = JSON.readTree(response.body());
        } catch (Exception e) {
            if (response.statusCode() >= 400) {
                throw classifyHttpStatus(response.statusCode(), response.body());
            }
            throw new DownloadException("Invalid JSON response from Cobalt", e);
        }

        if (response.statusCode() >= 400 || "error".equals(root.path("status").asText(""))) {
            throw classifyCobaltError(root, response.statusCode());
        }

        return root;
    }

    private DownloadResult handleSingleMedia(JsonNode root, DownloadRequest request, Path outputDir, long maxBytes, long start) {
        String mediaUrl = root.path("url").asText("");
        if (mediaUrl.isBlank()) {
            throw new DownloadException("Cobalt returned empty media URL");
        }
        String filename = root.path("filename").asText(null);
        Path file = directDownloadService.downloadToFile(
                mediaUrl,
                outputDir,
                request.correlationId(),
                maxBytes,
                filename,
                isCobaltHost(mediaUrl)
        );

        long size = sizeOrZero(file);
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "mp4";
        String title = dot >= 0 ? name.substring(0, dot) : name;

        log.info("Cobalt download completed in {}ms: correlationId={} file={} size={}",
                System.currentTimeMillis() - start, request.correlationId(), name, size);
        return new DownloadResult(file, title, size, ext, List.of(file), postText(root));
    }

    private DownloadResult handlePicker(JsonNode root, DownloadRequest request, Path outputDir, long maxBytes, long start) {
        JsonNode picker = root.path("picker");
        if (!picker.isArray() || picker.isEmpty()) {
            throw new DownloadException("Cobalt picker returned no items");
        }

        List<Path> files = new ArrayList<>();
        int limit = Math.min(picker.size(), MAX_PICKER_ITEMS);
        for (int i = 0; i < limit; i++) {
            String itemUrl = picker.get(i).path("url").asText("");
            if (itemUrl.isBlank()) continue;
            try {
                Path file = directDownloadService.downloadToFile(
                        itemUrl,
                        outputDir,
                        request.correlationId(),
                        maxBytes,
                        null,
                        isCobaltHost(itemUrl)
                );
                files.add(file);
            } catch (DownloadInterruptedException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Failed to download Cobalt picker item {}: correlationId={} error={}",
                        i, request.correlationId(), e.getMessage());
            }
        }

        if (files.isEmpty()) {
            throw new DownloadException("All Cobalt picker items failed to download");
        }

        Path primary = files.getFirst();
        long totalSize = files.stream().mapToLong(CobaltService::sizeOrZero).sum();
        String name = primary.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "mp4";
        String title = dot >= 0 ? name.substring(0, dot) : name;

        log.info("Cobalt picker completed in {}ms: correlationId={} files={} totalSize={}",
                System.currentTimeMillis() - start, request.correlationId(), files.size(), totalSize);
        return new DownloadResult(primary, title, totalSize, ext, files, postText(root));
    }

    static PostText postText(JsonNode root) {
        JsonNode text = root.path("text");
        if (!text.isObject()) {
            return null;
        }
        return PostText.of(
                text.path("title").asText(null),
                text.path("description").asText(null),
                text.path("author").asText(null)
        );
    }

    private boolean isCobaltHost(String url) {
        try {
            String cobaltHost = URI.create(properties.cobaltUrl()).getHost();
            String targetHost = URI.create(url).getHost();
            return cobaltHost != null && targetHost != null && cobaltHost.equalsIgnoreCase(targetHost);
        } catch (Exception e) {
            return false;
        }
    }

    static String mapVideoQuality(String qualidade) {
        if (qualidade == null || qualidade.isBlank() || "original".equalsIgnoreCase(qualidade.strip())) {
            return "1080";
        }
        String normalized = qualidade.strip().toLowerCase(Locale.ROOT);
        if (normalized.endsWith("p")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return switch (normalized) {
            case "4320", "2160", "1440", "1080", "720", "480", "360", "240", "144" -> normalized;
            default -> "1080";
        };
    }

    private DownloadException classifyCobaltError(JsonNode root, int httpStatus) {
        String code = root.path("error").path("code").asText("");
        String text = root.path("text").asText("");
        String combined = (code + " " + text).toLowerCase(Locale.ROOT);

        if (combined.contains("content.video.live")) {
            return new LiveContentException("Cobalt refused a live stream (" + code + ")");
        }

        if (httpStatus == 401 || httpStatus == 403 || httpStatus == 429
                || BLOCKED_ERROR_MARKERS.stream().anyMatch(combined::contains)) {
            return new SourceBlockedException("Cobalt blocked/rate-limited (" + code + ")");
        }
        if (httpStatus == 404 || httpStatus == 410
                || UNAVAILABLE_ERROR_MARKERS.stream().anyMatch(combined::contains)) {
            return new ContentUnavailableException("Cobalt content unavailable (" + code + ")");
        }
        return new DownloadException("Cobalt error (" + (code.isBlank() ? "http_" + httpStatus : code) + ")");
    }

    private static DownloadException classifyHttpStatus(int status, String body) {
        if (status == 401 || status == 403 || status == 429) {
            return new SourceBlockedException("Cobalt returned HTTP " + status);
        }
        if (status == 404 || status == 410) {
            return new ContentUnavailableException("Cobalt returned HTTP " + status);
        }
        return new DownloadException("Cobalt returned HTTP " + status + ": " + body);
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    @SuppressWarnings("unused")
    private DownloadResult cobaltFallback(DownloadRequest request, long maxBytes, Throwable t) {
        if (t instanceof DownloadException de) {
            throw de;
        }
        log.error("Cobalt circuit breaker open or bulkhead full: correlationId={}", request.correlationId(), t);
        throw new DownloadException("Cobalt service temporarily unavailable", t);
    }
}
