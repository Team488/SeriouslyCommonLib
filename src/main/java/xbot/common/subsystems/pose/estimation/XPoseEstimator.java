package xbot.common.subsystems.pose.estimation;

import java.util.List;
import java.util.Optional;

import org.wpilib.math.estimator.PoseEstimator;
import org.wpilib.math.geometry.Pose2d;
import org.wpilib.math.geometry.Rotation2d;
import org.wpilib.math.geometry.Translation2d;
import org.wpilib.math.linalg.Matrix;
import org.wpilib.math.numbers.N1;
import org.wpilib.math.numbers.N3;

import xbot.common.advantage.AKitLogger;
import xbot.common.logging.assertion.RobotAssertionException;
import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * Runtime object for one pose estimator: owns the WPILib {@link PoseEstimator} and the updaters that feed it. Created
 * by {@link XbotPoseEstimators} from an {@link XPoseEstimatorConfig}.
 *
 * @param <E>
 *            the season-defined enum that identifies estimators
 * @param <T>
 *            the wheel position type of the estimator
 */
public class XPoseEstimator<E extends Enum<E>, T> {

    private final XPoseEstimatorConfig<E, T> config;
    private final PoseEstimator<T> estimator;
    private final AKitLogger aKitLog;
    private final String estimateLogKey;

    XPoseEstimator(XPoseEstimatorConfig<E, T> config, PoseEstimator<T> estimator, AKitLogger aKitLog) {
        this.config = config;
        this.estimator = estimator;
        this.aKitLog = aKitLog;
        this.estimateLogKey = config.getId().name() + "Estimate";
    }

    /**
     * Builds the runtime estimator from a config. Invalid configs are reported and produce an empty result.
     */
    static <E extends Enum<E>, T> Optional<XPoseEstimator<E, T>> create(XPoseEstimatorConfig<E, T> config, AKitLogger aKitLog) {
        return config.createEstimator().map(estimator -> new XPoseEstimator<>(config, estimator, aKitLog));
    }

    public E getId() {
        return config.getId();
    }

    public XPoseEstimatorType getType() {
        return config.getType();
    }

    /**
     * @return the updaters in run order (odometry first); unmodifiable
     */
    public List<IPoseEstimatorSensorUpdater<T>> getUpdaters() {
        return config.getUpdaters();
    }

    /**
     * Runs the odometry updater, then the measurement updaters, then logs {@code <id>Estimate}. An updater that throws is
     * reported and skipped for this loop; the remaining updaters still run.
     */
    public void update() {
        for (IPoseEstimatorSensorUpdater<T> updater : config.getUpdaters()) {
            try {
                updater.update(estimator);
            } catch (RobotAssertionException e) {
                // Controlled-test assertion policy: let it propagate.
                throw e;
            } catch (RuntimeException e) {
                RobotAssertionManager.throwException("Pose estimator " + getId().name() + " " + updater.getInputType() + " updater failed", e);
            }
        }
        aKitLog.record(estimateLogKey, estimator.getEstimatedPosition());
    }

    public Pose2d getEstimatedPose() {
        return estimator.getEstimatedPosition();
    }

    /**
     * @param timestampSeconds
     *            the timestamp to sample at
     * @return the estimated pose at that time, if it is still in the estimator's history
     */
    public Optional<Pose2d> sampleAt(double timestampSeconds) {
        return estimator.sampleAt(timestampSeconds);
    }

    /**
     * Resets the estimator to the given pose. Uses the odometry updater's current heading and wheel positions
     * ({@code resetPosition}), falling back to {@code resetPose} if odometry can't be read.
     *
     * @param pose
     *            the new pose; null is reported and ignored
     */
    public void resetPose(Pose2d pose) {
        if (pose == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " resetPose called with null; pose unchanged");
            return;
        }
        if (!config.getOdometry().resetPose(estimator, pose)) {
            estimator.resetPose(pose);
        }
    }

    /**
     * @param translation
     *            the new translation; null is reported and ignored
     */
    public void resetTranslation(Translation2d translation) {
        if (translation == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " resetTranslation called with null; pose unchanged");
            return;
        }
        estimator.resetTranslation(translation);
    }

    /**
     * @param rotation
     *            the new rotation; null is reported and ignored
     */
    public void resetRotation(Rotation2d rotation) {
        if (rotation == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " resetRotation called with null; pose unchanged");
            return;
        }
        estimator.resetRotation(rotation);
    }

    /**
     * Resets this estimator to another estimator's current pose.
     *
     * @param other
     *            the estimator to copy from; null is reported and ignored
     */
    public void snapTo(XPoseEstimator<E, ?> other) {
        if (other == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " snapTo called with null; pose unchanged");
            return;
        }
        resetPose(other.getEstimatedPose());
    }

    /**
     * Adds a one-off absolute pose measurement (e.g. a known field position).
     *
     * @param pose
     *            the measured pose; null is reported and ignored
     * @param timestampSeconds
     *            when the measurement was taken (same timebase as the estimator)
     * @param stdDevs
     *            measurement std devs, or null to use the estimator's vision defaults
     */
    public void addMeasurement(Pose2d pose, double timestampSeconds, Matrix<N3, N1> stdDevs) {
        if (pose == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " addMeasurement called with null pose; ignored");
            return;
        }
        if (stdDevs == null) {
            estimator.addVisionMeasurement(pose, timestampSeconds);
        } else {
            estimator.addVisionMeasurement(pose, timestampSeconds, stdDevs);
        }
    }

    /**
     * @param stdDevs
     *            the new default vision std devs; null is reported and ignored
     */
    public void setVisionMeasurementStdDevs(Matrix<N3, N1> stdDevs) {
        if (stdDevs == null) {
            RobotAssertionManager.fail("Pose estimator " + getId().name() + " setVisionMeasurementStdDevs called with null; ignored");
            return;
        }
        estimator.setVisionMeasurementStdDevs(stdDevs);
    }
}
