package dev.gdiniz.discorddownloaderbot.dto;

public class LiveContentException extends ContentUnavailableException {

    public LiveContentException(String message) {
        super(message);
    }
}
