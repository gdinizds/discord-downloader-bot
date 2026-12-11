package dev.gdiniz.discorddownloaderbot.util;

import dev.gdiniz.discorddownloaderbot.dto.PostText;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PostCaptionFormatterTest {

    @Test
    void returnsNullWithoutText() {
        assertThat(PostCaptionFormatter.format(null)).isNull();
        assertThat(PostText.of(" ", null, "")).isNull();
    }

    @Test
    void formatsAuthorHandleAndDescription() {
        var text = PostText.of(null, "Recebendo dividendos #ativos #fyp", "deilton_c.oficial");

        assertThat(PostCaptionFormatter.format(text))
                .isEqualTo("**@deilton\\_c.oficial**\nRecebendo dividendos #ativos #fyp");
    }

    @Test
    void formatsTitleWithChannelName() {
        var text = PostText.of("Meu vídeo *novo*", null, "Canal");

        assertThat(PostCaptionFormatter.format(text)).isEqualTo("**Meu vídeo \\*novo\\*** — Canal");
    }

    @Test
    void descriptionOnlyHasNoHeader() {
        assertThat(PostCaptionFormatter.format(PostText.of(null, "só texto", null))).isEqualTo("só texto");
    }

    @Test
    void wrapsLinksToSuppressPreviews() {
        var text = PostText.of(null, "veja https://example.com/a?b=1. e <https://x.com>", null);

        assertThat(PostCaptionFormatter.format(text))
                .isEqualTo("veja <https://example.com/a?b=1>. e <https://x.com>");
    }

    @Test
    void neutralizesMassMentions() {
        var text = PostText.of(null, "oi @everyone e @here <@123>", null);

        assertThat(PostCaptionFormatter.format(text))
                .isEqualTo("oi @​everyone e @​here <@​123>");
    }

    @Test
    void capsLongDescriptions() {
        var text = PostText.of(null, "a".repeat(5000), "autor");

        String formatted = PostCaptionFormatter.format(text);

        assertThat(formatted).startsWith("**@autor**\n").endsWith("...");
        assertThat(formatted.length()).isEqualTo("**@autor**\n".length() + PostCaptionFormatter.MAX_DESCRIPTION_LENGTH);
    }
}
