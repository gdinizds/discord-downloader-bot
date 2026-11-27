package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.testsupport.FakeTools;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class YtDlpServiceTest {

    @TempDir
    Path tmp;

    @Test
    void recognizesYoutubeAndShortUrlHosts() {
        var service = new YtDlpService(FakeTools.properties(tmp, tmp.resolve("downloads"), 10),
                "/usr/bin/yt-dlp", "/missing/cookies.txt", "http://127.0.0.1:4416", "");

        assertThat(service.supportsUrl("https://youtube.com/shorts/abc")).isTrue();
        assertThat(service.supportsUrl("https://music.youtube.com/watch?v=abc")).isTrue();
        assertThat(service.supportsUrl("https://youtu.be/abc")).isTrue();
        assertThat(service.supportsUrl("https://example.com/video.mp4")).isFalse();
    }

    @Test
    void formatSelectorUsesRequestedHeightAndDefaultsTo1080() {
        assertThat(YtDlpService.formatSelector("720p"))
                .isEqualTo("bv*[ext=mp4][height<=720]+ba[ext=m4a]/b[ext=mp4][height<=720]/best[height<=720]");
        assertThat(YtDlpService.formatSelector("original"))
                .isEqualTo("bv*[ext=mp4][height<=1080]+ba[ext=m4a]/b[ext=mp4][height<=1080]/best[height<=1080]");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void executesYtDlpAndReturnsDownloadedFile() throws Exception {
        var tools = Files.createDirectories(tmp.resolve("tools"));
        var script = tools.resolve("yt-dlp");
        var cookies = Files.writeString(tmp.resolve("cookies.txt"), "test cookies");
        Files.writeString(script, """
                #!/bin/sh
                output=""
                cookies=""
                extractor=""
                proxy=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --output) output="$2"; shift 2 ;;
                    --cookies) cookies="$2"; shift 2 ;;
                    --extractor-args) extractor="$2"; shift 2 ;;
                    --proxy) proxy="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                dir="${output%/*}"
                mkdir -p "$dir"
                printf '%s\n%s\n%s\n' "$cookies" "$extractor" "$proxy" > "$dir/args.txt"
                printf 'valid video bytes' > "$dir/test.mp4"
                """);
        assertThat(script.toFile().setExecutable(true)).isTrue();

        var properties = FakeTools.properties(tmp, tmp.resolve("downloads"), 10);
        var service = new YtDlpService(properties, script.toString(), cookies.toString(),
                "http://127.0.0.1:4416", "http://proxy:8888");
        var request = new DownloadRequest("corr-ytdlp", "guild-1", "channel-1", "user-1",
                "token-1", null, "https://youtube.com/shorts/abc", "original");

        var result = service.execute(request, 26_214_400L);

        assertThat(result.filePath()).exists();
        assertThat(result.filePath().getFileName().toString()).isEqualTo("test.mp4");
        assertThat(result.fileSizeBytes()).isEqualTo("valid video bytes".length());
        assertThat(result.extension()).isEqualTo("mp4");
        var args = Files.readString(result.filePath().getParent().resolve("args.txt"));
        assertThat(args).contains("yt-dlp-cookies.txt", "youtubepot-bgutilhttp:base_url=http://127.0.0.1:4416",
                "http://proxy:8888");
        assertThat(Files.readString(result.filePath().getParent().resolve("yt-dlp-cookies.txt")))
                .isEqualTo("test cookies");
    }
}
