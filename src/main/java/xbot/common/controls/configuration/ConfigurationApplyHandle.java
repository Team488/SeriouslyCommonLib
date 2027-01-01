package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.Optional;

/**
 * Thread-safe observation of one desired revision. Success is historical confirmation for that revision, not permanent
 * device readiness. A newer pending revision supersedes this one; timeout or interruption only ends a wait.
 */
public interface ConfigurationApplyHandle {
    /** The edit number this handle observes; managed loop handles return -1 until their first input frame. */
    long requestedRevision();

    /** Nonblocking; empty means pending. Repeated polls reuse the retained observation. */
    Optional<ConfigurationApplyResult> poll();

    /**
     * Waits on the calling thread with a finite nonnegative budget. Prefer poll() in the robot loop to avoid spending its
     * timing budget. CAN-worker waits and pending prestart waits are rejected. Interruption preserves interrupt status.
     * Timeout/interruption do not cancel reconciliation or reopen a disabling control gate. Managed adapters observe
     * published loop inputs: a waiting robot thread cannot publish its next frame, and replay returns pending timeouts
     * without sleeping.
     */
    ConfigurationApplyResult await(Duration timeout);

    static ConfigurationApplyHandle unsupported(String detail) {
        return ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.UNSUPPORTED, detail);
    }
}
