package dev.gdiniz.discorddownloaderbot.service;

import com.sun.net.httpserver.HttpServer;
import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectMediaDownloadServiceTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private int port;
    private DirectMediaDownloadService service;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        port = server.getAddress().getPort();
        server.start();

        UrlPolicy testPolicy = new UrlPolicy() {
            @Override
            public Optional<String> rejectionReason(String url) {
                if (url != null && url.startsWith("http://127.0.0.1:" + port)) {
                    return Optional.empty();
                }
                return super.rejectionReason(url);
            }
        };

        var props = new DownloaderProperties(
                new DownloaderProperties.S3Properties("http://localhost:3900", "b", "k", "s", "garage"),
                "/usr/bin/ffmpeg", 2,
                tmp.toString(), 26214400L, 5);

        service = new DirectMediaDownloadService(props, testPolicy);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void detectsDirectMediaUrlsCorrectly() {
        assertThat(service.isDirectMediaUrl("https://example.com/cat.jpg")).isTrue();
        assertThat(service.isDirectMediaUrl("https://example.com/photo.PNG")).isTrue();
        assertThat(service.isDirectMediaUrl("https://example.com/song.mp3")).isTrue();
        assertThat(service.isDirectMediaUrl("https://example.com/clip.mp4")).isTrue();
        assertThat(service.isDirectMediaUrl("https://example.com/audio.ogg")).isTrue();
        assertThat(service.isDirectMediaUrl("https://youtube.com/watch?v=123")).isFalse();
        assertThat(service.isDirectMediaUrl("https://twitter.com/user/status/123")).isFalse();
        assertThat(service.isDirectMediaUrl("not-a-url")).isFalse();
    }

    @Test
    void addsExtensionFromContentTypeWhenPreferredFilenameHasNone() throws Exception {
        server.createContext("/media", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            byte[] body = "dummy video data".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
        });

        Path outputDir = tmp.resolve("corr-no-extension");
        Files.createDirectories(outputDir);
        Path result = service.downloadToFile(
                "http://127.0.0.1:" + port + "/media",
                outputDir,
                "corr-no-extension",
                10000,
                "Se_vocfosse_uma_cartaParte_31_Nove_de_Pentculos-_Bruxinha_das_Cartas1080p_h264",
                false);

        assertThat(result.getFileName().toString())
                .isEqualTo("Se_vocfosse_uma_cartaParte_31_Nove_de_Pentculos-_Bruxinha_das_Cartas1080p_h264.mp4");
        assertThat(result).hasContent("dummy video data");
    }

    @Test
    void rejectsAndDeletesEmptyMediaResponses() {
        server.createContext("/empty.mp4", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        assertThatThrownBy(() -> service.downloadToFile(
                "http://127.0.0.1:" + port + "/empty.mp4",
                tmp,
                "corr-empty",
                10000,
                null,
                false))
                .isInstanceOf(DownloadException.class)
                .hasMessageContaining("contained no bytes");

        assertThat(tmp.resolve("empty.mp4")).doesNotExist();
    }

    @Test
    void followsValidRedirectsSuccessfully() {
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "/media.jpg");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        server.createContext("/media.jpg", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
            byte[] body = "dummy image data".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
        });

        var req = new DownloadRequest("corr-redir", "g1", "c1", "u1", "t1", null,
                "http://127.0.0.1:" + port + "/redirect", "original");

        var result = service.download(req, 10000);

        assertThat(result.filePath()).exists();
        assertThat(result.filePath().getFileName().toString()).isEqualTo("media.jpg");
        assertThat(result.extension()).isEqualTo("jpg");
    }

    @Test
    void redirectBlockedWhenTargetResolvesToInternalAddress() {
        server.createContext("/redirect-internal", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://10.0.0.1/admin/metadata");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        var req = new DownloadRequest("corr-ssrf-redir", "g1", "c1", "u1", "t1", null,
                "http://127.0.0.1:" + port + "/redirect-internal", "original");

        assertThatThrownBy(() -> service.download(req, 10000))
                .isInstanceOf(DownloadException.class)
                .hasMessageContaining("Direct download redirect blocked");
    }

    @Test
    void redirectLoopExceedingMaxHopsFails() {
        server.createContext("/loop", exchange -> {
            exchange.getResponseHeaders().set("Location", "/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        var req = new DownloadRequest("corr-hops", "g1", "c1", "u1", "t1", null,
                "http://127.0.0.1:" + port + "/loop", "original");

        assertThatThrownBy(() -> service.download(req, 10000))
                .isInstanceOf(DownloadException.class)
                .hasMessageContaining("maximum redirect hops");
    }

    @Test
    void contentLengthHeaderExceedingLimitFailsFast() {
        server.createContext("/large.mp4", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "video/mp4");
                exchange.sendResponseHeaders(200, 100000000L);
                OutputStream os = exchange.getResponseBody();
                os.write(new byte[1024]);
                os.flush();
            } catch (Exception ignored) {}
        });

        var req = new DownloadRequest("corr-toolarge", "g1", "c1", "u1", "t1", null,
                "http://127.0.0.1:" + port + "/large.mp4", "original");

        assertThatThrownBy(() -> service.download(req, 10000))
                .isInstanceOf(DownloadException.class)
                .hasMessageContaining("Content-Length (100000000) exceeds maximum limit");
    }

    @Test
    void htmlContentTypeIsRejectedFast() {
        server.createContext("/page.html", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                byte[] body = "<html><body>Not a video</body></html>".getBytes();
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
                exchange.close();
            } catch (Exception ignored) {}
        });

        var req = new DownloadRequest("corr-html", "g1", "c1", "u1", "t1", null,
                "http://127.0.0.1:" + port + "/page.html", "original");

        assertThatThrownBy(() -> service.download(req, 10000))
                .isInstanceOf(DownloadException.class)
                .hasMessageContaining("rejected non-media content type");
    }
}
