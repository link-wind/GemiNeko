## Why

T06 实测无视频的播放页时，Python 写出了 `NO_VIDEO_FOUND`，但 Java 按子进程退出码报告 `UNEXPECTED`。这让任务状态和播放器失去了 DESIGN 11.3 要求的明确失败原因。

## What Changes

- 让外部集 Worker 读取本次执行的协议失败清单，保留已知错误码并返回固定的用户提示。
- 在播放器上显示未找到视频的原因，保留切换线路与重试入口。

## Capabilities

### New Capabilities

### Modified Capabilities

- `external-animations` 补充 Worker 找不到视频及清单异常时的状态语义。

## Impact

影响 Python 进程退出异常、外部集解析处理器和外部集播放器提示。复用 DESIGN 12.2 的现有任务协议。
