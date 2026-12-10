package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisabledOnOs(OS.WINDOWS)
class FfmpegEncoderSelectionTest {

    private static final String FAKE_FFMPEG = """
            #!/bin/sh
            dir=$(dirname "$0")
            echo "$*" >> "$dir/calls.log"
            for last in "$@"; do :; done
            case "$*" in
              *h264_nvenc*)
                [ -f "$dir/nvenc-broken" ] && { echo "No NVENC capable devices found"; exit 1; }
                [ -f "$dir/nvenc-oversize" ] && { head -c 11000000 /dev/zero > "$last"; exit 0; } ;;
            esac
            : > "$last"
            """;

    private static final String FAKE_FFPROBE = """
            #!/bin/sh
            dir=$(dirname "$0")
            case "$*" in
              *stream=height*) if [ -f "$dir/height" ]; then cat "$dir/height"; else echo "1080"; fi; exit 0 ;;
            esac
            if [ -f "$dir/duration" ]; then cat "$dir/duration"; else echo "60.0"; fi
            """;

    @TempDir
    Path tmp;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void defaultEncoderNeverTouchesNvenc() throws IOException {
        var service = service("libx264");

        service.encode(input(), "c1");

        assertThat(calls()).hasSize(1);
        assertThat(calls().get(0)).contains("-c:v libx264 -preset veryfast -crf 23").doesNotContain("nvenc");
        assertThat(timerCount("codec", "libx264")).isEqualTo(1);
    }

    @Test
    void nvencEncodesWithConstantQuality() throws IOException {
        var service = service("h264_nvenc");

        service.encode(input(), "c2");

        assertThat(calls()).hasSize(1);
        assertThat(calls().get(0)).contains("-c:v h264_nvenc -preset p4 -tune hq -rc vbr -cq 28 -b:v 0 -pix_fmt yuv420p");
        assertThat(timerCount("codec", "h264_nvenc")).isEqualTo(1);
        assertThat(registry.find("downloader.ffmpeg.nvenc.fallback").counter()).isNull();
    }

    @Test
    void nvencFailureFallsBackToLibx264() throws IOException {
        var service = service("h264_nvenc");
        Files.writeString(tmp.resolve("bin/nvenc-broken"), "");

        var output = service.encode(input(), "c3");

        assertThat(output).exists();
        assertThat(calls()).hasSize(2);
        assertThat(calls().get(0)).contains("h264_nvenc");
        assertThat(calls().get(1)).contains("-c:v libx264").doesNotContain("nvenc");
        assertThat(registry.get("downloader.ffmpeg.nvenc.fallback").tags("mode", "codec", "reason", "error").counter().count()).isEqualTo(1.0);
        assertThat(timerCount("codec", "libx264")).isEqualTo(1);
    }

    @Test
    void sizeEncodeUsesBitrateTargetOnNvenc() throws IOException {
        var service = service("h264_nvenc");

        var output = service.encodeToSize(input(), "c4", 10_485_760L);

        assertThat(output).exists();
        assertThat(calls()).hasSize(1);
        assertThat(calls().get(0))
                .contains("-c:v h264_nvenc -preset p4 -tune hq -rc vbr -b:v ")
                .contains("-maxrate ")
                .contains("-bufsize ")
                .contains("-c:a aac -b:a 128k")
                .doesNotContain("-cq");
        assertThat(timerCount("size", "h264_nvenc")).isEqualTo(1);
    }

    @Test
    void oversizedNvencOutputIsRedoneWithLibx264() throws IOException {
        var service = service("h264_nvenc");
        Files.writeString(tmp.resolve("bin/nvenc-oversize"), "");

        var output = service.encodeToSize(input(), "c7", 10_485_760L);

        assertThat(Files.size(output)).isZero();
        assertThat(calls()).hasSize(2);
        assertThat(calls().get(0)).contains("h264_nvenc");
        assertThat(calls().get(1)).contains("-c:v libx264").doesNotContain("nvenc");
        assertThat(registry.get("downloader.ffmpeg.nvenc.fallback").tags("mode", "size", "reason", "oversize").counter().count())
                .isEqualTo(1.0);
        assertThat(timerCount("size", "libx264")).isEqualTo(1);
    }

