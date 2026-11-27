package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.util.ProcessRunner;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;

@Service
public class YtDlpService {

    private static final Logger log = LoggerFactory.getLogger(YtDlpService.class);
    private static final Set<String> YOUTUBE_HOSTS = Set.of("youtube.com", "youtu.be");
    private static final Set<String> MEDIA_EXTENSIONS = Set.of("mp4", "m4v", "mkv", "webm", "mov", "avi", "mp3", "m4a", "opus");

    private final DownloaderProperties properties;
    private final String binaryPath;
    private final String cookiesPath;
    private final String providerUrl;
    private final String proxyUrl;

    public YtDlpService(DownloaderProperties properties,
                       @Value("${downloader.ytdlp-path:/opt/yt-dlp/bin/yt-dlp}") String binaryPath,
                       @Value("${downloader.ytdlp-cookies-path:/app/cookies-secret/cookies.txt}") String cookiesPath,
                       @Value("${downloader.ytdlp-provider-url:http://127.0.0.1:4416}") String providerUrl,
                       @Value("${downloader.ytdlp-proxy-url:}") String proxyUrl) {
        this.properties = properties;
        this.binaryPath = binaryPath;
        this.cookiesPath = cookiesPath;
        this.providerUrl = providerUrl;
        this.proxyUrl = proxyUrl;
    }

    public boolean supportsUrl(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return YOUTUBE_HOSTS.contains(host) || host.endsWith(".youtube.com");
        } catch (Exception ignored) {
            return false;
        }
    }

    @CircuitBreaker(name = "ytDlp", fallbackMethod = "ytDlpFallback")
    @Retry(name = "ytDlpRetry")
    @Bulkhead(name = "ytDlpBulkhead")
    public DownloadResult execute(DownloadRequest request, long maxBytes) throws DownloadException {
        if (Thread.currentThread().isInterrupted()) {
            throw new DownloadInterruptedException("yt-dlp skipped — processing timed out", null);
        }

        Path outputDir = Path.of(properties.tmpDir(), request.correlationId());
        Path writableCookies = outputDir.resolve("yt-dlp-cookies.txt");
        try {
            Files.createDirectories(outputDir);
            Path sourceCookies = Path.of(cookiesPath);
            if (Files.isRegularFile(sourceCookies)) {
                Files.copy(sourceCookies, writableCookies, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new DownloadException("Failed to prepare yt-dlp working directory", e);
        }

        List<String> command = buildCommand(request, maxBytes, outputDir,
                Files.isRegularFile(writableCookies) ? writableCookies : null);
        ProcessRunner.Result processResult;
        try {
            processResult = ProcessRunner.run(command,
                    Duration.ofSeconds(Math.max(1, properties.processingTimeoutSeconds())), 50, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("yt-dlp interrupted", e);
        } catch (TimeoutException e) {
            throw new DownloadInterruptedException("yt-dlp timed out", e);
        } catch (IOException e) {
            throw new DownloadException("yt-dlp execution failed", e);
        }

        if (!processResult.succeeded()) {
            log.warn("yt-dlp failed: correlationId={} exitCode={}", request.correlationId(), processResult.exitCode());
            throw new DownloadException("yt-dlp exited with code " + processResult.exitCode());
        }

        Path downloaded = findDownloadedFile(outputDir, writableCookies);
        if (downloaded == null) {
            throw new DownloadException("yt-dlp completed without producing a media file");
        }

        long size;
        try {
            size = Files.size(downloaded);
        } catch (IOException e) {
            throw new DownloadException("Failed to read yt-dlp output size", e);
        }
        if (size <= 0) {
            try {
                Files.deleteIfExists(downloaded);
            } catch (IOException ignored) {}
            throw new DownloadException("yt-dlp produced an empty media file");
        }

        String filename = downloaded.getFileName().toString();
        int dot = filename.lastIndexOf('.');
        String extension = dot >= 0 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "mp4";
        String title = dot > 0 ? filename.substring(0, dot) : filename;

        log.info("yt-dlp download completed: correlationId={} size={}", request.correlationId(), size);
        return new DownloadResult(downloaded, title, size, extension, List.of(downloaded));
    }

    List<String> buildCommand(DownloadRequest request, long maxBytes, Path outputDir, Path writableCookies) {
        var command = new ArrayList<String>();
        command.add(binaryPath);
        command.add("--no-playlist");
        command.add("--no-progress");
        command.add("--no-warnings");
        command.add("--no-part");
        command.add("--js-runtimes");
        command.add("node");
        command.add("--extractor-args");
        command.add("youtubepot-bgutilhttp:base_url=" + providerUrl);
        command.add("--format");
        command.add(formatSelector(request.qualidade()));
        command.add("--merge-output-format");
        command.add("mp4");
        command.add("--max-filesize");
        command.add(maxFileSize(maxBytes));
        command.add("--cache-dir");
        command.add(outputDir.resolve(".yt-dlp-cache").toString());
        if (writableCookies != null) {
            command.add("--cookies");
            command.add(writableCookies.toString());
        }
        if (proxyUrl != null && !proxyUrl.isBlank()) {
            command.add("--proxy");
            command.add(proxyUrl);
        }
        command.add("--output");
        command.add(outputDir.resolve("%(title).80s-%(id)s.%(ext)s").toString());
        command.add(request.url());
        return command;
    }

    static String formatSelector(String quality) {
        int height = switch (quality == null ? "" : quality.strip().toLowerCase(Locale.ROOT)) {
            case "4320", "4320p" -> 4320;
            case "2160", "2160p" -> 2160;
            case "1440", "1440p" -> 1440;
            case "720", "720p" -> 720;
            case "480", "480p" -> 480;
            case "360", "360p" -> 360;
            case "240", "240p" -> 240;
            case "144", "144p" -> 144;
            default -> 1080;
        };
        return "bv*[ext=mp4][height<=" + height + "]+ba[ext=m4a]/b[ext=mp4][height<="
                + height + "]/best[height<=" + height + "]";
    }

    private static String maxFileSize(long bytes) {
        long mb = Math.max(1, bytes / 1_000_000L);
        return mb + "M";
    }

    private static Path findDownloadedFile(Path outputDir, Path writableCookies) {
        try (var files = Files.list(outputDir)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> writableCookies == null || !path.equals(writableCookies))
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .filter(path -> !path.getFileName().toString().endsWith(".part"))
                    .filter(path -> MEDIA_EXTENSIONS.contains(extension(path)))
                    .max(Comparator.comparingLong(path -> path.toFile().lastModified()))
                    .orElse(null);
        } catch (IOException e) {
            throw new DownloadException("Failed to inspect yt-dlp output directory", e);
        }
    }

    private static String extension(Path path) {
        String filename = path.getFileName().toString();
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    @SuppressWarnings("unused")
    private DownloadResult ytDlpFallback(DownloadRequest request, long maxBytes, Throwable t) {
        if (t instanceof DownloadException de) throw de;
        log.error("yt-dlp circuit breaker open or bulkhead full: correlationId={}", request.correlationId(), t);
        throw new DownloadException("yt-dlp service temporarily unavailable", t);
    }
}
