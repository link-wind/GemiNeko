package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * 影视外部片源与代理目标的公网地址防 SSRF 校验器（DESIGN 第 19 节）：
 * - 拒绝非 http/https、内嵌 userInfo、#fragment、非法端口与本地域名（含尾点绕过）；
 * - 单次 DNS 解析覆盖 IPv4（私网/环回/链路本地/CGNAT/保留/基准/文档段）与
 *   IPv6（ULA fc00::/7、IPv4 兼容 ::/96、IPv4 映射/翻译 ::ffff:0:0/96、NAT64 64:ff9b::/96 & 64:ff9b:1::/48、
 *   6to4 2002::/16、Teredo 2001::/32、文档 2001:db8::/32、丢弃 100::/64）；
 * - 校验通过后将 scheme 与 host 规范化为小写以严格满足数据库 CHECK 约束。
 */
@Component
public class CinemaUriValidator {

    private static final int MAX_URL_LENGTH = 2048;

    private final Predicate<URI> publicUriCheck;

    @Autowired
    public CinemaUriValidator() {
        this(CinemaUriValidator::isSafePublicUriDefault);
    }

    /** 仅包内单测注入，用于连接本机测试 HTTP 服务。 */
    CinemaUriValidator(Predicate<URI> publicUriCheck) {
        this.publicUriCheck = publicUriCheck;
    }

    public URI parseAndValidate(String rawUrl, String fieldName) {
        String label = (fieldName == null || fieldName.isBlank()) ? "URL" : fieldName;
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiException(400, "INVALID_URL", label + " 不能为空。");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new ApiException(400, "INVALID_URL", label + " 长度超过限制。");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_URL", label + " 格式无效。");
        }
        if (uri.getRawFragment() != null) {
            throw new ApiException(400, "INVALID_URL", label + " 不能包含 #fragment。");
        }
        if (!isSafe(uri)) {
            throw new ApiException(400, "UNSAFE_URL", label + " 必须是不含凭据的合法公网 http/https 地址。");
        }
        return normalizeSchemeAndHost(uri);
    }

    public boolean isSafe(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()) {
            return false;
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (uri.getUserInfo() != null || uri.getRawFragment() != null) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            return false;
        }
        return publicUriCheck.test(uri);
    }

    static URI normalizeSchemeAndHost(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String rawAuthority = host + (uri.getPort() != -1 ? ":" + uri.getPort() : "");
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        String rebuilt = scheme + "://" + rawAuthority + rawPath + (rawQuery != null ? "?" + rawQuery : "");
        try {
            return new URI(rebuilt);
        } catch (URISyntaxException e) {
            return uri;
        }
    }

    static boolean isSafePublicUriDefault(URI uri) {
        String host = stripTrailingDots(uri.getHost().toLowerCase(Locale.ROOT));
        if (host.isEmpty() || "localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")) {
            return false;
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) {
                return false;
            }
            boolean isLiteralIp = isIpLiteral(host);
            for (InetAddress addr : addrs) {
                if (isNonPublicAddress(addr, isLiteralIp)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String stripTrailingDots(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    private static boolean isIpLiteral(String host) {
        if (host.startsWith("[") || host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!((c >= '0' && c <= '9') || c == '.')) {
                return false;
            }
        }
        return !host.isEmpty();
    }

    static boolean isNonPublicAddress(InetAddress addr) {
        return isNonPublicAddress(addr, true);
    }

    static boolean isNonPublicAddress(InetAddress addr, boolean rejectBenchmarkRange) {
        if (addr == null || addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        if (addr instanceof Inet4Address) {
            return isNonPublicIpv4Bytes(addr.getAddress(), 0, rejectBenchmarkRange);
        }
        if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // fc00::/7 (Unique Local Address)
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
            // ::/96 (deprecated IPv4-compatible IPv6, e.g. ::127.0.0.1)
            if (allZero(b, 0, 12)) {
                return true;
            }
            // ::ffff:0:0/96 (IPv4-mapped) & ::ffff:0:0:0/96 (IPv4-translated)
            if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
                return true;
            }
            if (allZero(b, 0, 8) && (b[8] & 0xFF) == 0xFF && (b[9] & 0xFF) == 0xFF
                    && b[10] == 0 && b[11] == 0) {
                return true;
            }
            // 64:ff9b::/96 & 64:ff9b:1::/48 (NAT64 well-known / local-use)
            if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B) {
                return true;
            }
            // 2002::/16 (6to4 embedding IPv4)
            if (b0 == 0x20 && b1 == 0x02) {
                return true;
            }
            // 2001::/32 (Teredo) & 2001:db8::/32 (documentation)
            if (b0 == 0x20 && b1 == 0x01 && ((b[2] == 0 && b[3] == 0) || ((b[2] & 0xFF) == 0x0D && (b[3] & 0xFF) == 0xB8))) {
                return true;
            }
            // 100::/64 (RFC 6666 discard)
            if (b0 == 0x01 && b1 == 0x00 && allZero(b, 2, 6)) {
                return true;
            }
            return false;
        }
        return true;
    }

    private static boolean isNonPublicIpv4Bytes(byte[] b, int off, boolean rejectBenchmarkRange) {
        int b0 = b[off] & 0xFF;
        int b1 = b[off + 1] & 0xFF;
        int b2 = b[off + 2] & 0xFF;
        // 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8, 224.0.0.0/4+, 240.0.0.0/4
        if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 169.254.0.0/16 (link-local / cloud metadata)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && (b1 & 0xF0) == 16) {
            return true;
        }
        // 192.0.0.0/24, 192.0.2.0/24 (TEST-NET-1), 192.168.0.0/16
        if (b0 == 192 && (b1 == 168 || (b1 == 0 && (b2 == 0 || b2 == 2)))) {
            return true;
        }
        // 198.18.0.0/15：拦截字面 IP，但允许域名经本机 Clash/Mihomo TUN fake-ip 正常解析
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return rejectBenchmarkRange;
        }
        // 198.51.100.0/24 (TEST-NET-2), 203.0.113.0/24 (TEST-NET-3)
        if (b0 == 198 && b1 == 51 && b2 == 100) {
            return true;
        }
        return b0 == 203 && b1 == 0 && b2 == 113;
    }

    private static boolean allZero(byte[] b, int start, int len) {
        for (int i = start; i < start + len; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
