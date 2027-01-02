package xbot.common.controls.actuators.wpi_adapters;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.ctre.phoenix6.configs.TalonFXConfiguration;
import com.ctre.phoenix6.signals.FeedbackSensorSourceValue;
import com.ctre.phoenix6.signals.InvertedValue;
import com.ctre.phoenix6.signals.NeutralModeValue;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.NeutralMode;

/** Retained changes to SDK configuration objects, keyed by wrapper operation rather than vendor fields. */
final class TalonFxDesiredUpdate {
    record Change(Object value, Consumer<TalonFXConfiguration> apply) {
    }

    final Map<String, Change> changes = new LinkedHashMap<>();

    TalonFxDesiredUpdate(MotorConfigurationUpdate update) {
        var output = update.outputConfig();
        if (output != null) {
            boolean inverted = output.inversionType() == InversionType.Inverted;
            var inversion = inverted ? InvertedValue.Clockwise_Positive : InvertedValue.CounterClockwise_Positive;
            put("inversion", inversion, c -> c.MotorOutput.withInverted(inversion));
            var neutral = output.neutralMode() == NeutralMode.Brake ? NeutralModeValue.Brake : NeutralModeValue.Coast;
            put("neutral", neutral, c -> c.MotorOutput.withNeutralMode(neutral));
            if (output.talonFx()) {
                boolean statorEnabled = output.statorCurrentLimitAmps() != null;
                put("statorEnabled", statorEnabled, c -> c.CurrentLimits.withStatorCurrentLimitEnable(statorEnabled));
                if (statorEnabled) {
                    put("statorLimit", output.statorCurrentLimitAmps(), c -> c.CurrentLimits.withStatorCurrentLimit(output.statorCurrentLimitAmps()));
                }
                put("supplyLimits", List.of(output.burstSupplyCurrentLimitAmps(), output.supplyCurrentLimitAmps(),
                        output.supplyCurrentBurstDurationSeconds()),
                        c -> c.CurrentLimits.withSupplyCurrentLimitEnable(true)
                                .withSupplyCurrentLimit(output.burstSupplyCurrentLimitAmps())
                                .withSupplyCurrentLowerLimit(output.supplyCurrentLimitAmps())
                                .withSupplyCurrentLowerTime(output.supplyCurrentBurstDurationSeconds()));
                boolean remote = output.feedbackCanCoderDeviceId() >= 0;
                var source = remote ? FeedbackSensorSourceValue.RemoteCANcoder : FeedbackSensorSourceValue.RotorSensor;
                put("feedbackSource", source, c -> c.Feedback.withFeedbackSensorSource(source));
                if (remote) {
                    put("feedbackId", output.feedbackCanCoderDeviceId(), c -> c.Feedback.withFeedbackRemoteSensorID(output.feedbackCanCoderDeviceId()));
                }
            }
        }
        update.pidSlots().forEach((slot, pid) -> put("pid/" + slot, pid, c -> applyPid(c, slot, pid)));
        if (update.powerRange() != null) {
            var range = update.powerRange();
            put("powerRange", range, c -> c.MotorOutput.withPeakReverseDutyCycle(range.min()).withPeakForwardDutyCycle(range.max()));
        }
        if (update.voltageRange() != null) {
            var range = update.voltageRange();
            put("voltageRange", range, c -> c.Voltage.withPeakReverseVoltage(range.min()).withPeakForwardVoltage(range.max()));
        }
        if (update.openLoopRampRates() != null) {
            var ramps = update.openLoopRampRates();
            put("openRamps", ramps, c -> c.OpenLoopRamps.withDutyCycleOpenLoopRampPeriod(ramps.dutyCycleSeconds())
                    .withVoltageOpenLoopRampPeriod(ramps.voltageSeconds()));
        }
        if (update.closedLoopRampRates() != null) {
            var ramps = update.closedLoopRampRates();
            put("closedRamps", ramps, c -> c.ClosedLoopRamps.withDutyCycleClosedLoopRampPeriod(ramps.dutyCycleSeconds())
                    .withVoltageClosedLoopRampPeriod(ramps.voltageSeconds()));
        }
        if (update.trapezoidalProfileAcceleration() != null) {
            put("acceleration", update.trapezoidalProfileAcceleration(),
                    c -> c.MotionMagic.withMotionMagicAcceleration(update.trapezoidalProfileAcceleration()));
        }
        if (update.trapezoidalProfileJerk() != null) {
            put("jerk", update.trapezoidalProfileJerk(), c -> c.MotionMagic.withMotionMagicJerk(update.trapezoidalProfileJerk()));
        }
        if (update.trapezoidalProfileMaxVelocity() != null) {
            put("velocity", update.trapezoidalProfileMaxVelocity(), c -> c.MotionMagic.withMotionMagicCruiseVelocity(update.trapezoidalProfileMaxVelocity()));
        }
    }

    static TalonFxDesiredUpdate music(boolean enabled) {
        var update = new TalonFxDesiredUpdate(MotorConfigurationUpdate.builder().build());
        update.put("music", enabled, c -> c.Audio.withAllowMusicDurDisable(enabled));
        return update;
    }

    private void put(String name, Object value, Consumer<TalonFXConfiguration> apply) {
        changes.put(name, new Change(value, apply));
    }

    private static void applyPid(TalonFXConfiguration config, int slot, XCANMotorControllerPIDProperties pid) {
        switch (slot) {
            case 0 -> config.Slot0.withKP(pid.p()).withKI(pid.i()).withKD(pid.d()).withKS(pid.staticFeedForward())
                    .withKV(pid.velocityFeedForward()).withKG(pid.gravityFeedForward());
            case 1 -> config.Slot1.withKP(pid.p()).withKI(pid.i()).withKD(pid.d()).withKS(pid.staticFeedForward())
                    .withKV(pid.velocityFeedForward()).withKG(pid.gravityFeedForward());
            case 2 -> config.Slot2.withKP(pid.p()).withKI(pid.i()).withKD(pid.d()).withKS(pid.staticFeedForward())
                    .withKV(pid.velocityFeedForward()).withKG(pid.gravityFeedForward());
            default -> {
            }
        }
    }
}
