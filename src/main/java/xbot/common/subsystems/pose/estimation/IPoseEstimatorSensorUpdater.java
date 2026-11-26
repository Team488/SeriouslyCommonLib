package xbot.common.subsystems.pose.estimation;

import org.wpilib.math.estimator.PoseEstimator;
import org.wpilib.math.geometry.Pose2d;

/**
 * Feeds one sensor input into a WPILib pose estimator once per loop.
 *
 * @param <T>
 *            the wheel position type of the estimator (e.g. {@code SwerveModulePosition[]})
 */
public interface IPoseEstimatorSensorUpdater<T> {

    /**
     * @return what kind of input this updater provides; determines the order updaters run in
     */
    PoseSensorInput getInputType();

    /**
     * Pushes this loop's data into the estimator.
     *
     * @param estimator
     *            the estimator to update
     */
    void update(PoseEstimator<T> estimator);

    /**
     * Resets the estimator to the given pose using this updater's current sensor state. Only
     * {@link PoseSensorInput#ODOMETRY} updaters implement this, since {@code resetPosition} needs the current heading and
     * wheel positions.
     *
     * @param estimator
     *            the estimator to reset
     * @param pose
     *            the new pose
     * @return true if this updater performed the reset; false if the caller should fall back to {@code estimator.resetPose}
     */
    default boolean resetPose(PoseEstimator<T> estimator, Pose2d pose) {
        return false;
    }
}
