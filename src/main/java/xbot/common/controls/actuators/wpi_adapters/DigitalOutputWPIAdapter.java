package xbot.common.controls.actuators.wpi_adapters;

import org.wpilib.hardware.discrete.DigitalOutput;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.controls.actuators.XDigitalOutput;
import xbot.common.injection.DevicePolice;

public class DigitalOutputWPIAdapter extends XDigitalOutput {

    DigitalOutput adapter;

    @AssistedFactory
    public abstract static class DigitalOutputWPIAdapterFactory implements XDigitalOutputFactory {
        public abstract DigitalOutputWPIAdapter create(@Assisted("channel") int channel);
    }

    @AssistedInject
    public DigitalOutputWPIAdapter(@Assisted("channel") int channel, DevicePolice police) {
        super(channel, police);
        adapter = new DigitalOutput(channel);
    }

    public void set(boolean value) {
        adapter.set(value);
    }

    public DigitalOutput getWPIDigitalOutput() {
        return adapter;
    }

    @Override
    public boolean get() {
        return adapter.get();
    }
}
