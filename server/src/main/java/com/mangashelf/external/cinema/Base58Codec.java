package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * 纯 Java 标准 Bitcoin 字母表 Base58 编解码器（零第三方依赖）：
 * - 在进入大数转换前先以 O(1) 下界预判拒绝超限输入，并按指数缓存 58^k，防止大文本 CPU/内存 DoS；
 * - 非法字符显式返回 400 INVALID_BASE58。
 */
public final class Base58Codec {

    private static final String ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private static final BigInteger BASE_58 = BigInteger.valueOf(58);
    // log(58) / log(256) ≈ 0.7322476243909465
    private static final double MIN_BYTES_PER_CHAR = 0.7322476;
    private static final int[] DECODE_TABLE = new int[128];

    static {
        Arrays.fill(DECODE_TABLE, -1);
        for (int i = 0; i < ALPHABET.length(); i++) {
            DECODE_TABLE[ALPHABET.charAt(i)] = i;
        }
    }

    private Base58Codec() {
    }

    public static String encode(byte[] input) {
        if (input == null || input.length == 0) {
            return "";
        }
        int leadingZeros = 0;
        while (leadingZeros < input.length && input[leadingZeros] == 0) {
            leadingZeros++;
        }
        if (leadingZeros == input.length) {
            return "1".repeat(leadingZeros);
        }
        BigInteger value = new BigInteger(1, input);
        StringBuilder sb = new StringBuilder((int) (input.length * 1.4) + 2);
        while (value.signum() > 0) {
            BigInteger[] qr = value.divideAndRemainder(BASE_58);
            sb.append(ALPHABET.charAt(qr[1].intValue()));
            value = qr[0];
        }
        for (int i = 0; i < leadingZeros; i++) {
            sb.append('1');
        }
        return sb.reverse().toString();
    }

    public static byte[] decode(String rawInput, int maxOutputBytes) {
        if (rawInput == null) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 内容不能为空。");
        }
        String input = rawInput.trim();
        if (input.isEmpty()) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 内容不能为空。");
        }
        int maxInputChars = (int) Math.min(Integer.MAX_VALUE, (long) Math.ceil(maxOutputBytes / MIN_BYTES_PER_CHAR) + 8L);
        if (input.length() > maxInputChars) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 订阅内容超出最大长度限制。");
        }

        int len = input.length();
        byte[] digits = new byte[len];
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            int d = c < 128 ? DECODE_TABLE[c] : -1;
            if (d < 0) {
                throw new ApiException(400, "INVALID_BASE58", "包含非法 Base58 字符，无法解码订阅内容。");
            }
            digits[i] = (byte) d;
        }

        int leadingZeros = 0;
        while (leadingZeros < len && digits[leadingZeros] == 0) {
            leadingZeros++;
        }
        if (leadingZeros > maxOutputBytes) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 解码结果超出最大字节限制。");
        }
        if (leadingZeros == len) {
            return new byte[leadingZeros];
        }

        // O(1) 字节下界预判：在进入大数乘法前立即拒绝必然超限的输入
        int nonZeroChars = len - leadingZeros;
        long minDecodedBytes = leadingZeros + (long) Math.floor((nonZeroChars - 1) * MIN_BYTES_PER_CHAR);
        if (minDecodedBytes > maxOutputBytes) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 解码结果超出最大字节限制。");
        }

        Map<Integer, BigInteger> powCache = new HashMap<>();
        BigInteger value = parseTree(digits, leadingZeros, len, powCache);
        byte[] raw = value.toByteArray();
        int stripSign = (raw.length > 0 && raw[0] == 0) ? 1 : 0;
        int bodyLen = raw.length - stripSign;
        int totalLen = leadingZeros + bodyLen;
        if (totalLen > maxOutputBytes) {
            throw new ApiException(400, "INVALID_BASE58", "Base58 解码结果超出最大字节限制。");
        }

        byte[] out = new byte[totalLen];
        System.arraycopy(raw, stripSign, out, leadingZeros, bodyLen);
        return out;
    }

    public static String decodeToUtf8(String rawInput, int maxOutputBytes) {
        return new String(decode(rawInput, maxOutputBytes), StandardCharsets.UTF_8);
    }

    private static BigInteger parseTree(byte[] digits, int lo, int hi, Map<Integer, BigInteger> powCache) {
        int count = hi - lo;
        if (count <= 10) {
            long acc = 0L;
            for (int i = lo; i < hi; i++) {
                acc = acc * 58L + (digits[i] & 0xFFL);
            }
            return BigInteger.valueOf(acc);
        }
        int mid = lo + (count >>> 1);
        BigInteger left = parseTree(digits, lo, mid, powCache);
        BigInteger right = parseTree(digits, mid, hi, powCache);
        BigInteger factor = powCache.computeIfAbsent(hi - mid, BASE_58::pow);
        return left.multiply(factor).add(right);
    }
}
