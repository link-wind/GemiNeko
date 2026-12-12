package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 影视片源管理服务：
 * - 所有 URL 与 DNS 防 SSRF 校验均在数据库事务外完成，严禁持锁占死 HikariCP 连接池；
 * - 写操作经 {@link TransactionTemplate} 提交后再失效 {@link CinemaCache} 并推进缓存代际号；
 * - 批量测活具备独立总时间预算与真中断取消能力。
 */
@Service
public class CinemaSourceService {

    private static final Pattern SOURCE_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final int MAX_NAME_LEN = 120;
    private static final int MAX_IMPORT_ENTRIES = 200;
    private static final int MAX_SUBSCRIPTION_BYTES = 2 * 1024 * 1024;
    private static final int MAX_BASE58_DECODED_BYTES = 512 * 1024;
    private static final int MAX_SUBSCRIPTION_REDIRECTS = 2;
    private static final Duration SUBSCRIPTION_TIMEOUT = Duration.ofSeconds(10);
    private static final String SUBSCRIPTION_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public record SourceUpsertRequest(
            String sourceKey,
            String name,
            String apiUrl,
            String detailUrl,
            Boolean isAdult,
            Boolean enabled,
            Integer priority) {
    }

    public record RejectedSite(String key, String reason) {
    }

    public record MoonTvImportResult(
            String mode,
            int imported,
            int updated,
            int skipped,
            int deleted,
            List<RejectedSite> rejected) {
    }

    public record SubscriptionImportRequest(
            String url,
            String rawText,
            String mode,
            Boolean dryRun) {
    }

    public record SubscriptionPreviewSite(
            String key,
            String name,
            String api,
            String detail,
            boolean isAdult,
            String action) {
    }

    public record SubscriptionImportResult(
            String mode,
            boolean dryRun,
            String format,
            int imported,
            int updated,
            int skipped,
            int deleted,
            List<SubscriptionPreviewSite> preview,
            List<RejectedSite> rejected) {
    }

    public record MoonTvSiteExport(String api, String name, String detail, boolean is_adult) {
    }

    public record MoonTvExport(int cache_time, Map<String, MoonTvSiteExport> api_site) {
    }

    private record ValidatedSite(
            String sourceKey,
            String name,
            String apiUrl,
            String detailUrl,
            boolean isAdult,
            int priority) {
    }

    private record ValidatedBatch(List<ValidatedSite> valid, List<RejectedSite> rejected) {
    }

    private final CinemaSourceRepository repository;
    private final CinemaUriValidator uriValidator;
    private final MacCmsClient macCmsClient;
    private final CinemaCache cache;
    private final TransactionTemplate tx;
    private final HttpClient subscriptionHttp;
    private final ObjectMapper objectMapper;
    private final ProviderResilienceGuard resilience;
    private final int maxConcurrency;
    private final int sourceTimeoutMs;
    private final ExecutorService checkExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public CinemaSourceService(CinemaSourceRepository repository,
                               CinemaUriValidator uriValidator,
                               MacCmsClient macCmsClient,
                               CinemaCache cache,
                               TransactionTemplate tx,
                               ExternalHttpClients httpClients,
                               ObjectMapper objectMapper,
                               ObjectProvider<ProviderResilienceGuard> resilienceProvider,
                               MangaShelfProperties props) {
        this.repository = repository;
        this.uriValidator = uriValidator;
        this.macCmsClient = macCmsClient;
        this.cache = cache;
        this.tx = tx;
        this.subscriptionHttp = httpClients.client(SUBSCRIPTION_TIMEOUT, HttpClient.Redirect.NEVER);
        this.objectMapper = objectMapper;
        this.resilience = resilienceProvider == null ? null : resilienceProvider.getIfAvailable();
        MangaShelfProperties.Cinema cfg = props.effectiveCinema();
        this.maxConcurrency = cfg.effectiveMaxConcurrency();
        this.sourceTimeoutMs = cfg.effectiveSourceTimeoutMs();
    }

    public List<CinemaSource> listAll() {
        return repository.findAll();
    }

