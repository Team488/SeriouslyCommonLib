package xbot.common.controls.actuators;

import xbot.common.controls.XBaseIO;
import xbot.common.injection.DeviceAddress;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.DevicePolice.DeviceType;

public abstract class XDigitalOutput implements XBaseIO {

    protected int channel;

    public interface XDigitalOutputFactory {
        XDigitalOutput create(int channel);
    }

    protected XDigitalOutput(int channel, DevicePolice police) {
        this.channel = channel;
        police.registerDevice(this, DeviceAddress.channel(DeviceType.DigitalIO, channel));
    }

    public int getChannel() {
        return channel;
    }

    public abstract void set(boolean value);

    public abstract boolean get();
}
