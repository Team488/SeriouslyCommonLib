package xbot.common.subsystems.arm;

import javax.inject.Singleton;

import org.wpilib.command2.Command;
import org.wpilib.command2.Commands;
import org.wpilib.units.measure.Angle;

import xbot.common.command.BaseSetpointSubsystem;
import xbot.common.controls.actuators.XCANMotorController;
import xbot.common.properties.TunableFactory;

@Singleton
public abstract class BaseArmSubsystem extends BaseSetpointSubsystem<Angle, Double> {

    boolean isCalibrated = false;
    boolean hasAbsoluteEncoder;

    public BaseArmSubsystem(XCANMotorController.XCANMotorControllerFactory xcanMotorControllerFactory, TunableFactory tunableFactory) {
        super();
        tunableFactory.setPrefix(this);

    }

    public Angle getTargetValue() {
        return null;
    }

    public boolean hasAbsoluteEncoder() {
        return isCalibrated;
    }

    public void setTargetValue(Angle desiredAngle) {

    }

    public abstract void setPower(Double power);

    public abstract boolean isCalibrated();

    protected abstract boolean areTwoTargetsEquivalent(Angle target1, Angle target2);

    public void periodic() {
        super.periodic();
    }

    public abstract Angle getCurrentValue();

}
