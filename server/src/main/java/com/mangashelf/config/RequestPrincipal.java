package com.mangashelf.config;

import java.util.UUID;

/** 请求可观测性使用的最小主体标识接口，避免 config 反向依赖 identity 模块（ADR-001）。 */
public interface RequestPrincipal {
    UUID id();
}
