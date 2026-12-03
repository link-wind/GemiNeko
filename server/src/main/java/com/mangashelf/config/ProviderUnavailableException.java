package com.mangashelf.config;

/** 外部源处于断路开启或并发配额耗尽时的快速失败异常（显式映射为 503）。 */
public class ProviderUnavailableException extends ApiException {

    private final String provider;
    private final String reason;

    public ProviderUnavailableException(String provider, String reason, String message) {
        super(503, "PROVIDER_UNAVAILABLE", message);
        this.provider = provider;
        this.reason = reason;
    }

    public String getProvider() {
        return provider;
    }

    public String getReason() {
        return reason;
    }
}
