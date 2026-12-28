package xbot.common.controls.sensors;

import org.littletonrobotics.junction.Logger;

import org.wpilib.units.measure.Angle;
import org.wpilib.units.measure.AngularVelocity;

import xbot.common.advantage.DataFrameRefreshable;
import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.io_inputs.XAbsoluteEncoderInputs;
import xbot.common.controls.io_inputs.XAbsoluteEncoderInputsAutoLogged;
import xbot.common.injection.electrical_contract.DeviceInfo;
import xbot.common.resiliency.DeviceHealth;

public abstract class XAbsoluteEncoder implements DataFrameRefreshable {

    XAbsoluteEncoderInputsAutoLogged inputs;
    protected DeviceInfo info;
    private final String akitName;

    public interface XAbsoluteEncoderFactory {
        XAbsoluteEncoder create(DeviceInfo deviceInfo, String owningSystemPrefix);
    }

    public XAbsoluteEncoder(DeviceInfo info, DataFrameRegistry dataFrameRegistry) {
        inputs = new XAbsoluteEncoderInputsAutoLogged();
        this.info = info;
        this.akitName = info.name() + "/AbsoluteEncoder";
        dataFrameRegistry.register(this);
    }

    public abstract int getDeviceId();

    public Angle getPosition() {
        return inputs.position;
    }

    public Angle getAbsolutePosition() {
        return inputs.absolutePosition;
    }

    public AngularVelocity getVelocity() {
        return inputs.velocity;
    }

    public abstract void setPosition(Angle newPostition);

    public DeviceHealth getHealth() {
        if (inputs.deviceHealth == null) {
            return DeviceHealth.Unhealthy;
        }
        return DeviceHealth.valueOf(inputs.deviceHealth);
    }

    public abstract void updateInputs(XAbsoluteEncoderInputs inputs);

    public void refreshDataFrame() {
        updateInputs(inputs);
        Logger.processInputs(akitName, inputs);
    }
}
