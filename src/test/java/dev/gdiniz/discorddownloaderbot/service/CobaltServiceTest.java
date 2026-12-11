package dev.gdiniz.discorddownloaderbot.service;

import com.sun.net.httpserver.HttpServer;
import dev.gdiniz.discorddownloaderbot.config.DownloaderProperties;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CobaltServiceTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private int port;
    private CobaltService service;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        var props = new DownloaderProperties(
                new DownloaderProperties.S3Properties("http://localhost:3900", "b", "k", "s", "garage"),
                "http://127.0.0.1:" + port,
                "test-api-key",
                "/usr/bin/ffmpeg",
                2,
                tmp.toString(),
                26_214_400L,
                10
        );
        var direct = new DirectMediaDownloadService(props);
        service = new CobaltService(props, direct);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void tunnelResponseDownloadsMediaFromInternalCobaltHost() {
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        byte[] videoBytes = new byte[]{0, 1, 2, 3, 4, 5};

        server.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] json = ("""
                        {"status":"tunnel","url":"http://127.0.0.1:%d/tunnel?id=1","filename":"video_teste.mp4"}
                        """.formatted(port)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(json);
                }
            } else {
                exchange.getResponseHeaders().add("Content-Type", "video/mp4");
                exchange.sendResponseHeaders(200, videoBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(videoBytes);
                }
            }
        });
        server.start();

        var result = service.execute(request("corr-tunnel", "https://youtube.com/watch?v=123", "720p"), 26_214_400L);

        assertThat(authHeader.get()).isEqualTo("Api-Key test-api-key");
        assertThat(requestBody.get()).contains("\"videoQuality\":\"720\"").contains("\"filenameStyle\":\"basic\"");
        assertThat(result.filePath().getFileName().toString()).isEqualTo("video_teste.mp4");
        assertThat(result.fileSizeBytes()).isEqualTo(videoBytes.length);
        assertThat(Files.exists(result.filePath())).isTrue();
    }

    @Test
    void responseTextIsExposedAsPostText() {
        byte[] videoBytes = new byte[]{0, 1, 2};
        server.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                byte[] json = ("""
                        {"status":"redirect","url":"http://127.0.0.1:%d/media","filename":"instagram_abc.mp4",
                         "text":{"description":"Recebendo dividendos #ativos #fyp","author":"deiltonc.oficial"}}
                        """.formatted(port)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(json);
                }
            } else {
                exchange.getResponseHeaders().add("Content-Type", "video/mp4");
                exchange.sendResponseHeaders(200, videoBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(videoBytes);
                }
            }
        });
        server.start();

        var result = service.execute(request("corr-text", "https://www.instagram.com/reel/abc/", "original"), 26_214_400L);

        assertThat(result.text()).isNotNull();
        assertThat(result.text().title()).isNull();
        assertThat(result.text().description()).isEqualTo("Recebendo dividendos #ativos #fyp");
        assertThat(result.text().author()).isEqualTo("deiltonc.oficial");
    }

    @Test
    void responseWithoutTextHasNoPostText() {
        var root = tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree("{\"status\":\"tunnel\",\"text\":{\"description\":\"   \"}}");

        assertThat(CobaltService.postText(root)).isNull();
    }

    @Test
    void pickerResponseDownloadsAllItemsWithoutOverwriting() {
        byte[] imgBytes = new byte[]{9, 8, 7};
        server.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                byte[] json = ("""
                        {
                          "status": "picker",
                          "picker": [
                            {"type": "photo", "url": "http://127.0.0.1:%d/media/1"},
                            {"type": "photo", "url": "http://127.0.0.1:%d/media/2"}
                          ]
                        }
                        """.formatted(port, port)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(json);
                }
            } else {
                exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
                exchange.sendResponseHeaders(200, imgBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(imgBytes);
                }
            }
        });
        server.start();

        var result = service.execute(request("corr-picker", "https://instagram.com/p/abc", "original"), 26_214_400L);

        assertThat(result.allFiles()).hasSize(2);
        assertThat(result.allFiles().get(0)).isNotEqualTo(result.allFiles().get(1));
        assertThat(result.fileSizeBytes()).isEqualTo(imgBytes.length * 2L);
    }

    @Test
    void blockedErrorMapsToSourceBlockedException() {
        server.createContext("/", exchange -> {
            byte[] json = """
                    {"status":"error","error":{"code":"error.api.youtube.api_error"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, json.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(json);
            }
        });
        server.start();

        assertThatThrownBy(() -> service.execute(request("corr-err1", "https://youtube.com/watch?v=123", "original"), 1024))
                .isInstanceOf(SourceBlockedException.class);
    }

    @Test
    void liveErrorMapsToLiveContentException() {
        server.createContext("/", exchange -> {
            byte[] json = """
                    {"status":"error","error":{"code":"error.api.content.video.live"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, json.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(json);
            }
        });
        server.start();

        assertThatThrownBy(() -> service.execute(request("corr-live", "https://youtube.com/watch?v=live", "original"), 1024))
                .isInstanceOf(dev.gdiniz.discorddownloaderbot.dto.LiveContentException.class);
    }

    @Test
    void unavailableErrorMapsToContentUnavailableException() {
        server.createContext("/", exchange -> {
            byte[] json = """
                    {"status":"error","error":{"code":"error.api.content.video.unavailable"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, json.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(json);
            }
        });
        server.start();

        assertThatThrownBy(() -> service.execute(request("corr-err2", "https://youtube.com/watch?v=missing", "original"), 1024))
                .isInstanceOf(ContentUnavailableException.class);
    }

    @Test
    void mapVideoQualityHandlesExpectedValues() {
        assertThat(CobaltService.mapVideoQuality("original")).isEqualTo("1080");
        assertThat(CobaltService.mapVideoQuality("1080p")).isEqualTo("1080");
        assertThat(CobaltService.mapVideoQuality("720p")).isEqualTo("720");
        assertThat(CobaltService.mapVideoQuality("480p")).isEqualTo("480");
        assertThat(CobaltService.mapVideoQuality("360p")).isEqualTo("360");
        assertThat(CobaltService.mapVideoQuality(null)).isEqualTo("1080");
    }

    private static DownloadRequest request(String correlationId, String url, String quality) {
        return new DownloadRequest(correlationId, "guild-1", "channel-1", "user-1", "token-1", null, url, quality);
    }
}
