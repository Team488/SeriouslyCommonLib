package xbot.common.controls.actuators.wpi_adapters;

import java.util.stream.DoubleStream;

import com.revrobotics.spark.ClosedLoopSlot;
import com.revrobotics.spark.config.SparkBaseConfig;
import com.revrobotics.spark.config.SparkMaxConfig;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;

/** Translate validated wrapper updates using the public SDK builders. */
final class SparkMaxDesiredUpdate {
    static String unsupported(MotorConfigurationUpdate update) {
        if (update.outputConfig() != null && update.outputConfig().talonFx()) {
            return "TalonFX-specific output configuration is not supported by SparkMax";
        }
        if (update.voltageRange() != null) {
            return "Voltage output ranges are not supported by SparkMax";
        }
        if (update.trapezoidalProfileJerk() != null && update.trapezoidalProfileJerk() != 0) {
            return "Profile jerk is not supported by SparkMax";
        }
        if ((update.openLoopRampRates() != null && update.openLoopRampRates().voltageSeconds() != 0)
                || (update.closedLoopRampRates() != null && update.closedLoopRampRates().voltageSeconds() != 0)) {
            return "Independent voltage ramp rates are not supported by SparkMax";
        }
        if (update.positionAndVelocityUpdateFrequency() != null) {
            double period = 1000 / update.positionAndVelocityUpdateFrequency();
            if (period < 1 || period > 65535) {
                return "Spark signal periods must be within [1, 65535] milliseconds";
            }
        }
        return null;
    }

    static boolean representable(MotorConfigurationUpdate update) {
        for (var pid : update.pidSlots().values()) {
            if (!DoubleStream.of(pid.p(), pid.i(), pid.d(), pid.staticFeedForward(), pid.velocityFeedForward(), pid.gravityFeedForward())
                    .allMatch(value -> Float.isFinite((float) value))) {
                return false;
            }
        }
        if (!rampRepresentable(update.openLoopRampRates()) || !rampRepresentable(update.closedLoopRampRates())) {
            return false;
        }
        return (update.trapezoidalProfileAcceleration() == null || Float.isFinite((float) (update.trapezoidalProfileAcceleration() * 60)))
                && (update.trapezoidalProfileMaxVelocity() == null || Float.isFinite((float) (update.trapezoidalProfileMaxVelocity() * 60)));
    }

    private static boolean rampRepresentable(MotorConfigurationUpdate.RampRates ramps) {
        if (ramps == null || ramps.dutyCycleSeconds() == 0) {
            return true;
        }
        float rate = (float) (1 / ramps.dutyCycleSeconds());
        return Float.isFinite(rate) && rate > 0;
    }

    static SparkMaxConfig config(MotorConfigurationUpdate update) {
        var config = new SparkMaxConfig();
        var output = update.outputConfig();
        if (output != null) {
            config.inverted(output.inversionType() == CANMotorControllerOutputConfig.InversionType.Inverted)
                    .idleMode(output.neutralMode() == CANMotorControllerOutputConfig.NeutralMode.Brake
                            ? SparkBaseConfig.IdleMode.kBrake : SparkBaseConfig.IdleMode.kCoast);
            var limits = output.sparkCurrentLimits();
            if (limits != null) {
                config.smartCurrentLimit(limits.stallAmps(), limits.freeAmps(), limits.stallRpm());
            }
        }
        update.pidSlots().forEach((index, pid) -> {
            var slot = ClosedLoopSlot.values()[index];
            config.closedLoop.pid(pid.p(), pid.i(), pid.d(), slot);
            config.closedLoop.feedForward.kS(pid.staticFeedForward(), slot).kV(pid.velocityFeedForward(), slot).kG(pid.gravityFeedForward(), slot);
        });
        if (update.powerRange() != null) {
            for (var slot : ClosedLoopSlot.values()) {
                config.closedLoop.outputRange(update.powerRange().min(), update.powerRange().max(), slot);
            }
        }
        if (update.openLoopRampRates() != null) {
            config.openLoopRampRate(update.openLoopRampRates().dutyCycleSeconds());
        }
        if (update.closedLoopRampRates() != null) {
            config.closedLoopRampRate(update.closedLoopRampRates().dutyCycleSeconds());
        }
        if (update.trapezoidalProfileAcceleration() != null) {
            config.closedLoop.maxMotion.maxAcceleration(update.trapezoidalProfileAcceleration() * 60);
        }
        if (update.trapezoidalProfileMaxVelocity() != null) {
            config.closedLoop.maxMotion.cruiseVelocity(update.trapezoidalProfileMaxVelocity() * 60);
        }
        if (update.positionAndVelocityUpdateFrequency() != null) {
            int period = (int) Math.round(1000 / update.positionAndVelocityUpdateFrequency());
            config.signals.primaryEncoderPositionPeriodMs(period).primaryEncoderVelocityPeriodMs(period);
        }
        return config;
    }
}
