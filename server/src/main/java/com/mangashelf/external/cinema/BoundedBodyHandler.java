package com.mangashelf.external.cinema;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * 有界字节响应体接收器：
 * - 使 JDK HttpClient 的 {@code HttpRequest.timeout} 覆盖完整响应体读取（解决 ofInputStream 在响应头后不计超时的问题）；
 * - 响应流一旦超过 {@code maxBytes} 立即取消订阅并抛出 {@link BodyTooLargeException}，杜绝堆内存撑爆。
 */
final class BoundedBodyHandler {

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException(String message) {
            super(message);
        }
    }

    private BoundedBodyHandler() {}

    static HttpResponse.BodyHandler<byte[]> ofMaxBytes(int maxBytes, String limitLabel) {
        return responseInfo -> new BoundedSubscriber(maxBytes, limitLabel);
    }

    private static final class BoundedSubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int maxBytes;
        private final String limitLabel;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> future = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean failed;

        BoundedSubscriber(int maxBytes, String limitLabel) {
            this.maxBytes = maxBytes;
            this.limitLabel = limitLabel;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return future;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (failed) {
                return;
            }
            for (ByteBuffer buf : items) {
                int len = buf.remaining();
                if (out.size() + len > maxBytes) {
                    failed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    future.completeExceptionally(new BodyTooLargeException("响应体积超过 " + limitLabel + " 上限"));
                    return;
                }
                if (len > 0) {
                    byte[] tmp = new byte[len];
                    buf.get(tmp);
                    out.write(tmp, 0, len);
                }
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!failed) {
                failed = true;
                future.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!failed) {
                future.complete(out.toByteArray());
            }
        }
    }
}
