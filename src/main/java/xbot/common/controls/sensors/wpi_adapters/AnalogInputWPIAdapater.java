package xbot.common.controls.sensors.wpi_adapters;

import org.wpilib.hardware.discrete.AnalogInput;
import org.wpilib.units.measure.Voltage;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.sensors.XAnalogInput;
import xbot.common.injection.DevicePolice;

import static org.wpilib.units.Units.Volts;

public class AnalogInputWPIAdapater extends XAnalogInput {
    AnalogInput input;

    @AssistedFactory
    public abstract static class AnalogInputWPIAdapaterFactory implements XAnalogInputFactory {
        public abstract AnalogInputWPIAdapater create(@Assisted("channel") int channel);
    }

    @AssistedInject
    public AnalogInputWPIAdapater(@Assisted("channel") int channel, DevicePolice police, DataFrameRegistry dataFrameRegistry) {
        super(channel, police, dataFrameRegistry);
        input = new AnalogInput(channel);
    }

    @Override
    public Voltage getVoltage() {
        return Volts.of(input.getVoltage());
    }

    public AnalogInput getInternalDevice() {
        return input;
    }

    @Override
    public int getChannel() {
        return input.getChannel();
    }

    @Override
    public boolean getAsDigital(double threshold) {
        return input.getVoltage() >= threshold;
    }
}