    public CinemaSource create(SourceUpsertRequest req) {
        if (req == null) {
            throw new ApiException(400, "INVALID_REQUEST", "请求体不能为空。");
        }
        // DNS 与 URL 校验在事务外完成
        String key = normalizeSourceKey(req.sourceKey());
        String name = normalizeName(req.name());
        String apiUrl = uriValidator.parseAndValidate(req.apiUrl(), "apiUrl").toString();
        String detailUrl = validateOptionalDetailUrl(req.detailUrl());
        boolean isAdult = Boolean.TRUE.equals(req.isAdult());
        boolean enabled = req.enabled() == null || req.enabled();
        int priority = validatePriority(req.priority());

        CinemaSource created = tx.execute(status -> {
            if (repository.findBySourceKey(key).isPresent()) {
                throw new ApiException(409, "SOURCE_KEY_EXISTS", "片源标识已存在：" + key);
            }
            try {
                return repository.insert(key, name, apiUrl, detailUrl, isAdult, enabled, priority);
            } catch (DataIntegrityViolationException e) {
                throw new ApiException(409, "SOURCE_CONFLICT", "片源标识重复或字段不满足约束。");
            }
        });
        cache.invalidateAllMacCms();
        return created;
    }

    public CinemaSource update(UUID id, SourceUpsertRequest req) {
        if (req == null) {
            throw new ApiException(400, "INVALID_REQUEST", "请求体不能为空。");
        }
        // 预先在事务外完成外部 URL / DNS 校验
        String validatedKey = req.sourceKey() == null ? null : normalizeSourceKey(req.sourceKey());
        String validatedName = req.name() == null ? null : normalizeName(req.name());
        String validatedApiUrl = req.apiUrl() == null
                ? null
                : uriValidator.parseAndValidate(req.apiUrl(), "apiUrl").toString();
        String validatedDetailUrl = req.detailUrl() == null
                ? null
                : validateOptionalDetailUrl(req.detailUrl());
        Integer validatedPriority = req.priority() == null ? null : validatePriority(req.priority());

        CinemaSource updated = tx.execute(status -> {
            CinemaSource existing = repository.findById(id)
                    .orElseThrow(() -> new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在。"));

            String key = validatedKey == null ? existing.sourceKey() : validatedKey;
            String name = validatedName == null ? existing.name() : validatedName;
            String apiUrl = validatedApiUrl == null ? existing.apiUrl() : validatedApiUrl;
            String detailUrl = validatedDetailUrl == null ? existing.detailUrl() : validatedDetailUrl;
            boolean isAdult = req.isAdult() == null ? existing.isAdult() : req.isAdult();
            boolean enabled = req.enabled() == null ? existing.enabled() : req.enabled();
            int priority = validatedPriority == null ? existing.priority() : validatedPriority;
            boolean apiChanged = !apiUrl.equals(existing.apiUrl());

            if (!key.equals(existing.sourceKey()) && repository.findBySourceKey(key).isPresent()) {
                throw new ApiException(409, "SOURCE_KEY_EXISTS", "片源标识已存在：" + key);
            }
            try {
                return repository.update(id, key, name, apiUrl, detailUrl, isAdult, enabled, priority, apiChanged)
                        .orElseThrow(() -> new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在。"));
            } catch (DataIntegrityViolationException e) {
                throw new ApiException(409, "SOURCE_CONFLICT", "片源标识重复或字段不满足约束。");
            }
        });
        cache.invalidateAllMacCms();
        return updated;
    }

    public void delete(UUID id) {
        tx.executeWithoutResult(status -> {
            if (!repository.deleteById(id)) {
                throw new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在。");
            }
        });
        cache.invalidateAllMacCms();
    }

    /**
     * 兼容 MoonTV config.json 批量导入：
     * - 所有 URL / DNS SSRF 校验在数据库事务外逐条执行，绝不在事务内阻塞连接池；
     * - 最多支持单批 200 条站点；replace 模式下禁止空 api_site 或全部被拦截时误清空现有源。
     */
    public MoonTvImportResult importMoonTv(JsonNode body) {
        if (body == null || (!body.isObject() && !body.isArray())) {
            throw new ApiException(400, "INVALID_JSON", "导入内容必须是合法的 JSON 对象或数组。");
        }
        String mode = body.isObject() ? normalizeImportMode(body.path("mode").asText("merge")) : "merge";
        JsonNode configRoot = body.isObject() && body.has("config") && (body.get("config").isObject() || body.get("config").isArray())
                ? body.get("config") : body;
        ValidatedBatch batch = validateUniversalSites(configRoot, mode);
        MoonTvImportResult result = applyValidatedBatch(batch, mode);
        cache.invalidateAllMacCms();
        return result;
    }

    /**
     * 远端订阅与 Base58 配置预检 / 导入：
     * - url 与 rawText 二选一；自动识别明文 JSON 与标准 Base58 编码 MoonTV 配置；
     * - 远端拉取经 Redirect.NEVER（最多 2 跳逐跳 SSRF 校验）、2 MiB 上限、10s 超时与独立断路器保护；
     * - dryRun=true 时仅做全量校验与差异预览，不写库、不失效缓存。
     */
    public SubscriptionImportResult importSubscription(SubscriptionImportRequest req) {
        if (req == null) {
            throw new ApiException(400, "INVALID_REQUEST", "请求体不能为空。");
        }
        String mode = normalizeImportMode(req.mode());
        boolean dryRun = Boolean.TRUE.equals(req.dryRun());
        boolean hasUrl = req.url() != null && !req.url().isBlank();
        boolean hasRaw = req.rawText() != null && !req.rawText().isBlank();
        if (hasUrl == hasRaw) {
            throw new ApiException(400, "INVALID_REQUEST", "请提供订阅地址 url 或粘贴文本 rawText（二者选其一）。");
        }

        String rawPayload;
        if (hasUrl) {
            URI startUri = uriValidator.parseAndValidate(req.url().trim(), "url");
            rawPayload = fetchSubscriptionBody(startUri);
        } else {
            rawPayload = req.rawText();
            if (rawPayload.getBytes(StandardCharsets.UTF_8).length > MAX_SUBSCRIPTION_BYTES) {
                throw new ApiException(400, "SUBSCRIPTION_TOO_LARGE", "订阅内容超出 2 MiB 大小上限。");
            }
        }

        String trimmed = stripBom(rawPayload).trim();
        if (trimmed.isEmpty()) {
            throw new ApiException(400, "EMPTY_SUBSCRIPTION", "订阅内容为空。");
        }

        String format;
        String jsonText;
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            format = "json";
            jsonText = trimmed;
        } else {
            format = "base58";
            jsonText = Base58Codec.decodeToUtf8(trimmed, MAX_BASE58_DECODED_BYTES);
            String decodedTrimmed = jsonText.trim();
            if (decodedTrimmed.isEmpty() || (!decodedTrimmed.startsWith("{") && !decodedTrimmed.startsWith("["))) {
                throw new ApiException(400, "INVALID_SUBSCRIPTION_JSON", "Base58 解码后的内容不是合法的 JSON 配置。");
            }
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(jsonText);
        } catch (Exception e) {
            throw new ApiException(400, "INVALID_SUBSCRIPTION_JSON", "订阅配置 JSON 解析失败，请检查格式。");
        }
        if (root == null || (!root.isObject() && !root.isArray())) {
            throw new ApiException(400, "INVALID_SUBSCRIPTION_JSON", "订阅配置必须是 JSON 对象或数组。");
        }
        JsonNode configRoot = root.isObject() && root.has("config") && root.get("config").isObject()
                ? root.get("config") : root;
        String detectedFormat = detectConfigFormat(format, configRoot);
        ValidatedBatch batch = validateUniversalSites(configRoot, mode);

        // 先计算逐条变更预览（ADD / UPDATE / SKIP）
        Map<String, CinemaSource> existingByKey = new LinkedHashMap<>();
        for (CinemaSource s : repository.findAll()) {
            existingByKey.put(s.sourceKey(), s);
        }
        List<SubscriptionPreviewSite> preview = new ArrayList<>(batch.valid().size());
        int estImported = 0;
        int estUpdated = 0;
        int estSkipped = 0;
        Set<String> keepKeys = new LinkedHashSet<>();
        for (ValidatedSite site : batch.valid()) {
            keepKeys.add(site.sourceKey());
            CinemaSource existing = existingByKey.get(site.sourceKey());
            String action;
            if (existing == null) {
                action = "ADD";
                estImported++;
            } else if (isUnchanged(existing, site)) {
                action = "SKIP";
                estSkipped++;
            } else {
                action = "UPDATE";
                estUpdated++;
            }
            preview.add(new SubscriptionPreviewSite(
                    site.sourceKey(), site.name(), site.apiUrl(), site.detailUrl(), site.isAdult(), action));
        }
        int estDeleted = 0;
        if ("replace".equals(mode)) {
            for (String existingKey : existingByKey.keySet()) {
                if (!keepKeys.contains(existingKey)) {
                    estDeleted++;
                }
            }
        }

        if (dryRun) {
            return new SubscriptionImportResult(
                    mode, true, detectedFormat, estImported, estUpdated, estSkipped, estDeleted,
                    List.copyOf(preview), batch.rejected());
        }

        MoonTvImportResult applied = applyValidatedBatch(batch, mode);
        cache.invalidateAllMacCms();
        return new SubscriptionImportResult(
                mode, false, detectedFormat, applied.imported(), applied.updated(), applied.skipped(), applied.deleted(),
                List.copyOf(preview), applied.rejected());
    }

    private String fetchSubscriptionBody(URI startUri) {
        ProviderResilienceGuard.CheckedSupplier<String> action = () -> doFetchSubscription(startUri);
        try {
            if (resilience != null) {
                return resilience.execute("cinema:subscription", "fetch", action);
            }
            return action.get();
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "SUBSCRIPTION_UNAVAILABLE", "远端订阅拉取触发保护熔断，请稍后重试。");
        } catch (ApiException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            throw new ApiException(504, "SUBSCRIPTION_TIMEOUT", "拉取远端订阅超时（10s），请检查网络或改用粘贴导入。");
        } catch (Exception e) {
            throw new ApiException(502, "SUBSCRIPTION_FETCH_FAILED", "拉取远端订阅失败，请确认地址可公开访问且内容合法。");
        }
    }

