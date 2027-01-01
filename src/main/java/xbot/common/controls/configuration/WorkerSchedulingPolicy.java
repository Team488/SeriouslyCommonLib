package xbot.common.controls.configuration;

import javax.inject.Inject;
import javax.inject.Singleton;

import xbot.common.injection.electrical_contract.CANBusId;

/**
 * Startup policy invoked on each worker before servicing requests. Override for a verified deployment-specific policy;
 * Java thread priority is deliberately not represented as an effective native scheduling priority.
 */
@Singleton
public class WorkerSchedulingPolicy {
    public record Status(String requestedPolicy, String appliedPolicy, int effectivePriority, boolean degraded,
            String detail) {
    }

    @Inject
    public WorkerSchedulingPolicy() {
    }

    /** The portable default makes no native scheduling changes or real-time dispatch guarantee. */
    public Status apply(CANBusId bus) {
        return new Status("INHERITED", "UNVERIFIED_INHERITED", -1, true,
                "Native policy and priority are not verified; no scheduling elevation requested.");
    }
}
