package com.tradepilot.billing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
class AsyncAiTiming {
    private final Duration execution;
    private final Duration queue;

    AsyncAiTiming(@Value("${app.ai.async.core-pool-size:2}") int coreWorkers,
                  @Value("${app.ai.async.queue-capacity:50}") int capacity,
                  @Value("${app.http-client.connect-timeout:5s}") Duration connect,
                  @Value("${app.http-client.read-timeout:30s}") Duration read) {
        if (coreWorkers < 1 || capacity < 0 || connect.isZero() || connect.isNegative()
                || read.isZero() || read.isNegative()) {
            throw new IllegalArgumentException("AI settlement requires a bounded executor and positive HTTP timeouts");
        }
        // All four generators make at most three attempts. Keep the existing 30-minute
        // processing budget unless the configured timeouts plus retry/persistence margin need more.
        var providerBudget = connect.plus(read).multipliedBy(3).plusMinutes(2);
        var minimumExecution = Duration.ofMinutes(30);
        execution = providerBudget.compareTo(minimumExecution) > 0 ? providerBudget : minimumExecution;

        // The executor grows beyond its core size only after its queue fills.
        long waves = (capacity + (long) coreWorkers - 1) / coreWorkers;
        var maximumQueueWait = execution.multipliedBy(waves).plusMinutes(1);
        var minimumQueue = Duration.ofMinutes(15);
        queue = maximumQueueWait.compareTo(minimumQueue) > 0 ? maximumQueueWait : minimumQueue;
    }

    Duration execution() {
        return execution;
    }

    Duration queue() {
        return queue;
    }
}
