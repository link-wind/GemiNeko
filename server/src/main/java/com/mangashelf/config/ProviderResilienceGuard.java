package com.mangashelf.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 按外部源隔离的轻量韧性网关（Wave 2-B）：
 * - 每源独立 Bulkhead（Semaphore 并发配额），慢源不会耗尽健康源线程与配额；
 * - 每源独立三态断路器（CLOSED / OPEN / HALF_OPEN），连续上游失败后快速失败保护主链路；
 * - 统一输出 Micrometer 计数、耗时与断路状态指标；
 * - 支持 mangashelf.resilience.enabled=false 一键旁路回滚。
 */
@Component
public class ProviderResilienceGuard {

    private static final Logger log = LoggerFactory.getLogger(ProviderResilienceGuard.class);

    public enum CircuitState {
        CLOSED(0),
        OPEN(1),
        HALF_OPEN(2);

        final int gaugeValue;

        CircuitState(int gaugeValue) {
            this.gaugeValue = gaugeValue;
        }
    }

    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    /** 调用方本地总预算耗尽（如等锁后剩余预算不足），不归咎为上游源故障、不触发断路。 */
    public static final class CallerBudgetExceededException extends Exception {
        public CallerBudgetExceededException(String message) {
            super(message);
        }
    }

    private final MeterRegistry registry;
    private final boolean enabled;
    private final int maxConcurrencyPerProvider;
    private final int failureThreshold;
    private final long openDurationMs;
    private final long acquireTimeoutMs;
    private final Clock clock;
    private final ConcurrentHashMap<String, ProviderState> states = new ConcurrentHashMap<>();

    @Autowired
    public ProviderResilienceGuard(
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            @Value("${mangashelf.resilience.enabled:true}") boolean enabled,
            @Value("${mangashelf.resilience.max-concurrency-per-provider:6}") int maxConcurrencyPerProvider,
            @Value("${mangashelf.resilience.failure-threshold:4}") int failureThreshold,
            @Value("${mangashelf.resilience.open-duration-seconds:30}") long openDurationSeconds,
            @Value("${mangashelf.resilience.acquire-timeout-ms:1500}") long acquireTimeoutMs) {
        this(meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable(),
                enabled, maxConcurrencyPerProvider, failureThreshold,
                Duration.ofSeconds(Math.max(1, openDurationSeconds)),
                Duration.ofMillis(Math.max(10, acquireTimeoutMs)),
                Clock.systemUTC());
    }

    ProviderResilienceGuard(MeterRegistry registry, boolean enabled,
                            int maxConcurrencyPerProvider, int failureThreshold,
                            Duration openDuration, Duration acquireTimeout, Clock clock) {
        this.registry = registry;
        this.enabled = enabled;
        this.maxConcurrencyPerProvider = Math.max(1, maxConcurrencyPerProvider);
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDurationMs = Math.max(100L, openDuration.toMillis());
        this.acquireTimeoutMs = Math.max(10L, acquireTimeout.toMillis());
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 执行受保护的外部源调用（透传原始受检异常）。 */
    public <T> T execute(String provider, String operation, CheckedSupplier<T> action) throws Exception {
        return execute(provider, operation, Duration.ofMillis(acquireTimeoutMs), action);
    }

    /** 调用方可缩短并发配额等待时间，零表示立即尝试。 */
    public <T> T execute(String provider, String operation, Duration maxAcquireWait,
                         CheckedSupplier<T> action) throws Exception {
        String p = normalize(provider);
        String op = normalize(operation);
        long startNs = System.nanoTime();

        if (!enabled) {
            try {
                T result = action.get();
                recordCall(p, op, "success", startNs);
                return result;
            } catch (Exception e) {
                recordCall(p, op, classifyOutcome(e), startNs);
                throw e;
            }
        }

        ProviderState state = stateOf(p);
        boolean isHalfOpenProbe;
        try {
            isHalfOpenProbe = state.tryEnterCircuit(clock.millis(), p);
        } catch (ProviderUnavailableException e) {
            recordCall(p, op, "circuit_open", startNs);
            throw e;
        }

        boolean acquired;
        try {
            long waitNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMs), maxAcquireWait.toNanos());
            acquired = state.permits.tryAcquire(waitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ie) {
            state.abortProbeIfNeeded(isHalfOpenProbe);
            Thread.currentThread().interrupt();
            recordCall(p, op, "interrupted", startNs);
            throw ie;
        }
        if (!acquired) {
            state.abortProbeIfNeeded(isHalfOpenProbe);
            recordCall(p, op, "bulkhead_rejected", startNs);
            throw new ProviderUnavailableException(p, "BULKHEAD_REJECTED",
                    "外部源 " + p + " 并发配额已满，请稍后重试。");
        }

        try {
            T result = action.get();
            state.onSuccess(p);
            recordCall(p, op, "success", startNs);
            return result;
        } catch (Exception e) {
            String outcome = classifyOutcome(e);
            if (countsAsUpstreamFailure(e)) {
                state.onFailure(clock.millis(), p, e);
            } else {
                state.abortProbeIfNeeded(isHalfOpenProbe);
            }
            recordCall(p, op, outcome, startNs);
            throw e;
        } finally {
            state.permits.release();
        }
    }

