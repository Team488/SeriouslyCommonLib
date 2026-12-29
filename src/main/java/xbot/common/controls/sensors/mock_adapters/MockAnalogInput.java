package xbot.common.controls.sensors.mock_adapters;

import org.wpilib.units.measure.Voltage;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.sensors.XAnalogInput;
import xbot.common.injection.DevicePolice;

import static org.wpilib.units.Units.Volts;

public class MockAnalogInput extends XAnalogInput {
    int channel;
    double voltage;

    @AssistedFactory
    public abstract static class MockAnalogInputFactory implements XAnalogInputFactory {
        public abstract MockAnalogInput create(@Assisted("channel") int channel);
    }

    @AssistedInject
    public MockAnalogInput(@Assisted("channel") int channel, DevicePolice police, DataFrameRegistry dataFrameRegistry) {
        super(channel, police, dataFrameRegistry);
        this.channel = channel;
    }

    public void setVoltage(double voltage) {
        this.voltage = voltage;
    }

    @Override
    public Voltage getVoltage() {
        return Volts.of(voltage);
    }

    @Override
    public int getChannel() {
        return channel;
    }

    @Override
    public boolean getAsDigital(double threshold) {
        return voltage >= threshold;
    }

}
