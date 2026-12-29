package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.domain.DownloadJob;
import dev.gdiniz.discorddownloaderbot.domain.DownloadJobRepository;
import dev.gdiniz.discorddownloaderbot.domain.DownloadSource;
import dev.gdiniz.discorddownloaderbot.domain.DownloadSourceRepository;
import dev.gdiniz.discorddownloaderbot.domain.GuildConfig;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.dto.GatewayResponse;
import dev.gdiniz.discorddownloaderbot.dto.LiveContentException;
import dev.gdiniz.discorddownloaderbot.kafka.ResponseProducer;
import dev.gdiniz.discorddownloaderbot.util.MetadataUtils;
import dev.gdiniz.discorddownloaderbot.util.PostCaptionFormatter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.trace.Span;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class DownloadOrchestrator implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DownloadOrchestrator.class);
    private static final long SOURCE_CACHE_TTL_MS = Duration.ofMinutes(5).toMillis();

    static final String MSG_IN_PROGRESS = "⏳ Download em andamento...";
    static final String MSG_INVALID_URL = "❌ Link inválido. Envie um link público começando com http:// ou https://.";
    static final String MSG_LIVE = "❌ Lives não são suportadas. Envie o link de novo quando a transmissão terminar e o vídeo estiver disponível.";
    static final String MSG_UNAVAILABLE = "❌ O conteúdo não está disponível (privado, removido ou link não suportado).";
    static final String MSG_BLOCKED = "❌ A plataforma limitou o acesso no momento (rate limit ou login exigido). Tente novamente mais tarde.";
    static final String MSG_FORBIDDEN = "❌ A plataforma recusou o download deste conteúdo (erro 403). Tente novamente em alguns minutos.";
    static final String MSG_GENERIC_FAILURE = "❌ Não foi possível baixar o conteúdo. Verifique se o link é válido e tente novamente.";
    static final String MSG_UNEXPECTED = "❌ Ocorreu um erro inesperado ao processar o download. Tente novamente em instantes.";

    private record CachedSource(Optional<DownloadSource> source, long loadedAt) {}

    private final CobaltService cobaltService;
    private final DirectMediaDownloadService directDownloadService;
    private final FfmpegService ffmpegService;
    private final S3UploadService s3UploadService;
    private final DownloadSourceRepository sourceRepository;
    private final DownloadJobRepository jobRepository;
    private final GuildConfigCache guildConfigCache;
    private final ResponseProducer responseProducer;
    private final DownloaderProperties properties;
    private final MeterRegistry meterRegistry;
    private final UrlPolicy urlPolicy;
    private final YtDlpService ytDlpService;
    private final ScheduledExecutorService timeoutScheduler =
            Executors.newScheduledThreadPool(1, Thread.ofVirtual().name("download-timeout-", 0).factory());

    private final Map<String, CachedSource> sourceCache = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final ReentrantLock drainLock = new ReentrantLock();
    private final Condition drainedCondition = drainLock.newCondition();

    private static final Set<String> KNOWN_HOST_DOMAINS = Set.of(
            "youtube.com", "youtu.be",
            "tiktok.com",
            "instagram.com",
            "twitter.com", "x.com",
            "reddit.com", "redd.it",
            "facebook.com", "fb.watch",
            "twitch.tv",
            "pinterest.com",
            "threads.net",
            "bluesky.app", "bsky.app"
    );

    static String normalizeMetricHost(String host) {
        if (host == null || host.isBlank() || "unknown".equalsIgnoreCase(host)) {
            return "unknown";
        }
        for (String known : KNOWN_HOST_DOMAINS) {
            if (host.equals(known) || host.endsWith("." + known)) {
                return known;
            }
        }
        return "other";
    }

    @Autowired
    public DownloadOrchestrator(CobaltService cobaltService,
                                DirectMediaDownloadService directDownloadService,
                                FfmpegService ffmpegService,
                                S3UploadService s3UploadService,
                                DownloadSourceRepository sourceRepository,
                                DownloadJobRepository jobRepository,
                                GuildConfigCache guildConfigCache,
                                ResponseProducer responseProducer,
                                DownloaderProperties properties,
                                MeterRegistry meterRegistry,
                                UrlPolicy urlPolicy,
                                YtDlpService ytDlpService) {
        this.cobaltService = cobaltService;
        this.directDownloadService = directDownloadService;
        this.ffmpegService = ffmpegService;
        this.s3UploadService = s3UploadService;
        this.sourceRepository = sourceRepository;
        this.jobRepository = jobRepository;
        this.guildConfigCache = guildConfigCache;
        this.responseProducer = responseProducer;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.urlPolicy = urlPolicy;
        this.ytDlpService = ytDlpService;
        meterRegistry.gauge("downloader.job.in_flight", inFlight);
    }

    public DownloadOrchestrator(CobaltService cobaltService,
                                DirectMediaDownloadService directDownloadService,
                                FfmpegService ffmpegService,
                                S3UploadService s3UploadService,
                                DownloadSourceRepository sourceRepository,
                                DownloadJobRepository jobRepository,
                                GuildConfigCache guildConfigCache,
                                ResponseProducer responseProducer,
                                DownloaderProperties properties,
                                MeterRegistry meterRegistry,
                                UrlPolicy urlPolicy) {
        this(cobaltService, directDownloadService, ffmpegService, s3UploadService, sourceRepository,
                jobRepository, guildConfigCache, responseProducer, properties, meterRegistry, urlPolicy, null);
    }

    public DownloadOrchestrator(FfmpegService ffmpegService,
                                S3UploadService s3UploadService,
                                DownloadSourceRepository sourceRepository,
                                DownloadJobRepository jobRepository,
                                GuildConfigCache guildConfigCache,
                                ResponseProducer responseProducer,
                                DownloaderProperties properties,
                                MeterRegistry meterRegistry,
                                UrlPolicy urlPolicy) {
        this(new CobaltService(properties, new DirectMediaDownloadService(properties, urlPolicy)),
                new DirectMediaDownloadService(properties, urlPolicy),
                ffmpegService,
                s3UploadService,
                sourceRepository,
                jobRepository,
                guildConfigCache,
                responseProducer,
                properties,
                meterRegistry,
                urlPolicy);
    }

    @PostConstruct
    public void init() {
        cleanOrphanedTempDirs();
    }

    @Override
    public void destroy() {
        long timeoutMillis = TimeUnit.SECONDS.toMillis(properties.processingTimeoutSeconds() + 5L);
        long nanosTimeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        drainLock.lock();
        try {
            while (inFlight.get() > 0 && nanosTimeout > 0) {
                log.info("Waiting for {} in-flight download(s) before shutdown", inFlight.get());
                nanosTimeout = drainedCondition.awaitNanos(nanosTimeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            drainLock.unlock();
        }
        timeoutScheduler.shutdownNow();
    }

    int inFlight() {
        return inFlight.get();
    }

    public void process(DownloadRequest request) {
        inFlight.incrementAndGet();
        try {
            doProcess(request);
        } finally {
            if (inFlight.decrementAndGet() == 0) {
                drainLock.lock();
                try {
                    drainedCondition.signalAll();
                } finally {
                    drainLock.unlock();
                }
            }
        }
    }

    private void doProcess(DownloadRequest request) {
        var host = extractHost(request.url());
        var metricHost = normalizeMetricHost(host);
        boolean isInteraction = request.interactionToken() != null;

        var rejection = urlPolicy.rejectionReason(request.url());
        if (rejection.isPresent()) {
            log.warn("Rejected download url: correlationId={} reason={}", request.correlationId(), rejection.get());
            meterRegistry.counter("downloader.job.rejected", "reason", "invalid_url").increment();
            responseProducer.send(buildReply(request, isInteraction, false, MSG_INVALID_URL, null, null, true));
            return;
        }

        if (alreadyProcessed(request.correlationId())) {
            log.info("Duplicate download event ignored: correlationId={}", request.correlationId());
            meterRegistry.counter("downloader.job.duplicate").increment();
            return;
        }

        var span = Span.current();
        span.setAttribute("discord.correlationId", request.correlationId());
        span.setAttribute("discord.guildId", request.guildId() != null ? request.guildId() : "");
        span.setAttribute("download.sourceHost", host);
        span.setAttribute("download.qualidade", request.qualidade());

        meterRegistry.counter("downloader.job.started",
                "source_host", metricHost, "qualidade", request.qualidade()).increment();

        long startTime = System.currentTimeMillis();
        Path workDir = Path.of(properties.tmpDir(), request.correlationId());

        var replied   = new AtomicBoolean(false);
        var announced = new AtomicBoolean(false);
        var timedOut  = new AtomicBoolean(false);
        var worker    = Thread.currentThread();
        var timeoutTask = timeoutScheduler.schedule(() -> {
            if (timedOut.compareAndSet(false, true)) {
                log.warn("Processing timed out after {}s: correlationId={}",
                        properties.processingTimeoutSeconds(), request.correlationId());
                worker.interrupt();
            }
        }, properties.processingTimeoutSeconds(), TimeUnit.SECONDS);

        DownloadJob job = null;
        try {
            long maxFileBytes = guildConfigCache.get(request.guildId())
                    .map(GuildConfig::getMaxFileSizeBytes)
                    .orElse(properties.discordMaxFileBytes());

            job = jobRepository.save(DownloadJob.create(request.correlationId(), request.guildId(), request.userId(),
                    request.url(), host, request.qualidade()));

            responseProducer.send(isInteraction
                    ? GatewayResponse.deferredReply(request.interactionToken(), request.correlationId(),
                            MSG_IN_PROGRESS, null, null, false)
                    : GatewayResponse.messageReply(request.messageId(), request.channelId(), request.correlationId(),
                            MSG_IN_PROGRESS, null, null, false));
            announced.set(true);

            resolveSource(host);

            job.markDownloading();
            jobRepository.save(job);

            DownloadResult result;
            boolean isDirect = directDownloadService.isDirectMediaUrl(request.url());
            if (isDirect) {
                log.info("Direct media URL detected, taking fast-path: correlationId={} url={}",
                        request.correlationId(), request.url());
                try {
                    result = directDownloadService.download(request, maxFileBytes);
                } catch (Exception directErr) {
                    if (timedOut.get() || directErr instanceof DownloadInterruptedException || directErr instanceof SourceBlockedException) {
                        throw directErr;
                    }
                    if (directErr.getMessage() != null && directErr.getMessage().toLowerCase(java.util.Locale.ROOT).contains("exceed")) {
                        throw directErr;
                    }
                    log.info("Direct fast-path failed, attempting Cobalt: correlationId={} error={}",
                            request.correlationId(), directErr.getMessage());
                    result = cobaltService.execute(request, maxFileBytes);
                }
            } else {
                result = downloadWithFallbacks(request, maxFileBytes, timedOut);
            }

            List<Path> files = (result.allFiles() != null && !result.allFiles().isEmpty())
                    ? result.allFiles()
                    : List.of(result.filePath());

            if (files.size() > 10) {
                log.info("Capping attachments from {} to 10 for Discord message limit: correlationId={}",
                        files.size(), request.correlationId());
                files = files.subList(0, 10);
            }

            List<GatewayResponse.Attachment> attachments = new ArrayList<>();
            List<String> s3Keys = new ArrayList<>();
            long totalActualSize = 0;

            for (int i = 0; i < files.size(); i++) {
                Path fileToUpload = files.get(i);
                if (fileSize(fileToUpload) == 0) {
                    throw new DownloadException("Downloaded file is empty: " + fileToUpload.getFileName());
                }
                boolean image = ffmpegService.isImage(fileToUpload);
                boolean audio = ffmpegService.isAudio(fileToUpload);

                if (!image && !audio && ffmpegService.needsEncode(fileToUpload, request.qualidade())) {
                    job.markEncoding();
                    jobRepository.save(job);
                    fileToUpload = ffmpegService.encode(fileToUpload, request.correlationId());
                }

                long actualSize = fileSize(fileToUpload);
                if (actualSize > maxFileBytes) {
                    Path compressed = null;
                    if (!image && !audio) {
                        log.info("File too large ({}MB), attempting size-targeted compression: correlationId={}",
                                actualSize / 1_048_576, request.correlationId());
                        job.markEncoding();
                        jobRepository.save(job);
                        try {
                            compressed = ffmpegService.encodeToSize(fileToUpload, request.correlationId(), maxFileBytes);
                        } catch (DownloadException e) {
                            if (timedOut.get()) throw e;
                            log.error("Compression failed: correlationId={}", request.correlationId(), e);
                        }
                        if (compressed != null) {
                            long compressedSize = fileSize(compressed);
                            if (compressedSize <= maxFileBytes) {
                                fileToUpload = compressed;
                                actualSize = compressedSize;
                            } else {
                                compressed = null;
                            }
                        }
                    }
                    if (compressed == null) {
                        double mb      = actualSize / 1_048_576.0;
                        double limitMb = maxFileBytes / 1_048_576.0;
                        var msg = "❌ O arquivo tem **%.1f MB** e não foi possível comprimir para o limite de **%.0f MB** deste servidor."
                                .formatted(mb, limitMb);
                        replied.set(true);
                        responseProducer.send(buildReply(request, isInteraction, announced.get(), msg, null, null, true));
                        job.markFailed("File too large after compression: %.1f MB".formatted(mb));
                        jobRepository.save(job);
                        countFailure(metricHost, request, "too_large");
                        return;
                    }
                }

                job.markUploading();
                jobRepository.save(job);
                var s3Key = s3UploadService.upload(fileToUpload, request.guildId(), request.correlationId(), i);
                s3Keys.add(s3Key);
                totalActualSize += actualSize;

                String attachmentUrl = "%s/%s/%s".formatted(
                        properties.s3().endpoint(),
                        properties.s3().bucket(),
                        s3Key);

                attachments.add(new GatewayResponse.Attachment(
                        attachmentUrl,
                        uploadName(result.title(), fileToUpload, i, files.size()),
                        MetadataUtils.truncateSafely(result.title(), 1024)));
            }

            replied.set(true);
            responseProducer.send(buildReply(request, isInteraction, announced.get(),
                    replyContent(result), null, attachments, true));

            job.markDone(totalActualSize, String.join(",", s3Keys));
            jobRepository.save(job);

            long elapsed = System.currentTimeMillis() - startTime;
            meterRegistry.timer("downloader.job.duration", "source_host", metricHost, "qualidade", request.qualidade())
                    .record(elapsed, TimeUnit.MILLISECONDS);
            meterRegistry.counter("downloader.job.completed", "source_host", metricHost, "qualidade", request.qualidade()).increment();
            meterRegistry.summary("downloader.file.size", "source_host", metricHost).record(totalActualSize);

        } catch (Exception e) {
            Thread.interrupted();
            String reason = failureReason(e, timedOut.get());
            if (timedOut.get()) {
                log.warn("Processing timed out: correlationId={}", request.correlationId());
            } else if (e instanceof ContentUnavailableException) {
                log.info("Content unavailable: correlationId={} detail={}", request.correlationId(), e.getMessage());
            } else if (e instanceof SourceBlockedException) {
                log.warn("Source blocked the download: correlationId={} host={} detail={}", request.correlationId(), host, e.getMessage());
            } else {
                log.error("Download failed: correlationId={}", request.correlationId(), e);
            }
            if (replied.compareAndSet(false, true)) {
                responseProducer.send(buildReply(request, isInteraction, announced.get(), failureMessage(e, timedOut.get()), null, null, true));
            }
            if (job != null) {
                try {
                    job.markFailed(timedOut.get() ? "Timeout" : truncate(e.getMessage()));
                    jobRepository.save(job);
                } catch (Exception persistError) {
                    log.error("Failed to persist job failure: correlationId={}", request.correlationId(), persistError);
                }
            }
            countFailure(metricHost, request, reason);
        } finally {
            timeoutTask.cancel(false);
            Thread.interrupted();
            cleanup(workDir);
        }
    }

    private String failureMessage(Exception e, boolean timedOut) {
        if (timedOut) {
            return "⏱ Tempo limite de **%ds** atingido. Tente com um arquivo mais curto."
                    .formatted(properties.processingTimeoutSeconds());
        }
        if (e instanceof LiveContentException) return MSG_LIVE;
        if (e instanceof ContentUnavailableException) return MSG_UNAVAILABLE;
        if (e instanceof SourceBlockedException blocked) return blocked.isForbidden() ? MSG_FORBIDDEN : MSG_BLOCKED;
        if (e instanceof DownloadException) return MSG_GENERIC_FAILURE;
        return MSG_UNEXPECTED;
    }

    private static String failureReason(Exception e, boolean timedOut) {
        if (timedOut) return "Timeout";
        if (e instanceof LiveContentException) return "Live";
        if (e instanceof ContentUnavailableException) return "ContentUnavailable";
        if (e instanceof SourceBlockedException) return "SourceBlocked";
        return e.getClass().getSimpleName();
    }

    private void countFailure(String metricHost, DownloadRequest request, String reason) {
        meterRegistry.counter("downloader.job.failed", "source_host", metricHost,
                "qualidade", request.qualidade(), "reason", reason).increment();
    }

    private boolean alreadyProcessed(String correlationId) {
        try {
            return jobRepository.existsByCorrelationId(correlationId);
        } catch (Exception e) {
            log.warn("Could not check for duplicate job: correlationId={}", correlationId, e);
            return false;
        }
    }

    private static String truncate(String message) {
        if (message == null) return null;
        return message.length() > 2000 ? message.substring(0, 2000) : message;
    }

    static String replyContent(DownloadResult result) {
        String caption = PostCaptionFormatter.format(result.text());
        if (caption != null) {
            return caption;
        }
        return MetadataUtils.truncateWithEllipsis(result.title(), 2000);
    }

    private static String uploadName(String title, Path file, int index, int totalFiles) {
        var name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        var ext = dot >= 0 ? name.substring(dot) : "";
        var fallback = dot >= 0 ? name.substring(0, dot) : name;
        var base = sanitizeFileName(title, fallback.isBlank() ? "download" : fallback);
        if (totalFiles > 1) {
            return "%s_%d%s".formatted(base, index + 1, ext);
        }
        return base + ext;
    }

    /**
     * Cobalt first (fast, no local processing), then yt-dlp (thousands of sites), then a plain
     * HTTP download for links that point straight at a media file. When everything fails the
     * most specific error wins, so the user hears "private/removed" or "blocked" instead of
     * an exit code.
     */
    private DownloadResult downloadWithFallbacks(DownloadRequest request, long maxFileBytes, AtomicBoolean timedOut) {
        List<DownloadException> failures = new ArrayList<>();
        DownloadResult result = null;
        try {
            result = cobaltService.execute(request, maxFileBytes);
        } catch (DownloadException cobaltErr) {
            rethrowIfAborted(cobaltErr, timedOut);
            failures.add(cobaltErr);
            log.info("Cobalt failed: correlationId={} error={}", request.correlationId(), cobaltErr.getMessage());
        }

        if (result != null && isVideoOnlyInstagramUrl(request.url()) && isImageOnly(result)) {
            // When Instagram refuses Cobalt's API calls it falls back to the embed page,
            // which only exposes the cover image of a reel. Try yt-dlp for the real video.
            log.warn("Cobalt returned only an image for an Instagram reel, trying yt-dlp: correlationId={}",
                    request.correlationId());
            DownloadResult video = tryYtDlp(request, maxFileBytes, timedOut, failures);
            if (video == null) {
                return result;
            }
            return video.text() != null ? video : video.withText(result.text());
        }
        if (result != null) {
            return result;
        }

        result = tryYtDlp(request, maxFileBytes, timedOut, failures);
        if (result != null) {
            return result;
        }

        try {
            log.info("Attempting direct download fallback: correlationId={}", request.correlationId());
            result = directDownloadService.download(request, maxFileBytes);
            if (result != null) {
                return result;
            }
        } catch (DownloadException directErr) {
            rethrowIfAborted(directErr, timedOut);
            failures.add(directErr);
        } catch (Exception directErr) {
            failures.add(new DownloadException(String.valueOf(directErr.getMessage()), directErr));
        }

        log.error("All downloaders failed: correlationId={} errors={}", request.correlationId(),
                failures.stream().map(Throwable::getMessage).toList());
        throw mostSpecific(failures);
    }

    private DownloadResult tryYtDlp(DownloadRequest request, long maxFileBytes, AtomicBoolean timedOut,
                                    List<DownloadException> failures) {
        if (ytDlpService == null || !ytDlpService.supportsUrl(request.url())) {
            return null;
        }
        try {
            return ytDlpService.execute(request, maxFileBytes);
        } catch (DownloadException ytDlpErr) {
            rethrowIfAborted(ytDlpErr, timedOut);
            failures.add(ytDlpErr);
            log.info("yt-dlp failed: correlationId={} error={}", request.correlationId(), ytDlpErr.getMessage());
            return null;
        }
    }

    private static void rethrowIfAborted(DownloadException e, AtomicBoolean timedOut) {
        if (timedOut.get() || e instanceof DownloadInterruptedException || e instanceof LiveContentException) {
            throw e;
        }
        String message = e.getMessage();
        if (message != null && message.toLowerCase(java.util.Locale.ROOT).contains("maximum limit")) {
            throw e; // too large: the other downloaders would fetch the same file
        }
    }

    private static DownloadException mostSpecific(List<DownloadException> failures) {
        if (failures.isEmpty()) {
            return new DownloadException("No downloader could handle this link");
        }
        return failures.stream().filter(LiveContentException.class::isInstance).findFirst()
                .or(() -> failures.stream().filter(ContentUnavailableException.class::isInstance).findFirst())
                .or(() -> failures.stream().filter(SourceBlockedException.class::isInstance).findFirst())
                .orElse(failures.getFirst());
    }

    private static final Set<String> IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "heic", "avif", "gif");

    /** Reel/TV links are always videos on Instagram; /p/ links may legitimately be photos. */
    static boolean isVideoOnlyInstagramUrl(String url) {
        if (!YtDlpService.isInstagramUrl(url)) return false;
        try {
            String path = URI.create(url).getPath();
            return path != null && (path.startsWith("/reel/") || path.startsWith("/reels/") || path.startsWith("/tv/"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isImageOnly(DownloadResult result) {
        List<Path> files = (result.allFiles() != null && !result.allFiles().isEmpty())
                ? result.allFiles()
                : List.of(result.filePath());
        return files.stream().allMatch(file -> {
            String name = file.getFileName().toString();
            int dot = name.lastIndexOf('.');
            return dot >= 0 && IMAGE_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
        });
    }

    private static String sanitizeFileName(String title, String fallback) {
        return MetadataUtils.sanitizeFileName(title, fallback);
    }

    private GatewayResponse buildReply(DownloadRequest request, boolean isInteraction, boolean announced,
                                       String content, List<GatewayResponse.Embed> embeds,
                                       List<GatewayResponse.Attachment> attachments, Boolean finished) {
        if (isInteraction) {
            return GatewayResponse.deferredReply(request.interactionToken(), request.correlationId(), content, embeds, attachments, finished);
        }
        if (!announced) {
            return GatewayResponse.messageReply(request.messageId(), request.channelId(), request.correlationId(), content, embeds, attachments, finished);
        }
        return GatewayResponse.updateMessage(request.messageId(), request.channelId(), request.correlationId(), content, embeds, attachments, finished);
    }

    private long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw new DownloadException("Failed to read file size: " + path, e);
        }
    }

    private DownloadSource resolveSource(String host) {
        if (host == null || host.isBlank()) {
            return DownloadSource.generic("unknown");
        }
        long now = System.currentTimeMillis();
        var cached = sourceCache.get(host);
        if (cached == null || now - cached.loadedAt() > SOURCE_CACHE_TTL_MS) {
            cached = new CachedSource(sourceRepository.findByHostAndEnabledTrue(host), now);
            sourceCache.put(host, cached);
        }
        return cached.source().orElseGet(() -> {
            log.warn("No configured source for host '{}' — using generic fallback", host);
            return DownloadSource.generic(host);
        });
    }

    static String extractHost(String url) {
        try {
            var uri = URI.create(url);
            String host = uri.getHost();
            if (host == null) return "unknown";
            host = host.toLowerCase(java.util.Locale.ROOT);
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private void cleanOrphanedTempDirs() {
        var tmp = Path.of(properties.tmpDir());
        if (!Files.exists(tmp)) return;
        try (var stream = Files.list(tmp)) {
            stream.filter(Files::isDirectory).forEach(this::cleanup);
            log.info("Cleaned orphaned temporary download directories from: {}", tmp);
        } catch (Exception e) {
            log.warn("Could not clean orphaned temp directories: {}", e.getMessage());
        }
    }

    private void cleanup(Path dir) {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
        } catch (IOException e) {
            log.warn("Failed to clean up temp dir: {}", dir, e);
        }
    }
}
