package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.util.ProcessRunner;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

@Service
public class FfmpegService {

    private static final Logger log = LoggerFactory.getLogger(FfmpegService.class);
    private static final int MAX_LOG_LINES = 50;

    private static final long MIN_VIDEO_BITRATE_BPS = 150_000;
    private static final long AUDIO_BITRATE_BPS     = 128_000;
    private static final Duration PROBE_TIMEOUT     = Duration.ofSeconds(15);

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "bmp", "tiff", "svg"
    );
    private static final Set<String> AUDIO_EXTENSIONS = Set.of(
            "mp3", "m4a", "ogg", "opus", "wav", "flac", "aac", "wma", "aiff"
    );
    private static final Set<String> DISCORD_AUDIO_CODECS = Set.of("aac", "mp3");

    static final String LIBX264 = "libx264";
    static final String NVENC = "h264_nvenc";
    static final int DEFAULT_NVENC_CQ = 28;
    static final int DEFAULT_NVENC_MIN_SIZE_KBPS = 1000;
    static final int REFERENCE_HEIGHT = 1080;

    public record MediaInfo(String videoCodec, String audioCodec) {
        public boolean hasVideo() {
            return videoCodec != null;
        }

        public boolean hasAudio() {
            return audioCodec != null;
        }
    }

    private final DownloaderProperties properties;
    private final MeterRegistry meterRegistry;
    private final boolean nvencEnabled;
    private final int nvencCq;
    private final long nvencMinSizeBitrateBps;

    public FfmpegService(DownloaderProperties properties) {
        this(properties, new SimpleMeterRegistry(), LIBX264, DEFAULT_NVENC_CQ, DEFAULT_NVENC_MIN_SIZE_KBPS);
    }

    public FfmpegService(DownloaderProperties properties, MeterRegistry meterRegistry, String encoder, int nvencCq) {
        this(properties, meterRegistry, encoder, nvencCq, DEFAULT_NVENC_MIN_SIZE_KBPS);
    }

    @Autowired
    public FfmpegService(DownloaderProperties properties,
                         MeterRegistry meterRegistry,
                         @Value("${downloader.ffmpeg-encoder:libx264}") String encoder,
                         @Value("${downloader.ffmpeg-nvenc-cq:28}") int nvencCq,
                         @Value("${downloader.ffmpeg-nvenc-min-size-kbps:1000}") int nvencMinSizeKbps) {
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.nvencCq = nvencCq >= 1 && nvencCq <= 51 ? nvencCq : DEFAULT_NVENC_CQ;
        this.nvencMinSizeBitrateBps = Math.max(0, nvencMinSizeKbps) * 1000L;
        String normalized = encoder == null ? LIBX264 : encoder.strip().toLowerCase(Locale.ROOT);
        if (!LIBX264.equals(normalized) && !NVENC.equals(normalized)) {
            log.warn("Unknown ffmpeg encoder '{}', using {}", encoder, LIBX264);
            normalized = LIBX264;
        }
        this.nvencEnabled = NVENC.equals(normalized);
        log.info("ffmpeg video encoder: {}{}", normalized,
                nvencEnabled ? " (cq " + this.nvencCq + ", size mode from " + nvencMinSizeBitrateBps / 1000
                        + "kbps, fallback " + LIBX264 + ")" : "");
    }

    @CircuitBreaker(name = "ffmpeg", fallbackMethod = "ffmpegFallback")
    @Bulkhead(name = "ffmpegBulkhead")
    public Path encode(Path input, String correlationId) throws DownloadException {
        var output = input.resolveSibling("encoded_" + baseName(input) + ".mp4");

        log.info("Starting ffmpeg encode: correlationId={} input={}", correlationId, input);
        Span.current().setAttribute("ffmpeg.input", input.toString());

        long start = System.nanoTime();
        String used = runWithFallback("codec", "ffmpeg", correlationId, nvencEnabled, () -> true, encoder -> command(input, output,
                NVENC.equals(encoder)
                        ? List.of("-c:v", NVENC, "-preset", "p4", "-tune", "hq", "-rc", "vbr", "-cq", String.valueOf(nvencCq), "-b:v", "0")
                        : List.of("-c:v", LIBX264, "-preset", "veryfast", "-crf", "23"),
                List.of("-c:a", "aac")));

        long elapsed = recordDuration("codec", used, start);
        log.info("ffmpeg encode completed in {}ms with {}: correlationId={}", elapsed, used, correlationId);
        return output;
    }

    @CircuitBreaker(name = "ffmpeg", fallbackMethod = "ffmpegSizeFallback")
    @Bulkhead(name = "ffmpegBulkhead")
    public Path encodeToSize(Path input, String correlationId, long maxBytes) throws DownloadException {
        double duration = getDurationSeconds(input);
        if (duration <= 0) throw new DownloadException("Could not determine video duration");

        long videoBitrate = targetVideoBitrate(duration, maxBytes);

        int sourceHeight = probeHeight(input);
        int targetHeight = targetHeight(videoBitrate);
        boolean downscale = targetHeight != Integer.MAX_VALUE && (sourceHeight <= 0 || sourceHeight > targetHeight);
        int effectiveHeight = downscale ? targetHeight : (sourceHeight > 0 ? sourceHeight : REFERENCE_HEIGHT);

        log.info("Size compression: correlationId={} duration={}s videoBitrate={}kbps sourceHeight={} outputHeight={}",
                correlationId, (int) duration, videoBitrate / 1000,
                sourceHeight > 0 ? sourceHeight : "unknown", downscale ? targetHeight : "source");

        if (videoBitrate < MIN_VIDEO_BITRATE_BPS) {
            log.warn("Calculated bitrate {}kbps below minimum — video too long to compress acceptably",
                    videoBitrate / 1000);
            return null;
        }

        var output = input.resolveSibling("compressed_" + baseName(input) + ".mp4");
        long start = System.nanoTime();
        var rate = List.of(
                "-b:v",     (videoBitrate / 1000) + "k",
                "-maxrate", (videoBitrate * 3 / 2 / 1000) + "k",
                "-bufsize",  (videoBitrate * 2 / 1000) + "k");

        var scaleFilter = downscale
                ? List.of("-vf", "scale=-2:'min(ih," + targetHeight + ")'")
                : List.<String>of();
        long nvencMinimum = nvencMinimumFor(effectiveHeight);

        boolean tryNvenc = nvencEnabled && videoBitrate >= nvencMinimum;
        if (nvencEnabled && !tryNvenc) {
            meterRegistry.counter("downloader.ffmpeg.nvenc.fallback", "mode", "size", "reason", "low_bitrate").increment();
            log.info("Target bitrate {}kbps below NVENC minimum {}kbps at {}p, using {}: correlationId={}",
                    videoBitrate / 1000, nvencMinimum / 1000, effectiveHeight, LIBX264, correlationId);
        }
        if (downscale) {
            meterRegistry.counter("downloader.ffmpeg.size.downscale", "height", String.valueOf(targetHeight)).increment();
        }
        BooleanSupplier fitsLimit = () -> {
            try {
                long size = Files.size(output);
                if (size <= maxBytes) return true;
                log.warn("NVENC output {}MB exceeds limit {}MB, retrying with {}: correlationId={}",
                        size / 1_048_576, maxBytes / 1_048_576, LIBX264, correlationId);
                return false;
            } catch (IOException e) {
                return false;
            }
        };
        String used = runWithFallback("size", "ffmpeg size-encode", correlationId, tryNvenc, fitsLimit, encoder -> {
            var video = new ArrayList<String>(scaleFilter);
            if (NVENC.equals(encoder)) {
                video.addAll(List.of("-c:v", NVENC, "-preset", "p4", "-tune", "hq", "-rc", "vbr"));
            } else {
                video.addAll(List.of("-c:v", LIBX264, "-preset", "veryfast"));
            }
            video.addAll(rate);
            return command(input, output, video, List.of("-c:a", "aac", "-b:a", "128k"));
        });

        long elapsed = recordDuration("size", used, start);
        try {
            long resultSize = Files.size(output);
            log.info("ffmpeg size-encode done in {}ms with {} at {}p: correlationId={} resultSize={}MB",
                    elapsed, used, effectiveHeight, correlationId, resultSize / 1_048_576);
        } catch (IOException e) {
            throw new DownloadException("ffmpeg size-encode produced no output", e);
        }
        return output;
    }

    static int targetHeight(long videoBitrateBps) {
        if (videoBitrateBps >= 2_500_000) return Integer.MAX_VALUE;
        if (videoBitrateBps >= 1_200_000) return 720;
        if (videoBitrateBps >= 600_000) return 540;
        if (videoBitrateBps >= 200_000) return 480;
        return 360;
    }

    long nvencMinimumFor(int height) {
        double ratio = (double) height / REFERENCE_HEIGHT;
        return (long) (nvencMinSizeBitrateBps * Math.min(1.0, ratio * ratio));
    }

    int probeHeight(Path input) {
        try {
            var result = ProcessRunner.run(List.of(
                    ffprobePath(),
                    "-v", "error",
                    "-select_streams", "v:0",
                    "-show_entries", "stream=height",
                    "-of", "csv=p=0",
                    input.toString()
            ), PROBE_TIMEOUT, 5, false);
            if (!result.succeeded()) return -1;
            var out = result.output().strip().split("\\s+")[0].replace(",", "");
            return out.isBlank() ? -1 : Integer.parseInt(out);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("ffprobe interrupted", e);
        } catch (Exception e) {
            log.warn("ffprobe height detection failed for {}: {}", input, e.getMessage());
            return -1;
        }
    }

    public boolean canFitInSize(double durationSeconds, long maxBytes) {
        if (durationSeconds <= 0) return true;
        return targetVideoBitrate(durationSeconds, maxBytes) >= MIN_VIDEO_BITRATE_BPS;
    }

    public boolean needsEncode(Path filePath, String qualidade) {
        if (isImage(filePath)) return false;
        if (isAudio(filePath)) return false;
        String ext = extension(filePath);
        if (!"mp4".equals(ext)) return true;

        var info = probeCodecs(filePath);
        if (info == null) return !"original".equals(qualidade);
        if (!info.hasVideo()) return false;
        boolean videoOk = "h264".equals(info.videoCodec());
        boolean audioOk = info.audioCodec() == null || DISCORD_AUDIO_CODECS.contains(info.audioCodec());
        return !(videoOk && audioOk);
    }

    public boolean isImage(Path filePath) {
        return IMAGE_EXTENSIONS.contains(extension(filePath));
    }

    public boolean isAudio(Path filePath) {
        return AUDIO_EXTENSIONS.contains(extension(filePath));
    }

    MediaInfo probeCodecs(Path input) {
        try {
            var result = ProcessRunner.run(List.of(
                    ffprobePath(),
                    "-v", "error",
                    "-show_entries", "stream=codec_type,codec_name",
                    "-of", "csv=p=0",
                    input.toString()
            ), PROBE_TIMEOUT, 20, false);
            if (!result.succeeded()) return null;
            String video = null;
            String audio = null;
            for (String line : result.output().split("\n")) {
                var parts = line.strip().split(",");
                if (parts.length < 2) continue;
                String name = parts[0].strip().toLowerCase(Locale.ROOT);
                String type = parts[1].strip().toLowerCase(Locale.ROOT);
                if ("video".equals(type) && video == null && !"mjpeg".equals(name) && !"png".equals(name)) video = name;
                if ("audio".equals(type) && audio == null) audio = name;
            }
            return new MediaInfo(video, audio);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("ffprobe interrupted", e);
        } catch (Exception e) {
            log.warn("ffprobe codec detection failed for {}: {}", input, e.getMessage());
            return null;
        }
    }

    private List<String> command(Path input, Path output, List<String> videoArgs, List<String> audioArgs) {
        var command = new ArrayList<String>(List.of(
                properties.ffmpegPath(),
                "-y",
                "-nostats",
                "-loglevel", "error",
                "-threads", String.valueOf(properties.ffmpegThreads()),
                "-i", input.toString()));
        command.addAll(videoArgs);
        command.addAll(List.of("-pix_fmt", "yuv420p"));
        command.addAll(audioArgs);
        command.addAll(List.of("-movflags", "+faststart", output.toString()));
        return command;
    }

    private String runWithFallback(String mode, String label, String correlationId, boolean tryNvenc,
                                   BooleanSupplier acceptNvencOutput, Function<String, List<String>> commandFor) {
        if (tryNvenc) {
            try {
                runFfmpeg(commandFor.apply(NVENC), label + " (nvenc)", correlationId);
                if (acceptNvencOutput.getAsBoolean()) return NVENC;
                meterRegistry.counter("downloader.ffmpeg.nvenc.fallback", "mode", mode, "reason", "oversize").increment();
            } catch (DownloadInterruptedException e) {
                throw e;
            } catch (DownloadException e) {
                log.warn("NVENC encode failed, retrying with {}: correlationId={} mode={}", LIBX264, correlationId, mode);
                meterRegistry.counter("downloader.ffmpeg.nvenc.fallback", "mode", mode, "reason", "error").increment();
            }
        }
        runFfmpeg(commandFor.apply(LIBX264), label, correlationId);
        return LIBX264;
    }

    private long recordDuration(String mode, String encoder, long startNanos) {
        long nanos = System.nanoTime() - startNanos;
        meterRegistry.timer("downloader.ffmpeg.encode.duration", "mode", mode, "encoder", encoder)
                .record(Duration.ofNanos(nanos));
        return nanos / 1_000_000;
    }

    private void runFfmpeg(List<String> command, String label, String correlationId) {
        ProcessRunner.Result result;
        try {
            result = ProcessRunner.run(command,
                    Duration.ofSeconds(Math.max(1, properties.processingTimeoutSeconds())), MAX_LOG_LINES, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException(label + " interrupted", e);
        } catch (TimeoutException e) {
            throw new DownloadInterruptedException(label + " timed out", e);
        } catch (IOException e) {
            throw new DownloadException(label + " execution error", e);
        }
        if (!result.succeeded()) {
            log.error("{} failed (exit {}): correlationId={}\n{}", label, result.exitCode(), correlationId, result.output());
            throw new DownloadException(label + " exited with code " + result.exitCode() + ": " + result.output());
        }
    }

    private static long targetVideoBitrate(double durationSeconds, long maxBytes) {
        long targetBits = (long) (maxBytes * 0.92 * 8);
        return (long) (targetBits / Math.max(1.0, durationSeconds)) - AUDIO_BITRATE_BPS;
    }

    private double getDurationSeconds(Path input) {
        try {
            var result = ProcessRunner.run(List.of(
                    ffprobePath(),
                    "-v", "quiet",
                    "-show_entries", "format=duration",
                    "-of", "csv=p=0",
                    input.toString()
            ), PROBE_TIMEOUT, 5, false);
            var out = result.output().strip();
            return out.isBlank() ? -1 : Double.parseDouble(out);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownloadInterruptedException("ffprobe interrupted", e);
        } catch (Exception e) {
            log.warn("ffprobe failed for {}: {}", input, e.getMessage());
            return -1;
        }
    }

    private String ffprobePath() {
        var ffmpeg = Path.of(properties.ffmpegPath());
        var name = ffmpeg.getFileName().toString().replace("ffmpeg", "ffprobe");
        return ffmpeg.getParent() == null ? name : ffmpeg.resolveSibling(name).toString();
    }

    private static String extension(Path path) {
        var name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : "";
    }

    private static String baseName(Path path) {
        var name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private Path ffmpegFallback(Path input, String correlationId, Throwable t) {
        if (t instanceof DownloadException downloadException) throw downloadException;
        log.error("ffmpeg circuit breaker open or bulkhead full: correlationId={}", correlationId, t);
        throw new DownloadException("ffmpeg service temporarily unavailable", t);
    }

    private Path ffmpegSizeFallback(Path input, String correlationId, long maxBytes, Throwable t) {
        if (t instanceof DownloadException downloadException) throw downloadException;
        log.error("ffmpeg size-encode circuit breaker open or bulkhead full: correlationId={}", correlationId, t);
        throw new DownloadException("ffmpeg service temporarily unavailable", t);
    }
}
