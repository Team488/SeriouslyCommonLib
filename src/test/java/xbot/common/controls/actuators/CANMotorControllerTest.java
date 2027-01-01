package xbot.common.controls.actuators;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.wpilib.tunable.TunableRegistry;
import org.wpilib.util.Alert;
import org.wpilib.util.AlertDataJNI;
import org.wpilib.util.AlertDataJNI.AlertInfo;

import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType;
import xbot.common.injection.electrical_contract.MotorControllerType;
import xbot.common.injection.electrical_contract.TalonFxMotorControllerOutputConfig;
import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionException;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Hertz;
import static org.wpilib.units.Units.Meters;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Second;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

public class CANMotorControllerTest extends BaseCommonLibTest {

    @BeforeEach
    @Override
    public void setUp() {
        super.setUp();
    }

    @Test
    public void createWithoutPIDProperties() {

        CANMotorControllerInfo info = CANMotorControllerInfo.builder("Test").withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 1).build();

        XCANMotorController motor = getInjectorComponent().motorControllerFactory().create(info, "TestOwningPrefix", "TestPIDPrefix", null);

        motor.refreshDataFrame();
        motor.periodic();

        MockCANMotorController mockMotor = (MockCANMotorController) motor;
        assertEquals(0, mockMotor.p, 0.001);
        assertEquals(0, mockMotor.i, 0.001);
        assertEquals(0, mockMotor.d, 0.001);
        assertEquals(0, mockMotor.f, 0.001);
        assertEquals(0, mockMotor.g, 0.001);
    }

    @Test
    public void sameDeviceAlertsHaveIndependentIdentityAndState() throws ReflectiveOperationException {
        CANMotorControllerInfo info = CANMotorControllerInfo.builder("DuplicateDeviceAlertTest").withType(MotorControllerType.TalonFx)
                .withCanBus(CANBusId.Canivore, 91).build();
        String expectedText = "Motor Controller 91 on CAN bus " + CANBusId.Canivore + " (DuplicateDeviceAlertOwner) is unhealthy";
        Set<String> initialAlertIds = getDeviceHealthAlertIds(expectedText);

        XCANMotorController firstMotor = getInjectorComponent().motorControllerFactory().create(info, "DuplicateDeviceAlertOwner", "TestPIDPrefix", null);
        TunableRegistry.reset();
        TunableRegistry.registerBackend("", tunableBackend);
        XCANMotorController secondMotor = createDaggerComponent().motorControllerFactory().create(info, "DuplicateDeviceAlertOwner", "TestPIDPrefix", null);

        Alert firstAlert = getUnhealthyAlert(firstMotor);
        Alert secondAlert = getUnhealthyAlert(secondMotor);
        firstAlert.set(true);

        assertTrue(firstAlert.get());
        assertFalse(secondAlert.get());
        assertEquals(expectedText, firstAlert.getText());
        assertEquals(expectedText, secondAlert.getText());
        assertEquals(Alert.Level.HIGH, firstAlert.getLevel());
        assertEquals(Alert.Level.HIGH, secondAlert.getLevel());

        Set<String> newAlertIds = getDeviceHealthAlertIds(expectedText);
        newAlertIds.removeAll(initialAlertIds);
        assertEquals(2, newAlertIds.size());
        String[] alertIds = newAlertIds.toArray(String[]::new);
        assertNotEquals(alertIds[0], alertIds[1]);

        firstAlert.set(false);
    }

    @Test
    public void createWithPidProperties() {
        CANMotorControllerInfo info = CANMotorControllerInfo.builder("Test").withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 1).build();

        XCANMotorControllerPIDProperties pidProperties = new XCANMotorControllerPIDProperties.Builder().withP(1).withI(2).withD(3).withStaticFeedForward(4)
                .withVelocityFeedForward(5).withGravityFeedForward(6).withMinPowerOutput(-1.0).withMaxPowerOutput(1.0).build();

        XCANMotorController motor = getInjectorComponent().motorControllerFactory().create(info, "TestOwningPrefix", "TestPIDPrefix", pidProperties);

        motor.refreshDataFrame();
        motor.periodic();

        MockCANMotorController mockMotor = (MockCANMotorController) motor;
        assertEquals(1, mockMotor.p, 0.001);
        assertEquals(2, mockMotor.i, 0.001);
        assertEquals(3, mockMotor.d, 0.001);
        assertEquals(4, mockMotor.s, 0.001);
        assertEquals(5, mockMotor.f, 0.001);
        assertEquals(6, mockMotor.g, 0.001);
    }

    @Test
    public void softwareLimitTests() {
        CANMotorControllerInfo info = CANMotorControllerInfo.builder("Test").withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 1).build();
        XCANMotorController motor = getInjectorComponent().motorControllerFactory().create(info, "TestOwningPrefix", "TestPIDPrefix", null);

        motor.setSoftwareForwardLimit(() -> true);
        motor.setSoftwareReverseLimit(() -> false);

        motor.setPower(1);
        assertEquals(0, motor.getPower(), 0.001);

        motor.setPower(-1);
        assertEquals(-1, motor.getPower(), 0.001);

        motor.setSoftwareReverseLimit(() -> true);

        motor.refreshDataFrame();
        motor.periodic();
        assertEquals(0, motor.getPower(), 0.001);
    }

    @Test
    public void testScaleFactors() {
        CANMotorControllerInfo info = CANMotorControllerInfo.builder("Test").withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 1).build();
        var motor = (MockCANMotorController) getInjectorComponent().motorControllerFactory().create(info, "TestOwningPrefix", "TestPIDPrefix", null);

        motor.setAngleScaleFactor(Rotations.per(Rotations).of(2));
        motor.setDistancePerMotorRotationsScaleFactor(Meters.per(Rotations).of(4));

        motor.setRawPosition(Rotations.of(1));
        motor.refreshDataFrame();

        assertTrue(Meters.of(4).isNear(motor.getPositionAsDistance(), 0.001));
        assertTrue(Rotations.of(2).isNear(motor.getPosition(), 0.001));

        motor.setPosition(Rotations.of(1));
        motor.refreshDataFrame();

        assertTrue(Meters.of(2).isNear(motor.getPositionAsDistance(), 0.001));
        assertTrue(Rotations.of(0.5).isNear(motor.getRawPosition(), 0.001));

        motor.setRawVelocity(RotationsPerSecond.of(1));
        motor.refreshDataFrame();

        assertTrue(RotationsPerSecond.of(2).isNear(motor.getVelocity(), 0.001));

        motor.setVelocityTarget(RotationsPerSecond.of(1));
        assertTrue(RotationsPerSecond.of(0.5).isNear(motor.getRawTargetVelocity(), 0.001));

        motor.setAngleScaleFactor(null);
        assertTrue(motor.getPosition().isEquivalent(motor.getRawPosition()));

        motor.setPosition(Rotations.of(10));
        motor.refreshDataFrame();

        assertTrue(motor.getPosition().isEquivalent(motor.getRawPosition()));
        assertTrue(Rotations.of(10).isNear(motor.getRawPosition(), 0.001));
        motor.setVelocityTarget(RotationsPerSecond.of(1));
        assertTrue(RotationsPerSecond.of(1).isNear(motor.getRawTargetVelocity(), 0.001));
    }

    @Test
    public void mockManagedUpdatesKeepLiveControlAndDisablingBarriersDistinct() {
        var motor = createManagedMock(null);
        motor.setAutomaticConfigurationApply(false);
        motor.setPower(0.4);
        var live = motor.updateConfiguration(MotorConfigurationUpdate.builder().withPowerRange(-0.5, 0.5).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);

        assertTrue(live.poll().isEmpty());
        assertTrue(motor.isReadyForControl());
        assertFalse(motor.isConfigurationSynchronized());
        assertEquals(0.4, motor.getPower());
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, live.await(Duration.ZERO).outcome());
        assertTrue(live.poll().isEmpty());

        var gated = motor.updateConfiguration(MotorConfigurationUpdate.builder().withVoltageRange(Volts.of(-5), Volts.of(5)).build(),
                ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, live.poll().orElseThrow().outcome());
        assertFalse(motor.isReadyForControl());
        motor.setPower(0.8);
        motor.setRawPositionTarget(Rotations.of(4), XCANMotorController.MotorPidMode.Voltage, 0);
        motor.setRawVelocityTarget(RotationsPerSecond.of(4), XCANMotorController.MotorPidMode.Voltage, 0);
        assertEquals(0, motor.getPower());
        assertEquals(MockCANMotorController.ControlMode.DutyCycle, motor.getControlMode());

        motor.requestApply();
        assertFalse(motor.isReadyForControl());
        motor.completeConfigurationApply();
        assertTrue(gated.poll().orElseThrow().isApplied());
        assertTrue(motor.isReadyForControl());
        assertTrue(motor.isConfigurationSynchronized());
        assertEquals(0, motor.getPower());
        assertEquals(new MotorConfigurationUpdate.Range(-5, 5), motor.getDesiredVoltageRange());
    }

    @Test
    public void mockRejectsInvalidUpdatesAtomicallyWithBothAssertionPolicies() {
        var motor = createManagedMock(null);
        var valid = MotorConfigurationUpdate.builder().withPowerRange(-0.5, 0.5).build();
        motor.updateConfiguration(valid, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        motor.setPower(0.3);
        long revision = motor.getConfigurationStatus().desiredRevision();
        String[] diagnostic = new String[1];
        RobotAssertionManager.configure(new SilentRobotAssertionHandler() {
            @Override
            protected void handlePlatformException(RuntimeException exception) {
                diagnostic[0] = exception.getMessage();
            }
        });
        var invalid = MotorConfigurationUpdate.builder().withOutputConfig(new CANMotorControllerOutputConfig().withInversionType(InversionType.Inverted))
                .withPowerRange(-0.2, Double.NaN).build();
        var rejected = motor.updateConfiguration(invalid, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);

        assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST, rejected.poll().orElseThrow().outcome());
        assertTrue(diagnostic[0].contains(invalid.validationError()));
        assertEquals(revision, motor.getConfigurationStatus().desiredRevision());
        assertEquals(-0.5, motor.minPower);
        assertEquals(0.5, motor.maxPower);
        assertEquals(0.3, motor.getPower());
        assertFalse(motor.isInverted());
        assertTrue(motor.isReadyForControl());
        RobotAssertionManager.configure(new LoudRobotAssertionHandler());
        assertThrows(RobotAssertionException.class, () -> motor.updateConfiguration(invalid, ConfigurationApplyPolicy.CONTINUE_CONTROL));
        assertEquals(revision, motor.getConfigurationStatus().desiredRevision());
    }

    @Test
    public void mockRetainsImmutableDesiredFieldsAcrossPartialUpdates() {
        var motor = createManagedMock(null);
        motor.setOnline(false);
        var output = new TalonFxMotorControllerOutputConfig().withStatorCurrentLimit(null).withInversionType(InversionType.Inverted);
        var update = MotorConfigurationUpdate.builder().withOutputConfig(output).withPid(2, new XCANMotorControllerPIDProperties(4, 5, 6))
                .withOpenLoopRampRates(Seconds.of(0.1), Seconds.of(0.2)).withClosedLoopRampRates(Seconds.of(0.3), Seconds.of(0.4))
                .withTrapezoidalProfileAcceleration(RotationsPerSecond.per(Second).of(7))
                .withTrapezoidalProfileJerk(RotationsPerSecond.per(Second).per(Second).of(8))
                .withTrapezoidalProfileMaxVelocity(RotationsPerSecond.of(9)).withPositionAndVelocityUpdateFrequency(Hertz.of(50)).build();
        motor.updateConfiguration(update, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        output.inversionType = InversionType.Normal;
        motor.updateConfiguration(MotorConfigurationUpdate.builder().withPowerRange(-0.4, 0.6).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);

        assertTrue(motor.isInverted());
        assertNull(motor.getDesiredOutputConfiguration().statorCurrentLimitAmps());
        assertEquals(new XCANMotorControllerPIDProperties(4, 5, 6), motor.getDesiredPidProperties(2));
        assertEquals(new MotorConfigurationUpdate.RampRates(0.1, 0.2), motor.getDesiredOpenLoopRampRates());
        assertEquals(new MotorConfigurationUpdate.RampRates(0.3, 0.4), motor.getDesiredClosedLoopRampRates());
        assertEquals(7, motor.getDesiredProfileAcceleration());
        assertEquals(8, motor.getDesiredProfileJerk());
        assertEquals(9, motor.getDesiredProfileMaxVelocity());
        assertEquals(50, motor.getDesiredUpdateFrequency());
        assertEquals(-0.4, motor.minPower);
        assertEquals(0.6, motor.maxPower);
        assertFalse(motor.isReadyForControl());
    }

    @Test
    public void tunablesAndDesiredGettersUpdateWhileOfflineAndOnlyChangesAdvanceRevision() {
        var motor = createManagedMock(new XCANMotorControllerPIDProperties(1, 2, 3));
        motor.periodic();
        long initial = motor.getConfigurationStatus().desiredRevision();
        motor.periodic();
        assertEquals(initial, motor.getConfigurationStatus().desiredRevision());
        motor.setOnline(false);
        long offlineRevision = motor.getConfigurationStatus().desiredRevision();
        motor.kPTunables.get(0).set(8);
        motor.kMinOutputTunable.set(-0.2);
        motor.kMaxOutputTunable.set(0.7);
        motor.setSoftwareForwardLimit(() -> {
            throw new AssertionError("Limits must not run while unhealthy");
        });
        motor.periodic();

        assertEquals(8, motor.getDesiredPidProperties(0).p());
        assertEquals(-0.2, motor.minPower);
        assertEquals(0.7, motor.maxPower);
        assertTrue(motor.getConfigurationStatus().desiredRevision() > offlineRevision);
        assertFalse(motor.isReadyForControl());
        assertFalse(motor.isConfigurationSynchronized());
        long changed = motor.getConfigurationStatus().desiredRevision();
        motor.periodic();
        assertEquals(changed, motor.getConfigurationStatus().desiredRevision());
        motor.setOnline(true);
        assertTrue(motor.isReadyForControl());
        assertTrue(motor.isConfigurationSynchronized());
        assertEquals(8, motor.getDesiredPidProperties(0).p());
    }

    private MockCANMotorController createManagedMock(XCANMotorControllerPIDProperties pid) {
        var info = CANMotorControllerInfo.builder("Managed").withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 23).build();
        return (MockCANMotorController) getInjectorComponent().motorControllerFactory().create(info, "Owner", "Pid", pid);
    }

    private static Alert getUnhealthyAlert(XCANMotorController motor) throws ReflectiveOperationException {
        Field unhealthyAlertField = XCANMotorController.class.getDeclaredField("unhealthyAlert");
        unhealthyAlertField.setAccessible(true);
        return (Alert) unhealthyAlertField.get(motor);
    }

    private static Set<String> getDeviceHealthAlertIds(String text) {
        Set<String> alertIds = new HashSet<>();
        for (AlertInfo alert : AlertDataJNI.getAlerts()) {
            if ("DeviceHealth".equals(alert.group) && text.equals(alert.text)) {
                alertIds.add(alert.id);
            }
        }
        return alertIds;
    }
}
