package xbot.common.controls.actuators.wpi_adapters;

import com.revrobotics.PersistMode;
import com.revrobotics.REVLibError;
import com.revrobotics.ResetMode;
import com.revrobotics.spark.ClosedLoopSlot;
import com.revrobotics.spark.SparkBase;
import com.revrobotics.spark.SparkClosedLoopController;
import com.revrobotics.spark.SparkMax;
import com.revrobotics.spark.config.SparkMaxConfig;

/** Synchronous SDK configuration runs on the bus worker; the adapter owns the device. */
final class SparkMaxConfigurationTransport implements SparkMaxConfigurationCache.Transport {
    private final SparkMax spark;
    private final SparkClosedLoopController controller;
    private static final ClosedLoopSlot[] SLOTS = ClosedLoopSlot.values();
    private boolean resetSeen;

    SparkMaxConfigurationTransport(SparkMax spark) {
        this.spark = spark;
        controller = spark.getClosedLoopController();
        spark.setCANMaxRetries(0);
        spark.setCANTimeout(25);
    }

    @Override
    public boolean connected() {
        var faults = spark.getFaults();
        return faults.isValid() && !faults.get().can && !faults.get().firmware;
    }

    @Override
    public boolean resetOccurred() {
        var warnings = spark.getWarnings();
        boolean reset = warnings.isValid() && warnings.get().hasReset;
        boolean occurred = reset && !resetSeen;
        resetSeen = reset;
        return occurred;
    }

    @Override
    public boolean neutral() {
        return controller.setSetpoint(0, SparkBase.ControlType.kDutyCycle) == REVLibError.kOk;
    }

    @Override
    public boolean write(SparkMaxConfig config) {
        return spark.configure(config, ResetMode.kNoResetSafeParameters, PersistMode.kNoPersistParameters) == REVLibError.kOk;
    }

    @Override
    public boolean control(SparkBase.ControlType type, double value, int slot, double feedForward) {
        return slot >= 0 && slot < SLOTS.length
                && controller.setSetpoint(value, type, SLOTS[slot], feedForward) == REVLibError.kOk;
    }

    @Override
    public boolean position(double rotations) {
        return spark.getEncoder().setPosition(rotations) == REVLibError.kOk;
    }
}
