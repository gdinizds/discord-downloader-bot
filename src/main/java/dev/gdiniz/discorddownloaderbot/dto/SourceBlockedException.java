package dev.gdiniz.discorddownloaderbot.dto;

public class SourceBlockedException extends DownloadException {

    /** {@code true} for a plain HTTP 403, which says nothing about rate limits or login. */
    private final boolean forbidden;

    public SourceBlockedException(String message) {
        this(message, false);
    }

    public SourceBlockedException(String message, boolean forbidden) {
        super(message);
        this.forbidden = forbidden;
    }

    public boolean isForbidden() {
        return forbidden;
    }
}