    private String doFetchSubscription(URI startUri) throws Exception {
        long deadlineNanos = System.nanoTime() + SUBSCRIPTION_TIMEOUT.toNanos();
        URI current = startUri; // 已在入口完成防 SSRF 校验
        for (int hop = 0; hop <= MAX_SUBSCRIPTION_REDIRECTS; hop++) {
            long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainMs <= 0) {
                throw new HttpTimeoutException("远端订阅拉取超时");
            }
            HttpRequest req = HttpRequest.newBuilder(current)
                    .timeout(Duration.ofMillis(remainMs))
                    .header("User-Agent", SUBSCRIPTION_UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = subscriptionHttp.send(
                    req, BoundedBodyHandler.ofMaxBytes(MAX_SUBSCRIPTION_BYTES, "2 MiB"));
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                String loc = resp.headers().firstValue("Location").orElse("");
                if (loc.isBlank() || hop == MAX_SUBSCRIPTION_REDIRECTS) {
                    throw new IOException("远端订阅重定向过多或缺少 Location");
                }
                URI next;
                try {
                    next = current.resolve(loc.trim());
                } catch (IllegalArgumentException e) {
                    throw new ApiException(400, "SUBSCRIPTION_INVALID_REDIRECT", "远端订阅返回了非法重定向地址。");
                }
                current = uriValidator.parseAndValidate(next.toString(), "redirectLocation");
                continue;
            }
            if (status >= 400 && status < 500 && status != 429) {
                // 上游 4xx 错链不触发全局订阅断路器
                throw new ApiException(400, "SUBSCRIPTION_UPSTREAM_CLIENT_ERROR",
                        "远端订阅地址返回 HTTP " + status + "，请确认订阅链接可公开访问。");
            }
            if (status < 200 || status >= 300) {
                throw new IOException("远端订阅返回 HTTP " + status);
            }
            return new String(resp.body(), StandardCharsets.UTF_8);
        }
        throw new IOException("远端订阅重定向超出上限");
    }

    private static String normalizeImportMode(String rawMode) {
        String mode = (rawMode == null || rawMode.isBlank()) ? "merge" : rawMode.trim().toLowerCase(Locale.ROOT);
        if (!"merge".equals(mode) && !"replace".equals(mode)) {
            throw new ApiException(400, "INVALID_MODE", "导入模式仅支持 merge 或 replace。");
        }
        return mode;
    }

    private static String detectConfigFormat(String transportFormat, JsonNode configRoot) {
        if ("base58".equals(transportFormat)) {
            return "base58";
        }
        if (configRoot.isObject() && configRoot.has("api_site") && configRoot.get("api_site").isObject()) {
            return "json";
        }
        if (configRoot.isObject() && configRoot.has("sites") && configRoot.get("sites").isArray()) {
            return "tvbox";
        }
        if (configRoot.isArray() || (configRoot.isObject() && configRoot.has("apis") && configRoot.get("apis").isArray())) {
            return "libretv";
        }
        return transportFormat;
    }

    /** 统一解析 MoonTV (api_site)、TVBox (sites[], type=1) 与 LibreTV (apis[] / 顶层数组) 配置。 */
    private ValidatedBatch validateUniversalSites(JsonNode configRoot, String mode) {
        if (configRoot.isObject() && configRoot.has("api_site") && configRoot.get("api_site").isObject()) {
            return validateMoonTvSites(configRoot, mode);
        }
        if (configRoot.isObject() && configRoot.has("sites") && configRoot.get("sites").isArray()) {
            return validateSiteArray(configRoot.get("sites"), mode, true);
        }
        if (configRoot.isObject() && configRoot.has("apis") && configRoot.get("apis").isArray()) {
            return validateSiteArray(configRoot.get("apis"), mode, false);
        }
        if (configRoot.isArray()) {
            return validateSiteArray(configRoot, mode, false);
        }
        throw new ApiException(400, "MISSING_API_SITE",
                "未识别的配置格式：需要 MoonTV (api_site)、TVBox (sites) 或 LibreTV (apis) 结构。");
    }

    private ValidatedBatch validateSiteArray(JsonNode arrayNode, String mode, boolean tvBoxMode) {
        if (arrayNode.size() > MAX_IMPORT_ENTRIES) {
            throw new ApiException(400, "IMPORT_TOO_LARGE",
                    "单次最多导入 " + MAX_IMPORT_ENTRIES + " 个片源，当前包含 " + arrayNode.size() + " 条。");
        }
        if ("replace".equals(mode) && arrayNode.isEmpty()) {
            throw new ApiException(400, "REPLACE_EMPTY_NOT_ALLOWED",
                    "replace 模式至少需要包含 1 条合法片源，如需清空请逐条删除。");
        }

        List<ValidatedSite> valid = new ArrayList<>();
        List<RejectedSite> rejected = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        int index = 0;

        for (JsonNode siteNode : arrayNode) {
            index++;
            if (siteNode == null || !siteNode.isObject()) {
                rejected.add(new RejectedSite("#" + index, "站点条目必须是 JSON 对象"));
                continue;
            }
            String rawKey = siteNode.path("key").asText("").trim();
            String name = siteNode.path("name").asText("").trim();
            String labelKey = !rawKey.isBlank() ? rawKey : (!name.isBlank() ? name : "#" + index);

            if (tvBoxMode && siteNode.has("type")) {
                int siteType = siteNode.path("type").asInt(-1);
                if (siteType != 1) {
                    rejected.add(new RejectedSite(labelKey,
                            "TVBox 仅支持 type=1（MacCMS V10 JSON）站点，已跳过 type=" + siteType));
                    continue;
                }
            }
            if (name.isBlank()) {
                rejected.add(new RejectedSite(labelKey, "缺少必填字段 name"));
                continue;
            }
            if (name.length() > MAX_NAME_LEN) {
                name = name.substring(0, MAX_NAME_LEN);
            }
            String rawApi = siteNode.path("api").asText("").trim();
            if (rawApi.isBlank()) {
                rejected.add(new RejectedSite(labelKey, "缺少必填字段 api"));
                continue;
            }
            URI validatedApiUri;
            try {
                validatedApiUri = uriValidator.parseAndValidate(rawApi, "api");
            } catch (ApiException e) {
                rejected.add(new RejectedSite(labelKey, e.getMessage()));
                continue;
            }
            String rawDetail = siteNode.path("detail").asText("").trim();
            String validatedDetail = "";
            if (!rawDetail.isBlank()) {
                try {
                    validatedDetail = uriValidator.parseAndValidate(rawDetail, "detail").toString();
                } catch (ApiException e) {
                    rejected.add(new RejectedSite(labelKey, "detail 地址无效：" + e.getMessage()));
                    continue;
                }
            }

            String normKey = deriveArraySourceKey(rawKey, validatedApiUri);
            if (!seenKeys.add(normKey)) {
                rejected.add(new RejectedSite(labelKey, "导入清单中存在重复的片源标识：" + normKey));
                continue;
            }
            boolean isAdult = siteNode.path("is_adult").asBoolean(false)
                    || siteNode.path("adult").asBoolean(false);
            int priority = Math.min(10000, index * 10);
            valid.add(new ValidatedSite(normKey, name, validatedApiUri.toString(), validatedDetail, isAdult, priority));
        }

        if ("replace".equals(mode) && valid.isEmpty()) {
            throw new ApiException(400, "IMPORT_ALL_REJECTED",
                    "replace 模式下全部条目均未通过校验，已中止替换以保护现有片源。");
        }
        return new ValidatedBatch(List.copyOf(valid), List.copyOf(rejected));
    }

    static String deriveArraySourceKey(String rawKey, URI apiUri) {
        if (rawKey != null && !rawKey.isBlank()) {
            String slug = sanitizeSlug(rawKey);
            if (SOURCE_KEY_PATTERN.matcher(slug).matches()) {
                return slug;
            }
        }
        String host = apiUri.getHost() == null ? "src" : apiUri.getHost().toLowerCase(Locale.ROOT);
        String hostSlug = sanitizeSlug(host.replace('.', '_'));
        if (hostSlug.length() > 48) {
            hostSlug = hostSlug.substring(0, 48);
        }
        if (hostSlug.isEmpty() || !Character.isLetterOrDigit(hostSlug.charAt(0))) {
            hostSlug = "src";
        }
        String hash = shortSha256Hex(apiUri.toString());
        return hostSlug + "_" + hash;
    }

    private static String sanitizeSlug(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), 64));
        for (int i = 0; i < lower.length() && sb.length() < 64; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else if (c == '.' || c == ' ') {
                sb.append('_');
            }
        }
        while (!sb.isEmpty() && !Character.isLetterOrDigit(sb.charAt(0))) {
            sb.deleteCharAt(0);
        }
        return sb.toString();
    }

    private static String shortSha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xFF));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private ValidatedBatch validateMoonTvSites(JsonNode configRoot, String mode) {
        JsonNode apiSite = configRoot.get("api_site");
        if (apiSite == null || !apiSite.isObject()) {
            throw new ApiException(400, "MISSING_API_SITE", "缺少标准 MoonTV api_site 对象字段。");
        }
        if (apiSite.size() > MAX_IMPORT_ENTRIES) {
            throw new ApiException(400, "IMPORT_TOO_LARGE",
                    "单次最多导入 " + MAX_IMPORT_ENTRIES + " 个片源，当前包含 " + apiSite.size() + " 条。");
        }
        if ("replace".equals(mode) && apiSite.isEmpty()) {
            throw new ApiException(400, "REPLACE_EMPTY_NOT_ALLOWED",
                    "replace 模式至少需要包含 1 条合法片源，如需清空请逐条删除。");
        }

        List<ValidatedSite> valid = new ArrayList<>();
        List<RejectedSite> rejected = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        int index = 0;

        for (Map.Entry<String, JsonNode> entry : apiSite.properties()) {
            index++;
            String rawKey = entry.getKey() == null ? "" : entry.getKey().trim();
            String normKey = rawKey.toLowerCase(Locale.ROOT);
            JsonNode siteNode = entry.getValue();
            if (!SOURCE_KEY_PATTERN.matcher(normKey).matches()) {
                rejected.add(new RejectedSite(rawKey, "source_key 仅允许小写字母、数字、下划线或连字符，且须以字母或数字开头"));
                continue;
            }
            if (!seenKeys.add(normKey)) {
                rejected.add(new RejectedSite(rawKey, "导入清单中存在重复的 source_key（忽略大小写冲突）"));
                continue;
            }
            if (siteNode == null || !siteNode.isObject()) {
                rejected.add(new RejectedSite(rawKey, "站点条目必须是 JSON 对象"));
                continue;
            }
            String name = siteNode.path("name").asText("").trim();
            if (name.isBlank()) {
                rejected.add(new RejectedSite(rawKey, "缺少必填字段 name"));
                continue;
            }
            if (name.length() > MAX_NAME_LEN) {
                name = name.substring(0, MAX_NAME_LEN);
            }
            String rawApi = siteNode.path("api").asText("").trim();
            if (rawApi.isBlank()) {
                rejected.add(new RejectedSite(rawKey, "缺少必填字段 api"));
                continue;
            }
            String validatedApi;
            try {
                validatedApi = uriValidator.parseAndValidate(rawApi, "api").toString();
            } catch (ApiException e) {
                rejected.add(new RejectedSite(rawKey, e.getMessage()));
                continue;
            }
            String rawDetail = siteNode.path("detail").asText("").trim();
            String validatedDetail = "";
            if (!rawDetail.isBlank()) {
                try {
                    validatedDetail = uriValidator.parseAndValidate(rawDetail, "detail").toString();
                } catch (ApiException e) {
                    rejected.add(new RejectedSite(rawKey, "detail 地址无效：" + e.getMessage()));
                    continue;
                }
            }
            boolean isAdult = siteNode.path("is_adult").asBoolean(false)
                    || siteNode.path("adult").asBoolean(false);
            int priority = Math.min(10000, index * 10);
            valid.add(new ValidatedSite(normKey, name, validatedApi, validatedDetail, isAdult, priority));
        }

        if ("replace".equals(mode) && valid.isEmpty()) {
            throw new ApiException(400, "IMPORT_ALL_REJECTED",
                    "replace 模式下全部条目均未通过校验，已中止替换以保护现有片源。");
        }
        return new ValidatedBatch(List.copyOf(valid), List.copyOf(rejected));
    }

    private MoonTvImportResult applyValidatedBatch(ValidatedBatch batch, String mode) {
        return tx.execute(status -> {
            int imported = 0;
            int updated = 0;
            int skipped = 0;
            Set<String> keepKeys = new LinkedHashSet<>();

            try {
                for (ValidatedSite site : batch.valid()) {
                    keepKeys.add(site.sourceKey());
                    var existingOpt = repository.findBySourceKey(site.sourceKey());
                    if (existingOpt.isEmpty()) {
                        repository.insert(site.sourceKey(), site.name(), site.apiUrl(), site.detailUrl(),
                                site.isAdult(), true, site.priority());
                        imported++;
                    } else {
                        CinemaSource existing = existingOpt.get();
                        boolean apiChanged = !existing.apiUrl().equals(site.apiUrl());
                        if (isUnchanged(existing, site)) {
                            skipped++;
                        } else {
                            repository.update(existing.id(), existing.sourceKey(), site.name(), site.apiUrl(),
                                    site.detailUrl(), site.isAdult(), existing.enabled(), existing.priority(), apiChanged);
                            updated++;
                        }
                    }
                }
                int deleted = "replace".equals(mode) ? repository.deleteBySourceKeysNotIn(keepKeys) : 0;
                return new MoonTvImportResult(mode, imported, updated, skipped, deleted, batch.rejected());
            } catch (DataIntegrityViolationException e) {
                throw new ApiException(409, "SOURCE_CONFLICT", "导入片源时发生约束冲突，请检查配置内容。");
            }
        });
    }

    private static boolean isUnchanged(CinemaSource existing, ValidatedSite site) {
        return existing.apiUrl().equals(site.apiUrl())
                && existing.name().equals(site.name())
                && existing.detailUrl().equals(site.detailUrl())
                && existing.isAdult() == site.isAdult();
    }

    private static String stripBom(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    public MoonTvExport exportMoonTv() {
        Map<String, MoonTvSiteExport> sites = new LinkedHashMap<>();
        for (CinemaSource s : repository.findAll()) {
            sites.put(s.sourceKey(), new MoonTvSiteExport(s.apiUrl(), s.name(), s.detailUrl(), s.isAdult()));
        }
        return new MoonTvExport(7200, sites);
    }

    /** 单源实时测活（网络调用在数据库事务外执行，不占用连接池）。 */
    public CinemaSource checkOne(UUID id) {
        CinemaSource source = repository.findById(id)
                .orElseThrow(() -> new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在。"));
        MacCmsClient.CheckResult result = macCmsClient.checkSource(source);
        repository.updateHealth(
                source.id(),
                Instant.now(),
                result.ok() ? "OK" : "FAILED",
                result.latencyMs(),
                result.ok() ? "" : result.error());
        cache.invalidateAllMacCms();
        return repository.findById(id).orElse(source);
    }

    /** 并发测活所有已启用片源，附带总超时预算与线程中断收尾。 */
    public List<CinemaSource> checkAllEnabled() {
        List<CinemaSource> targets = repository.findEnabled(true);
        if (targets.isEmpty()) {
            return List.of();
        }
        int concurrency = Math.max(1, maxConcurrency);
        int batches = (targets.size() + concurrency - 1) / concurrency;
        long totalBudgetMs = Math.max(15_000L, Math.min(45_000L, (long) batches * sourceTimeoutMs + 3_000L));
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);

        Semaphore permits = new Semaphore(concurrency);
        List<Future<Void>> futures = new ArrayList<>(targets.size());
        for (CinemaSource source : targets) {
            futures.add(checkExecutor.submit(() -> {
                long waitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                if (waitMs == 0L || !permits.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) {
                    repository.updateHealth(source.id(), Instant.now(), "FAILED", sourceTimeoutMs, "批量测活排队超时");
                    return null;
                }
                try {
                    MacCmsClient.CheckResult result = macCmsClient.checkSource(source);
                    repository.updateHealth(
                            source.id(),
                            Instant.now(),
                            result.ok() ? "OK" : "FAILED",
                            result.latencyMs(),
                            result.ok() ? "" : result.error());
                } finally {
                    permits.release();
                }
                return null;
            }));
        }

        for (int i = 0; i < targets.size(); i++) {
            Future<Void> future = futures.get(i);
            CinemaSource source = targets.get(i);
            long remainMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                future.get(remainMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                repository.updateHealth(source.id(), Instant.now(), "FAILED", sourceTimeoutMs, "批量测活超出总预算");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
            } catch (Exception ignored) {
                // 单源错误已在任务内回写
            }
        }
        cache.invalidateAllMacCms();
        return repository.findAll();
    }

    private String normalizeSourceKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "INVALID_SOURCE_KEY", "sourceKey 不能为空。");
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        if (!SOURCE_KEY_PATTERN.matcher(key).matches()) {
            throw new ApiException(400, "INVALID_SOURCE_KEY",
                    "sourceKey 仅允许小写字母、数字、下划线与连字符，且须以字母或数字开头（最多 64 字符）。");
        }
        return key;
    }

    private String normalizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "INVALID_SOURCE_NAME", "片源名称不能为空。");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_NAME_LEN) {
            throw new ApiException(400, "INVALID_SOURCE_NAME", "片源名称最多 120 字符。");
        }
        return trimmed;
    }

    private String validateOptionalDetailUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return uriValidator.parseAndValidate(raw, "detailUrl").toString();
    }

    private int validatePriority(Integer priority) {
        int value = priority == null ? 100 : priority;
        if (value < 0 || value > 10000) {
            throw new ApiException(400, "INVALID_PRIORITY", "优先级必须在 0..10000 之间。");
        }
        return value;
    }

    @PreDestroy
    void shutdown() {
        checkExecutor.shutdownNow();
    }
}
