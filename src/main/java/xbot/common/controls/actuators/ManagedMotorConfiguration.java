package xbot.common.controls.actuators;

import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;

/**
 * Lifecycle boundary for a motor's vendor-specific reconciler. Implementations keep native I/O outside their short
 * state lock. Closing rejects new callers without waiting; native disposal additionally requires worker termination.
 */
public interface ManagedMotorConfiguration extends AutoCloseable {
    ConfigurationApplyHandle request(ConfigurationApplyPolicy policy);

    void invalidate();

    void captureInputs(CANConfigurationInputs inputs);

    /**
     * Performs one settings step. Return a negative number to wait until woken, or the number of nanoseconds before the
     * service should try another step.
     */
    long step();

    void setWake(Runnable wake);

    /** True only after logical closure and completion of all previously admitted caller operations. */
    boolean closedAndCallersStopped();

    @Override
    void close();
}
