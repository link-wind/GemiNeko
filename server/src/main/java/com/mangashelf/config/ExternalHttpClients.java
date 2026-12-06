package com.mangashelf.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 全仓统一的外部 HTTP 客户端工厂（Wave 4-A）：
 * - 按不可变规格键（连接超时、重定向策略、HTTP 版本、代理模式与地址）缓存复用长生命周期 {@link HttpClient}；
 * - 统一通过 {@link PreDestroy} 优雅关闭全部共享实例，杜绝各处散落 {@code HttpClient.newBuilder()} 导致的线程与句柄泄漏；
 * - 调用方借用的共享实例由本工厂统一管理生命周期，调用方不得自行 {@code close()}。
 */
@Component
public class ExternalHttpClients implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ExternalHttpClients.class);
    private static final Path DOCKER_ENV_MARKER = Path.of("/.dockerenv");

    public enum ProxyMode {
        /** 沿用 JVM 默认代理配置。 */
        SYSTEM,
        /** 显式直连（{@link HttpClient.Builder#NO_PROXY}），不走环境代理。 */
        DIRECT,
        /** 显式指定的 HTTP 代理主机与端口。 */
        EXPLICIT
    }

    public record ClientSpec(
            Duration connectTimeout,
            HttpClient.Redirect followRedirects,
            HttpClient.Version version,
            ProxyMode proxyMode,
            String proxyHost,
            int proxyPort
    ) {
        public ClientSpec {
            Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空");
            if (connectTimeout.isZero() || connectTimeout.isNegative()) {
                throw new IllegalArgumentException("connectTimeout 必须大于 0");
            }
            followRedirects = followRedirects == null ? HttpClient.Redirect.NEVER : followRedirects;
            proxyMode = proxyMode == null ? ProxyMode.SYSTEM : proxyMode;
            if (proxyMode == ProxyMode.EXPLICIT) {
                if (proxyHost == null || proxyHost.isBlank()) {
                    throw new IllegalArgumentException("EXPLICIT 代理模式必须指定 proxyHost");
                }
                if (proxyPort < 1 || proxyPort > 65535) {
                    throw new IllegalArgumentException("代理端口必须在 1..65535 之间：" + proxyPort);
                }
                proxyHost = proxyHost.trim().toLowerCase(Locale.ROOT);
            } else {
                proxyHost = null;
                proxyPort = -1;
            }
        }
    }

    private final Object lock = new Object();
    private final Map<ClientSpec, HttpClient> clients = new HashMap<>();
    private final boolean dockerEnvironment;
    private boolean closed = false;

    public ExternalHttpClients() {
        this(Files.exists(DOCKER_ENV_MARKER));
    }

    @Autowired
    public ExternalHttpClients(ObjectProvider<MeterRegistry> registry) {
        this(registry.getIfAvailable());
    }

    ExternalHttpClients(MeterRegistry registry) {
        this();
        if (registry != null) {
            Gauge.builder("mangashelf.http.clients.active", this, ExternalHttpClients::activeClientCount)
                    .description("Current number of shared external HTTP clients")
                    .register(registry);
        }
    }

    ExternalHttpClients(boolean dockerEnvironment) {
        this.dockerEnvironment = dockerEnvironment;
    }

    /** 标准客户端（沿用 JVM 默认代理与 HTTP 版本）。 */
    public HttpClient client(Duration connectTimeout, HttpClient.Redirect followRedirects) {
        return getOrCreate(new ClientSpec(connectTimeout, followRedirects, null, ProxyMode.SYSTEM, null, -1));
    }

    /** 显式直连客户端（{@code NO_PROXY}）。 */
    public HttpClient direct(Duration connectTimeout, HttpClient.Redirect followRedirects,
                             HttpClient.Version version) {
        return getOrCreate(new ClientSpec(connectTimeout, followRedirects, version, ProxyMode.DIRECT, null, -1));
    }

    /**
     * 可选 HTTP 代理客户端（用于 Bangumi / AniList 等）：
     * 空白时走 {@link ProxyMode#SYSTEM}；非空时解析 {@code http://host:port} 或 {@code host:port}（缺端口默认 80），
     * 容器内回环地址（{@code 127.0.0.1} / {@code localhost}）自动改写为 {@code host.docker.internal}。
     */
    public HttpClient optionalHttpProxy(String proxyUrl, Duration connectTimeout,
                                        HttpClient.Redirect followRedirects) {
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return client(connectTimeout, followRedirects);
        }
        URI uri = resolveOptionalProxyUri(proxyUrl, dockerEnvironment);
        int port = uri.getPort() == -1 ? 80 : uri.getPort();
        return getOrCreate(new ClientSpec(
                connectTimeout, followRedirects, null, ProxyMode.EXPLICIT, uri.getHost(), port));
    }

    /**
     * 严格校验 HTTP 代理客户端（用于哔哩/拷贝在线客户端）：
     * 空白时走显式直连 {@link ProxyMode#DIRECT}；
     * 非空时严格要求 {@code http://host:port}（无凭据、无 query/fragment、无非根路径），非法时抛出带精确提示的 {@link IllegalArgumentException}。
     */
    public HttpClient strictHttpProxy(String proxyUrl, String invalidMessage, Duration connectTimeout,
                                      HttpClient.Redirect followRedirects, HttpClient.Version version) {
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return direct(connectTimeout, followRedirects, version);
        }
        URI target = parseStrictHttpProxy(proxyUrl, invalidMessage);
        return getOrCreate(new ClientSpec(
                connectTimeout, followRedirects, version, ProxyMode.EXPLICIT, target.getHost(), target.getPort()));
    }

    /**
     * 宽容 HTTP 代理客户端（用于后台批量同步）：
     * 空白或非法代理地址时记录不含凭据的告警日志并降级为显式直连 {@link ProxyMode#DIRECT}。
     */
    public HttpClient lenientHttpProxy(String proxyUrl, Duration connectTimeout,
                                       HttpClient.Redirect followRedirects, HttpClient.Version version) {
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return direct(connectTimeout, followRedirects, version);
        }
        try {
            URI target = parseStrictHttpProxy(proxyUrl, "代理必须是带端口且不含凭据的 http 地址");
            return getOrCreate(new ClientSpec(
                    connectTimeout, followRedirects, version, ProxyMode.EXPLICIT, target.getHost(), target.getPort()));
        } catch (IllegalArgumentException e) {
            log.warn("ignoring invalid proxy {}: {}", sanitizeProxyForLog(proxyUrl), e.getMessage());
            return direct(connectTimeout, followRedirects, version);
        }
    }

    public HttpClient getOrCreate(ClientSpec spec) {
        Objects.requireNonNull(spec, "spec 不能为空");
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("ExternalHttpClients 已关闭，无法创建新的 HttpClient");
            }
            HttpClient existing = clients.get(spec);
            if (existing != null) {
                return existing;
            }
            HttpClient created = buildClient(spec);
            clients.put(spec, created);
            return created;
        }
    }

    public int activeClientCount() {
        synchronized (lock) {
            return clients.size();
        }
    }

    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /** 解析可选代理地址；在 Docker 容器内将回环地址改写为 host.docker.internal。 */
    public static URI resolveOptionalProxyUri(String rawProxy, boolean inDocker) {
        if (rawProxy == null || rawProxy.isBlank()) {
            throw new IllegalArgumentException("代理地址不能为空");
        }
        String trimmed = rawProxy.trim();
        String normalized = trimmed.contains("://") ? trimmed : "http://" + trimmed;
        URI uri;
        try {
            uri = URI.create(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("可选代理格式无效：" + sanitizeProxyForLog(rawProxy));
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("可选代理仅支持 http 协议：" + sanitizeProxyForLog(rawProxy));
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("可选代理不支持内嵌凭据：" + sanitizeProxyForLog(rawProxy));
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("代理缺少主机名：" + sanitizeProxyForLog(rawProxy));
        }
        String path = uri.getPath();
        if (uri.getQuery() != null || uri.getFragment() != null
                || (path != null && !path.isEmpty() && !"/".equals(path))) {
            throw new IllegalArgumentException("可选代理不支持路径或查询参数：" + sanitizeProxyForLog(rawProxy));
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("代理端口无效：" + port);
        }
        boolean loopback = "127.0.0.1".equals(host)
                || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
        if (inDocker && loopback) {
            try {
                URI rewritten = new URI("http", null, "host.docker.internal", port, null, null, null);
                log.warn("HTTP proxy {} points to loopback inside Docker container; rewriting to {}",
                        sanitizeProxyForLog(uri.toString()), sanitizeProxyForLog(rewritten.toString()));
                return rewritten;
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("容器代理地址改写失败：" + sanitizeProxyForLog(rawProxy));
            }
        }
        return uri;
    }

    private static URI parseStrictHttpProxy(String rawProxy, String invalidMessage) {
        String message = (invalidMessage == null || invalidMessage.isBlank())
                ? "HTTP 代理必须是带端口且不含凭据的 http 地址" : invalidMessage;
        URI target;
        try {
            target = URI.create(rawProxy.trim());
        } catch (IllegalArgumentException e) {
            // 不附加原始 cause，避免含明文凭据的代理串经异常栈泄入日志（DESIGN 19）
            throw new IllegalArgumentException(message);
        }
        String path = target.getPath();
        if (!"http".equals(target.getScheme())
                || target.getHost() == null || target.getHost().isBlank()
                || target.getUserInfo() != null
                || target.getPort() < 1 || target.getPort() > 65535
                || target.getQuery() != null
                || target.getFragment() != null
                || (path != null && !path.isEmpty() && !"/".equals(path))) {
            throw new IllegalArgumentException(message);
        }
        return target;
    }

    private static HttpClient buildClient(ClientSpec spec) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(spec.connectTimeout())
                .followRedirects(spec.followRedirects());
        if (spec.version() != null) {
            builder.version(spec.version());
        }
        if (spec.proxyMode() == ProxyMode.DIRECT) {
            builder.proxy(HttpClient.Builder.NO_PROXY);
        } else if (spec.proxyMode() == ProxyMode.EXPLICIT) {
            // createUnresolved：避免在锁内阻塞 DNS 解析，且代理域名 IP 变更时可动态解析
            builder.proxy(ProxySelector.of(InetSocketAddress.createUnresolved(spec.proxyHost(), spec.proxyPort())));
        }
        return builder.build();
    }

    /** 脱敏日志中的代理地址，剥离可能误填的 user:pass 凭据与路径/查询串。 */
    static String sanitizeProxyForLog(String rawProxy) {
        if (rawProxy == null) return "<null>";
        String trimmed = rawProxy.trim();
        try {
            URI uri = URI.create(trimmed.contains("://") ? trimmed : "http://" + trimmed);
            if (uri.getHost() != null) {
                String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
                return scheme + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
            }
        } catch (IllegalArgumentException ignored) {
            // 回落至简单掩码
        }
        int at = trimmed.lastIndexOf('@');
        if (at >= 0) {
            String hostPart = trimmed.substring(at + 1);
            int cut = hostPart.length();
            for (char sep : new char[]{'/', '?', '#'}) {
                int idx = hostPart.indexOf(sep);
                if (idx >= 0 && idx < cut) cut = idx;
            }
            return "<redacted>@" + hostPart.substring(0, cut);
        }
        return "<invalid-proxy>";
    }

    @PreDestroy
    @Override
    public void close() {
        List<HttpClient> toClose;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = new ArrayList<>(clients.values());
            clients.clear();
        }
        for (HttpClient client : toClose) {
            try {
                client.close();
            } catch (Exception e) {
                log.warn("Failed to close shared HttpClient: {}", e.getMessage());
            }
        }
    }
}
