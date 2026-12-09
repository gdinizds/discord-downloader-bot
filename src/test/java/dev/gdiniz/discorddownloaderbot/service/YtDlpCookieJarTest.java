package dev.gdiniz.discorddownloaderbot.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class YtDlpCookieJarTest {

    private static final String HEADER = "# Netscape HTTP Cookie File\n";

    @TempDir
    Path tmp;

    @Test
    void returnsNullWithoutVaultCookies() throws Exception {
        var jar = new YtDlpCookieJar(tmp.resolve("missing.txt"), tmp.resolve("jar/cookies.txt"));

        assertThat(jar.checkout(tmp.resolve("job.txt"))).isNull();
    }

    @Test
    void keepsCookiesRotatedDuringASuccessfulRun() throws Exception {
        var source = Files.writeString(tmp.resolve("vault.txt"), HEADER + "a\tv1\n");
        var jar = new YtDlpCookieJar(source, tmp.resolve("jar/cookies.txt"));

        var first = jar.checkout(tmp.resolve("job1.txt"));
        assertThat(Files.readString(first.file())).isEqualTo(HEADER + "a\tv1\n");
        Files.writeString(first.file(), HEADER + "a\tv2\n"); // what yt-dlp saves on exit
        jar.commit(first);

        var second = jar.checkout(tmp.resolve("job2.txt"));
        assertThat(Files.readString(second.file())).isEqualTo(HEADER + "a\tv2\n");
    }

    @Test
    void vaultRenewalReplacesTheJarAndDropsCommitsFromOlderRuns() throws Exception {
        var source = Files.writeString(tmp.resolve("vault.txt"), HEADER + "a\told\n");
        var jar = new YtDlpCookieJar(source, tmp.resolve("jar/cookies.txt"));
        var running = jar.checkout(tmp.resolve("job1.txt"));

        Files.writeString(source, HEADER + "a\trenewed\n");
        var fresh = jar.checkout(tmp.resolve("job2.txt"));
        Files.writeString(running.file(), HEADER + "a\told-rotated\n");
        jar.commit(running);

        assertThat(Files.readString(fresh.file())).isEqualTo(HEADER + "a\trenewed\n");
        assertThat(Files.readString(jar.checkout(tmp.resolve("job3.txt")).file()))
                .isEqualTo(HEADER + "a\trenewed\n");
    }

    @Test
    void ignoresFilesThatAreNotCookieJars() throws Exception {
        var source = Files.writeString(tmp.resolve("vault.txt"), HEADER + "a\tv1\n");
        var jar = new YtDlpCookieJar(source, tmp.resolve("jar/cookies.txt"));
        var lease = jar.checkout(tmp.resolve("job1.txt"));

        Files.writeString(lease.file(), "");
        jar.commit(lease);

        assertThat(Files.readString(jar.checkout(tmp.resolve("job2.txt")).file())).isEqualTo(HEADER + "a\tv1\n");
    }
}
