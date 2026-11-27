package dev.gdiniz.discorddownloaderbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("downloader")
public record DownloaderProperties(
        S3Properties s3,
        String cobaltUrl,
        String cobaltApiKey,
        String ffmpegPath,
        int ffmpegThreads,
        String tmpDir,
        long discordMaxFileBytes,
        int processingTimeoutSeconds
) {
    @ConstructorBinding
    public DownloaderProperties(
            S3Properties s3,
            @DefaultValue("http://cobalt:9000") String cobaltUrl,
            @DefaultValue("") String cobaltApiKey,
            String ffmpegPath,
            @DefaultValue("2") int ffmpegThreads,
            String tmpDir,
            long discordMaxFileBytes,
            int processingTimeoutSeconds
    ) {
        this.s3 = s3;
        this.cobaltUrl = (cobaltUrl == null || cobaltUrl.isBlank()) ? "http://cobalt:9000" : cobaltUrl.replaceAll("/+$", "");
        this.cobaltApiKey = cobaltApiKey == null ? "" : cobaltApiKey.strip();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegThreads = ffmpegThreads <= 0 ? 2 : ffmpegThreads;
        this.tmpDir = tmpDir;
        this.discordMaxFileBytes = discordMaxFileBytes;
        this.processingTimeoutSeconds = processingTimeoutSeconds;
    }

    public DownloaderProperties(
            S3Properties s3,
            String cobaltUrl,
            String ffmpegPath,
            int ffmpegThreads,
            String tmpDir,
            long discordMaxFileBytes,
            int processingTimeoutSeconds
    ) {
        this(s3, cobaltUrl, "", ffmpegPath, ffmpegThreads, tmpDir, discordMaxFileBytes, processingTimeoutSeconds);
    }

    public DownloaderProperties(
            S3Properties s3,
            String ffmpegPath,
            int ffmpegThreads,
            String tmpDir,
            long discordMaxFileBytes,
            int processingTimeoutSeconds
    ) {
        this(s3, "http://cobalt:9000", "", ffmpegPath, ffmpegThreads, tmpDir, discordMaxFileBytes, processingTimeoutSeconds);
    }

    public DownloaderProperties(
            S3Properties s3,
            String ffmpegPath,
            String tmpDir,
            long discordMaxFileBytes,
            int processingTimeoutSeconds
    ) {
        this(s3, "http://cobalt:9000", "", ffmpegPath, 2, tmpDir, discordMaxFileBytes, processingTimeoutSeconds);
    }

    public record S3Properties(
            String endpoint,
            String bucket,
            String accessKey,
            String secretKey,
            String region
    ) {
        public S3Properties {
            if (region == null || region.isBlank()) {
                region = "garage";
            }
        }

        @Override
        public String toString() {
            return "S3Properties[endpoint=" + endpoint + ", bucket=" + bucket + ", accessKey=" + accessKey + ", secretKey=***, region=" + region + "]";
        }
    }
}
