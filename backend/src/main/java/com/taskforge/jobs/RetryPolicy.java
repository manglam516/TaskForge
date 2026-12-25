package com.taskforge.jobs;

import java.util.concurrent.ThreadLocalRandom;

final class RetryPolicy {
    private RetryPolicy() {}

    static long delayMillis(int attempt) {
        if (attempt == 1) return 5000;
        long ceiling = Math.min(300000L, 5000L << (attempt - 1));
        return ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1);
    }
}
