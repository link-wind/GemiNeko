package com.mangashelf.external.anime;

import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.PythonTaskRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExternalResolveHandlerTest {
    @TempDir Path workDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalRepository externals = mock(ExternalRepository.class);
    private final PythonTaskRunner python = mock(PythonTaskRunner.class);
    private final ExternalResolveHandler handler = new ExternalResolveHandler(externals, python, mapper);
    private final UUID jobId = UUID.randomUUID();
    private final UUID episodeId = UUID.randomUUID();
    private JobContext ctx;

    @BeforeEach
    void bindEpisode() {
        Job job = mock(Job.class);
        when(job.id()).thenReturn(jobId);
        when(job.externalEpisodeId()).thenReturn(episodeId);
        ExternalEpisode episode = mock(ExternalEpisode.class);
        when(episode.id()).thenReturn(episodeId);
        when(episode.sourceId()).thenReturn(UUID.randomUUID());
        when(episode.episodeUrl()).thenReturn("http://127.0.0.1/test");
        when(externals.findEpisode(episodeId)).thenReturn(Optional.of(episode));
        ctx = new JobContext(job, 2, UUID.randomUUID(), workDir, (stage, message) -> {}, () -> false);
    }

    @Test
    void preservesKnownFailureWithoutReturningRawPythonMessage() throws Exception {
        pythonResult(1, "FAILED", 2);
        var result = handler.run(ctx);
        assertEquals("FAILED", result.status());
        assertEquals("NO_VIDEO_FOUND", result.errorCode());
        assertEquals("在该线路未找到可播放的视频流", result.errorMessage());
        verify(externals, never()).markResolved(eq(episodeId), anyString(), anyString());
    }

    @ParameterizedTest
    @CsvSource({"1, FAILED, 1", "1, SUCCEEDED, 2", "2, FAILED, 2", "0, FAILED, 2"})
    void rejectsMismatchedAttemptOrExitStatus(int exit, String status, int attempt) throws Exception {
        pythonResult(exit, status, attempt);
        var result = handler.run(ctx);
        assertEquals("RESOLVE_PROCESS_FAILED", result.errorCode());
        assertEquals("播放解析进程异常，请切换线路或重试", result.errorMessage());
        verify(externals, never()).markResolved(eq(episodeId), anyString(), anyString());
    }

    @Test
    void clearsPreviousResultBeforeLaunchingPython() throws Exception {
        writeResult("FAILED", 2);
        doAnswer(call -> { throw new PythonTaskRunner.ProcessExitException(1, workDir.resolve("stderr")); })
                .when(python).run(any(), any(), any());
        assertEquals("RESOLVE_PROCESS_FAILED", handler.run(ctx).errorCode());
    }

    private void pythonResult(int exit, String status, int attempt) throws Exception {
        doAnswer(call -> {
            writeResult(status, attempt);
            if (exit != 0) {
                throw new PythonTaskRunner.ProcessExitException(exit, workDir.resolve("stderr"));
            }
            return null;
        }).when(python).run(any(), any(), any());
    }

    private void writeResult(String status, int attempt) throws Exception {
        Files.writeString(workDir.resolve("result.json"), mapper.writeValueAsString(Map.of(
                "schema_version", 1, "task", "external.resolve", "job_id", jobId, "attempt", attempt,
                "status", status, "error_code", "NO_VIDEO_FOUND", "message", "/private/worker-path",
                "play_url", "http://127.0.0.1/test.mp4")));
    }
}