    /** 执行受保护的外部源调用（面向抛出非受检异常的调用方）。 */
    public <T> T executeUnchecked(String provider, String operation, Supplier<T> action) {
        try {
            return execute(provider, operation, action::get);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("provider call failed: " + provider + "/" + operation, e);
        }
    }

    public CircuitState circuitState(String provider) {
        ProviderState state = states.get(normalize(provider));
        return state == null ? CircuitState.CLOSED : state.effectiveState(clock.millis());
    }

    private ProviderState stateOf(String provider) {
        return states.computeIfAbsent(provider, p -> {
            ProviderState created = new ProviderState(maxConcurrencyPerProvider, failureThreshold, openDurationMs);
            if (registry != null) {
                Gauge.builder("mangashelf.provider.circuit.state", created, s -> s.effectiveState(clock.millis()).gaugeValue)
                        .description("外部源断路器状态（0=CLOSED, 1=OPEN, 2=HALF_OPEN）")
                        .tag("provider", p)
                        .register(registry);
            }
            return created;
        });
    }

    private void recordCall(String provider, String operation, String outcome, long startNs) {
        if (registry == null) return;
        Counter.builder("mangashelf.provider.calls.total")
                .description("外部源调用计数")
                .tag("provider", provider)
                .tag("operation", operation)
                .tag("outcome", outcome)
                .register(registry)
                .increment();
        Timer.builder("mangashelf.provider.call.duration")
                .description("外部源调用耗时")
                .tag("provider", provider)
                .tag("operation", operation)
                .register(registry)
                .record(Duration.ofNanos(System.nanoTime() - startNs));
    }

    private static boolean countsAsUpstreamFailure(Exception e) {
        if (e instanceof InterruptedException || e instanceof CallerBudgetExceededException) return false;
        if (e instanceof ApiException api) {
            return api.getStatus() >= 500;
        }
        return true;
    }

    private static String classifyOutcome(Exception e) {
        if (e instanceof InterruptedException) return "interrupted";
        if (e instanceof CallerBudgetExceededException) return "budget_exhausted";
        if (e instanceof ProviderUnavailableException pue) {
            return pue.getReason().toLowerCase();
        }
        if (e instanceof java.net.http.HttpTimeoutException || e instanceof java.util.concurrent.TimeoutException) {
            return "timeout";
        }
        if (e instanceof ApiException api && api.getStatus() < 500) {
            return "client_error";
        }
        return "failure";
    }

    private static String normalize(String s) {
        return (s == null || s.isBlank()) ? "unknown" : s.trim().toLowerCase();
    }

    private static final class ProviderState {
        final Semaphore permits;
        private final int failureThreshold;
        private final long openDurationMs;
        private CircuitState state = CircuitState.CLOSED;
        private int consecutiveFailures = 0;
        private long openUntilMs = 0L;
        private boolean halfOpenProbeInFlight = false;

        ProviderState(int maxConcurrency, int failureThreshold, long openDurationMs) {
            this.permits = new Semaphore(maxConcurrency);
            this.failureThreshold = failureThreshold;
            this.openDurationMs = openDurationMs;
        }

        synchronized boolean tryEnterCircuit(long nowMs, String provider) {
            if (state == CircuitState.OPEN) {
                if (nowMs < openUntilMs) {
                    throw new ProviderUnavailableException(provider, "CIRCUIT_OPEN",
                            "外部源 " + provider + " 处于熔断保护期，请稍后重试。");
                }
                state = CircuitState.HALF_OPEN;
                halfOpenProbeInFlight = true;
                return true;
            }
            if (state == CircuitState.HALF_OPEN) {
                if (halfOpenProbeInFlight) {
                    throw new ProviderUnavailableException(provider, "CIRCUIT_OPEN",
                            "外部源 " + provider + " 正在半开探测恢复中，请稍后重试。");
                }
                halfOpenProbeInFlight = true;
                return true;
            }
            return false;
        }

        synchronized void abortProbeIfNeeded(boolean wasProbe) {
            if (wasProbe && state == CircuitState.HALF_OPEN) {
                halfOpenProbeInFlight = false;
            }
        }

        synchronized void onSuccess(String provider) {
            if (state != CircuitState.CLOSED) {
                log.info("provider circuit recovered to CLOSED: {}", provider);
            }
            state = CircuitState.CLOSED;
            consecutiveFailures = 0;
            openUntilMs = 0L;
            halfOpenProbeInFlight = false;
        }

        synchronized void onFailure(long nowMs, String provider, Exception cause) {
            if (state == CircuitState.HALF_OPEN) {
                state = CircuitState.OPEN;
                openUntilMs = nowMs + openDurationMs;
                halfOpenProbeInFlight = false;
                log.warn("provider half-open probe failed, re-opening circuit for {}: {}", provider, cause.getMessage());
                return;
            }
            consecutiveFailures++;
            if (consecutiveFailures >= failureThreshold) {
                state = CircuitState.OPEN;
                openUntilMs = nowMs + openDurationMs;
                log.warn("provider circuit opened for {} after {} consecutive failures (cooldown={}ms): {}",
                        provider, consecutiveFailures, openDurationMs, cause.getMessage());
            }
        }

        synchronized CircuitState effectiveState(long nowMs) {
            if (state == CircuitState.OPEN && nowMs >= openUntilMs) {
                return CircuitState.HALF_OPEN;
            }
            return state;
        }
    }
}
