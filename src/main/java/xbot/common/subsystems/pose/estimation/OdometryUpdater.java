package xbot.common.subsystems.pose.estimation;

import java.util.function.Supplier;

import org.wpilib.math.estimator.PoseEstimator;
import org.wpilib.math.geometry.Pose2d;
import org.wpilib.math.geometry.Rotation2d;

import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * The {@link PoseSensorInput#ODOMETRY} updater: reads the heading and wheel positions and passes them together to
 * {@code PoseEstimator.update}.
 *
 * @param <T>
 *            the wheel position type of the estimator (e.g. {@code SwerveModulePosition[]})
 */
public class OdometryUpdater<T> implements IPoseEstimatorSensorUpdater<T> {

    private final Supplier<Rotation2d> headingSupplier;
    private final Supplier<T> wheelPositionsSupplier;

    /**
     * @param headingSupplier
     *            the robot heading, typically {@code BasePoseSubsystem::getCurrentHeadingGyroOnly}
     * @param wheelPositionsSupplier
     *            the current wheel positions (this is where a simulated-position override should live)
     */
    public OdometryUpdater(Supplier<Rotation2d> headingSupplier, Supplier<T> wheelPositionsSupplier) {
        this.headingSupplier = headingSupplier;
        this.wheelPositionsSupplier = wheelPositionsSupplier;
    }

    /**
     * @return the current heading, or null if no heading is available (already reported)
     */
    public Rotation2d getHeading() {
        if (headingSupplier == null) {
            RobotAssertionManager.fail("OdometryUpdater has no heading supplier");
            return null;
        }
        Rotation2d heading = headingSupplier.get();
        if (heading == null) {
            RobotAssertionManager.fail("OdometryUpdater heading supplier returned null");
        }
        return heading;
    }

    /**
     * @return the current wheel positions, or null if none are available (already reported)
     */
    public T getWheelPositions() {
        if (wheelPositionsSupplier == null) {
            RobotAssertionManager.fail("OdometryUpdater has no wheel position supplier");
            return null;
        }
        T positions = wheelPositionsSupplier.get();
        if (positions == null) {
            RobotAssertionManager.fail("OdometryUpdater wheel position supplier returned null");
        }
        return positions;
    }

    @Override
    public PoseSensorInput getInputType() {
        return PoseSensorInput.ODOMETRY;
    }

    @Override
    public void update(PoseEstimator<T> estimator) {
        Rotation2d heading = getHeading();
        T positions = getWheelPositions();
        if (heading == null || positions == null) {
            // Skip this loop; the estimator keeps its last estimate.
            return;
        }
        estimator.update(heading, positions);
    }

    @Override
    public boolean resetPose(PoseEstimator<T> estimator, Pose2d pose) {
        Rotation2d heading = getHeading();
        T positions = getWheelPositions();
        if (heading == null || positions == null) {
            return false;
        }
        estimator.resetPosition(heading, positions, pose);
        return true;
    }
}
