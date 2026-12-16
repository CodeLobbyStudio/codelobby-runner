package pl.codelobby.runner.api;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import pl.codelobby.runner.core.ExecutionQueue;

/**
 * Trusted deployment settings for active and waiting capacity. {@code maxActive} (1..8) should match
 * the Judge0 worker count; up to {@code maxPending} operations wait in FIFO order for a free slot
 * instead of being rejected.
 */
@ConfigurationProperties(prefix = "runner.execution", ignoreUnknownFields = false)
public record ExecutionProperties(@DefaultValue("2") int maxActive, @DefaultValue("16") int maxPending) {

    public ExecutionProperties {
        if (maxActive < 1 || maxActive > ExecutionQueue.MAX_ACTIVE || maxPending < 0
                || (long) maxActive + maxPending > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("runner.execution requires 1 to " + ExecutionQueue.MAX_ACTIVE
                    + " active operations and a nonnegative pending limit without total overflow");
        }
    }
}
