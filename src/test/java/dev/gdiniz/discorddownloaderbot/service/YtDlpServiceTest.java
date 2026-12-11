package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.testsupport.FakeTools;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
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
    void acceptsAnyHttpUrlAsFallback() {
        var service = new YtDlpService(FakeTools.properties(tmp, tmp.resolve("downloads"), 10),
                "/usr/bin/yt-dlp", "/missing/cookies.txt", "http://127.0.0.1:4416", "",
                tmp.resolve("jar/cookies.txt").toString());

        assertThat(service.supportsUrl("https://youtube.com/shorts/abc")).isTrue();
        assertThat(service.supportsUrl("https://www.instagram.com/reel/abc/")).isTrue();
        assertThat(service.supportsUrl("https://vimeo.com/123")).isTrue();
        assertThat(service.supportsUrl("http://example.com/video")).isTrue();
        assertThat(service.supportsUrl("ftp://example.com/video.mp4")).isFalse();
        assertThat(service.supportsUrl("not a url")).isFalse();
    }

    @Test
    void recognizesInstagramUrls() {
        assertThat(YtDlpService.isInstagramUrl("https://www.instagram.com/reel/abc/")).isTrue();
        assertThat(YtDlpService.isInstagramUrl("https://instagram.com/p/abc/")).isTrue();
        assertThat(YtDlpService.isInstagramUrl("https://notinstagram.com/p/abc/")).isFalse();
    }

    @Test
    void commandSortsByResolutionAndSkipsTheGenericExtractor() {
        var service = new YtDlpService(FakeTools.properties(tmp, tmp.resolve("downloads"), 10),
                "/usr/bin/yt-dlp", "/missing/cookies.txt", "http://127.0.0.1:4416", "",
                tmp.resolve("jar/cookies.txt").toString());
        var request = new DownloadRequest("corr-ig", "guild-1", "channel-1", "user-1",
                "token-1", null, "https://www.instagram.com/reel/abc/", "720p");

        var command = service.buildCommand(request, 10_000_000L, tmp, null);

        assertThat(command).containsSequence("--use-extractors", "default,-generic");
        assertThat(command).containsSequence("--match-filter",
                "!is_live & live_status!=?is_live & live_status!=?is_upcoming & live_status!=?post_live");
        assertThat(command).containsSequence("--format", "bv*+ba/b");
        assertThat(command).containsSequence("--format-sort", "res:720,vcodec:h264,acodec:aac,ext:mp4:m4a");
    }

    @Test
    void formatSortUsesRequestedResolutionAndDefaultsTo1080() {
        assertThat(YtDlpService.formatSort("720p")).startsWith("res:720,");
        assertThat(YtDlpService.formatSort("original")).startsWith("res:1080,");
        assertThat(YtDlpService.formatSort(null)).startsWith("res:1080,");
    }

    @Test
    void classifiesYtDlpErrors() {
        assertThat(YtDlpService.classifyFailure(1, "ERROR: [Instagram] abc: There is no video in this post"))
                .isInstanceOf(ContentUnavailableException.class);
        assertThat(YtDlpService.classifyFailure(1, "ERROR: Unsupported URL: https://example.com/page"))
                .isInstanceOf(ContentUnavailableException.class);
        assertThat(YtDlpService.classifyFailure(1, "ERROR: No suitable extractor found for URL https://example.com/"))
                .isInstanceOf(ContentUnavailableException.class);
        assertThat(YtDlpService.classifyFailure(1,
                "ERROR: [Instagram] abc: Video info extraction failed: HTTP Error 401: Unauthorized"))
                .isInstanceOf(SourceBlockedException.class);
        assertThat(YtDlpService.classifyFailure(1, "ERROR: something odd"))
                .isExactlyInstanceOf(DownloadException.class)
                .hasMessageContaining("something odd");
    }

    @Test
    void recognisesLiveStreams() {
        assertThat(YtDlpService.classifyFailure(1, "ERROR: [youtube] abc: This live event will begin in 3 hours."))
                .isInstanceOf(dev.gdiniz.discorddownloaderbot.dto.LiveContentException.class);
        assertThat(YtDlpService.isLiveOutput(
                "[download] Live now does not pass filter (!is_live & live_status!=?is_live), skipping ..")).isTrue();
        assertThat(YtDlpService.isLiveOutput("[download] Destination: video.mp4")).isFalse();
    }

    @Test
    void picksTheLastErrorLineFromOutput() {
        assertThat(YtDlpService.lastErrorLine("[info] a\nERROR: first\n[debug] b\nERROR: last\n[x] tail"))
                .isEqualTo("ERROR: last");
        assertThat(YtDlpService.lastErrorLine("only\nlines")).isEqualTo("lines");
        assertThat(YtDlpService.lastErrorLine(null)).isEmpty();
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
                "http://127.0.0.1:4416", "http://proxy:8888", tmp.resolve("jar/cookies.txt").toString());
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

    @Test
    @EnabledOnOs(OS.LINUX)
    void instagramRunsWithoutCookies() throws Exception {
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
                "http://127.0.0.1:4416", "http://proxy:8888", tmp.resolve("jar/cookies.txt").toString());
        var request = new DownloadRequest("corr-ig-anon", "guild-1", "channel-1", "user-1",
                "token-1", null, "https://www.instagram.com/reel/abc/", "original");

        var result = service.execute(request, 26_214_400L);

        var args = Files.readString(result.filePath().getParent().resolve("args.txt"));
        assertThat(args.lines().findFirst()).hasValue("");
        assertThat(result.filePath().getParent().resolve("yt-dlp-cookies.txt")).doesNotExist();
    }
}
