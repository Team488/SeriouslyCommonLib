package xbot.common.subsystems.pose.estimation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.wpilib.math.estimator.PoseEstimator;
import org.wpilib.math.geometry.Pose2d;
import org.wpilib.math.geometry.Rotation2d;
import org.wpilib.math.geometry.Translation2d;
import org.wpilib.math.kinematics.DifferentialDriveWheelPositions;
import org.wpilib.math.kinematics.SwerveDriveKinematics;
import org.wpilib.math.kinematics.SwerveModulePosition;
import org.wpilib.math.linalg.VecBuilder;
import org.wpilib.math.util.MathSharedStore;

import xbot.common.injection.BaseCommonLibTest;
import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionException;
import xbot.common.logging.assertion.RobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.subsystems.vision.VisionPoseObservation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class XbotPoseEstimatorsTest extends BaseCommonLibTest {

    enum Id {
        WHEELS_ONLY, VISION_FUSED, UNUSED
    }

    private static final double EPSILON = 1e-6;

    private RecordingAssertions assertions;
    private AtomicReference<Rotation2d> heading;
    private AtomicReference<DifferentialDriveWheelPositions> wheels;
    private List<VisionPoseObservation> observations;
    private OdometryUpdater<DifferentialDriveWheelPositions> odometry;

    @BeforeEach
    public void setupEstimators() {
        assertions = new RecordingAssertions();
        RobotAssertionManager.configure(assertions);
        heading = new AtomicReference<>(Rotation2d.ZERO);
        wheels = new AtomicReference<>(new DifferentialDriveWheelPositions(0, 0));
        observations = new ArrayList<>();
        odometry = new OdometryUpdater<>(heading::get, wheels::get);
    }

    private XbotPoseEstimators<Id> createWheelsAndVision() {
        return new XbotPoseEstimators<>(Id.class, Id.VISION_FUSED, "Test/",
                XPoseEstimatorConfig.differential(Id.WHEELS_ONLY, odometry).build(),
                XPoseEstimatorConfig.differential(Id.VISION_FUSED, odometry)
                        .withUpdaters(new AprilTagVisionPoseUpdater<>(() -> observations))
                        .build());
    }

    private void driveStraight(double meters) {
        var current = wheels.get();
        wheels.set(new DifferentialDriveWheelPositions(current.left + meters, current.right + meters));
    }

    @Test
    public void wheelsOnlyEstimatorTracksOdometry() {
        var estimators = createWheelsAndVision();
        driveStraight(2.0);
        estimators.updateAll();

        assertEquals(2.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);
        assertEquals(0.0, estimators.getPose(Id.WHEELS_ONLY).getY(), EPSILON);
        assertEquals(0, assertions.failures);
    }

    @Test
    public void visionFusedEstimatorMovesTowardMeasurement() {
        var estimators = createWheelsAndVision();
        estimators.updateAll();

        observations.add(new VisionPoseObservation(new Pose2d(3, 0, Rotation2d.ZERO), MathSharedStore.getTimestamp(),
                VecBuilder.fill(0.01, 0.01, 0.01)));
        estimators.updateAll();

        assertEquals(0.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);
        assertTrue(estimators.getPose(Id.VISION_FUSED).getX() > 1.0, "Vision fused estimate should move toward vision");
        assertEquals(estimators.getPose(Id.VISION_FUSED), estimators.getPrimaryPose());
    }

    @Test
    public void setPrimarySwitchesPrimaryPose() {
        var estimators = createWheelsAndVision();
        estimators.get(Id.VISION_FUSED).orElseThrow().resetPose(new Pose2d(5, 5, Rotation2d.ZERO));

        assertEquals(5.0, estimators.getPrimaryPose().getX(), EPSILON);
        assertTrue(estimators.setPrimary(Id.WHEELS_ONLY));
        assertEquals(Id.WHEELS_ONLY, estimators.getPrimaryId().orElseThrow());
        assertEquals(0.0, estimators.getPrimaryPose().getX(), EPSILON);
    }

    @Test
    public void resetAllAndSnapAllTo() {
        var estimators = createWheelsAndVision();
        estimators.resetAll(new Pose2d(1, 2, Rotation2d.fromDegrees(90)));
        for (var estimator : estimators.getAll()) {
            assertEquals(1.0, estimator.getEstimatedPose().getX(), EPSILON);
            assertEquals(2.0, estimator.getEstimatedPose().getY(), EPSILON);
            assertEquals(90.0, estimator.getEstimatedPose().getRotation().getDegrees(), EPSILON);
        }

        estimators.get(Id.VISION_FUSED).orElseThrow().resetTranslation(new Translation2d(4, 4));
        assertTrue(estimators.snapAllTo(Id.VISION_FUSED));
        assertEquals(4.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);

        // After a reset, further driving continues from the reset pose rather than jumping.
        driveStraight(1.0);
        estimators.updateAll();
        assertEquals(4.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);
        assertEquals(5.0, estimators.getPose(Id.WHEELS_ONLY).getY(), EPSILON);
        assertEquals(0, assertions.failures);
    }

    @Test
    public void swerveEstimatorIsCreatedFromKinematics() {
        var kinematics = new SwerveDriveKinematics(new Translation2d(0.3, 0.3), new Translation2d(0.3, -0.3), new Translation2d(-0.3, 0.3),
                new Translation2d(-0.3, -0.3));
        var modules = new AtomicReference<>(new SwerveModulePosition[] { new SwerveModulePosition(), new SwerveModulePosition(),
                new SwerveModulePosition(), new SwerveModulePosition() });
        var estimators = new XbotPoseEstimators<>(Id.class, Id.WHEELS_ONLY, "Test/", XPoseEstimatorConfig
                .swerve(Id.WHEELS_ONLY, kinematics, new OdometryUpdater<>(heading::get, modules::get)).withInitialPose(new Pose2d(1, 1, Rotation2d.ZERO))
                .build());

        var estimator = estimators.getPrimary().orElseThrow();
        assertEquals(XPoseEstimatorType.SWERVE, estimator.getType());
        assertEquals(1.0, estimators.getPrimaryPose().getX(), EPSILON);

        var moved = new SwerveModulePosition(1.0, Rotation2d.ZERO);
        modules.set(new SwerveModulePosition[] { moved, moved, moved, moved });
        estimators.updateAll();
        assertEquals(2.0, estimators.getPrimaryPose().getX(), EPSILON);
    }

    @Test
    public void updatersRunOdometryFirstThenByInputType() {
        var external = new RecordingUpdater(PoseSensorInput.EXTERNAL_POSE);
        var vision = new RecordingUpdater(PoseSensorInput.VISION);
        var config = XPoseEstimatorConfig.differential(Id.WHEELS_ONLY, odometry).withUpdaters(external, vision).build();

        var updaters = config.getUpdaters();
        assertEquals(List.of(PoseSensorInput.ODOMETRY, PoseSensorInput.VISION, PoseSensorInput.EXTERNAL_POSE),
                updaters.stream().map(IPoseEstimatorSensorUpdater::getInputType).toList());

        var estimators = new XbotPoseEstimators<>(Id.class, Id.WHEELS_ONLY, "Test/", config);
        driveStraight(1.0);
        estimators.updateAll();
        // Measurement updaters see the estimator after this loop's odometry was applied.
        assertEquals(1.0, vision.seenX, EPSILON);
        assertEquals(1.0, external.seenX, EPSILON);
    }

    @Test
    public void invalidConfigsAreReportedAndSkipped() {
        var extraOdometry = XPoseEstimatorConfig.differential(Id.UNUSED, odometry).withUpdaters(new OdometryUpdater<>(heading::get, wheels::get))
                .build();
        var missingKinematics = XPoseEstimatorConfig.swerve(Id.UNUSED, null,
                new OdometryUpdater<SwerveModulePosition[]>(heading::get, () -> new SwerveModulePosition[0])).build();
        var noOdometry = XPoseEstimatorConfig.differential(Id.UNUSED, null).build();
        assertTrue(extraOdometry.getInvalidReason().isPresent());
        assertTrue(missingKinematics.getInvalidReason().isPresent());
        assertTrue(noOdometry.getInvalidReason().isPresent());

        var estimators = new XbotPoseEstimators<>(Id.class, Id.UNUSED, "Test/", XPoseEstimatorConfig.differential(Id.WHEELS_ONLY, odometry).build(),
                XPoseEstimatorConfig.differential(Id.WHEELS_ONLY, odometry).build(), extraOdometry, missingKinematics, noOdometry);

        // duplicate + 3 invalid configs + unconfigured primary
        assertEquals(5, assertions.failures);
        assertEquals(1, estimators.getAll().size());
        assertEquals(Id.WHEELS_ONLY, estimators.getPrimaryId().orElseThrow());
        assertFalse(estimators.has(Id.UNUSED));
    }

    @Test
    public void invalidRequestsLeaveStateUnchanged() {
        var estimators = createWheelsAndVision();
        estimators.resetAll(new Pose2d(1, 1, Rotation2d.ZERO));

        assertFalse(estimators.setPrimary(Id.UNUSED));
        assertFalse(estimators.setPrimary(null));
        assertFalse(estimators.snapAllTo(Id.UNUSED));
        estimators.resetAll(null);
        estimators.get(Id.WHEELS_ONLY).orElseThrow().resetPose(null);
        estimators.get(Id.WHEELS_ONLY).orElseThrow().snapTo(null);
        assertEquals(estimators.getPrimaryPose(), estimators.getPose(Id.UNUSED));
        assertTrue(estimators.get(Id.UNUSED).isEmpty());

        assertEquals(7, assertions.failures);
        assertEquals(Id.VISION_FUSED, estimators.getPrimaryId().orElseThrow());
        for (var estimator : estimators.getAll()) {
            assertEquals(new Pose2d(1, 1, Rotation2d.ZERO), estimator.getEstimatedPose());
        }
    }

    @Test
    public void emptyEstimatorSetReturnsOrigin() {
        var estimators = new XbotPoseEstimators<>(Id.class, Id.WHEELS_ONLY, "Test/");
        estimators.updateAll();
        assertEquals(Pose2d.ZERO, estimators.getPrimaryPose());
        assertTrue(estimators.getPrimary().isEmpty());
        assertEquals(1, assertions.failures);
    }

    @Test
    public void throwingUpdaterIsReportedAndOtherEstimatorsStillUpdate() {
        IPoseEstimatorSensorUpdater<DifferentialDriveWheelPositions> broken = new IPoseEstimatorSensorUpdater<>() {
            @Override
            public PoseSensorInput getInputType() {
                return PoseSensorInput.VISION;
            }

            @Override
            public void update(PoseEstimator<DifferentialDriveWheelPositions> estimator) {
                throw new IllegalStateException("camera exploded");
            }
        };
        var estimators = new XbotPoseEstimators<>(Id.class, Id.WHEELS_ONLY, "Test/",
                XPoseEstimatorConfig.differential(Id.VISION_FUSED, odometry).withUpdaters(broken).build(),
                XPoseEstimatorConfig.differential(Id.WHEELS_ONLY, odometry).build());

        driveStraight(1.0);
        estimators.updateAll();

        assertEquals(1, assertions.failures);
        assertEquals(1.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);
        assertEquals(1.0, estimators.getPose(Id.VISION_FUSED).getX(), EPSILON);
    }

    @Test
    public void missingOdometryDataSkipsUpdateAndKeepsEstimate() {
        var estimators = createWheelsAndVision();
        driveStraight(1.0);
        estimators.updateAll();
        heading.set(null);
        driveStraight(1.0);
        estimators.updateAll();

        assertEquals(1.0, estimators.getPose(Id.WHEELS_ONLY).getX(), EPSILON);
        assertTrue(assertions.failures > 0);
    }

    @Test
    public void controlledTestPolicyStillThrows() {
        RobotAssertionManager.configure(new LoudRobotAssertionHandler());
        var estimators = createWheelsAndVision();
        var exception = assertThrows(RuntimeException.class, () -> estimators.setPrimary(Id.UNUSED));
        assertInstanceOf(RobotAssertionException.class, exception);
        assertEquals(Id.VISION_FUSED, estimators.getPrimaryId().orElseThrow());
    }

    private static class RecordingUpdater implements IPoseEstimatorSensorUpdater<DifferentialDriveWheelPositions> {
        private final PoseSensorInput inputType;
        private double seenX = Double.NaN;

        RecordingUpdater(PoseSensorInput inputType) {
            this.inputType = inputType;
        }

        @Override
        public PoseSensorInput getInputType() {
            return inputType;
        }

        @Override
        public void update(PoseEstimator<DifferentialDriveWheelPositions> estimator) {
            seenX = estimator.getEstimatedPosition().getX();
        }
    }

    private static class RecordingAssertions extends RobotAssertionHandler {
        private int failures;

        @Override
        public boolean isExceptionsEnabled() {
            return false;
        }

        @Override
        protected void handlePlatformException(RuntimeException exception) {
            failures++;
        }
    }
}
