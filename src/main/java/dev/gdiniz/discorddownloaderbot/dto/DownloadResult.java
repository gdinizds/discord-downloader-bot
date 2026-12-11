package dev.gdiniz.discorddownloaderbot.dto;

import java.nio.file.Path;
import java.util.List;

public record DownloadResult(
        Path filePath,
        String title,
        long fileSizeBytes,
        String extension,
        List<Path> allFiles,
        PostText text
) {
    public DownloadResult(Path filePath, String title, long fileSizeBytes, String extension, List<Path> allFiles) {
        this(filePath, title, fileSizeBytes, extension, allFiles, null);
    }

    public DownloadResult(Path filePath, String title, long fileSizeBytes, String extension) {
        this(filePath, title, fileSizeBytes, extension, filePath != null ? List.of(filePath) : List.of());
    }

    public DownloadResult withText(PostText text) {
        return new DownloadResult(filePath, title, fileSizeBytes, extension, allFiles, text);
    }
}
