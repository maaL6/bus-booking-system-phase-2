package com.example.busbooking.cache;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

class AppCacheInvalidationExecutorTest {

    @Test
    void dropsWhenTheQueueIsFullAndWarnsAtMostOncePerLogInterval() {
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        List<String> warns = new ArrayList<>();
        Executor full = task -> {
            throw new RejectedExecutionException("queue full");
        };
        AppCacheInvalidationExecutor executor = new AppCacheInvalidationExecutor(
                full, Duration.ofSeconds(10), nowNanos::get, warns::add);

        assertThat(executor.submit("principal.invalidate", () -> { })).isFalse();
        assertThat(warns).hasSize(1);
        assertThat(warns.getFirst()).contains("op=principal.invalidate").contains("dropped=1");

        for (int i = 0; i < 50; i++) {
            assertThat(executor.submit("trip.seats.invalidate", () -> { })).isFalse();
        }
        assertThat(warns).hasSize(1);

        nowNanos.addAndGet(Duration.ofSeconds(11).toNanos());
        executor.submit("trip.seats.invalidate", () -> { });
        assertThat(warns).hasSize(2);
        assertThat(warns.getLast()).contains("op=trip.seats.invalidate").contains("dropped=51");
    }

    @Test
    void neitherARejectionNorAFailingTaskEscapes() {
        AppCacheInvalidationExecutor rejecting = new AppCacheInvalidationExecutor(
                task -> {
                    throw new IllegalStateException("executor broken");
                },
                Duration.ofSeconds(10), () -> 0L, msg -> { });
        assertThatCode(() -> rejecting.submit("op", () -> { })).doesNotThrowAnyException();

        AppCacheInvalidationExecutor direct = new AppCacheInvalidationExecutor(
                Runnable::run, Duration.ofSeconds(10), () -> 0L, msg -> { });
        assertThatCode(() -> direct.submit("op", () -> {
            throw new IllegalStateException("task failed");
        })).doesNotThrowAnyException();
    }

    @Test
    void defaultPoolIsBoundedAndUsesDaemonThreads() throws Exception {
        ExecutorService pool = AppCacheInvalidationExecutor.boundedDaemonPool(2, 8);
        try {
            ThreadPoolExecutor threads = (ThreadPoolExecutor) pool;
            assertThat(threads.getMaximumPoolSize()).isEqualTo(2);
            assertThat(threads.getQueue().remainingCapacity()).isEqualTo(8);

            AtomicReference<Thread> worker = new AtomicReference<>();
            pool.submit(() -> worker.set(Thread.currentThread())).get();
            assertThat(worker.get().isDaemon()).isTrue();
            assertThat(worker.get().getName()).startsWith("app-cache-invalidation-");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void springClosesTheClientAndItsExecutorWithTheContext() {
        AtomicReference<RedisAppCacheClient> created = new AtomicReference<>();
        new ApplicationContextRunner()
                .withUserConfiguration(RedisCacheConfig.class)
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RedisAppCacheClient client = (RedisAppCacheClient) context.getBean(AppCacheClient.class);
                    created.set(client);
                    assertThat(client.backgroundInvalidations().isShutdown()).isFalse();
                });

        assertThat(created.get().backgroundInvalidations().isShutdown()).isTrue();
    }
}
