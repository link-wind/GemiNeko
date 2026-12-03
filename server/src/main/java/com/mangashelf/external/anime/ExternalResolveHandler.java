package com.mangashelf.external.anime;

import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.JobHandler;
import com.mangashelf.ingestion.JobResult;
import com.mangashelf.ingestion.PythonTaskRunner;
import com.mangashelf.ingestion.TaskSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * external.resolve：无头浏览器嗅探外部剧集页视频直链（M7 design.md D5）。
 * 结果落 external_episodes.resolved_url（领域状态在集上行，design.md D2）。
 */
@Component
public class ExternalResolveHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(ExternalResolveHandler.class);
    /** Playwright 嗅探超时：正常站点 3–5s 出流，18s 收紧避免无流页面长时间阻塞队列。 */
    private static final int SNIFF_TIMEOUT_SECONDS = 18;

    private final ExternalRepository externals;
    private final PythonTaskRunner python;
    private final ObjectMapper objectMapper;

    public ExternalResolveHandler(ExternalRepository externals, PythonTaskRunner python,
                                  ObjectMapper objectMapper) {
        this.externals = externals;
        this.python = python;
        this.objectMapper = objectMapper;
    }

    @Override
    public String kind() {
        return Job.KIND_EXTERNAL_RESOLVE;
    }

    @Override
    public JobResult run(JobContext ctx) throws Exception {
        Job job = ctx.job();
        ExternalEpisode episode = externals.findEpisode(job.externalEpisodeId()).orElse(null);
        if (episode == null) {
            return JobResult.failure("EPISODE_NOT_FOUND", "外部集不存在");
        }

        String cookie = externals.findSource(episode.sourceId())
                .map(ExternalSource::cookie).orElse("");
        var params = new java.util.HashMap<String, Object>();
        params.put("episode_url", episode.episodeUrl());
        params.put("timeout_seconds", SNIFF_TIMEOUT_SECONDS);
        if (cookie != null && !cookie.isBlank()) {
            params.put("cookie", cookie);
        }
        TaskSpec spec = new TaskSpec(TaskSpec.SCHEMA_VERSION, job.id(), ctx.attempt(),
                "external.resolve", List.of(), "output", null, params);
        Path resultPath = ctx.workDir().resolve("result.json");
        boolean reportedFailure = false;
        try {
            Files.createDirectories(ctx.workDir());
            Files.deleteIfExists(resultPath);
            python.run(ctx.workDir(), spec, line -> ctx.progress().emit(line.stage(), line.message()));
        } catch (PythonTaskRunner.ProcessExitException e) {
            if (e.exitCode() != 1) {
                return processFailed(job, "退出码 " + e.exitCode());
            }
            reportedFailure = true;
        } catch (IOException e) {
            return processFailed(job, e.getClass().getSimpleName());
        }

        JsonNode result;
        try {
            result = objectMapper.readTree(Files.readString(resultPath));
        } catch (IOException | JacksonException e) {
            return processFailed(job, "无法读取结果清单");
        }
        if (result == null || !spec.jobId().toString().equals(result.path("job_id").asText())
                || !spec.task().equals(result.path("task").asText())
                || !result.path("schema_version").isIntegralNumber()
                || !result.path("schema_version").canConvertToInt()
                || result.path("schema_version").intValue() != spec.schemaVersion()
                || !result.path("attempt").isIntegralNumber()
                || !result.path("attempt").canConvertToInt()
                || result.path("attempt").intValue() != spec.attempt()
                || !(reportedFailure ? "FAILED" : "SUCCEEDED").equals(result.path("status").asText())) {
            return processFailed(job, "清单与当前执行不符");
        }
        if (reportedFailure) {
            return reportedFailure(job, result.path("error_code").asText());
        }
        String playUrl = result.path("play_url").asText("");
        if (playUrl.isBlank()) {
            return processFailed(job, "成功清单缺少有效播放地址");
        }
        String playKind = result.path("play_kind").asText("hls");
        externals.markResolved(episode.id(), playUrl, playKind);
        ctx.progress().emit("resolve", "已获得播放直链");
        log.info("job {} resolved episode {}", job.id(), episode.id());
        return JobResult.success("resolved");
    }

    private static JobResult reportedFailure(Job job, String code) {
        JobResult failure = switch (code) {
            case "NO_VIDEO_FOUND" -> JobResult.failure(code, "在该线路未找到可播放的视频流");
            case "NO_EPISODE_URL" -> JobResult.failure(code, "当前剧集缺少播放来源");
            case "PLAYWRIGHT_MISSING" -> JobResult.failure(code, "当前播放解析服务不可用");
            default -> JobResult.failure("RESOLVE_FAILED", "视频解析失败，请切换线路或重试");
        };
        log.info("job {} external resolve failed: {}", job.id(), failure.errorCode());
        return failure;
    }

    private static JobResult processFailed(Job job, String reason) {
        log.warn("job {} external resolve process failed: {}", job.id(), reason);
        return JobResult.failure("RESOLVE_PROCESS_FAILED", "播放解析进程异常，请切换线路或重试");
    }
}
