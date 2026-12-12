package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/** 影视专区 Phase 2 关键纯逻辑单测：HLS 广告清洗与防误删护栏、HMAC 令牌签发验签、纯 Java Base58 编解码。 */
class CinemaPhase2UnitTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void hlsCleanerStripsDiscontinuityAdBlockAndPreservesAbsoluteKeyAndSegments() {
        String raw = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:10
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                #EXTINF:10.0,
                seg001.ts
                #EXTINF:10.0,
                seg002.ts
                #EXTINF:10.0,
                seg003.ts
                #EXTINF:10.0,
                seg004.ts
                #EXTINF:10.0,
                seg005.ts
                #EXTINF:10.0,
                seg006.ts
                #EXT-X-DISCONTINUITY
                #EXT-X-KEY:METHOD=NONE
                #EXTINF:5.0,
                https://ad.cdn.example.com/promo/ad1.ts
                #EXTINF:5.0,
                https://ad.cdn.example.com/promo/ad2.ts
                #EXT-X-DISCONTINUITY
                #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                #EXTINF:10.0,
                seg007.ts
                #EXT-X-ENDLIST
                """;
        URI base = URI.create("https://video.example.com/2026/ep1/index.m3u8");

        HlsPlaylistCleaner.CleanResult res = HlsPlaylistCleaner.clean(raw, base, true, URI::toString);

        assertFalse(res.isMaster());
        assertFalse(res.guardAborted());
        assertEquals(2, res.removedSegments());
        assertEquals(10.0, res.removedDurationSec(), 0.01);
        assertTrue(res.playlist().contains("URI=\"https://video.example.com/2026/ep1/enc.key\""));
        // RFC 8216 §5.2：跳过 2 段广告后 seg007.ts 原始序列号为 8，输出清单必须补齐显式 IV=0x...08 防止解密偏移
        assertTrue(res.playlist().contains("URI=\"https://video.example.com/2026/ep1/enc.key\",IV=0x00000000000000000000000000000008"));
        assertTrue(res.playlist().contains("https://video.example.com/2026/ep1/seg001.ts"));
        assertTrue(res.playlist().contains("https://video.example.com/2026/ep1/seg007.ts"));
        assertFalse(res.playlist().contains("ad1.ts"));
        assertFalse(res.playlist().contains("ad2.ts"));
        assertTrue(res.playlist().endsWith("#EXT-X-ENDLIST\n"));
    }

    @Test
    void hlsCleanerStripsScteCueOutAndAbortsWhenOverFortyPercent() {
        String scte = """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXTINF:10.0,
                main1.ts
                #EXTINF:10.0,
                main2.ts
                #EXTINF:10.0,
                main3.ts
                #EXT-X-CUE-OUT:DURATION=6.0
                #EXTINF:6.0,
                sponsor.ts
                #EXT-X-CUE-IN
                #EXTINF:10.0,
                main4.ts
                #EXT-X-ENDLIST
                """;
        URI base = URI.create("https://cdn.example.com/movie/index.m3u8");
        HlsPlaylistCleaner.CleanResult cleaned = HlsPlaylistCleaner.clean(scte, base, true, URI::toString);
        assertEquals(1, cleaned.removedSegments());
        assertFalse(cleaned.playlist().contains("sponsor.ts"));
        assertTrue(cleaned.playlist().contains("https://cdn.example.com/movie/main4.ts"));

        // 拟剔除超过总时长 40% 时触发防误删护栏，回退输出完整绝对化清单
        String overForty = """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXTINF:10.0,
                part1.ts
                #EXT-X-CUE-OUT:DURATION=20.0
                #EXTINF:20.0,
                huge_candidate.ts
                #EXT-X-CUE-IN
                #EXT-X-ENDLIST
                """;
        HlsPlaylistCleaner.CleanResult aborted = HlsPlaylistCleaner.clean(overForty, base, true, URI::toString);
        assertTrue(aborted.guardAborted());
        assertEquals(0, aborted.removedSegments());
        assertTrue(aborted.playlist().contains("https://cdn.example.com/movie/huge_candidate.ts"));
    }

    @Test
    void hlsCleanerRewritesMasterPlaylistVariantsAndRespectsAdFilterOff() {
        String master = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="zh",URI="audio/index.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1920x1080
                1080p/index.m3u8
                """;
        URI base = URI.create("https://cdn.example.com/vod/master.m3u8");
        HlsPlaylistCleaner.CleanResult res = HlsPlaylistCleaner.clean(
                master, base, true, uri -> "/api/v1/cinema/hls/variant?token=SIGNED(" + uri + ")");

