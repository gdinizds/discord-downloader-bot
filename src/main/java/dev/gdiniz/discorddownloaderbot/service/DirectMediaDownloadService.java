package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
public class DirectMediaDownloadService {

    private static final Logger log = LoggerFactory.getLogger(DirectMediaDownloadService.class);

    private static final Set<String> MEDIA_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "bmp", "tiff", "svg",
            "mp4", "webm", "mkv", "mov", "avi", "flv", "wmv", "m4v",
            "mp3", "m4a", "ogg", "opus", "wav", "flac", "aac"
    );

    private static final int MAX_REDIRECT_HOPS = 5;

    private final DownloaderProperties properties;
    private final UrlPolicy urlPolicy;
    private final HttpClient httpClient;

    @org.springframework.beans.factory.annotation.Autowired
    public DirectMediaDownloadService(DownloaderProperties properties, UrlPolicy urlPolicy) {
        this.properties = properties;
        this.urlPolicy = urlPolicy != null ? urlPolicy : new UrlPolicy();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public DirectMediaDownloadService(DownloaderProperties properties) {
        this(properties, new UrlPolicy());
    }

    public boolean isDirectMediaUrl(String url) {
        try {
            var uri = URI.create(url);
            var path = uri.getPath();
            if (path == null) return false;
            int dot = path.lastIndexOf('.');
            if (dot >= 0) {
                String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
                return MEDIA_EXTENSIONS.contains(ext);
            }
        } catch (Exception ignored) {}
        return false;
    }

    @Bulkhead(name = "directDownloadBulkhead")
    public DownloadResult download(DownloadRequest request, long maxBytes) throws DownloadException {
        Path outputDir = Path.of(properties.tmpDir(), request.correlationId());
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new DownloadException("Failed to create download directory", e);
        }

        log.info("Attempting direct HTTP download: correlationId={} url={}", request.correlationId(), request.url());

        Path targetFile = downloadToFile(request.url(), outputDir, request.correlationId(), maxBytes, null, false);
        long written;
        try {
            written = Files.size(targetFile);
        } catch (IOException e) {
            throw new DownloadException("Failed to read downloaded file size", e);
        }

        String filename = targetFile.getFileName().toString();
        String ext = getExtension(filename);
        String title = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')) : filename;

        log.info("Direct HTTP download completed: correlationId={} file={} size={}",
                request.correlationId(), filename, written);

        return new DownloadResult(targetFile, title, written, ext, List.of(targetFile));
    }

    public Path downloadToFile(String mediaUrl, Path outputDir, String correlationId, long maxBytes,
                               String preferredFilename, boolean allowInternalHost) throws DownloadException {
        URI currentUri = URI.create(mediaUrl);
        HttpResponse<InputStream> response = null;
        int redirects = 0;

        try {
            while (true) {
                var httpRequest = HttpRequest.newBuilder()
                        .uri(currentUri)
                        .timeout(Duration.ofSeconds(Math.max(1, properties.processingTimeoutSeconds())))
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                        .GET()
                        .build();

                try {
                    response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new DownloadInterruptedException("Direct download interrupted", e);
                } catch (IOException e) {
                    throw new DownloadException("Direct download network error: " + e.getMessage(), e);
                }

                int status = response.statusCode();
                if (isRedirect(status)) {
                    if (++redirects > MAX_REDIRECT_HOPS) {
                        closeQuietly(response);
                        throw new DownloadException("Direct download exceeded maximum redirect hops (" + MAX_REDIRECT_HOPS + ")");
                    }
                    String location = response.headers().firstValue("Location").orElse(null);
                    closeQuietly(response);
                    if (location == null || location.isBlank()) {
                        throw new DownloadException("Direct download received redirect status " + status + " without Location header");
                    }
                    URI nextUri;
                    try {
                        nextUri = currentUri.resolve(location);
                    } catch (IllegalArgumentException e) {
                        throw new DownloadException("Direct download invalid redirect URI: " + location, e);
                    }
                    String nextUrl = nextUri.toString();
                    boolean sameInternalHost = allowInternalHost && currentUri.getHost() != null
                            && currentUri.getHost().equalsIgnoreCase(nextUri.getHost());
                    if (!sameInternalHost) {
                        var rejection = urlPolicy.rejectionReason(nextUrl);
                        if (rejection.isPresent()) {
                            log.warn("Direct download redirect rejected by UrlPolicy: correlationId={} nextUrl={} reason={}",
                                    correlationId, nextUrl, rejection.get());
                            throw new DownloadException("Direct download redirect blocked: " + rejection.get());
                        }
                    }
                    currentUri = nextUri;
                    continue;
                }

                if (status == 404 || status == 410) {
                    closeQuietly(response);
                    throw new ContentUnavailableException("Direct download returned HTTP " + status);
                }
                if (status == 401 || status == 403 || status == 429) {
                    closeQuietly(response);
                    throw new SourceBlockedException("Direct download returned HTTP " + status, status == 403);
                }
                if (status >= 400) {
                    closeQuietly(response);
                    throw new DownloadException("Direct download failed with HTTP status " + status);
                }

                break;
            }

            String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("text/html") || contentType.contains("text/plain")) {
                closeQuietly(response);
                throw new DownloadException("Direct download rejected non-media content type: " + contentType);
            }

            var contentLengthHeader = response.headers().firstValueAsLong("Content-Length");
            if (contentLengthHeader.isPresent() && contentLengthHeader.getAsLong() > maxBytes * 2) {
                closeQuietly(response);
                throw new DownloadException("Direct download Content-Length (" + contentLengthHeader.getAsLong()
                        + ") exceeds maximum limit (" + (maxBytes * 2) + ")");
            }

            String filename = (preferredFilename != null && !preferredFilename.isBlank())
                    ? sanitizeFilename(preferredFilename)
                    : deriveFilename(currentUri.toString(), response);
            filename = ensureFilenameExtension(filename, contentType);
            Path targetFile = resolveUniqueTarget(outputDir, filename, contentType);

            long written = 0;
            try (InputStream in = response.body();
                 OutputStream out = Files.newOutputStream(targetFile)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    written += read;
                    if (written > maxBytes * 2) {
                        throw new DownloadException("Direct download stream exceeded maximum limit");
                    }
                    out.write(buffer, 0, read);
                }
            } catch (IOException e) {
                throw new DownloadException("Failed writing downloaded stream to disk", e);
            }

            if (written == 0) {
                try {
                    Files.deleteIfExists(targetFile);
                } catch (IOException e) {
                    log.warn("Could not delete empty media file: correlationId={} file={}", correlationId, targetFile, e);
                }
                log.warn("Direct media response was empty: correlationId={} host={} status={} contentType={} contentLength={}",
                        correlationId, currentUri.getHost(), response.statusCode(), contentType,
                        contentLengthHeader.isPresent() ? contentLengthHeader.getAsLong() : "unknown");
                throw new DownloadException("Direct media response contained no bytes");
            }

            return targetFile;
        } catch (Exception e) {
            closeQuietly(response);
            throw e;
        }
    }

    private Path resolveUniqueTarget(Path outputDir, String filename, String contentType) {
        Path normalizedDir = outputDir.normalize();
        Path targetFile = normalizedDir.resolve(filename).normalize();
        if (!targetFile.startsWith(normalizedDir) || targetFile.equals(normalizedDir)) {
            log.warn("Path traversal or invalid filename detected: {} - falling back to safe name", filename);
            filename = "download." + extensionFromMime(contentType);
            targetFile = normalizedDir.resolve(filename).normalize();
        }
        if (!Files.exists(targetFile)) {
            return targetFile;
        }
        int dot = filename.lastIndexOf('.');
        String base = dot >= 0 ? filename.substring(0, dot) : filename;
        String ext = dot >= 0 ? filename.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            Path candidate = normalizedDir.resolve(base + "_" + i + ext).normalize();
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        return normalizedDir.resolve(base + "_" + System.nanoTime() + ext).normalize();
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static void closeQuietly(HttpResponse<InputStream> response) {
        if (response != null && response.body() != null) {
            try {
                response.body().close();
            } catch (Exception ignored) {}
        }
    }

    private String deriveFilename(String url, HttpResponse<?> response) {
        var disposition = response.headers().firstValue("Content-Disposition").orElse("");
        if (disposition.contains("filename=")) {
            int start = disposition.indexOf("filename=") + 9;
            String part = disposition.substring(start).strip();
            if (part.startsWith("\"") && part.length() > 1) {
                int end = part.indexOf('"', 1);
                if (end > 1) return sanitizeFilename(part.substring(1, end));
            } else {
                int semi = part.indexOf(';');
                return sanitizeFilename(semi > 0 ? part.substring(0, semi) : part);
            }
        }

        try {
            var uri = URI.create(url);
            var path = uri.getPath();
            if (path != null && path.contains("/")) {
                var candidate = path.substring(path.lastIndexOf('/') + 1);
                if (!candidate.isBlank() && candidate.contains(".")) {
                    return sanitizeFilename(candidate);
                }
            }
        } catch (Exception ignored) {}

        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String ext = extensionFromMime(contentType);
        return "download." + ext;
    }

    private static String sanitizeFilename(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String ensureFilenameExtension(String filename, String contentType) {
        int dot = filename.lastIndexOf('.');
        if (dot > 0 && dot < filename.length() - 1) {
            return filename;
        }
        return filename + "." + extensionFromMime(contentType);
    }

    private static String getExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "bin";
    }

    private static String extensionFromMime(String mime) {
        if (mime == null) return "bin";
        String lower = mime.toLowerCase(Locale.ROOT);
        if (lower.contains("image/jpeg")) return "jpg";
        if (lower.contains("image/png")) return "png";
        if (lower.contains("image/webp")) return "webp";
        if (lower.contains("image/gif")) return "gif";
        if (lower.contains("video/mp4")) return "mp4";
        if (lower.contains("video/webm")) return "webm";
        if (lower.contains("audio/mpeg") || lower.contains("audio/mp3")) return "mp3";
        if (lower.contains("audio/ogg")) return "ogg";
        if (lower.contains("audio/aac") || lower.contains("audio/mp4")) return "m4a";
        return "bin";
    }
}
