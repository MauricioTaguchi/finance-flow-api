package com.financeflow.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccountRequestLimitFilterTest {
    @Test
    void expiredAccountsReleaseCapacityWithoutEvictingLiveAccounts() {
        var now = new AtomicLong();
        var limits = new AccountRequestLimitFilter.Limits(1, 10, 1);
        var limiter = new AccountRequestLimitFilter(limits, new SimpleMeterRegistry(), now::get);
        var active = UUID.randomUUID();
        var next = UUID.randomUUID();
        assertThat(limiter.acquire(active)).isNull();
        now.set(8_900_000_000L);
        assertThat(limiter.acquire(next)).isEqualTo(new AccountRequestLimitFilter.Rejection("capacity", 2));
        now.set(9_999_999_999L);
        assertThat(limiter.acquire(active)).isEqualTo(new AccountRequestLimitFilter.Rejection("account", 1));
        now.incrementAndGet();
        assertThat(limiter.acquire(next)).isNull();
        assertThat(limiter.acquire(active)).isEqualTo(new AccountRequestLimitFilter.Rejection("capacity", 10));
    }

    @Test
    void concurrentRequestsShareOneBudget() throws Exception {
        var limits = new AccountRequestLimitFilter.Limits(5, 60, 100);
        var limiter = new AccountRequestLimitFilter(limits, new SimpleMeterRegistry(), () -> 0L);
        var owner = UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        try {
            var calls = IntStream.range(0, 32).mapToObj(i -> pool.submit(() -> {
                start.await();
                return limiter.acquire(owner) == null;
            })).toList();
            start.countDown();
            int accepted = 0;
            for (var call : calls) {
                if (call.get(5, TimeUnit.SECONDS)) accepted++;
            }
            assertThat(accepted).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void invalidConfigurationCannotSilentlyDisableThrottling() {
        assertThatThrownBy(() -> new AccountRequestLimitFilter.Limits(0, 60, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
