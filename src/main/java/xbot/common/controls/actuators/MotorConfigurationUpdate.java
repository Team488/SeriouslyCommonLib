package xbot.common.controls.actuators;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.wpilib.units.AngularAccelerationUnit;
import org.wpilib.units.measure.AngularAcceleration;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Frequency;
import org.wpilib.units.measure.Time;
import org.wpilib.units.measure.Velocity;
import org.wpilib.units.measure.Voltage;

import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.NeutralMode;
import xbot.common.injection.electrical_contract.SparkMaxMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.TalonFxMotorControllerOutputConfig;

import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.Hertz;
import static org.wpilib.units.Units.RPM;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Second;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

/**
 * An immutable partial hardware configuration. Null accessors denote unspecified fields, not firmware defaults. Numeric
 * motion values use rotations and seconds; voltage ranges use volts and frequency uses hertz. Building never performs
 * hardware I/O or reports assertions. Controllers reject invalid updates atomically.
 */
public final class MotorConfigurationUpdate {
    public record Range(double min, double max) {
    }

    public record RampRates(double dutyCycleSeconds, double voltageSeconds) {
    }

    /** A null stator current limit disables that limit on TalonFX; the remaining Talon fields are required. */
    public record OutputSnapshot(InversionType inversionType, NeutralMode neutralMode, boolean talonFx,
            Double statorCurrentLimitAmps, Double supplyCurrentLimitAmps, Double burstSupplyCurrentLimitAmps,
            Double supplyCurrentBurstDurationSeconds, Integer feedbackCanCoderDeviceId, SparkCurrentLimits sparkCurrentLimits) {
    }

    public record SparkCurrentLimits(int stallAmps, int freeAmps, int stallRpm) {
    }

    private final OutputSnapshot outputConfig;
    private final Map<Integer, XCANMotorControllerPIDProperties> pidSlots;
    private final Range powerRange;
    private final Range voltageRange;
    private final RampRates openLoopRampRates;
    private final RampRates closedLoopRampRates;
    private final Double trapezoidalProfileAcceleration;
    private final Double trapezoidalProfileJerk;
    private final Double trapezoidalProfileMaxVelocity;
    private final Double positionAndVelocityUpdateFrequency;
    private final String validationError;

    private MotorConfigurationUpdate(Builder builder) {
        outputConfig = builder.snapshotOutput();
        pidSlots = Collections.unmodifiableMap(new LinkedHashMap<>(builder.pidSlots));
        powerRange = builder.powerRange;
        voltageRange = builder.voltageRange;
        openLoopRampRates = builder.openLoopRampRates;
        closedLoopRampRates = builder.closedLoopRampRates;
        trapezoidalProfileAcceleration = builder.trapezoidalProfileAcceleration;
        trapezoidalProfileJerk = builder.trapezoidalProfileJerk;
        trapezoidalProfileMaxVelocity = builder.trapezoidalProfileMaxVelocity;
        positionAndVelocityUpdateFrequency = builder.positionAndVelocityUpdateFrequency;
        validationError = builder.validationError;
    }

    public static Builder builder() {
        return new Builder();
    }

    public OutputSnapshot outputConfig() {
        return outputConfig;
    }

    public Map<Integer, XCANMotorControllerPIDProperties> pidSlots() {
        return pidSlots;
    }

    public Range powerRange() {
        return powerRange;
    }

    public Range voltageRange() {
        return voltageRange;
    }

    public RampRates openLoopRampRates() {
        return openLoopRampRates;
    }

    public RampRates closedLoopRampRates() {
        return closedLoopRampRates;
    }

    public Double trapezoidalProfileAcceleration() {
        return trapezoidalProfileAcceleration;
    }

    public Double trapezoidalProfileJerk() {
        return trapezoidalProfileJerk;
    }

    public Double trapezoidalProfileMaxVelocity() {
        return trapezoidalProfileMaxVelocity;
    }

    public Double positionAndVelocityUpdateFrequency() {
        return positionAndVelocityUpdateFrequency;
    }

    public boolean isValid() {
        return validationError == null;
    }

    public String validationError() {
        return validationError;
    }

