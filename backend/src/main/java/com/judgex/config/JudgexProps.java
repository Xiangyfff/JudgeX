package com.judgex.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Strongly typed view over the "judgex.*" configuration block.
 */
@ConfigurationProperties(prefix = "judgex")
public record JudgexProps(
        String jwtSecret,
        int tokenTtlHours,
        Worker worker,
        Sandbox sandbox,
        Limits limits,
        Redis redis,
        Mq mq,
        Cache cache
) {
    public record Worker(
            String id,
            int concurrency,
            boolean enabled,
            long heartbeatIntervalMs,
            long leaseSeconds,
            /**
             * Only a fallback: the dispatcher is woken by a message. If the broker is
             * unreachable this is how long an idle node waits before looking anyway.
             */
            long idlePollMs,
            /** Very slow second net for leases whose alarm message never arrived. */
            long safetySweepMs
    ) {
    }

    public record Sandbox(
            String mode,
            int maxOutputBytes,
            String workDir,
            String dockerImage,
            /**
             * uid:gid the judge program runs as inside the container. Empty means Docker's
             * default (root), which is only a fallback for hosts whose bind mounts nobody
             * cannot write to.
             */
            String runAsUser,
            /** Explicit seccomp profile; blank uses the profile bundled in the jar. */
            String seccompProfile,
            /**
             * Extra wall clock on top of the problem limit before the outer fuse fires, in
             * docker mode. The container must boot (700-800 ms and rising under load) before
             * the program even starts; the fuse only exists to stop a hung judge, it never
             * decides TLE — runtime is measured inside the sandbox.
             */
            int startupAllowanceMs,
            /** Same fuse headroom for local-process mode, where nothing boots. */
            int localStartupAllowanceMs
    ) {
    }

    public record Limits(
            int maxSourceBytes,
            int maxActivePerUser,
            int submitRatePerMinute
    ) {
    }

    /** Ephemeral state only: rate-limit buckets, worker presence, ranking. Never tasks. */
    public record Redis(
            boolean enabled,
            String keyPrefix
    ) {
    }

    /**
     * Cache-aside TTLs. Redis only ever holds snapshots that can be rebuilt from MySQL, so
     * an aggressive TTL is cheaper than an invalidation bug. Jitter keeps a whole class of
     * keys from expiring in the same millisecond.
     */
    public record Cache(
            long problemListTtlMs,
            long problemListJitterMs,
            long judgePackageTtlMs,
            long judgePackageJitterMs
    ) {
    }

    /**
     * One broker, three jobs. Only the notification path needs the outbox: a lost
     * "there is work" ping or a lost lease alarm costs a few seconds of latency,
     * while a lost notification is a verdict the user never sees.
     */
    public record Mq(
            boolean enabled,
            String namesrv,
            /** Notifications, delivered from the outbox. */
            String topic,
            /** "A task is queued" wake-up pings. Lossy on purpose. */
            String taskTopic,
            /** "This lease is about to expire" alarms. Lossy on purpose. */
            String leaseTopic,
            String producerGroup,
            String consumerGroup,
            String dispatchGroup,
            String leaseGroup,
            /** RocketMQ delay level 4 = 30s; the alarm re-arms itself if the lease is still live. */
            int leaseDelayLevel,
            int maxAttempts
    ) {
    }
}
