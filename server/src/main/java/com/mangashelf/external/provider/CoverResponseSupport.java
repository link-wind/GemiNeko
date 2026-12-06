package com.mangashelf.external.provider;

import org.springframework.http.ResponseEntity;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 外部封面与海报代理的共用 ETag / 304 响应辅助（供 anime 与 cinema 复用）。 */
public final class CoverResponseSupport {

    private CoverResponseSupport() {}

    public static ResponseEntity<byte[]> serveCover(byte[] bytes, String contentType, String ifNoneMatch) {
        String etag = computeEtag(bytes);
        if (etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(304)
                    .header("ETag", etag)
                    .header("Cache-Control", "public, max-age=604800")
                    .build();
        }
        return ResponseEntity.ok()
                .header("Content-Type", contentType)
                .header("ETag", etag)
                .header("Cache-Control", "public, max-age=604800")
                .body(bytes);
    }

    private static String computeEtag(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return "\"" + HexFormat.of().formatHex(digest, 0, 16) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String trimmed = candidate.trim();
            if ("*".equals(trimmed) || etag.equals(trimmed) || trimmed.equals("W/" + etag)) {
                return true;
            }
        }
        return false;
    }
}
