package xbot.common.subsystems.pose.estimation;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

import org.wpilib.math.geometry.Pose2d;

import xbot.common.advantage.AKitLogger;
import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * A set of pose estimators built once at startup from {@link XPoseEstimatorConfig}s, keyed by a season-defined enum.
 * Call {@link #updateAll()} once per loop, and read the selected primary estimate with {@link #getPrimaryPose()}.
 *
 * <pre>
 * enum PoseEstimatorId {
 *     WHEELS_ONLY, VISION_FUSED
 * }
 *
 * var odometry = new OdometryUpdater&lt;&gt;(this::getCurrentHeadingGyroOnly, this::getSwerveModulePositions);
 * estimators = new XbotPoseEstimators&lt;&gt;(PoseEstimatorId.class, PoseEstimatorId.VISION_FUSED, getPrefix(),
 *         XPoseEstimatorConfig.swerve(PoseEstimatorId.WHEELS_ONLY, kinematics, odometry).build(),
 *         XPoseEstimatorConfig.swerve(PoseEstimatorId.VISION_FUSED, kinematics, odometry)
 *                 .withUpdaters(new AprilTagVisionPoseUpdater&lt;&gt;(vision)).build());
 * </pre>
 *
 * @param <E>
 *            the season-defined enum that identifies estimators
 */
public class XbotPoseEstimators<E extends Enum<E>> {

    private final Map<E, XPoseEstimator<E, ?>> estimators;
    private final AKitLogger aKitLog;
    private E primaryId;

    /**
     * Validates the configs and builds an {@link XPoseEstimator} for each. Invalid or duplicate configs are reported and
     * skipped. If {@code primary} has no valid estimator, the first valid one (in enum order) becomes primary.
     *
     * @param idType
     *            the estimator id enum class
     * @param primary
     *            the estimator whose pose {@link #getPrimaryPose()} returns
     * @param loggingPrefix
     *            AdvantageKit prefix for estimator logs (e.g. the owning subsystem's prefix)
     * @param configs
     *            one config per estimator
     */
    @SafeVarargs
    public XbotPoseEstimators(Class<E> idType, E primary, String loggingPrefix, XPoseEstimatorConfig<E, ?>... configs) {
        this.estimators = new EnumMap<>(idType);
        this.aKitLog = new AKitLogger(loggingPrefix == null ? "" : loggingPrefix);

        if (configs == null || configs.length == 0) {
            RobotAssertionManager.fail("XbotPoseEstimators created with no configs; all poses will be the origin");
        } else {
            for (XPoseEstimatorConfig<E, ?> config : configs) {
                addFromConfig(config);
            }
        }

        if (primary != null && estimators.containsKey(primary)) {
            primaryId = primary;
        } else {
            primaryId = estimators.keySet().stream().findFirst().orElse(null);
            if (!estimators.isEmpty()) {
                RobotAssertionManager.fail("Primary pose estimator " + primary + " is not configured; using " + primaryId);
            }
        }
    }

    private <T> void addFromConfig(XPoseEstimatorConfig<E, T> config) {
        if (config == null) {
            RobotAssertionManager.fail("Ignoring null pose estimator config");
            return;
        }
        if (config.getId() != null && estimators.containsKey(config.getId())) {
            RobotAssertionManager.fail("Duplicate pose estimator id " + config.getId().name() + "; keeping the first");
            return;
        }
        XPoseEstimator.create(config, aKitLog).ifPresent(estimator -> estimators.put(config.getId(), estimator));
    }

    /**
     * @return every estimator, in enum order; unmodifiable
     */
    public Collection<XPoseEstimator<E, ?>> getAll() {
        return Collections.unmodifiableCollection(estimators.values());
    }

    /**
     * @param id
     *            the estimator id
     * @return the estimator, or empty if that id had no valid config
     */
    public Optional<XPoseEstimator<E, ?>> get(E id) {
        return id == null ? Optional.empty() : Optional.ofNullable(estimators.get(id));
    }

    public boolean has(E id) {
        return id != null && estimators.containsKey(id);
    }

    /**
     * Updates every estimator with this loop's sensor data. Call once per loop.
     */
    public void updateAll() {
        for (XPoseEstimator<E, ?> estimator : estimators.values()) {
            estimator.update();
        }
        if (primaryId != null) {
            aKitLog.record("PrimaryEstimator", primaryId);
        }
    }

    /**
     * @return the primary estimator id, or empty if no estimators are configured
     */
    public Optional<E> getPrimaryId() {
        return Optional.ofNullable(primaryId);
    }

    /**
     * @return the primary estimator, or empty if no estimators are configured
     */
    public Optional<XPoseEstimator<E, ?>> getPrimary() {
        return get(primaryId);
    }

    /**
     * Selects which estimator {@link #getPrimaryPose()} reads from.
     *
     * @param id
     *            the new primary
     * @return true if changed; false (reported, primary unchanged) if that id has no estimator
     */
    public boolean setPrimary(E id) {
        if (!has(id)) {
            RobotAssertionManager.fail("Cannot make " + id + " the primary pose estimator: not configured. Keeping " + primaryId);
            return false;
        }
        primaryId = id;
        return true;
    }

    /**
     * @return the primary estimator's pose, or the origin if no estimators are configured
     */
    public Pose2d getPrimaryPose() {
        return getPrimary().map(XPoseEstimator::getEstimatedPose).orElse(Pose2d.ZERO);
    }

    /**
     * @param id
     *            the estimator id
     * @return that estimator's pose; if it isn't configured, this is reported and the primary pose is returned
     */
    public Pose2d getPose(E id) {
        if (!has(id)) {
            RobotAssertionManager.fail("Pose estimator " + id + " is not configured; returning the primary pose");
            return getPrimaryPose();
        }
        return estimators.get(id).getEstimatedPose();
    }

    /**
     * Resets every estimator to the given pose.
     *
     * @param pose
     *            the new pose; null is reported and ignored
     */
    public void resetAll(Pose2d pose) {
        if (pose == null) {
            RobotAssertionManager.fail("resetAll called with null; poses unchanged");
            return;
        }
        for (XPoseEstimator<E, ?> estimator : estimators.values()) {
            estimator.resetPose(pose);
        }
    }

    /**
     * Resets every estimator to the given estimator's current pose (e.g. snap wheels-only odometry to the vision estimate).
     *
     * @param sourceId
     *            the estimator to copy from
     * @return true if snapped; false (reported, nothing changed) if that id has no estimator
     */
    public boolean snapAllTo(E sourceId) {
        if (!has(sourceId)) {
            RobotAssertionManager.fail("Cannot snap to pose estimator " + sourceId + ": not configured; poses unchanged");
            return false;
        }
        Pose2d pose = estimators.get(sourceId).getEstimatedPose();
        for (XPoseEstimator<E, ?> estimator : estimators.values()) {
            if (estimator.getId() != sourceId) {
                estimator.resetPose(pose);
            }
        }
        return true;
    }
}