        assertTrue(res.isMaster());
        assertTrue(res.playlist().contains("URI=\"https://cdn.example.com/vod/audio/index.m3u8\""));
        assertTrue(res.playlist().contains("/api/v1/cinema/hls/variant?token=SIGNED(https://cdn.example.com/vod/1080p/index.m3u8)"));

        // adFilter=false 时保留全部段但仍完成绝对 URL 重写
        String mediaWithCue = """
                #EXTM3U
                #EXT-X-CUE-OUT:DURATION=5
                #EXTINF:5.0,
                a.ts
                #EXT-X-CUE-IN
                #EXTINF:10.0,
                b.ts
                """;
        HlsPlaylistCleaner.CleanResult rawOff = HlsPlaylistCleaner.clean(mediaWithCue, base, false, URI::toString);
        assertEquals(0, rawOff.removedSegments());
        assertTrue(rawOff.playlist().contains("https://cdn.example.com/vod/a.ts"));
        assertTrue(rawOff.playlist().contains("https://cdn.example.com/vod/b.ts"));
    }

    @Test
    void hlsTokenSignerValidatesSignatureExpirationAndDepth() {
        Clock fixedNow = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        HlsTokenSigner signer = new HlsTokenSigner(secret, mapper, fixedNow);

        String token = signer.sign("demo", "https://cdn.example.com/1080p/index.m3u8", true, false, 1, 120);
        HlsTokenSigner.TokenPayload payload = signer.verify(token);
        assertEquals("demo", payload.s());
        assertEquals("https://cdn.example.com/1080p/index.m3u8", payload.u());
        assertTrue(payload.a());
        assertFalse(payload.ia());
        assertEquals(1, payload.d());

        // 篡改签名必报 403
        String tampered = token.substring(0, token.length() - 2) + "AA";
        ApiException badSig = assertThrows(ApiException.class, () -> signer.verify(tampered));
        assertEquals(403, badSig.getStatus());

        // 超时后必报 403 HLS_TOKEN_EXPIRED
        Clock expiredClock = Clock.fixed(Instant.ofEpochSecond(1_700_000_500L), ZoneOffset.UTC);
        HlsTokenSigner expiredVerifier = new HlsTokenSigner(secret, mapper, expiredClock);
        ApiException expiredEx = assertThrows(ApiException.class, () -> expiredVerifier.verify(token));
        assertEquals(403, expiredEx.getStatus());
        assertEquals("HLS_TOKEN_EXPIRED", expiredEx.getCode());

        // 嵌套深度越界在签发阶段拦截
        assertThrows(IllegalArgumentException.class,
                () -> signer.sign("demo", "https://cdn.example.com/a.m3u8", true, false, 3, 60));
    }

    @Test
    void base58CodecRoundTripsUtf8JsonAndRejectsInvalidOrOversizedInput() {
        String json = "{\"cache_time\":7200,\"api_site\":{\"demo\":{\"name\":\"中文影视源\",\"api\":\"https://example.com/api\"}}}";
        String encoded = Base58Codec.encode(json.getBytes(StandardCharsets.UTF_8));
        assertFalse(encoded.isBlank());
        assertEquals(json, Base58Codec.decodeToUtf8(encoded, 4096));

        // 保留前导零字节
        byte[] withLeadingZeros = new byte[]{0, 0, 1, 2, 3};
        assertArrayEquals(withLeadingZeros, Base58Codec.decode(Base58Codec.encode(withLeadingZeros), 64));

        // 非法 Base58 字符（0/O/I/l）显式返回 400
        ApiException badChar = assertThrows(ApiException.class, () -> Base58Codec.decode("0OIl_invalid", 1024));
        assertEquals(400, badChar.getStatus());
        assertEquals("INVALID_BASE58", badChar.getCode());

        // 超过输出上限返回 400
        ApiException tooBig = assertThrows(ApiException.class, () -> Base58Codec.decode(encoded, 16));
        assertEquals(400, tooBig.getStatus());
    }

    @Test
    void deriveArraySourceKeyProducesStableValidKeysForTvBoxAndLibreTv() {
        URI api = URI.create("https://vod.example.com/api.php/provide/vod");
        assertEquals("bfzy_1", CinemaSourceService.deriveArraySourceKey("BFZY.1", api));
        String derived1 = CinemaSourceService.deriveArraySourceKey("", api);
        String derived2 = CinemaSourceService.deriveArraySourceKey("纯中文标识", api);
        assertEquals(derived1, derived2);
        assertTrue(derived1.matches("^[a-z0-9][a-z0-9_-]{0,63}$"));
    }
}