    public static final class Builder {
        private CANMotorControllerOutputConfig outputConfig;
        private boolean outputSpecified;
        private final Map<Integer, XCANMotorControllerPIDProperties> pidSlots = new LinkedHashMap<>();
        private Range powerRange;
        private Range voltageRange;
        private RampRates openLoopRampRates;
        private RampRates closedLoopRampRates;
        private Double trapezoidalProfileAcceleration;
        private Double trapezoidalProfileJerk;
        private Double trapezoidalProfileMaxVelocity;
        private Double positionAndVelocityUpdateFrequency;
        private String validationError;

        private Builder() {
        }

        public Builder withOutputConfig(CANMotorControllerOutputConfig config) {
            outputSpecified = true;
            outputConfig = config;
            return this;
        }

        public Builder withPid(int slot, XCANMotorControllerPIDProperties pid) {
            if (slot < 0 || slot >= 4 || pid == null) {
                invalid("PID requires a non-null configuration and a slot from 0 through 3");
            } else if (!finite(pid.p(), pid.i(), pid.d(), pid.staticFeedForward(), pid.velocityFeedForward(),
                    pid.gravityFeedForward(), pid.minPowerOutput(), pid.maxPowerOutput())
                    || !validPowerRange(pid.minPowerOutput(), pid.maxPowerOutput())) {
                invalid("PID gains must be finite and its power range must be ordered within [-1, 1]");
            } else {
                pidSlots.put(slot, pid);
            }
            return this;
        }

        public Builder withPowerRange(double minPower, double maxPower) {
            if (!validPowerRange(minPower, maxPower)) {
                invalid("Power range must be finite, ordered, and within [-1, 1]");
            }
            powerRange = new Range(minPower, maxPower);
            return this;
        }

        public Builder withVoltageRange(Voltage minVoltage, Voltage maxVoltage) {
            if (minVoltage == null || maxVoltage == null) {
                invalid("Voltage range must not contain null");
            } else {
                double min = minVoltage.in(Volts);
                double max = maxVoltage.in(Volts);
                if (!finite(min, max) || min > max) {
                    invalid("Voltage range must be finite and ordered");
                }
                voltageRange = new Range(min, max);
            }
            return this;
        }

        public Builder withOpenLoopRampRates(Time dutyCyclePeriod, Time voltagePeriod) {
            openLoopRampRates = rampRates(dutyCyclePeriod, voltagePeriod);
            return this;
        }

        public Builder withClosedLoopRampRates(Time dutyCyclePeriod, Time voltagePeriod) {
            closedLoopRampRates = rampRates(dutyCyclePeriod, voltagePeriod);
            return this;
        }

        public Builder withTrapezoidalProfileAcceleration(AngularAcceleration acceleration) {
            if (acceleration == null) {
                invalid("Profile acceleration is required");
            } else {
                trapezoidalProfileAcceleration = acceleration.in(RotationsPerSecond.per(Second));
                nonnegative(trapezoidalProfileAcceleration, "Profile acceleration");
            }
            return this;
        }

        public Builder withTrapezoidalProfileJerk(Velocity<AngularAccelerationUnit> jerk) {
            if (jerk == null) {
                invalid("Profile jerk is required");
            } else {
                trapezoidalProfileJerk = jerk.in(RotationsPerSecond.per(Second).per(Second));
                nonnegative(trapezoidalProfileJerk, "Profile jerk");
            }
            return this;
        }

        public Builder withTrapezoidalProfileMaxVelocity(AngularVelocity velocity) {
            if (velocity == null) {
                invalid("Profile velocity is required");
            } else {
                trapezoidalProfileMaxVelocity = velocity.in(RotationsPerSecond);
                nonnegative(trapezoidalProfileMaxVelocity, "Profile velocity");
            }
            return this;
        }

        public Builder withPositionAndVelocityUpdateFrequency(Frequency frequency) {
            if (frequency == null) {
                invalid("Update frequency is required");
            } else {
                positionAndVelocityUpdateFrequency = frequency.in(Hertz);
                if (!Double.isFinite(positionAndVelocityUpdateFrequency) || positionAndVelocityUpdateFrequency <= 0) {
                    invalid("Update frequency must be finite and positive");
                }
            }
            return this;
        }

        public MotorConfigurationUpdate build() {
            // Snapshot validation must not poison a reusable builder after the caller repairs its mutable output object.
            String previousError = validationError;
            MotorConfigurationUpdate update = new MotorConfigurationUpdate(this);
            validationError = previousError;
            return update;
        }

