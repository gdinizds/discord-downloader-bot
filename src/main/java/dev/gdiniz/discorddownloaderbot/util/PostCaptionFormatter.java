package dev.gdiniz.discorddownloaderbot.util;

import dev.gdiniz.discorddownloaderbot.dto.PostText;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PostCaptionFormatter {

    static final int MAX_DESCRIPTION_LENGTH = 1000;
    static final int MAX_MESSAGE_LENGTH = 2000;

    private static final String ZERO_WIDTH_SPACE = "​";
    private static final Pattern URL = Pattern.compile("(?<![<(])\\bhttps?://[^\\s<>]+[^\\s<>.,;:!?)\\]'\"]");
    private static final Pattern MARKDOWN = Pattern.compile("([\\\\*_~`|>#\\[\\]()-])");

    private PostCaptionFormatter() {}

    public static String format(PostText text) {
        if (text == null) {
            return null;
        }

        StringBuilder message = new StringBuilder();
        String header = header(text);
        if (header != null) {
            message.append(header);
        }

        if (text.description() != null) {
            String description = MetadataUtils.truncateWithEllipsis(text.description(), MAX_DESCRIPTION_LENGTH);
            if (!message.isEmpty()) {
                message.append('\n');
            }
            message.append(suppressLinkPreviews(description));
        }

        if (message.isEmpty()) {
            return null;
        }
        return MetadataUtils.truncateWithEllipsis(neutralizeMentions(message.toString()), MAX_MESSAGE_LENGTH);
    }

    private static String header(PostText text) {
        if (text.title() != null) {
            String header = "**" + escapeMarkdown(text.title()) + "**";
            if (text.author() != null) {
                header += " — " + escapeMarkdown(text.author());
            }
            return header;
        }
        if (text.author() != null) {
            return "**@" + escapeMarkdown(text.author()) + "**";
        }
        return null;
    }

    static String escapeMarkdown(String value) {
        return MARKDOWN.matcher(value).replaceAll("\\\\$1");
    }

    static String suppressLinkPreviews(String value) {
        return URL.matcher(value).replaceAll(match -> Matcher.quoteReplacement("<" + match.group() + ">"));
    }

    static String neutralizeMentions(String value) {
        return value
                .replace("@everyone", "@" + ZERO_WIDTH_SPACE + "everyone")
                .replace("@here", "@" + ZERO_WIDTH_SPACE + "here")
                .replace("<@", "<@" + ZERO_WIDTH_SPACE)
                .replace("<#", "<#" + ZERO_WIDTH_SPACE);
    }
}
