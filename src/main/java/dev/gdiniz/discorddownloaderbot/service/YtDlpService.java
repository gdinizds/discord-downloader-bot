package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.dto.LiveContentException;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@Service
public class YtDlpService {

    private static final Logger log = LoggerFactory.getLogger(YtDlpService.class);
    private static final String INSTAGRAM_HOST = "instagram.com";
    private static final Set<String> YOUTUBE_HOSTS = Set.of("youtube.com", "youtu.be", "youtube-nocookie.com");
    static final int YOUTUBE_ANONYMOUS_ATTEMPTS = 3;
    /** Player for embeds: still served (with a PO token) when YouTube distrusts the server's IP. */
    static final String YOUTUBE_EMBEDDED_CLIENT = "web_embedded";
    private static final String BOT_CHECK_MARKER = "not a bot";
    private static final String FORBIDDEN_MARKER = "http error 403";
    /** Best video+audio, or the best single file; the quality limit is applied by {@link #formatSort}. */
    static final String FORMAT = "bv*+ba/b";
    /**
     * Known-site extractors only: the generic extractor would scrape arbitrary pages and follow
     * whatever URLs they embed, bypassing the URL policy. Direct media links go through
     * DirectMediaDownloadService instead.
     */
    static final String EXTRACTORS = "default,-generic";
    static final String NOT_LIVE_FILTER =
            "!is_live & live_status!=?is_live & live_status!=?is_upcoming & live_status!=?post_live";

    private static final List<String> LIVE_MARKERS = List.of(
            "does not pass filter",
            "live event will begin",
            "this live event",
            "premieres in",
            "is_live"
    );

    private static final List<String> UNAVAILABLE_MARKERS = List.of(
            "unsupported url",
            "no suitable extractor",
            "no video",
            "no media",
            "video unavailable",
            "this video is unavailable",
            "is not available",
            "has been removed",
            "private video",
            "this post is private",
            "content is not available",
            "does not exist",
            "http error 404",
            "http error 410"
    );
    private static final List<String> BLOCKED_MARKERS = List.of(
            "http error 401",
            "http error 403",
            "http error 429",
            "rate-limit",
            "rate limit",
            "login required",
            "requires login",
            "log in",
            "sign in to confirm",
            "use --cookies",
            "cookies"
    );
    private static final List<String> LOGIN_MARKERS = List.of(
            "sign in",
            "log in",
            "login required",
            "requires login",
            "use --cookies",
            "age-restricted",
            "members-only",
            "join this channel"
    );
    private static final Set<String> MEDIA_EXTENSIONS = Set.of("mp4", "m4v", "mkv", "webm", "mov", "avi", "mp3", "m4a", "opus");

    private final DownloaderProperties properties;
    private final String binaryPath;
    private final YtDlpCookieJar cookieJar;
    private final String providerUrl;
    private final String proxyUrl;
    Duration youtubeRetryDelay = Duration.ofSeconds(1);

    public YtDlpService(DownloaderProperties properties,
                       @Value("${downloader.ytdlp-path:/opt/yt-dlp/bin/yt-dlp}") String binaryPath,
                       @Value("${downloader.ytdlp-cookies-path:/app/cookies-secret/cookies.txt}") String cookiesPath,
                       @Value("${downloader.ytdlp-provider-url:http://127.0.0.1:4416}") String providerUrl,
                       @Value("${downloader.ytdlp-proxy-url:}") String proxyUrl,
                       @Value("${downloader.ytdlp-cookie-jar-path:/tmp/yt-dlp-cookies/cookies.txt}") String cookieJarPath) {
        this.properties = properties;
        this.binaryPath = binaryPath;
        this.cookieJar = new YtDlpCookieJar(Path.of(cookiesPath), Path.of(cookieJarPath));
        this.providerUrl = providerUrl;
        this.proxyUrl = proxyUrl;
    }