        private OutputSnapshot snapshotOutput() {
            if (!outputSpecified) {
                return null;
            }
            if (outputConfig == null) {
                invalid("Output configuration is required");
                return null;
            }
            if (outputConfig.getClass() != CANMotorControllerOutputConfig.class
                    && outputConfig.getClass() != TalonFxMotorControllerOutputConfig.class
                    && outputConfig.getClass() != SparkMaxMotorControllerOutputConfig.class) {
                invalid("Unsupported output configuration type: " + outputConfig.getClass().getName());
                return null;
            }
            if (outputConfig.inversionType == null || outputConfig.neutralMode == null) {
                invalid("Output inversion and neutral mode are required");
            }
            if (outputConfig instanceof TalonFxMotorControllerOutputConfig talon) {
                if (talon.supplyCurrentLimit == null || talon.burstSupplyCurrentLimit == null || talon.supplyCurrentBurstDuration == null) {
                    invalid("Talon supply current limits and burst duration are required");
                    return null;
                }
                Double stator = talon.statorCurrentLimit == null ? null : talon.statorCurrentLimit.in(Amps);
                double supply = talon.supplyCurrentLimit.in(Amps);
                double burst = talon.burstSupplyCurrentLimit.in(Amps);
                double duration = talon.supplyCurrentBurstDuration.in(Seconds);
                if (stator != null) {
                    nonnegative(stator, "Stator current limit");
                }
                nonnegative(supply, "Supply current limit");
                nonnegative(burst, "Burst supply current limit");
                nonnegative(duration, "Supply burst duration");
                if (talon.feedbackCanCoderDeviceId < -1 || talon.feedbackCanCoderDeviceId > 62) {
                    invalid("Feedback CANcoder ID must be -1 or from 0 through 62");
                }
                return new OutputSnapshot(talon.inversionType, talon.neutralMode, true, stator, supply, burst, duration, talon.feedbackCanCoderDeviceId, null);
            }
            SparkCurrentLimits sparkLimits = null;
            if (outputConfig instanceof SparkMaxMotorControllerOutputConfig spark) {
                if (spark.sparkStallCurrentLimit == null || spark.sparkFreeCurrentLimit == null || spark.sparkStallSpeed == null) {
                    invalid("Spark current limits and stall speed are required");
                    return null;
                }
                double stall = spark.sparkStallCurrentLimit.in(Amps);
                double free = spark.sparkFreeCurrentLimit.in(Amps);
                double speed = spark.sparkStallSpeed.in(RPM);
                boolean validLimits = nativeInteger(stall) && nativeInteger(free) && nativeInteger(speed);
                if (!validLimits) {
                    invalid("Spark current limits and stall speed must be nonnegative and representable by native integers");
                }
                sparkLimits = new SparkCurrentLimits((int) stall, (int) free, (int) speed);
            }
            return new OutputSnapshot(outputConfig.inversionType, outputConfig.neutralMode, false, null, null, null, null, null, sparkLimits);
        }

        private RampRates rampRates(Time dutyCycle, Time voltage) {
            if (dutyCycle == null || voltage == null) {
                invalid("Ramp periods are required");
                return null;
            }
            double dutySeconds = dutyCycle.in(Seconds);
            double voltageSeconds = voltage.in(Seconds);
            nonnegative(dutySeconds, "Duty cycle ramp period");
            nonnegative(voltageSeconds, "Voltage ramp period");
            return new RampRates(dutySeconds, voltageSeconds);
        }

        private void nonnegative(double value, String name) {
            if (!Double.isFinite(value) || value < 0) {
                invalid(name + " must be finite and nonnegative");
            }
        }

        private static boolean nativeInteger(double value) {
            return Double.isFinite(value) && value >= 0 && value <= Integer.MAX_VALUE;
        }

        private void invalid(String detail) {
            if (validationError == null) {
                validationError = detail;
            }
        }

        private static boolean validPowerRange(double min, double max) {
            return finite(min, max) && min >= -1 && max <= 1 && min <= max;
        }

        private static boolean finite(double... values) {
            for (double value : values) {
                if (!Double.isFinite(value)) {
                    return false;
                }
            }
            return true;
        }
    }
}
