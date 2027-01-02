package xbot.common.controls.configuration;

import xbot.common.injection.electrical_contract.CANBusId;

/**
 * Explicit, allocating inspection snapshot for queue pressure and stuck operations. Busy does not measure CPU usage.
 */
public record CANWorkerMetrics(CANBusId bus, boolean running, boolean busy, int queueDepth, int delayedQueueDepth,
        int queueCapacity, int queueHighWaterMark, long failedTotal, long rejectedTotal, double oldestReadyRequestAgeMs,
        String currentRequestOwner, String currentRequestKey, double currentRequestAgeMs, double lastCompletionAgeMs,
        boolean schedulingDegraded, String schedulingDetail) {
}
