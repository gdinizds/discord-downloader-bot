package dev.gdiniz.discorddownloaderbot.service;

import dev.gdiniz.discorddownloaderbot.domain.DownloadJob;
import dev.gdiniz.discorddownloaderbot.domain.DownloadJobRepository;
import dev.gdiniz.discorddownloaderbot.domain.DownloadSourceRepository;
import dev.gdiniz.discorddownloaderbot.domain.DownloadStatus;
import dev.gdiniz.discorddownloaderbot.dto.ContentUnavailableException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadInterruptedException;
import dev.gdiniz.discorddownloaderbot.dto.DownloadRequest;
import dev.gdiniz.discorddownloaderbot.dto.DownloadResult;
import dev.gdiniz.discorddownloaderbot.dto.PostText;
import dev.gdiniz.discorddownloaderbot.dto.GatewayResponse;
import dev.gdiniz.discorddownloaderbot.dto.SourceBlockedException;
import dev.gdiniz.discorddownloaderbot.kafka.ResponseProducer;
import dev.gdiniz.discorddownloaderbot.testsupport.FakeTools;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DownloadOrchestratorTest {

    @TempDir
    Path tmp;

    private final CobaltService cobalt = mock(CobaltService.class);
    private final YtDlpService ytDlp = mock(YtDlpService.class);
    private final DirectMediaDownloadService directDownload = mock(DirectMediaDownloadService.class);
    private final FfmpegService ffmpeg = mock(FfmpegService.class);
    private final S3UploadService s3 = mock(S3UploadService.class);
    private final DownloadSourceRepository sources = mock(DownloadSourceRepository.class);
    private final DownloadJobRepository jobs = mock(DownloadJobRepository.class);
    private final GuildConfigCache guildConfigs = mock(GuildConfigCache.class);
    private final ResponseProducer responses = mock(ResponseProducer.class);
    private final List<DownloadStatus> savedStatuses = new ArrayList<>();
    private final UrlPolicy urlPolicy = new UrlPolicy(host -> new InetAddress[]{
            InetAddress.getByAddress(host, new byte[]{(byte) 142, (byte) 250, 0, 1})});

    private DownloadOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        when(jobs.save(any())).thenAnswer(inv -> {
            DownloadJob job = inv.getArgument(0);
            savedStatuses.add(job.getStatus());
            return job;
        });
        when(guildConfigs.get(any())).thenReturn(Optional.empty());
        when(sources.findByHostAndEnabledTrue(anyString())).thenReturn(Optional.empty());
        when(ffmpeg.canFitInSize(anyDouble(), anyLong())).thenReturn(true);
        when(directDownload.isDirectMediaUrl(anyString())).thenReturn(false);
        orchestrator = orchestrator(10);
    }

    @Test
    void successfulDownloadRepliesWithPostCaptionWhenAvailable() throws Exception {
        var file = downloaded("corr-caption", "clip.mp4", 2048);
        var text = PostText.of(null, "Recebendo dividendos #ativos #fyp", "deiltonc.oficial");
        when(cobalt.execute(any(), anyLong()))
                .thenReturn(new DownloadResult(file, "instagram_abc", 2048, "mp4").withText(text));
        when(s3.upload(any(), eq("guild-1"), eq("corr-caption"), anyInt())).thenReturn("guild-1/corr-caption.mp4");

        orchestrator.process(interaction("corr-caption", "https://www.instagram.com/reel/abc/"));

        var last = sentResponses().getLast();
        assertThat(last.content()).isEqualTo("**@deiltonc.oficial**\nRecebendo dividendos #ativos #fyp");
        assertThat(last.attachments()).singleElement()
                .satisfies(att -> assertThat(att.name()).isEqualTo("instagram_abc.mp4"));
    }

    @Test
    void successfulDownloadRepliesWithAttachmentAndMarksJobDone() throws Exception {
        var file = downloaded("corr-ok", "clip.mp4", 2048);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "Meu vídeo", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ok"), anyInt())).thenReturn("guild-1/corr-ok.mp4");

        orchestrator.process(interaction("corr-ok", "https://youtube.com/watch?v=ok"));

        var sent = sentResponses();
        assertThat(sent.getFirst().content()).isEqualTo(DownloadOrchestrator.MSG_IN_PROGRESS);
        var last = sent.getLast();
        assertThat(last.responseType()).isEqualTo("DEFERRED_REPLY");
        assertThat(last.finished()).isTrue();
        assertThat(last.attachments()).singleElement().satisfies(att -> {
            assertThat(att.url()).isEqualTo("http://garage:3900/bucket/guild-1/corr-ok.mp4");
            assertThat(att.name()).isEqualTo("Meu vídeo.mp4");
        });
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
        assertThat(orchestrator.inFlight()).isZero();
    }

    @Test
    void emptyDownloadIsRejectedInsteadOfUploadedAsAttachment() throws Exception {
        var emptyFile = downloaded("corr-empty", "empty.mp4", 0);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(emptyFile, "empty", 0, "mp4"));

        orchestrator.process(interaction("corr-empty", "https://youtube.com/shorts/empty"));

        var last = sentResponses().getLast();
        assertThat(last.content()).isEqualTo(DownloadOrchestrator.MSG_GENERIC_FAILURE);
        assertThat(last.attachments()).isNull();
        verify(s3, never()).upload(any(), any(), any(), anyInt());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void youtubeUsesCobaltWhenItsDownloadWorks() throws Exception {
        var file = downloaded("corr-ytdlp", "short.mp4", 2048);
        when(ytDlp.supportsUrl("https://youtube.com/shorts/abc")).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "short", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ytdlp"), anyInt())).thenReturn("guild-1/corr-ytdlp.mp4");

        orchestrator.process(interaction("corr-ytdlp", "https://youtube.com/shorts/abc"));

        verify(cobalt).execute(any(), anyLong());
        verify(ytDlp, never()).execute(any(), anyLong());
        assertThat(sentResponses().getLast().attachments()).singleElement()
                .extracting(GatewayResponse.Attachment::name).isEqualTo("short.mp4");
    }

    @Test
    void fallsBackToYtDlpWhenCobaltFails() throws Exception {
        var file = downloaded("corr-ytdlp-fallback", "short.mp4", 2048);
        when(ytDlp.supportsUrl("https://youtube.com/shorts/abc")).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenThrow(new DownloadException("Cobalt tunnel returned no bytes"));
        when(ytDlp.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "short", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ytdlp-fallback"), anyInt()))
                .thenReturn("guild-1/corr-ytdlp-fallback.mp4");

        orchestrator.process(interaction("corr-ytdlp-fallback", "https://youtube.com/shorts/abc"));

        verify(cobalt).execute(any(), anyLong());
        verify(ytDlp).execute(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void liveStreamsAreRefusedWithoutTryingOtherDownloaders() throws Exception {
        String url = "https://www.youtube.com/watch?v=live";
        when(cobalt.execute(any(), anyLong()))
                .thenThrow(new dev.gdiniz.discorddownloaderbot.dto.LiveContentException("live"));

        orchestrator.process(interaction("corr-live", url));

        verify(ytDlp, never()).execute(any(), anyLong());
        verify(directDownload, never()).download(any(), anyLong());
        assertThat(sentResponses().getLast().content()).isEqualTo(DownloadOrchestrator.MSG_LIVE);
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void instagramFallsBackToYtDlpWhenCobaltFindsNothing() throws Exception {
        String url = "https://www.instagram.com/reel/abc/";
        var file = downloaded("corr-ig-empty", "reel.mp4", 2048);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong()))
                .thenThrow(new ContentUnavailableException("Cobalt content unavailable (error.api.fetch.empty)"));
        when(ytDlp.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "reel", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ig-empty"), anyInt())).thenReturn("guild-1/corr-ig-empty.mp4");

        orchestrator.process(interaction("corr-ig-empty", url));

        verify(ytDlp).execute(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void keepsCobaltUnavailableMessageWhenYtDlpAlsoFails() {
        String url = "https://www.instagram.com/p/abc/";
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong()))
                .thenThrow(new ContentUnavailableException("Cobalt content unavailable (error.api.fetch.empty)"));
        when(ytDlp.execute(any(), anyLong())).thenThrow(new DownloadException("yt-dlp exited with code 1"));

        orchestrator.process(interaction("corr-ig-gone", url));

        assertThat(sentResponses().getLast().content()).isEqualTo(DownloadOrchestrator.MSG_UNAVAILABLE);
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void instagramReelReturnedAsImageIsRetriedWithYtDlp() throws Exception {
        String url = "https://www.instagram.com/reel/abc/?igsh=x";
        var cover = downloaded("corr-ig-cover", "instagram_abc.jpg", 1024);
        var video = downloaded("corr-ig-cover", "reel.mp4", 2048);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(cover, "instagram_abc", 1024, "jpg"));
        when(ytDlp.execute(any(), anyLong())).thenReturn(new DownloadResult(video, "reel", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ig-cover"), anyInt())).thenReturn("guild-1/corr-ig-cover.mp4");

        orchestrator.process(interaction("corr-ig-cover", url));

        verify(ytDlp).execute(any(), anyLong());
        assertThat(sentResponses().getLast().attachments()).singleElement()
                .extracting(GatewayResponse.Attachment::name).isEqualTo("reel.mp4");
    }

    @Test
    void instagramReelKeepsCobaltImageWhenYtDlpFails() throws Exception {
        String url = "https://www.instagram.com/reel/abc/";
        var cover = downloaded("corr-ig-keep", "instagram_abc.jpg", 1024);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(cover, "instagram_abc", 1024, "jpg"));
        when(ytDlp.execute(any(), anyLong())).thenThrow(new DownloadException("yt-dlp exited with code 1"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ig-keep"), anyInt())).thenReturn("guild-1/corr-ig-keep.jpg");

        orchestrator.process(interaction("corr-ig-keep", url));

        assertThat(sentResponses().getLast().attachments()).singleElement()
                .extracting(GatewayResponse.Attachment::name).isEqualTo("instagram_abc.jpg");
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void instagramPhotoPostIsNotRetriedWithYtDlp() throws Exception {
        String url = "https://www.instagram.com/p/abc/";
        var photo = downloaded("corr-ig-photo", "instagram_abc.jpg", 1024);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(photo, "instagram_abc", 1024, "jpg"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-ig-photo"), anyInt())).thenReturn("guild-1/corr-ig-photo.jpg");

        orchestrator.process(interaction("corr-ig-photo", url));

        verify(ytDlp, never()).execute(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void anySiteFallsBackToYtDlpWhenCobaltFails() throws Exception {
        String url = "https://vimeo.com/123";
        var file = downloaded("corr-any", "clip.mp4", 2048);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenThrow(new ContentUnavailableException("error.api.link.unsupported"));
        when(ytDlp.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "clip", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-any"), anyInt())).thenReturn("guild-1/corr-any.mp4");

        orchestrator.process(interaction("corr-any", url));

        verify(ytDlp).execute(any(), anyLong());
        verify(directDownload, never()).download(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void directDownloadIsTheLastResortAfterYtDlp() throws Exception {
        String url = "https://custom-site.com/file";
        var file = downloaded("corr-last", "file.mp4", 2048);
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong())).thenThrow(new DownloadException("Cobalt error (error.api.fetch.fail)"));
        when(ytDlp.execute(any(), anyLong())).thenThrow(new DownloadException("yt-dlp exited with code 1"));
        when(directDownload.download(any(), anyLong())).thenReturn(new DownloadResult(file, "file", 2048, "mp4"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-last"), anyInt())).thenReturn("guild-1/corr-last.mp4");

        orchestrator.process(interaction("corr-last", url));

        verify(ytDlp).execute(any(), anyLong());
        verify(directDownload).download(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void tooLargeFromCobaltDoesNotTryOtherDownloaders() {
        String url = "https://youtube.com/watch?v=huge";
        when(ytDlp.supportsUrl(url)).thenReturn(true);
        when(cobalt.execute(any(), anyLong()))
                .thenThrow(new DownloadException("Direct download stream exceeded maximum limit"));

        orchestrator.process(interaction("corr-huge", url));

        verify(ytDlp, never()).execute(any(), anyLong());
        verify(directDownload, never()).download(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void directMediaUrlTakesFastPath() throws Exception {
        var image = downloaded("corr-fast", "image.png", 5000);
        when(directDownload.isDirectMediaUrl("https://example.com/image.png")).thenReturn(true);
        when(directDownload.download(any(), anyLong())).thenReturn(new DownloadResult(image, "image", 5000, "png"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-fast"), anyInt())).thenReturn("guild-1/corr-fast.png");
        when(ffmpeg.isImage(image)).thenReturn(true);

        orchestrator.process(interaction("corr-fast", "https://example.com/image.png"));

        verifyNoInteractions(cobalt);
        verify(directDownload).download(any(), anyLong());
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void fallbackToDirectDownloadWhenCobaltFails() throws Exception {
        var photo = downloaded("corr-direct", "photo.jpg", 1024);
        when(cobalt.execute(any(), anyLong())).thenThrow(new DownloadException("unsupported url"));
        when(directDownload.download(any(), anyLong())).thenReturn(new DownloadResult(photo, "foto", 1024, "jpg"));
        when(s3.upload(any(), eq("guild-1"), eq("corr-direct"), anyInt())).thenReturn("guild-1/corr-direct.jpg");
        when(ffmpeg.isImage(photo)).thenReturn(true);

        orchestrator.process(interaction("corr-direct", "https://custom-site.com/photo"));

        var last = sentResponses().getLast();
        assertThat(last.finished()).isTrue();
        assertThat(last.attachments()).singleElement().satisfies(att -> {
            assertThat(att.url()).isEqualTo("http://garage:3900/bucket/guild-1/corr-direct.jpg");
            assertThat(att.name()).isEqualTo("foto.jpg");
        });
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void multiFileAttachmentsFromCobaltAreAllUploadedAndSent() throws Exception {
        var photo1 = downloaded("corr-multi", "img_1.jpg", 1000);
        var photo2 = downloaded("corr-multi", "img_2.jpg", 1200);
        var photo3 = downloaded("corr-multi", "img_3.jpg", 1400);
        var files = List.of(photo1, photo2, photo3);

        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(photo1, "album", 3600, "jpg", files));
        when(ffmpeg.isImage(any())).thenReturn(true);
        when(s3.upload(eq(photo1), eq("guild-1"), eq("corr-multi"), eq(0))).thenReturn("guild-1/corr-multi.jpg");
        when(s3.upload(eq(photo2), eq("guild-1"), eq("corr-multi"), eq(1))).thenReturn("guild-1/corr-multi_1.jpg");
        when(s3.upload(eq(photo3), eq("guild-1"), eq("corr-multi"), eq(2))).thenReturn("guild-1/corr-multi_2.jpg");

        orchestrator.process(interaction("corr-multi", "https://instagram.com/p/carousel"));

        var last = sentResponses().getLast();
        assertThat(last.finished()).isTrue();
        assertThat(last.attachments()).hasSize(3);
        assertThat(last.attachments().get(0).name()).isEqualTo("album_1.jpg");
        assertThat(last.attachments().get(1).name()).isEqualTo("album_2.jpg");
        assertThat(last.attachments().get(2).name()).isEqualTo("album_3.jpg");
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.DONE);
    }

    @Test
    void unexpectedErrorStillAnswersTheUserAndFailsTheJob() throws Exception {
        var file = downloaded("corr-boom", "clip.mp4", 2048);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "clip", 2048, "mp4"));
        when(s3.upload(any(), any(), any(), anyInt())).thenThrow(new IllegalStateException("socket closed"));

        orchestrator.process(interaction("corr-boom", "https://youtube.com/watch?v=ok"));

        var last = sentResponses().getLast();
        assertThat(last.content()).isEqualTo(DownloadOrchestrator.MSG_UNEXPECTED);
        assertThat(last.finished()).isTrue();
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void internalUrlsAreRejectedBeforeAnyWork() {
        var policy = new UrlPolicy(host -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{10, 0, 0, 1})});
        var strict = new DownloadOrchestrator(cobalt, directDownload, ffmpeg, s3, sources, jobs, guildConfigs, responses,
                FakeTools.properties(tmp, tmp.resolve("work"), 10), new SimpleMeterRegistry(), policy);

        strict.process(interaction("corr-ssrf", "http://internal.example/admin"));

        assertThat(sentResponses()).singleElement()
                .extracting(GatewayResponse::content).isEqualTo(DownloadOrchestrator.MSG_INVALID_URL);
        verifyNoInteractions(cobalt, s3);
        verify(jobs, never()).save(any());
    }

    @Test
    void redeliveredEventIsIgnored() {
        when(jobs.existsByCorrelationId("corr-dup")).thenReturn(true);

        orchestrator.process(interaction("corr-dup", "https://youtube.com/watch?v=ok"));

        verifyNoInteractions(cobalt, responses);
        verify(jobs, never()).save(any());
    }

    @Test
    void unavailableContentGetsASpecificMessage() {
        when(cobalt.execute(any(), anyLong())).thenThrow(new ContentUnavailableException("private video"));

        orchestrator.process(interaction("corr-private", "https://youtube.com/watch?v=private"));

        assertThat(sentResponses().getLast().content()).isEqualTo(DownloadOrchestrator.MSG_UNAVAILABLE);
        assertThat(savedStatuses).last().isEqualTo(DownloadStatus.FAILED);
    }

    @Test
    void forbiddenAndRateLimitedGetDifferentMessages() {
        when(cobalt.execute(any(), anyLong())).thenThrow(new SourceBlockedException("HTTP 403", true))
                .thenThrow(new SourceBlockedException("HTTP 429"));

        orchestrator.process(interaction("corr-403", "https://www.instagram.com/p/abc/"));
        assertThat(sentResponses().getLast().content()).isEqualTo(DownloadOrchestrator.MSG_FORBIDDEN);

        orchestrator.process(interaction("corr-429", "https://www.instagram.com/p/abc/"));
        assertThat(sentResponses().getLast().content()).isEqualTo(DownloadOrchestrator.MSG_BLOCKED);
    }

    @Test
    void messageCommandFailingBeforeTheProgressMessageRepliesInsteadOfEditing() {
        doThrow(new IllegalStateException("database down")).when(jobs).save(any());

        orchestrator.process(messageCommand("corr-db", "https://youtube.com/watch?v=ok"));

        var only = sentResponses().getLast();
        assertThat(only.responseType()).isEqualTo("REPLY");
        assertThat(only.messageId()).isEqualTo("user-msg-1");
        assertThat(only.content()).isEqualTo(DownloadOrchestrator.MSG_UNEXPECTED);
    }

    @Test
    void messageCommandEditsTheProgressMessageOnceAnnounced() {
        when(cobalt.execute(any(), anyLong())).thenThrow(new ContentUnavailableException("removed"));

        orchestrator.process(messageCommand("corr-edit", "https://youtube.com/watch?v=gone"));

        var sent = sentResponses();
        assertThat(sent.getFirst().responseType()).isEqualTo("REPLY");
        assertThat(sent.getLast().responseType()).isEqualTo("UPDATE_MESSAGE");
    }

    @Test
    void processingTimeoutInterruptsTheWorkerAndTellsTheUser() {
        var quick = orchestrator(1);
        when(cobalt.execute(any(), anyLong())).thenAnswer(inv -> {
            try {
                TimeUnit.SECONDS.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DownloadInterruptedException("interrupted", e);
            }
            return null;
        });

        long start = System.nanoTime();
        quick.process(interaction("corr-slow", "https://youtube.com/watch?v=slow"));

        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(10);
        assertThat(sentResponses().getLast().content()).contains("Tempo limite");
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void imagesAboveTheLimitAreNotCompressed() throws Exception {
        var image = downloaded("corr-img", "photo.jpg", 30_000_000);
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(image, "photo", 30_000_000, "jpg"));
        when(ffmpeg.isImage(image)).thenReturn(true);

        orchestrator.process(interaction("corr-img", "https://youtube.com/watch?v=img"));

        verify(ffmpeg, never()).encodeToSize(any(), anyString(), anyLong());
        assertThat(sentResponses().getLast().content()).contains("não foi possível comprimir");
    }

    @Test
    void workDirectoryIsRemovedAfterProcessing() throws Exception {
        var file = downloaded("corr-clean", "clip.mp4", 10);
        var workDir = file.getParent();
        when(cobalt.execute(any(), anyLong())).thenReturn(new DownloadResult(file, "clip", 10, "mp4"));
        when(s3.upload(any(), any(), any(), anyInt())).thenReturn("key");

        orchestrator.process(interaction("corr-clean", "https://youtube.com/watch?v=ok"));

        assertThat(workDir).doesNotExist();
    }

    @Test
    void shutdownWaitsForInFlightDownloads() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            release.await(5, TimeUnit.SECONDS);
            throw new ContentUnavailableException("gone");
        }).when(cobalt).execute(any(), anyLong());

        var worker = Thread.ofVirtual().start(() ->
                orchestrator.process(interaction("corr-drain", "https://youtube.com/watch?v=ok")));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> orchestrator.inFlight() == 1);

        var shutdown = Thread.ofVirtual().start(orchestrator::destroy);
        shutdown.join(300);
        assertThat(shutdown.isAlive()).isTrue();

        release.countDown();
        shutdown.join(5000);
        worker.join(5000);
        assertThat(shutdown.isAlive()).isFalse();
        assertThat(orchestrator.inFlight()).isZero();
    }

    private DownloadOrchestrator orchestrator(int timeoutSeconds) {
        return new DownloadOrchestrator(cobalt, directDownload, ffmpeg, s3, sources, jobs, guildConfigs, responses,
                FakeTools.properties(tmp, tmp.resolve("work"), timeoutSeconds), new SimpleMeterRegistry(), urlPolicy,
                ytDlp);
    }

    private Path downloaded(String correlationId, String name, long size) throws Exception {
        var dir = Files.createDirectories(tmp.resolve("work").resolve(correlationId));
        var file = dir.resolve(name);
        try (var raf = new java.io.RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(size);
        }
        return file;
    }

    private List<GatewayResponse> sentResponses() {
        var captor = ArgumentCaptor.forClass(GatewayResponse.class);
        verify(responses, atLeastOnce()).send(captor.capture());
        return captor.getAllValues();
    }

    private static DownloadRequest interaction(String correlationId, String url) {
        return new DownloadRequest(correlationId, "guild-1", "channel-1", "user-1", "token-1", null, url, "original");
    }

    private static DownloadRequest messageCommand(String correlationId, String url) {
        return new DownloadRequest(correlationId, "guild-1", "channel-1", "user-1", null, "user-msg-1", url, "original");
    }
}
