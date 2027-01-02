package xbot.common.controls.configuration;

import java.time.Duration;

/**
 * Device-independent configuration confirmation, also suitable for sensors and lights. The robot owns the common
 * service lifecycle; adapters retain desired state and use workers for native configuration I/O, not AdvantageKit
 * logging or motion control. Unsupported adapters must report that explicitly. Managed robot-facing observations come
 * from loop inputs, replayed without worker or hardware activity.
 */
public interface CANConfigurationLifecycle {
    /** Requests/observes confirmation of current desired settings without waiting. */
    ConfigurationApplyHandle requestApply();

    /** Explicitly spends the caller's time budget; normal periodic code should poll instead. */
    default ConfigurationApplyResult applyAndWait(Duration timeout) {
        return requestApply().await(timeout);
    }

    /** Whether the latest desired revision is confirmed; distinct from physical health and motor readiness. */
    boolean isConfigurationSynchronized();

    CANDeviceConfigurationStatus getConfigurationStatus();

    /** Marks native configuration uncertain, retaining desired settings for reconciliation. */
    void invalidateConfiguration();
}
