package com.smg.orchestration;

import java.time.Duration;

/**
 * A claimed task. The attempt number fences stale holders: after expiry and re-claim, even by the same worker id,
 * the old lease is rejected. checkpointJson is the last saved cursor (null on a fresh start) to resume from.
 */
public record Lease(long taskId, String workerId, int attempt, Duration leaseDuration, String fingerprint,
    String taskType, String checkpointJson) {
}
