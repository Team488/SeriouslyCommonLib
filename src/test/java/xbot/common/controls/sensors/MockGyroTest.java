package xbot.common.controls.sensors;

import org.junit.jupiter.api.Test;
import org.littletonrobotics.junction.LogTable;

import org.wpilib.hardware.imu.OnboardIMU.MountOrientation;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.sensors.mock_adapters.MockGyro;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.electrical_contract.IMUInfo;
import xbot.common.injection.electrical_contract.PowerSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.wpilib.units.Units.MetersPerSecondPerSecond;

public class MockGyroTest {

    @Test
    public void accelerationSettersPopulateTypedInputs() {
        MockGyro gyro = new MockGyro(new DevicePolice(), new DataFrameRegistry(), IMUInfo.builder("IMU", XGyro.ImuType.onboard).withDeviceId(1)
                .withMountOrientation(MountOrientation.FLAT).withPowerFrom(PowerSource.RIO).build());

        gyro.setDeviceRawAccelX(1.25);
        gyro.setDeviceRawAccelY(MetersPerSecondPerSecond.of(-2.5));
        gyro.setDeviceRawAccelZ(3.75);
        gyro.refreshDataFrame();

        assertEquals(1.25, gyro.getAccelerationX().in(MetersPerSecondPerSecond), 0.001);
        assertEquals(-2.5, gyro.getAccelerationY().in(MetersPerSecondPerSecond), 0.001);
        assertEquals(3.75, gyro.getAccelerationZ().in(MetersPerSecondPerSecond), 0.001);

        LogTable table = new LogTable(0);
        gyro.io.toLog(table);
        assertEquals(1.25, table.getMeasure("AccelerationX", MetersPerSecondPerSecond.zero()).in(MetersPerSecondPerSecond), 0.001);
        assertEquals(-2.5, table.getMeasure("AccelerationY", MetersPerSecondPerSecond.zero()).in(MetersPerSecondPerSecond), 0.001);
        assertEquals(3.75, table.getMeasure("AccelerationZ", MetersPerSecondPerSecond.zero()).in(MetersPerSecondPerSecond), 0.001);
        for (String key : new String[] { "AccelerationX", "AccelerationY", "AccelerationZ" }) {
            assertEquals(MetersPerSecondPerSecond.name(), table.get(key).unitStr);
        }
        assertNull(table.get("Acceleration"));

        gyro.setDeviceRawAccelX(0);
        gyro.setDeviceRawAccelY(0);
        gyro.setDeviceRawAccelZ(0);
        gyro.refreshDataFrame();
        gyro.io.fromLog(table);
        assertEquals(1.25, gyro.getAccelerationX().in(MetersPerSecondPerSecond), 0.001);
        assertEquals(-2.5, gyro.getAccelerationY().in(MetersPerSecondPerSecond), 0.001);
        assertEquals(3.75, gyro.getAccelerationZ().in(MetersPerSecondPerSecond), 0.001);
    }
}
