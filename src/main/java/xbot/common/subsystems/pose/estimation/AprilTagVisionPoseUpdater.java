package xbot.common.subsystems.pose.estimation;

import java.util.Collection;
import java.util.function.Supplier;

import org.wpilib.math.estimator.PoseEstimator;

import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.subsystems.vision.AprilTagVisionSubsystem;
import xbot.common.subsystems.vision.VisionPoseObservation;

/**
 * A {@link PoseSensorInput#VISION} updater that adds every {@link VisionPoseObservation} from this loop to the
 * estimator. One instance can be shared by several estimators, since the observations are cached per loop.
 *
 * @param <T>
 *            the wheel position type of the estimator (e.g. {@code SwerveModulePosition[]})
 */
public class AprilTagVisionPoseUpdater<T> implements IPoseEstimatorSensorUpdater<T> {

    private final Supplier<? extends Collection<VisionPoseObservation>> observationSupplier;

    /**
     * @param vision
     *            the vision subsystem to read pose observations from
     */
    public AprilTagVisionPoseUpdater(AprilTagVisionSubsystem vision) {
        this(vision == null ? null : vision::getAllPoseObservations);
    }

    /**
     * @param observationSupplier
     *            the pose observations for the current loop
     */
    public AprilTagVisionPoseUpdater(Supplier<? extends Collection<VisionPoseObservation>> observationSupplier) {
        this.observationSupplier = observationSupplier;
    }

    @Override
    public PoseSensorInput getInputType() {
        return PoseSensorInput.VISION;
    }

    @Override
    public void update(PoseEstimator<T> estimator) {
        if (observationSupplier == null) {
            RobotAssertionManager.fail("AprilTagVisionPoseUpdater has no observation source");
            return;
        }
        Collection<VisionPoseObservation> observations = observationSupplier.get();
        if (observations == null) {
            return;
        }
        for (VisionPoseObservation observation : observations) {
            if (observation == null || observation.visionRobotPoseMeters() == null) {
                continue;
            }
            if (observation.visionMeasurementStdDevs() == null) {
                estimator.addVisionMeasurement(observation.visionRobotPoseMeters(), observation.timestampSeconds());
            } else {
                estimator.addVisionMeasurement(observation.visionRobotPoseMeters(), observation.timestampSeconds(),
                        observation.visionMeasurementStdDevs());
            }
        }
    }
}
