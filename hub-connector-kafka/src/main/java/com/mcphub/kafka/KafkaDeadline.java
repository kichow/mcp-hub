package com.mcphub.kafka;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.errors.InterruptException;

/** 一次调用的所有元数据、位点和拉取请求共用同一超时预算。 */
final class KafkaDeadline {
    private final long deadline;

    KafkaDeadline(int seconds) {
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    Duration remaining() {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw new org.apache.kafka.common.errors.TimeoutException();
        }
        return Duration.ofNanos(nanos);
    }

    <T> T await(KafkaFuture<T> request) {
        try {
            return request.get(remaining().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new org.apache.kafka.common.errors.TimeoutException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof KafkaException error) {
                throw error;
            }
            throw new IllegalStateException("Kafka 请求失败");
        }
    }
}