    /** yt-dlp is the fallback for every http(s) link; its own extractors decide what they can handle. */
    public boolean supportsUrl(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isInstagramUrl(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null && isInstagramHost(host.toLowerCase(Locale.ROOT));
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isYoutubeUrl(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return YOUTUBE_HOSTS.stream().anyMatch(known -> lower.equals(known) || lower.endsWith("." + known));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isInstagramHost(String host) {
        return host.equals(INSTAGRAM_HOST) || host.endsWith("." + INSTAGRAM_HOST);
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
        } catch (IOException e) {
            throw new DownloadException("Failed to prepare yt-dlp working directory", e);
        }

        long deadline = System.nanoTime()
                + Duration.ofSeconds(Math.max(1, properties.processingTimeoutSeconds())).toNanos();
        ProcessRunner.Result processResult;
        if (isYoutubeUrl(request.url())) {
            processResult = runYoutube(request, maxBytes, outputDir, writableCookies, deadline);
        } else {
            // Instagram: Cobalt is the only client that uses the logged-in session (it tries
            // anonymously first and keeps the rotated cookies). The same session showing up from a
            // second client with another fingerprint is what makes Instagram invalidate it, so
            // yt-dlp always goes in anonymously there.
            YtDlpCookieJar.Lease cookies = isInstagramUrl(request.url()) ? null : checkoutCookies(writableCookies);
            processResult = run(request, maxBytes, outputDir, cookies, deadline);
        }
        if (!processResult.succeeded()) {
            throw failure(processResult);
        }

        if (isLiveOutput(processResult.output())) {
            log.info("yt-dlp skipped a live stream: correlationId={}", request.correlationId());
            throw new LiveContentException("yt-dlp skipped a live stream");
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

    /**
     * YouTube works better without an account: stale cookies make it answer 403 for videos anyone
     * can watch. So go in anonymously, repeat on 403 (it is often transient), and use the cookies
     * only when the video asks for a login. A "confirm you're not a bot" is about the IP rather than
     * the video, so the embedded player gets a try before the account does.
     */
    private ProcessRunner.Result runYoutube(DownloadRequest request, long maxBytes, Path outputDir,
                                            Path writableCookies, long deadline) {
        Set<Path> existing = listFiles(outputDir);
        ProcessRunner.Result result = run(request, maxBytes, outputDir, null, deadline);
        for (int attempt = 2; attempt <= YOUTUBE_ANONYMOUS_ATTEMPTS && isForbidden(result); attempt++) {
            pause(youtubeRetryDelay);
            deleteNewFiles(outputDir, existing);
            log.info("Retrying YouTube after a 403: correlationId={} attempt={}", request.correlationId(), attempt);
            result = run(request, maxBytes, outputDir, null, deadline);
        }
        if (result.succeeded() || !requiresLogin(lastErrorLine(result.output()))) {
            return result;
        }

        if (isBotCheck(lastErrorLine(result.output()))) {
            deleteNewFiles(outputDir, existing);
            log.info("YouTube bot check, retrying with the embedded player: correlationId={}", request.correlationId());
            ProcessRunner.Result embedded = run(request, maxBytes, outputDir, null, YOUTUBE_EMBEDDED_CLIENT, deadline);
            if (embedded.succeeded()) {
                return embedded;
            }
        }

        YtDlpCookieJar.Lease cookies = checkoutCookies(writableCookies);
        if (cookies == null) {
            return result;
        }
        deleteNewFiles(outputDir, existing, writableCookies);
        log.info("YouTube asked for a login, retrying with cookies: correlationId={}", request.correlationId());
        ProcessRunner.Result withCookies = run(request, maxBytes, outputDir, cookies, deadline);
        // With a dead session the second error is a side effect; the login request is the real reason.
        return !withCookies.succeeded() && hasInvalidCookies(withCookies.output()) ? result : withCookies;
    }

    private YtDlpCookieJar.Lease checkoutCookies(Path writableCookies) {
        try {
            return cookieJar.checkout(writableCookies);
        } catch (IOException e) {
            throw new DownloadException("Failed to prepare yt-dlp working directory", e);
        }
    }

    private ProcessRunner.Result run(DownloadRequest request, long maxBytes, Path outputDir,
                                     YtDlpCookieJar.Lease cookies, long deadline) {
        return run(request, maxBytes, outputDir, cookies, null, deadline);
    }

    private ProcessRunner.Result run(DownloadRequest request, long maxBytes, Path outputDir,
                                     YtDlpCookieJar.Lease cookies, String youtubeClient, long deadline) {
        List<String> command = buildCommand(request, maxBytes, outputDir,
                cookies != null ? cookies.file() : null, youtubeClient);
        ProcessRunner.Result result;
        try {
            Duration remaining = Duration.ofNanos(Math.max(1_000_000L, deadline - System.nanoTime()));
            result = ProcessRunner.run(command, remaining, 50, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("yt-dlp interrupted", e);
        } catch (TimeoutException e) {
            throw new DownloadInterruptedException("yt-dlp timed out", e);
        } catch (IOException e) {
            throw new DownloadException("yt-dlp execution failed", e);
        }

        if (cookies != null && hasInvalidCookies(result.output())) {
            log.warn("Cookies are no longer valid, renew them in Vault: correlationId={} url={}",
                    request.correlationId(), request.url());
        }
        if (result.succeeded()) {
            cookieJar.commit(cookies);
        } else {
            log.warn("yt-dlp failed: correlationId={} exitCode={} cookies={} error={}", request.correlationId(),
                    result.exitCode(), cookies != null, lastErrorLine(result.output()));
        }
        return result;
    }

    private static DownloadException failure(ProcessRunner.Result result) {
        return classifyFailure(result.exitCode(), lastErrorLine(result.output()));
    }

    private static boolean isForbidden(ProcessRunner.Result result) {
        return !result.succeeded()
                && lastErrorLine(result.output()).toLowerCase(Locale.ROOT).contains(FORBIDDEN_MARKER);
    }

    static boolean requiresLogin(String error) {
        String lower = error.toLowerCase(Locale.ROOT);
        return LOGIN_MARKERS.stream().anyMatch(lower::contains);
    }

    static boolean isBotCheck(String error) {
        return error.toLowerCase(Locale.ROOT).contains(BOT_CHECK_MARKER);
    }

    static boolean hasInvalidCookies(String output) {
        return output != null && output.toLowerCase(Locale.ROOT).contains("cookies are no longer valid");
    }

    private static void pause(Duration delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("yt-dlp interrupted", e);
        }
    }

    private static Set<Path> listFiles(Path dir) {
        try (var files = Files.list(dir)) {
            return files.filter(Files::isRegularFile).collect(Collectors.toSet());
        } catch (IOException e) {
            throw new DownloadException("Failed to inspect yt-dlp output directory", e);
        }
    }

    /** With --no-part, a failed run leaves truncated media under its final name. */
    private static void deleteNewFiles(Path dir, Set<Path> existing, Path... keep) {
        for (Path file : listFiles(dir)) {
            if (existing.contains(file) || List.of(keep).contains(file)) continue;
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new DownloadException("Failed to clean up a failed yt-dlp run", e);
            }
        }
    }

    List<String> buildCommand(DownloadRequest request, long maxBytes, Path outputDir, Path writableCookies) {
        return buildCommand(request, maxBytes, outputDir, writableCookies, null);
    }

    private List<String> buildCommand(DownloadRequest request, long maxBytes, Path outputDir, Path writableCookies,
                                      String youtubeClient) {
        var command = new ArrayList<String>();
        command.add(binaryPath);
        command.add("--no-playlist");
        command.add("--no-progress");
        if (writableCookies == null) {
            command.add("--no-warnings"); // kept with cookies: that is how yt-dlp reports a dead session
        }
        command.add("--no-part");
        command.add("--js-runtimes");
        command.add("node");
        command.add("--extractor-args");
        command.add("youtubepot-bgutilhttp:base_url=" + providerUrl);
        if (youtubeClient != null) {
            command.add("--extractor-args");
            command.add("youtube:player_client=" + youtubeClient);
        }
        command.add("--use-extractors");
        command.add(EXTRACTORS);
        command.add("--match-filter");
        command.add(NOT_LIVE_FILTER);
        command.add("--format");
        command.add(FORMAT);
        command.add("--format-sort");
        command.add(formatSort(request.qualidade()));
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

    /**
     * Prefers the highest resolution up to the requested one, then Discord-friendly codecs.
     * {@code res} is the smaller dimension, so vertical videos (Shorts, Reels, TikTok) are
     * limited correctly; formats without size metadata are still eligible.
     */
    static String formatSort(String quality) {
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
        return "res:" + height + ",vcodec:h264,acodec:aac,ext:mp4:m4a";
    }

    static String lastErrorLine(String output) {
        if (output == null || output.isBlank()) return "";
        String[] lines = output.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (lines[i].startsWith("ERROR:")) return lines[i].strip();
        }
        return lines[lines.length - 1].strip();
    }

    static DownloadException classifyFailure(int exitCode, String error) {
        String message = "yt-dlp exited with code " + exitCode + (error.isBlank() ? "" : ": " + error);
        String lower = error.toLowerCase(Locale.ROOT);
        if (LIVE_MARKERS.stream().anyMatch(lower::contains)) {
            return new LiveContentException(message);
        }
        if (UNAVAILABLE_MARKERS.stream().anyMatch(lower::contains)) {
            return new ContentUnavailableException(message);
        }
        if (BLOCKED_MARKERS.stream().anyMatch(lower::contains)) {
            return new SourceBlockedException(message, lower.contains(FORBIDDEN_MARKER));
        }
        return new DownloadException(message);
    }

    static boolean isLiveOutput(String output) {
        return output != null && output.toLowerCase(Locale.ROOT).contains("does not pass filter");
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
