package dev.gdiniz.discorddownloaderbot.dto;

public record PostText(String title, String description, String author) {

    public static PostText of(String title, String description, String author) {
        String t = blankToNull(title);
        String d = blankToNull(description);
        String a = blankToNull(author);
        if (t == null && d == null && a == null) {
            return null;
        }
        return new PostText(t, d, a);
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }
}