    @Test
    void longVideoIsDownscaledTo480pAndStaysOnNvenc() throws IOException {
        var service = service("h264_nvenc");
        Files.writeString(tmp.resolve("bin/duration"), "552.0\n");

        service.encodeToSize(input(), "c8", 26_214_400L);

        assertThat(calls()).hasSize(1);
        assertThat(calls().get(0)).contains("-vf scale=-2:'min(ih,480)' -c:v h264_nvenc");
        assertThat(registry.get("downloader.ffmpeg.size.downscale").tag("height", "480").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("downloader.ffmpeg.nvenc.fallback").counter()).isNull();
    }

    @Test
    void sourceSmallerThanTargetIsNotScaled() throws IOException {
        var service = service("h264_nvenc");
        Files.writeString(tmp.resolve("bin/height"), "360\n");

        service.encodeToSize(input(), "c9", 10_485_760L);

        assertThat(calls().get(0)).doesNotContain("-vf").contains("-c:v h264_nvenc");
    }

    @Test
    void unknownSourceHeightStillCapsResolution() throws IOException {
        var service = service("libx264");
        Files.writeString(tmp.resolve("bin/height"), "N/A\n");

        service.encodeToSize(input(), "c10", 10_485_760L);

        assertThat(calls().get(0)).contains("-vf scale=-2:'min(ih,540)' -c:v libx264");
    }

    @Test
    void highMinimumFallsBackToLibx264ForSizeMode() throws IOException {
        var service = service("h264_nvenc", 5000);

        service.encodeToSize(input(), "c11", 10_485_760L);

        assertThat(calls()).hasSize(1);
        assertThat(calls().get(0)).contains("-c:v libx264").doesNotContain("nvenc");
        assertThat(registry.get("downloader.ffmpeg.nvenc.fallback").tags("mode", "size", "reason", "low_bitrate").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void targetHeightFollowsBitrate() {
        assertThat(FfmpegService.targetHeight(3_000_000)).isEqualTo(Integer.MAX_VALUE);
        assertThat(FfmpegService.targetHeight(1_500_000)).isEqualTo(720);
        assertThat(FfmpegService.targetHeight(800_000)).isEqualTo(540);
        assertThat(FfmpegService.targetHeight(221_000)).isEqualTo(480);
        assertThat(FfmpegService.targetHeight(180_000)).isEqualTo(360);
    }

    @Test
    void outOfRangeCqUsesDefault() throws IOException {
        var bin = Files.createDirectories(tmp.resolve("bin"));
        write(bin.resolve("ffmpeg"), FAKE_FFMPEG);
        var s3 = new DownloaderProperties.S3Properties("http://garage:3900", "bucket", "key", "secret", "garage");
        var props = new DownloaderProperties(s3, "http://localhost:9000", bin.resolve("ffmpeg").toString(), 2,
                tmp.resolve("work").toString(), 26_214_400L, 10);

        new FfmpegService(props, registry, "h264_nvenc", 99).encode(input(), "c6");

        assertThat(calls().get(0)).contains("-cq 28 ");
    }

    @Test
    void unknownEncoderFallsBackToLibx264() throws IOException {
        var service = service("hevc_whatever");

        service.encode(input(), "c5");

        assertThat(calls().get(0)).contains("-c:v libx264");
    }

    private FfmpegService service(String encoder) throws IOException {
        return service(encoder, 1000);
    }

    private FfmpegService service(String encoder, int nvencMinSizeKbps) throws IOException {
        var bin = Files.createDirectories(tmp.resolve("bin"));
        write(bin.resolve("ffmpeg"), FAKE_FFMPEG);
        write(bin.resolve("ffprobe"), FAKE_FFPROBE);
        var s3 = new DownloaderProperties.S3Properties("http://garage:3900", "bucket", "key", "secret", "garage");
        var props = new DownloaderProperties(s3, "http://localhost:9000", bin.resolve("ffmpeg").toString(), 2,
                tmp.resolve("work").toString(), 26_214_400L, 10);
        return new FfmpegService(props, registry, encoder, 28, nvencMinSizeKbps);
    }

    private Path input() throws IOException {
        var work = Files.createDirectories(tmp.resolve("work"));
        return Files.writeString(work.resolve("clip.webm"), "video");
    }

    private List<String> calls() throws IOException {
        var log = tmp.resolve("bin/calls.log");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private long timerCount(String mode, String encoder) {
        var timer = registry.find("downloader.ffmpeg.encode.duration").tags("mode", mode, "encoder", encoder).timer();
        return timer == null ? 0 : timer.count();
    }

    private static void write(Path path, String content) throws IOException {
        Files.writeString(path, content);
        path.toFile().setExecutable(true);
    }
}
