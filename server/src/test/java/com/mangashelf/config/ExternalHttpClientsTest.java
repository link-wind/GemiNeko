package com.mangashelf.config;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class ExternalHttpClientsTest {

    @Test
    void cachesIdenticalSpecsAndSeparatesDistinctSpecs() {
        try (var clients = new ExternalHttpClients(false)) {
            HttpClient a1 = clients.client(Duration.ofSeconds(10), HttpClient.Redirect.NEVER);
            HttpClient a2 = clients.client(Duration.ofSeconds(10), HttpClient.Redirect.NEVER);
            assertSame(a1, a2);

            HttpClient b = clients.client(Duration.ofSeconds(10), HttpClient.Redirect.NORMAL);
            assertNotSame(a1, b);

            HttpClient d1 = clients.direct(Duration.ofSeconds(10), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            HttpClient d2 = clients.strictHttpProxy("   ", "bad", Duration.ofSeconds(10),
                    HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            assertSame(d1, d2);
            assertNotSame(a1, d1);

            HttpClient p1 = clients.strictHttpProxy("http://PROXY.LOCAL:7890", "bad",
                    Duration.ofSeconds(10), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            HttpClient p2 = clients.strictHttpProxy("http://proxy.local:7890/", "bad",
                    Duration.ofSeconds(10), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            assertSame(p1, p2);
            assertEquals(4, clients.activeClientCount());
        }
    }

    @Test
    void strictHttpProxyEnforcesSchemePortAndNoCredentials() {
        try (var clients = new ExternalHttpClients(false)) {
            String msg = "自定义代理报错";
            for (String bad : new String[]{
                    "https://127.0.0.1:7890",
                    "http://user:secret@127.0.0.1:7890",
                    "http://127.0.0.1",
                    "http://127.0.0.1:7890/path",
                    "http://127.0.0.1:7890?a=1",
                    "http://127.0.0.1:7890#frag",
                    "://not-a-uri"
            }) {
                IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                        () -> clients.strictHttpProxy(bad, msg, Duration.ofSeconds(10),
                                HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1),
                        "应拒绝非法代理: " + bad);
                assertEquals(msg, ex.getMessage());
            }
            assertEquals(0, clients.activeClientCount());
        }
    }

    @Test
    void optionalProxySupportsDefaultPortAndDockerLoopbackRewrite() {
        URI nonDocker = ExternalHttpClients.resolveOptionalProxyUri("http://127.0.0.1:7890", false);
        assertEquals("127.0.0.1", nonDocker.getHost());
        assertEquals(7890, nonDocker.getPort());

        URI dockerRewritten = ExternalHttpClients.resolveOptionalProxyUri("http://127.0.0.1:7890", true);
        assertEquals("host.docker.internal", dockerRewritten.getHost());
        assertEquals(7890, dockerRewritten.getPort());

        URI noSchemeDefaultPort = ExternalHttpClients.resolveOptionalProxyUri("proxy.example.com", false);
        assertEquals("proxy.example.com", noSchemeDefaultPort.getHost());
        assertEquals(-1, noSchemeDefaultPort.getPort());

        try (var clients = new ExternalHttpClients(false)) {
            HttpClient implicit80 = clients.optionalHttpProxy("proxy.example.com",
                    Duration.ofSeconds(15), HttpClient.Redirect.NORMAL);
            HttpClient explicit80 = clients.optionalHttpProxy("http://proxy.example.com:80",
                    Duration.ofSeconds(15), HttpClient.Redirect.NORMAL);
            assertSame(implicit80, explicit80);
            assertEquals(1, clients.activeClientCount());
        }
    }

    @Test
    void lenientProxyDegradesToDirectAndSanitizesCredentialsForLogs() {
        try (var clients = new ExternalHttpClients(false)) {
            HttpClient direct = clients.direct(Duration.ofSeconds(10),
                    HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            HttpClient fallback = clients.lenientHttpProxy("http://user:topsecret@127.0.0.1:7890",
                    Duration.ofSeconds(10), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            assertSame(direct, fallback);
        }
        String sanitized = ExternalHttpClients.sanitizeProxyForLog("http://alice:super-secret@proxy.local:8080?token=abc");
        assertFalse(sanitized.contains("super-secret"));
        assertFalse(sanitized.contains("alice"));
        assertFalse(sanitized.contains("token=abc"));
        assertEquals("http://proxy.local:8080", sanitized);
    }

    @Test
    void closeIsIdempotentAndRejectsSubsequentClientCreation() {
        var clients = new ExternalHttpClients(false);
        assertNotNull(clients.client(Duration.ofSeconds(5), HttpClient.Redirect.NEVER));
        assertEquals(1, clients.activeClientCount());

        clients.close();
        assertTrue(clients.isClosed());
        assertEquals(0, clients.activeClientCount());

        // 二次关闭幂等
        assertDoesNotThrow(clients::close);

        // 关闭后拒绝新建，防止停机泄漏
        assertThrows(IllegalStateException.class,
                () -> clients.client(Duration.ofSeconds(5), HttpClient.Redirect.NEVER));
    }

    @Test
    void credentialedInvalidProxyNeverLeaksSecretInExceptionOrCauseOrSanitizer() {
        String rawSecretProxy = "http://alice:p@ss word@proxy.local:7890/p?token=topsecret";
        try (var clients = new ExternalHttpClients(false)) {
            IllegalArgumentException strictEx = assertThrows(IllegalArgumentException.class,
                    () -> clients.strictHttpProxy(rawSecretProxy, "代理格式不合法",
                            Duration.ofSeconds(10), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1));
            assertEquals("代理格式不合法", strictEx.getMessage());
            assertNull(strictEx.getCause(), "严格代理异常不得挂载含原始凭据的 cause");

            IllegalArgumentException optEx = assertThrows(IllegalArgumentException.class,
                    () -> ExternalHttpClients.resolveOptionalProxyUri(rawSecretProxy, false));
            assertNull(optEx.getCause());
            assertFalse(optEx.getMessage().contains("p@ss"));
            assertFalse(optEx.getMessage().contains("topsecret"));
            assertFalse(optEx.getMessage().contains("alice"));
        }

        String sanitized = ExternalHttpClients.sanitizeProxyForLog(rawSecretProxy);
        assertEquals("<redacted>@proxy.local:7890", sanitized);
        assertFalse(sanitized.contains("topsecret"));
        assertFalse(sanitized.contains("alice"));
    }

    @Test
    void optionalProxySupportsIpv6LoopbackRewriteInDocker() {
        URI rewritten = ExternalHttpClients.resolveOptionalProxyUri("http://[::1]:7890", true);
        assertEquals("host.docker.internal", rewritten.getHost());
        assertEquals(7890, rewritten.getPort());
    }

    @Test
    void concurrentGetOrCreateAndCloseLeavesZeroActiveClients() throws Exception {
        var clients = new ExternalHttpClients(false);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var latch = new java.util.concurrent.CountDownLatch(1);
            var f1 = pool.submit(() -> {
                latch.await();
                for (int i = 0; i < 20; i++) {
                    try {
                        clients.client(Duration.ofSeconds(5 + (i % 3)), HttpClient.Redirect.NEVER);
                    } catch (IllegalStateException expectedAfterClose) {
                        break;
                    }
                }
                return null;
            });
            var f2 = pool.submit(() -> {
                latch.await();
                clients.close();
                return null;
            });
            latch.countDown();
            f1.get(5, java.util.concurrent.TimeUnit.SECONDS);
            f2.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertTrue(clients.isClosed());
        assertEquals(0, clients.activeClientCount());
    }
}
