package xbot.common.subsystems.vision;

import org.junit.jupiter.api.Test;

import org.wpilib.fields.Fields;
import org.wpilib.math.geometry.Transform3d;

import xbot.common.injection.BaseCommonLibTest;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

public class AprilTagVisionIOPhotonVisionSimulatedTest extends BaseCommonLibTest {
    @Test
    public void testMultipleSimulatedCamerasHaveDistinctTunables() {
        var component = getInjectorComponent();
        assertDoesNotThrow(() -> {
            new AprilTagVisionIOPhotonVisionSimulated("SimCameraA", new Transform3d(), Fields.DEFAULT_FIELD, () -> null, component.tunableFactory());
            new AprilTagVisionIOPhotonVisionSimulated("SimCameraB", new Transform3d(), Fields.DEFAULT_FIELD, () -> null, component.tunableFactory());
        });
    }
}
