package xbot.common.subsystems.vision;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import org.wpilib.fields.Fields;
import org.wpilib.math.estimator.DifferentialDrivePoseEstimator;
import org.wpilib.math.geometry.Pose2d;
import org.wpilib.math.geometry.Pose3d;
import org.wpilib.math.geometry.Rotation2d;
import org.wpilib.math.geometry.Rotation3d;
import org.wpilib.math.geometry.Transform3d;
import org.wpilib.math.geometry.Translation3d;

import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CameraInfo;
import xbot.common.injection.electrical_contract.XCameraElectricalContract;
import xbot.common.subsystems.vision.AprilTagVisionCameraHelper.PoseRejection;
import xbot.common.subsystems.vision.AprilTagVisionCameraHelper.RejectionReason;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AprilTagVisionSubsystemTest extends BaseCommonLibTest {
    @Test
    public void testBasicOperation() {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        var registry = this.getInjectorComponent().dataFrameRegistry();

        assertEquals(1, subsystem.getCameraCount());
        assertEquals(1, subsystem.io.length);
        registry.refreshAll();
        subsystem.periodic();
        assertEquals(0, subsystem.getAllPoseObservations().size());
    }

    @Test
    public void testHandleResult() {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        var registry = this.getInjectorComponent().dataFrameRegistry();

        var io = (MockAprilTagVisionIO) subsystem.io[0];
        io.poseObservations = new AprilTagVisionIO.PoseObservation[] {
                new AprilTagVisionIO.PoseObservation(1, new Pose3d(new Translation3d(0.1, 0.1, 0.1), new Rotation3d()), 0, 2, 0, 0.02, 0.02, 0.6,
                        AprilTagVisionIO.PoseObservationType.PHOTONVISION),
                new AprilTagVisionIO.PoseObservation(2, new Pose3d(new Translation3d(0.1, 0.1, 0.1), new Rotation3d()), 0, 2, 0, 0.02, 0.02, 0.6,
                        AprilTagVisionIO.PoseObservationType.PHOTONVISION),
                new AprilTagVisionIO.PoseObservation(3, new Pose3d(new Translation3d(0.1, 0.1, 0.1), new Rotation3d()), 0, 2, 0, 0.02, 0.02, 0.6,
                        AprilTagVisionIO.PoseObservationType.PHOTONVISION) };
        io.tagIds = new int[] { 1, 2, 3 };
        registry.refreshAll();
        subsystem.periodic();

        assertEquals(3, subsystem.getAllPoseObservations().size());
        assertTrue(subsystem.tagVisibleByAnyCamera(1));
        assertFalse(subsystem.tagVisibleByAnyCamera(5));
        assertEquals(Set.of(0), subsystem.camerasWithTagVisible(1));

        io.poseObservations = new AprilTagVisionIO.PoseObservation[0];

        registry.refreshAll();
        subsystem.periodic();

        assertEquals(0, subsystem.getAllPoseObservations().size());
    }

    private static AprilTagVisionIO.PoseObservation timedObservation(double timestamp, double x, double stdDev) {
        return new AprilTagVisionIO.PoseObservation(timestamp, new Pose3d(new Translation3d(x, 3, 0), new Rotation3d()), 0.1, 1, 2.0, stdDev, stdDev, stdDev,
                AprilTagVisionIO.PoseObservationType.PHOTONVISION);
    }

    private static AprilTagVisionIO.PoseObservation stdDevObservation(double stdDev0, double stdDev1, double stdDev2) {
        return new AprilTagVisionIO.PoseObservation(1, new Pose3d(new Translation3d(3, 3, 0), new Rotation3d()), 0.1, 1, 2.0, stdDev0, stdDev1, stdDev2,
                AprilTagVisionIO.PoseObservationType.PHOTONVISION);
    }

    private AprilTagVisionSubsystem twoCameraSubsystem() {
        var component = this.getInjectorComponent();
        XCameraElectricalContract contract = () -> new CameraInfo[] {
                new CameraInfo("front", "Front", new Transform3d(), EnumSet.of(CameraCapabilities.APRIL_TAG)),
                new CameraInfo("back", "Back", new Transform3d(), EnumSet.of(CameraCapabilities.APRIL_TAG)) };
        return new AprilTagVisionSubsystem(component.tunableFactory(), Fields.DEFAULT_FIELD, contract, MockAprilTagVisionIO::new,
                component.dataFrameRegistry());
    }

    private static AprilTagVisionIO.PoseObservation observation(double x, double y, double z, double ambiguity, int tagCount, double distance) {
        return new AprilTagVisionIO.PoseObservation(1, new Pose3d(new Translation3d(x, y, z), new Rotation3d()), ambiguity, tagCount, distance, 0.02, 0.02, 0.6,
                AprilTagVisionIO.PoseObservationType.PHOTONVISION);
    }

    private List<RejectionReason> rejectionReasonsFor(AprilTagVisionIO.PoseObservation... observations) {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        var io = (MockAprilTagVisionIO) subsystem.io[0];
        io.poseObservations = observations;
        this.getInjectorComponent().dataFrameRegistry().refreshAll();
        subsystem.periodic();
        return subsystem.cameraHelpers[0].getPoseRejections().stream().map(PoseRejection::reason).toList();
    }

    static Stream<Arguments> acceptedWithDefaultSettingsCases() {
        return Stream.of(Arguments.of("single tag on field", observation(3, 3, 0, 0.1, 1, 2.0)),
                Arguments.of("multi tag on field", observation(3, 3, 0, 0.1, 2, 4.5)), Arguments.of("raised by bump", observation(3, 3, 0.3, 0.1, 2, 2.0)),
                Arguments.of("exactly at max z", observation(3, 3, 0.75, 0.1, 2, 2.0)), Arguments.of("exactly at min z", observation(3, 3, -0.75, 0.1, 2, 2.0)),
                Arguments.of("high ambiguity is not rejected", observation(3, 3, 0, 0.9, 1, 2.0)),
                Arguments.of("far tag is not rejected", observation(3, 3, 0, 0.1, 1, 8.0)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("acceptedWithDefaultSettingsCases")
    public void testAcceptedWithDefaultSettings(String description, AprilTagVisionIO.PoseObservation observation) {
        assertEquals(List.of(), rejectionReasonsFor(observation));
    }

    static Stream<Arguments> rejectedWithDefaultSettingsCases() {
        return Stream.of(Arguments.of("just above max z", observation(3, 3, 0.76, 0.1, 2, 2.0), RejectionReason.Z_ERROR),
                Arguments.of("above field", observation(3, 3, 1.5, 0.1, 2, 2.0), RejectionReason.Z_ERROR),
                Arguments.of("below field", observation(3, 3, -1.5, 0.1, 2, 2.0), RejectionReason.Z_ERROR));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedWithDefaultSettingsCases")
    public void testRejectedWithDefaultSettings(String description, AprilTagVisionIO.PoseObservation observation, RejectionReason expectedReason) {
        assertEquals(List.of(expectedReason), rejectionReasonsFor(observation));
    }

    static Stream<Arguments> outOfBoundsCases() {
        return Stream.of(Arguments.of("at origin", observation(0, 0, 0, 0.1, 2, 2.0)), Arguments.of("on x = 0 edge", observation(0, 3, 0, 0.1, 2, 2.0)),
                Arguments.of("on y = 0 edge", observation(3, 0, 0, 0.1, 2, 2.0)), Arguments.of("past negative x edge", observation(-1.0, 3, 0, 0.1, 2, 2.0)),
                Arguments.of("past positive x edge", observation(100, 3, 0, 0.1, 2, 2.0)),
                Arguments.of("past negative y edge", observation(3, -1.0, 0, 0.1, 2, 2.0)),
                Arguments.of("past positive y edge", observation(3, 100, 0, 0.1, 2, 2.0)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("outOfBoundsCases")
    public void testOutOfBoundsRejection(String description, AprilTagVisionIO.PoseObservation observation) {
        assertEquals(List.of(RejectionReason.OUT_OF_BOUNDS), rejectionReasonsFor(observation));
    }

    @Test
    public void testInBoundsAccepted() {
        assertEquals(List.of(), rejectionReasonsFor(observation(3, 3, 0, 0.1, 2, 2.0), observation(0.01, 0.01, 0, 0.1, 2, 2.0)));
    }

    @Test
    public void testOnlyFirstFailingRuleIsReported() {
        var aboveFieldAndOutOfBounds = observation(-1.0, 3, 1.5, 0.1, 2, 2.0);

        assertEquals(List.of(RejectionReason.Z_ERROR), rejectionReasonsFor(aboveFieldAndOutOfBounds));
    }

    @Test
    public void testZeroWeightObservationIsRejected() {
        assertEquals(List.of(RejectionReason.ZERO_WEIGHT), rejectionReasonsFor(stdDevObservation(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE)));
        assertEquals(List.of(RejectionReason.ZERO_WEIGHT),
                rejectionReasonsFor(stdDevObservation(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)));
        assertEquals(0, this.getInjectorComponent().getAprilTagVisionSubsystem().getAllPoseObservations().size());
    }

    @Test
    public void testObservationWithAnyUsableAxisIsAccepted() {
        assertEquals(List.of(), rejectionReasonsFor(stdDevObservation(1e10, 1e10, 1e10)));
        assertEquals(List.of(), rejectionReasonsFor(stdDevObservation(0.5, 0.5, Double.MAX_VALUE)));
        assertEquals(List.of(), rejectionReasonsFor(stdDevObservation(Double.MAX_VALUE, Double.MAX_VALUE, 1.0)));
    }

    @Test
    public void testPoseObservationsFromAllCamerasAreSortedByTimestamp() {
        var subsystem = twoCameraSubsystem();
        ((MockAprilTagVisionIO) subsystem.io[0]).poseObservations = new AprilTagVisionIO.PoseObservation[] { timedObservation(0.06, 3, 0.5),
                timedObservation(0.08, 3, 0.5) };
        ((MockAprilTagVisionIO) subsystem.io[1]).poseObservations = new AprilTagVisionIO.PoseObservation[] { timedObservation(0.03, 3, 0.5),
                timedObservation(0.07, 3, 0.5) };
        this.getInjectorComponent().dataFrameRegistry().refreshAll();

        var timestamps = subsystem.getAllPoseObservations().stream().map(VisionPoseObservation::timestampSeconds).toList();

        assertEquals(List.of(0.03, 0.06, 0.07, 0.08), timestamps);
    }

    @Test
    public void testOlderObservationFromAnotherCameraDoesNotEraseNewerCorrection() {
        var subsystem = twoCameraSubsystem();
        // Front sees a real correction; Back sees an older, zero-weight frame. Both claim x = 4, odometry says x = 3.
        ((MockAprilTagVisionIO) subsystem.io[0]).poseObservations = new AprilTagVisionIO.PoseObservation[] { timedObservation(0.16, 4, 0.1) };
        ((MockAprilTagVisionIO) subsystem.io[1]).poseObservations = new AprilTagVisionIO.PoseObservation[] {
                timedObservation(0.08, 4, Double.MAX_VALUE) };
        this.getInjectorComponent().dataFrameRegistry().refreshAll();

        var startPose = new Pose2d(3, 3, new Rotation2d());
        var estimator = new DifferentialDrivePoseEstimator(new Rotation2d(), 0, 0, startPose);
        for (int i = 0; i <= 10; i++) {
            estimator.updateWithTime(i * 0.02, new Rotation2d(), 0, 0);
        }
        for (var observation : subsystem.getAllPoseObservations()) {
            estimator.addVisionMeasurement(observation.visionRobotPoseMeters(), observation.timestampSeconds(), observation.visionMeasurementStdDevs());
        }

        assertTrue(estimator.getEstimatedPosition().getX() > startPose.getX() + 0.01,
                "vision correction was discarded; estimated x = " + estimator.getEstimatedPosition().getX());
    }

    @Test
    public void testRejectionRecordsCamera() {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        rejectionReasonsFor(observation(3, 3, 1.5, 0.1, 2, 2.0));

        var cameraHelper = subsystem.cameraHelpers[0];
        assertEquals(List.of(new PoseRejection(cameraHelper.getLogPath(), RejectionReason.Z_ERROR)), cameraHelper.getPoseRejections());
    }

    @Test
    public void testOnlyAcceptedObservationsAreUsed() {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        var accepted = observation(3, 3, 0, 0.1, 2, 2.0);

        var reasons = rejectionReasonsFor(accepted, observation(3, 3, 1.5, 0.1, 2, 2.0), observation(-1.0, 3, 0, 0.1, 2, 2.0));

        assertEquals(List.of(RejectionReason.Z_ERROR, RejectionReason.OUT_OF_BOUNDS), reasons);
        assertEquals(1, subsystem.getAllPoseObservations().size());
        assertEquals(accepted.pose().toPose2d(), subsystem.getAllPoseObservations().get(0).visionRobotPoseMeters());
        assertEquals(1, subsystem.cameraHelpers[0].getRobotPosesAccepted().size());
        assertEquals(2, subsystem.cameraHelpers[0].getRobotPosesRejected().size());
    }

    @Test
    public void testHandleTargetObservations() {
        var subsystem = this.getInjectorComponent().getAprilTagVisionSubsystem();
        var registry = this.getInjectorComponent().dataFrameRegistry();

        var io = (MockAprilTagVisionIO) subsystem.io[0];
        io.latestTargetObservation = new AprilTagVisionIO.TargetObservation(0, 1, new Rotation2d(), new Rotation2d(), new Transform3d(), 0.2, false);
        io.targetObservations = new AprilTagVisionIO.TargetObservation[] {
                new AprilTagVisionIO.TargetObservation(0, 1, new Rotation2d(), new Rotation2d(), new Transform3d(), 0.2, false),
                new AprilTagVisionIO.TargetObservation(0, 2, new Rotation2d(), new Rotation2d(), new Transform3d(), 0.2, false),
                new AprilTagVisionIO.TargetObservation(0, 3, new Rotation2d(), new Rotation2d(), new Transform3d(), 0.2, false) };
        io.tagIds = new int[] { 1, 2, 3 };
        registry.refreshAll();
        subsystem.periodic();

        assertEquals(1, subsystem.getBestTargetId(0).getAsInt());
        assertTrue(subsystem.tagVisibleByAnyCamera(1));
        assertFalse(subsystem.tagVisibleByAnyCamera(5));
        assertEquals(Set.of(0), subsystem.camerasWithTagVisible(1));
        assertEquals(0, subsystem.getTargetX(0, 2).get().getDegrees(), 0.001);
        assertTrue(subsystem.getTargetObservation(0, 2).isPresent());
        assertFalse(subsystem.getTargetObservation(0, 5).isPresent());
    }
}
