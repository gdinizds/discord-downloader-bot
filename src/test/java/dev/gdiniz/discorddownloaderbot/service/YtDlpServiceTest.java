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
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
                "token-1", null, "https://vimeo.com/123", "original");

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

    private static final String FORBIDDEN = "ERROR: unable to download video data: HTTP Error 403: Forbidden";
    private static final String LOGIN = "ERROR: [youtube] abc: Sign in to confirm your age";
    private static final String BOT_CHECK =
            "ERROR: [youtube] abc: Sign in to confirm you\u2019re not a bot. Use --cookies for the authentication";
    private static final String STALE =
            "WARNING: [youtube] The provided YouTube account cookies are no longer valid.";

    /** Fake yt-dlp: run N executes the N-th snippet; runs.txt records whether each one got cookies. */
    private YtDlpService youtubeService(String... runs) throws Exception {
        var script = Files.createDirectories(tmp.resolve("tools")).resolve("yt-dlp");
        var cookies = Files.writeString(tmp.resolve("cookies.txt"), "test cookies");
        var cases = new StringBuilder();
        for (int i = 0; i < runs.length; i++) {
            cases.append(i + 1).append(") ").append(runs[i]).append(" ;;\n");
        }
        Files.writeString(script, """
                #!/bin/sh
                mode=anonymous
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --output) dir="${2%/*}"; shift 2 ;;
                    --cookies) mode=cookies; shift 2 ;;
                    youtube:player_client=web_embedded) mode=embedded; shift ;;
                    *) shift ;;
                  esac
                done
                echo "$mode" >> "RUNS"
                case "$(wc -l < "RUNS" | tr -d ' ')" in
                CASES
                *) echo "ERROR: unexpected run"; exit 1 ;;
                esac
                """.replace("RUNS", tmp.resolve("runs.txt").toString()).replace("CASES", cases));
        assertThat(script.toFile().setExecutable(true)).isTrue();
        var service = new YtDlpService(FakeTools.properties(tmp, tmp.resolve("downloads"), 10), script.toString(),
                cookies.toString(), "http://127.0.0.1:4416", "", tmp.resolve("jar/cookies.txt").toString());
        service.youtubeRetryDelay = Duration.ZERO;
        return service;
    }

    private static String fail(String... lines) {
        return "printf '%s\\n' '" + String.join("' '", lines) + "'; exit 1";
    }

    private static final String OK = "printf 'full video' > \"$dir/ok.mp4\"";

    private static DownloadRequest youtubeRequest() {
        return new DownloadRequest("corr-yt", "guild-1", "channel-1", "user-1",
                "token-1", null, "https://youtube.com/shorts/abc", "original");
    }

    private java.util.List<String> runs() throws Exception {
        return Files.readAllLines(tmp.resolve("runs.txt"));
    }

    @Test
    void recognizesYoutubeUrls() {
        assertThat(YtDlpService.isYoutubeUrl("https://youtube.com/shorts/abc")).isTrue();
        assertThat(YtDlpService.isYoutubeUrl("https://m.youtube.com/watch?v=abc")).isTrue();
        assertThat(YtDlpService.isYoutubeUrl("https://youtu.be/abc")).isTrue();
        assertThat(YtDlpService.isYoutubeUrl("https://notyoutube.com/abc")).isFalse();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeStartsWithoutCookies() throws Exception {
        youtubeService(OK).execute(youtubeRequest(), 26_214_400L);

        assertThat(runs()).containsExactly("anonymous");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeRetriesA403AndDropsTheTruncatedFile() throws Exception {
        var service = youtubeService("printf 'a truncated file' > \"$dir/broken.mp4\"; " + fail(FORBIDDEN), OK);
        var workDir = Files.createDirectories(tmp.resolve("downloads/corr-yt"));
        var earlier = Files.writeString(workDir.resolve("earlier.jpg"), "from Cobalt");

        var result = service.execute(youtubeRequest(), 26_214_400L);

        assertThat(runs()).containsExactly("anonymous", "anonymous");
        assertThat(result.filePath()).hasFileName("ok.mp4");
        assertThat(workDir.resolve("broken.mp4")).doesNotExist();
        assertThat(earlier).exists();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeGivesUpAfterRepeated403sWithoutUsingCookies() throws Exception {
        var service = youtubeService(fail(FORBIDDEN), fail(FORBIDDEN), fail(FORBIDDEN));

        assertThatThrownBy(() -> service.execute(youtubeRequest(), 26_214_400L))
                .isInstanceOfSatisfying(SourceBlockedException.class, e -> assertThat(e.isForbidden()).isTrue());
        assertThat(runs()).containsExactly("anonymous", "anonymous", "anonymous");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeUsesCookiesOnlyWhenLoginIsRequired() throws Exception {
        var result = youtubeService(fail(LOGIN), OK).execute(youtubeRequest(), 26_214_400L);

        assertThat(runs()).containsExactly("anonymous", "cookies");
        assertThat(result.filePath()).hasFileName("ok.mp4");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeReportsTheLoginRequestWhenTheCookiesAreStale() throws Exception {
        var service = youtubeService(fail(LOGIN), fail(STALE, FORBIDDEN));

        assertThatThrownBy(() -> service.execute(youtubeRequest(), 26_214_400L))
                .isInstanceOfSatisfying(SourceBlockedException.class, e -> assertThat(e.isForbidden()).isFalse())
                .hasMessageContaining("Sign in to confirm your age");
        assertThat(runs()).containsExactly("anonymous", "cookies");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeBotCheckIsRetriedWithTheEmbeddedPlayerBeforeTheCookies() throws Exception {
        var result = youtubeService(fail(BOT_CHECK), OK).execute(youtubeRequest(), 26_214_400L);

        assertThat(runs()).containsExactly("anonymous", "embedded");
        assertThat(result.filePath()).hasFileName("ok.mp4");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeBotCheckFallsBackToCookiesAndDropsTheTruncatedFile() throws Exception {
        var service = youtubeService(fail(BOT_CHECK),
                "printf 'a truncated file' > \"$dir/broken.mp4\"; " + fail(FORBIDDEN), OK);

        var result = service.execute(youtubeRequest(), 26_214_400L);

        assertThat(runs()).containsExactly("anonymous", "embedded", "cookies");
        assertThat(result.filePath()).hasFileName("ok.mp4");
        assertThat(result.filePath().resolveSibling("broken.mp4")).doesNotExist();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeReportsTheBotCheckWhenEverythingFails() throws Exception {
        var service = youtubeService(fail(BOT_CHECK), fail("ERROR: [youtube] abc: Video unavailable"),
                fail(STALE, BOT_CHECK));

        assertThatThrownBy(() -> service.execute(youtubeRequest(), 26_214_400L))
                .isInstanceOfSatisfying(SourceBlockedException.class, e -> assertThat(e.isForbidden()).isFalse())
                .hasMessageContaining("not a bot");
        assertThat(runs()).containsExactly("anonymous", "embedded", "cookies");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void youtubeDoesNotRetryUnavailableVideos() throws Exception {
        var service = youtubeService(fail("ERROR: [youtube] abc: Video unavailable"));

        assertThatThrownBy(() -> service.execute(youtubeRequest(), 26_214_400L))
                .isInstanceOf(ContentUnavailableException.class);
        assertThat(runs()).containsExactly("anonymous");
    }

    @Test
    void warningsStayOnWithCookiesSoADeadSessionIsNoticed() throws Exception {
        var service = youtubeService(OK);

        assertThat(service.buildCommand(youtubeRequest(), 10_000_000L, tmp, null)).contains("--no-warnings");
        assertThat(service.buildCommand(youtubeRequest(), 10_000_000L, tmp, tmp.resolve("c.txt")))
                .doesNotContain("--no-warnings");
        assertThat(YtDlpService.hasInvalidCookies(STALE + "\n" + FORBIDDEN)).isTrue();
        assertThat(YtDlpService.hasInvalidCookies(FORBIDDEN)).isFalse();
    }
}
