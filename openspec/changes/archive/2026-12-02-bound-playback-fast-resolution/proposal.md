## Why

T03 用本机模拟源复现，播放页持续慢响应时，API 在两次请求及重试等待后约 12 秒才返回异步任务。按 DESIGN 11、14.2 与 19 收紧现有同步快路径的总等待。

## What Changes

- 播放页下载、有限重试和可选媒体重定向探测共享总时限。
- 同步预算耗尽后按现有规则进入异步解析。已解出的直链仍可交付。

## Capabilities

### New Capabilities

### Modified Capabilities

- `external-animations` 约束同步快路径的总时间预算。

## Impact

变更外部动画解析的 HTTP 快路径。沿用 API 响应和异步任务协议。
