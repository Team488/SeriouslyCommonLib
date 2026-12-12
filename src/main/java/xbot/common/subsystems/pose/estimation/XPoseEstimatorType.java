package xbot.common.subsystems.pose.estimation;

/**
 * The kind of WPILib {@link org.wpilib.math.estimator.PoseEstimator} backing an {@link XPoseEstimator}. Set by the
 * {@link XPoseEstimatorConfig} factory that built the estimator, so it always matches the real implementation.
 */
public enum XPoseEstimatorType {
    /** {@link org.wpilib.math.estimator.SwerveDrivePoseEstimator}. */
    SWERVE,
    /** {@link org.wpilib.math.estimator.DifferentialDrivePoseEstimator}. */
    DIFFERENTIAL,
    /** {@link org.wpilib.math.estimator.MecanumDrivePoseEstimator}. */
    MECANUM
}
