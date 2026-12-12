package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.MangaShelfProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;

/**
 * HLS Master 多码率子清单 HMAC-SHA256 令牌签发与校验器：
 * - 严格绑定 sourceKey、解析后的子清单 URL、adFilter 开关、嵌套深度（上限 2）与 2 小时过期时间；
 * - 未配置 MANGASHELF_CINEMA_HLS_SECRET 时在进程内随机生成 256-bit 密钥，严禁写入日志。
 */
@Component
public class HlsTokenSigner {

    public static final int MAX_DEPTH = 2;
    public static final long DEFAULT_TTL_SECONDS = 7200L;

    public record TokenPayload(
            String s,
            String u,
            boolean a,
            boolean ia,
            int d,
            long e) {
    }

    private final byte[] keyBytes;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public HlsTokenSigner(MangaShelfProperties props, ObjectMapper objectMapper) {
        this(deriveKey(props.effectiveCinema().hlsTokenSecret()), objectMapper, Clock.systemUTC());
    }

    HlsTokenSigner(byte[] keyBytes, ObjectMapper objectMapper, Clock clock) {
        this.keyBytes = keyBytes.clone();
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public String sign(String sourceKey, String variantUrl, boolean adFilter, boolean includeAdult, int depth) {
        return sign(sourceKey, variantUrl, adFilter, includeAdult, depth, DEFAULT_TTL_SECONDS);
    }

    String sign(String sourceKey, String variantUrl, boolean adFilter, boolean includeAdult, int depth, long ttlSeconds) {
        if (sourceKey == null || sourceKey.isBlank() || variantUrl == null || variantUrl.isBlank()) {
            throw new IllegalArgumentException("sourceKey 与 variantUrl 不能为空");
        }
        if (depth < 1 || depth > MAX_DEPTH) {
            throw new IllegalArgumentException("HLS 子清单嵌套深度越界：" + depth);
        }
        long exp = clock.instant().getEpochSecond() + Math.max(1L, ttlSeconds);
        TokenPayload payload = new TokenPayload(sourceKey.trim(), variantUrl.trim(), adFilter, includeAdult, depth, exp);
        byte[] jsonBytes;
        try {
            jsonBytes = objectMapper.writeValueAsBytes(payload);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化 HLS 子清单令牌失败", ex);
        }
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
        String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(payloadB64));
        return payloadB64 + "." + sigB64;
    }

    public TokenPayload verify(String token) {
        if (token == null || token.isBlank() || token.length() > 4096) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌无效。");
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot >= token.length() - 1 || token.indexOf('.', dot + 1) >= 0) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌格式错误。");
        }
        String payloadB64 = token.substring(0, dot);
        String sigB64 = token.substring(dot + 1);

        byte[] providedSig;
        try {
            providedSig = Base64.getUrlDecoder().decode(sigB64);
        } catch (IllegalArgumentException e) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌签名非法。");
        }
        byte[] expectedSig = hmac(payloadB64);
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌校验失败。");
        }

        TokenPayload payload;
        try {
            byte[] jsonBytes = Base64.getUrlDecoder().decode(payloadB64);
            payload = objectMapper.readValue(jsonBytes, TokenPayload.class);
        } catch (Exception e) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌载荷损坏。");
        }
        if (payload == null
                || payload.s() == null || payload.s().isBlank()
                || payload.u() == null || payload.u().isBlank()
                || payload.d() < 1 || payload.d() > MAX_DEPTH) {
            throw new ApiException(403, "INVALID_HLS_TOKEN", "子清单访问令牌参数越界。");
        }
        long now = clock.instant().getEpochSecond();
        if (now > payload.e()) {
            throw new ApiException(403, "HLS_TOKEN_EXPIRED", "子清单访问令牌已过期，请刷新播放页重试。");
        }
        return payload;
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 计算失败", e);
        }
    }

    private static byte[] deriveKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.trim().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new IllegalStateException("SHA-256 不可用", e);
            }
        }
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return random;
    }
}
