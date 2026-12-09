package dev.gdiniz.discorddownloaderbot.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Cookie jar that keeps the values sites rotate between yt-dlp runs.
 *
 * <p>The cookies file rendered from Vault is read-only and only changes when someone renews it.
 * yt-dlp rewrites its {@code --cookies} file with whatever the site set during the run
 * ({@code csrftoken}, {@code rur}, refreshed session tokens...). Copying the Vault file for every
 * download threw those updates away, so each request replayed stale cookies, which sites treat as
 * a stolen session. This jar is seeded from Vault, receives the updated file after each successful
 * run, and is re-seeded as soon as the Vault file changes (a renewal always wins).
 */
class YtDlpCookieJar {

    private static final Logger log = LoggerFactory.getLogger(YtDlpCookieJar.class);
    private static final String NETSCAPE_HEADER = "# Netscape HTTP Cookie File";

    /** A job's copy of the jar, tied to the Vault version it came from. */
    record Lease(Path file, String seedHash) {}

    private final Path source;
    private final Path jar;
    private final Path seedMarker;

    YtDlpCookieJar(Path source, Path jar) {
        this.source = source;
        this.jar = jar;
        this.seedMarker = jar.resolveSibling(jar.getFileName() + ".seed");
    }

    /**
     * Copies the jar to {@code jobFile}, seeding it from the Vault file first when that changed.
     * Returns {@code null} when there are no cookies at all; falls back to the Vault file if the
     * jar cannot be written.
     */
    synchronized Lease checkout(Path jobFile) throws IOException {
        if (!Files.isRegularFile(source)) {
            return null;
        }
        String sourceHash = sha256(Files.readAllBytes(source));
        try {
            if (!Files.isRegularFile(jar) || !sourceHash.equals(readSeedHash())) {
                Files.createDirectories(jar.getParent());
                replace(source, jar);
                Files.writeString(seedMarker, sourceHash, StandardCharsets.UTF_8);
                log.info("yt-dlp cookie jar seeded from {}", source);
            }
            Files.copy(jar, jobFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("yt-dlp cookie jar unavailable, using {} directly: {}", source, e.toString());
            Files.copy(source, jobFile, StandardCopyOption.REPLACE_EXISTING);
            return new Lease(jobFile, null);
        }
        return new Lease(jobFile, sourceHash);
    }

    /**
     * Stores the cookies yt-dlp saved during a successful run. Skipped when the Vault file was
     * renewed meanwhile, so an old session never overwrites a fresh one.
     */
    synchronized void commit(Lease lease) {
        if (lease == null || lease.seedHash() == null) {
            return;
        }
        try {
            if (!lease.seedHash().equals(readSeedHash())
                    || !Files.isRegularFile(source)
                    || !lease.seedHash().equals(sha256(Files.readAllBytes(source)))) {
                log.debug("Vault cookies changed during the run, not storing yt-dlp cookies");
                return;
            }
            if (!looksLikeCookieFile(lease.file())) {
                log.warn("yt-dlp left an unexpected cookies file, keeping the previous jar");
                return;
            }
            replace(lease.file(), jar);
        } catch (IOException e) {
            log.warn("Failed to store yt-dlp cookies: {}", e.toString());
        }
    }

    private String readSeedHash() throws IOException {
        return Files.isRegularFile(seedMarker) ? Files.readString(seedMarker, StandardCharsets.UTF_8).strip() : null;
    }

    private static boolean looksLikeCookieFile(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) == 0) {
            return false;
        }
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            return lines.findFirst().map(line -> line.startsWith(NETSCAPE_HEADER)).orElse(false);
        }
    }

    /** Copy to a temp file next to the target, then move it over: readers never see half a file. */
    private void replace(Path from, Path to) throws IOException {
        Path tmp = Files.createTempFile(to.getParent(), ".cookies", ".tmp");
        try {
            Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
