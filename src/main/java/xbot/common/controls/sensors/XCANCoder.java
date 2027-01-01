package xbot.common.controls.sensors;

import java.util.concurrent.atomic.AtomicLong;

import com.ctre.phoenix6.StatusCode;
import org.littletonrobotics.junction.Logger;

import org.wpilib.util.Alert;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.io_inputs.XCANCoderInputs;
import xbot.common.controls.io_inputs.XCANCoderInputsAutoLogged;
import xbot.common.injection.electrical_contract.DeviceInfo;
import xbot.common.logging.AlertGroups;
import xbot.common.resiliency.DeviceHealth;

public abstract class XCANCoder extends XAbsoluteEncoder {

    private static final AtomicLong NEXT_ALERT_ID = new AtomicLong();

    XCANCoderInputsAutoLogged inputs;

    private final String akitName;
    private final Alert unhealthyAlert;

    public interface XCANCoderFactory extends XAbsoluteEncoderFactory {
        XCANCoder create(DeviceInfo deviceInfo, String owningSystemPrefix);
    }

    public XCANCoder(DeviceInfo info, DataFrameRegistry dataFrameRegistry) {
        super(info, dataFrameRegistry);
        inputs = new XCANCoderInputsAutoLogged();
        this.akitName = info.name() + "/CANCoder";
        String alertId = getClass().getName() + "-" + NEXT_ALERT_ID.getAndIncrement();
        unhealthyAlert = new Alert(AlertGroups.DEVICE_HEALTH, alertId, "CANCoder " + info.channel() + " on CAN bus " + info.canBusId() + " is unhealthy",
                Alert.Level.HIGH);
    }

    /**
     * Updates how often we get data about the CANCoder position.
     *
     * @param frequencyInHz
     *            How many times per second we want to get data.
     * @return The status code returned from the underlying object.
     */
    public abstract StatusCode setUpdateFrequencyForPosition(double frequencyInHz);

    /**
     * Stops all signals that are not explicitly set. For example, if you haven't called setUpdateFrequencyForPosition, this
     * will stop that signal! Useful for reducing CAN bus traffic for data we're not reading.
     *
     * @return The status code returned from the underlying object.
     */
    public abstract StatusCode stopAllUnsetSignals();

    public abstract StatusCode clearStickyFaults();

    public boolean hasResetOccurred() {
        return inputs.hasResetOccurred;
    }

    public abstract void updateInputs(XCANCoderInputs inputs);

    public void refreshDataFrame() {
        super.refreshDataFrame();
        updateInputs(inputs);
        Logger.processInputs(akitName, inputs);

        unhealthyAlert.set(getHealth() == DeviceHealth.Unhealthy);
    }
}
