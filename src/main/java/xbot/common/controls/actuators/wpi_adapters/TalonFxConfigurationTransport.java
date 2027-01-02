package xbot.common.controls.actuators.wpi_adapters;

import java.util.List;

import com.ctre.phoenix6.BaseStatusSignal;
import com.ctre.phoenix6.StatusCode;
import com.ctre.phoenix6.configs.TalonFXConfiguration;
import com.ctre.phoenix6.controls.ControlRequest;
import com.ctre.phoenix6.controls.NeutralOut;
import com.ctre.phoenix6.hardware.TalonFX;

import org.wpilib.units.measure.Angle;

/** Configuration I/O belongs to the bus worker; fresh control calls remain on their caller's thread. */
final class TalonFxConfigurationTransport implements TalonFxConfigurationCache.Transport {
    private static final double TIMEOUT_SECONDS = 0.02;
    private final TalonFX talon;
    private final Object commandLock;
    private final NeutralOut neutral = new NeutralOut();
    private final List<BaseStatusSignal> frequencySignals;

    TalonFxConfigurationTransport(TalonFX talon, Object commandLock, List<BaseStatusSignal> frequencySignals) {
        this.talon = talon;
        this.commandLock = commandLock;
        this.frequencySignals = frequencySignals;
    }

    @Override
    public StatusCode write(TalonFXConfiguration buffer) {
        return talon.getConfigurator().apply(buffer, TIMEOUT_SECONDS);
    }

    @Override
    public StatusCode neutral() {
        synchronized (commandLock) {
            return talon.setControl(neutral);
        }
    }

    @Override
    public StatusCode setFrequency(double hertz) {
        return BaseStatusSignal.setUpdateFrequencyForAll(hertz, frequencySignals);
    }

    @Override
    public boolean connected() {
        return talon.isConnected();
    }

    @Override
    public boolean resetOccurred() {
        return talon.hasResetOccurred();
    }

    @Override
    public StatusCode control(ControlRequest request) {
        return talon.setControl(request);
    }

    @Override
    public StatusCode position(Angle position) {
        return talon.setPosition(position, 0.0);
    }
}
