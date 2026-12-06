package xbot.common.subsystems.pose.estimation;

/**
 * The kind of sensor input an {@link IPoseEstimatorSensorUpdater} provides. Updaters run each loop in the declaration
 * order of this enum, so odometry is always applied before any measurements.
 */
public enum PoseSensorInput {
    /**
     * Heading plus wheel positions, fed through {@code PoseEstimator.update}. WPILib needs both values in the same call, so
     * a single updater supplies them together. Every estimator has exactly one.
     */
    ODOMETRY,
    /** Vision pose measurements (e.g. AprilTags), fed through {@code addVisionMeasurement}. */
    VISION,
    /** Any other absolute pose source (e.g. LIDAR, QuestNav), fed through {@code addVisionMeasurement}. */
    EXTERNAL_POSE
}
