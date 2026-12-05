package xbot.common.subsystems.arm;

import javax.inject.Singleton;

import org.wpilib.command2.Command;
import org.wpilib.command2.Commands;
import org.wpilib.units.Units;
import org.wpilib.units.measure.Angle;

import xbot.common.command.BaseSetpointSubsystem;
import xbot.common.controls.actuators.XCANMotorController;
import xbot.common.properties.TunableFactory;

@Singleton
public abstract class BaseArmSubsystem extends BaseSetpointSubsystem<Angle, Double> {

    protected boolean isCalibrated = false;
    protected boolean hasAbsoluteEncoder = false;

    private Angle targetAngle;

    public BaseArmSubsystem(XCANMotorController.XCANMotorControllerFactory xcanMotorControllerFactory, TunableFactory tunableFactory) {
        super();
        tunableFactory.setPrefix(this);

    }

    public Angle getTargetValue() {
        return targetAngle;
    }

    public boolean hasAbsoluteEncoder() {
        return hasAbsoluteEncoder;
    }

    public void setTargetValue(Angle desiredAngle) {
        this.targetAngle = desiredAngle;
    }

    public Angle getAngularError() {
        return getTargetValue().minus(getCurrentValue());
    }

    public boolean isAtTarget() {
        return isCalibrated()
                && areTwoTargetsEquivalent(
                getCurrentValue(),
                getTargetValue()
        );
    }

    public abstract void setPower(Double power);

    public abstract boolean isCalibrated();

    protected boolean areTwoTargetsEquivalent(
            Angle target1, Angle target2) {

        return areTwoDoublesEquivalent(
                target1.in(Units.Degrees),
                target2.in(Units.Degrees)
        );
    }

    public void periodic() {
        super.periodic();
    }

    public abstract Angle getCurrentValue();

    protected void setCalibrated(boolean calibrated) {
        this.isCalibrated = calibrated;
    }


}
