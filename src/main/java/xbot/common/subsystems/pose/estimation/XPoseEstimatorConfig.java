package xbot.common.subsystems.pose.estimation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.wpilib.math.estimator.DifferentialDrivePoseEstimator;
import org.wpilib.math.estimator.MecanumDrivePoseEstimator;
import org.wpilib.math.estimator.PoseEstimator;
import org.wpilib.math.estimator.SwerveDrivePoseEstimator;
import org.wpilib.math.geometry.Pose2d;
import org.wpilib.math.geometry.Rotation2d;
import org.wpilib.math.kinematics.DifferentialDriveWheelPositions;
import org.wpilib.math.kinematics.MecanumDriveKinematics;
import org.wpilib.math.kinematics.MecanumDriveWheelPositions;
import org.wpilib.math.kinematics.SwerveDriveKinematics;
import org.wpilib.math.kinematics.SwerveModulePosition;
import org.wpilib.math.linalg.Matrix;
import org.wpilib.math.numbers.N1;
import org.wpilib.math.numbers.N3;

import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * Immutable, startup-only description of one pose estimator. Build one with {@link #swerve}, {@link #differential} or
 * {@link #mecanum} and pass it to {@link XbotPoseEstimators}, which turns it into a runtime {@link XPoseEstimator}.
 *
 * @param <E>
 *            the season-defined enum that identifies estimators
 * @param <T>
 *            the wheel position type of the estimator
 */
public final class XPoseEstimatorConfig<E extends Enum<E>, T> {

    /** Creates the WPILib estimator. {@code stateStdDevs}/{@code visionStdDevs} are null to use WPILib defaults. */
    @FunctionalInterface
    interface EstimatorFactory<T> {
        PoseEstimator<T> create(Rotation2d heading, T wheelPositions, Pose2d initialPose, Matrix<N3, N1> stateStdDevs,
                Matrix<N3, N1> visionStdDevs);
    }

    private final E id;
    private final XPoseEstimatorType type;
    private final OdometryUpdater<T> odometry;
    private final List<IPoseEstimatorSensorUpdater<T>> updaters;
    private final Pose2d initialPose;
    private final Matrix<N3, N1> stateStdDevs;
    private final Matrix<N3, N1> visionStdDevs;
    private final EstimatorFactory<T> factory;
    private final Optional<String> invalidReason;

    private XPoseEstimatorConfig(Builder<E, T> builder) {
        this.id = builder.id;
        this.type = builder.type;
        this.odometry = builder.odometry;
        List<IPoseEstimatorSensorUpdater<T>> all = new ArrayList<>();
        if (builder.odometry != null) {
            all.add(builder.odometry);
        }
        all.addAll(builder.updaters);
        // Stable sort keeps the caller's order within each input type.
        all.sort(Comparator.comparing(IPoseEstimatorSensorUpdater::getInputType));
        this.updaters = Collections.unmodifiableList(all);
        this.initialPose = builder.initialPose;
        this.stateStdDevs = builder.stateStdDevs;
        this.visionStdDevs = builder.visionStdDevs;
        this.factory = builder.factory;
        this.invalidReason = validate(builder);
    }

    private static <E extends Enum<E>, T> Optional<String> validate(Builder<E, T> builder) {
        if (builder.id == null) {
            return Optional.of("Pose estimator config has a null id");
        }
        if (builder.missingDependency != null) {
            return Optional.of("Pose estimator " + builder.id.name() + " is missing " + builder.missingDependency);
        }
        if (builder.odometry == null) {
            return Optional.of("Pose estimator " + builder.id.name() + " has no odometry updater");
        }
        long odometryCount = 1 + builder.updaters.stream().filter(u -> u.getInputType() == PoseSensorInput.ODOMETRY).count();
        if (odometryCount != 1) {
            return Optional.of("Pose estimator " + builder.id.name() + " has " + odometryCount + " odometry updaters; expected exactly 1");
        }
        return Optional.empty();
    }

    /**
     * Starts a config for a {@link SwerveDrivePoseEstimator}.
     *
     * @param id
     *            the estimator's id; also used as its log key
     * @param kinematics
     *            the drive's swerve kinematics
     * @param odometry
     *            the heading + module position source
     * @param <E>
     *            the season-defined estimator id enum
     * @return a builder for further options
     */
    public static <E extends Enum<E>> Builder<E, SwerveModulePosition[]> swerve(E id, SwerveDriveKinematics kinematics,
            OdometryUpdater<SwerveModulePosition[]> odometry) {
        Builder<E, SwerveModulePosition[]> builder = new Builder<>(id, XPoseEstimatorType.SWERVE, odometry,
                (heading, positions, pose, state, vision) -> state == null
                        ? new SwerveDrivePoseEstimator(kinematics, heading, positions, pose)
                        : new SwerveDrivePoseEstimator(kinematics, heading, positions, pose, state, vision));
        if (kinematics == null) {
            builder.missingDependency = "swerve kinematics";
        }
        return builder;
    }

    /**
     * Starts a config for a {@link DifferentialDrivePoseEstimator}.
     *
     * @param id
     *            the estimator's id; also used as its log key
     * @param odometry
     *            the heading + wheel distance source (meters)
     * @param <E>
     *            the season-defined estimator id enum
     * @return a builder for further options
     */
    public static <E extends Enum<E>> Builder<E, DifferentialDriveWheelPositions> differential(E id,
            OdometryUpdater<DifferentialDriveWheelPositions> odometry) {
        return new Builder<>(id, XPoseEstimatorType.DIFFERENTIAL, odometry,
                (heading, positions, pose, state, vision) -> state == null
                        ? new DifferentialDrivePoseEstimator(heading, positions.left, positions.right, pose)
                        : new DifferentialDrivePoseEstimator(heading, positions.left, positions.right, pose, state, vision));
    }

    /**
     * Starts a config for a {@link MecanumDrivePoseEstimator}.
     *
     * @param id
     *            the estimator's id; also used as its log key
     * @param kinematics
     *            the drive's mecanum kinematics
     * @param odometry
     *            the heading + wheel position source
     * @param <E>
     *            the season-defined estimator id enum
     * @return a builder for further options
     */
    public static <E extends Enum<E>> Builder<E, MecanumDriveWheelPositions> mecanum(E id, MecanumDriveKinematics kinematics,
            OdometryUpdater<MecanumDriveWheelPositions> odometry) {
        Builder<E, MecanumDriveWheelPositions> builder = new Builder<>(id, XPoseEstimatorType.MECANUM, odometry,
                (heading, positions, pose, state, vision) -> state == null
                        ? new MecanumDrivePoseEstimator(kinematics, heading, positions, pose)
                        : new MecanumDrivePoseEstimator(kinematics, heading, positions, pose, state, vision));
        if (kinematics == null) {
            builder.missingDependency = "mecanum kinematics";
        }
        return builder;
    }

    public E getId() {
        return id;
    }

    public XPoseEstimatorType getType() {
        return type;
    }

    /**
     * @return all updaters in run order (the odometry updater first)
     */
    public List<IPoseEstimatorSensorUpdater<T>> getUpdaters() {
        return updaters;
    }

    public OdometryUpdater<T> getOdometry() {
        return odometry;
    }

    public Pose2d getInitialPose() {
        return initialPose;
    }

    /**
     * @return the reason this config can't be used, or empty if it is valid
     */
    public Optional<String> getInvalidReason() {
        return invalidReason;
    }

    /**
     * Builds the WPILib estimator. Failures are reported and produce an empty result.
     */
    Optional<PoseEstimator<T>> createEstimator() {
        if (invalidReason.isPresent()) {
            RobotAssertionManager.fail(invalidReason.get());
            return Optional.empty();
        }
        Rotation2d heading = odometry.getHeading();
        T positions = odometry.getWheelPositions();
        if (heading == null || positions == null) {
            RobotAssertionManager.fail("Pose estimator " + id.name() + " could not read initial odometry");
            return Optional.empty();
        }
        try {
            PoseEstimator<T> estimator = factory.create(heading, positions, initialPose, stateStdDevs, visionStdDevs);
            if (stateStdDevs == null && visionStdDevs != null) {
                estimator.setVisionMeasurementStdDevs(visionStdDevs);
            }
            return Optional.of(estimator);
        } catch (IllegalArgumentException e) {
            // e.g. module count mismatch between kinematics and positions
            RobotAssertionManager.throwException("Pose estimator " + id.name() + " could not be created", e);
            return Optional.empty();
        }
    }

    /**
     * Collects optional settings for an {@link XPoseEstimatorConfig}.
     *
     * @param <E>
     *            the season-defined estimator id enum
     * @param <T>
     *            the wheel position type of the estimator
     */
    public static final class Builder<E extends Enum<E>, T> {
        private final E id;
        private final XPoseEstimatorType type;
        private final OdometryUpdater<T> odometry;
        private final EstimatorFactory<T> factory;
        private final List<IPoseEstimatorSensorUpdater<T>> updaters = new ArrayList<>();
        private Pose2d initialPose = Pose2d.ZERO;
        private Matrix<N3, N1> stateStdDevs;
        private Matrix<N3, N1> visionStdDevs;
        private String missingDependency;

        private Builder(E id, XPoseEstimatorType type, OdometryUpdater<T> odometry, EstimatorFactory<T> factory) {
            this.id = id;
            this.type = type;
            this.odometry = odometry;
            this.factory = factory;
        }

        /**
         * Adds measurement updaters (vision, external pose, ...). The odometry updater is already included.
         *
         * @param additionalUpdaters
         *            the updaters to add; null entries are reported and skipped
         * @return this builder
         */
        @SafeVarargs
        public final Builder<E, T> withUpdaters(IPoseEstimatorSensorUpdater<T>... additionalUpdaters) {
            if (additionalUpdaters == null) {
                RobotAssertionManager.fail("withUpdaters called with null");
                return this;
            }
            for (IPoseEstimatorSensorUpdater<T> updater : additionalUpdaters) {
                if (updater == null || updater.getInputType() == null) {
                    RobotAssertionManager.fail("Ignoring null pose estimator updater (or one with no input type)");
                } else {
                    updaters.add(updater);
                }
            }
            return this;
        }

        /**
         * Sets both the state (odometry) and vision standard deviations. If not called, WPILib's defaults are used.
         *
         * @param state
         *            x (m), y (m), heading (rad) std devs for the odometry model
         * @param vision
         *            x (m), y (m), heading (rad) std devs for vision measurements
         * @return this builder
         */
        public Builder<E, T> withStdDevs(Matrix<N3, N1> state, Matrix<N3, N1> vision) {
            if (state == null || vision == null) {
                RobotAssertionManager.fail("withStdDevs requires both state and vision std devs; keeping previous values");
                return this;
            }
            this.stateStdDevs = state;
            this.visionStdDevs = vision;
            return this;
        }

        /**
         * Sets only the default vision standard deviations, keeping WPILib's default state std devs.
         *
         * @param vision
         *            x (m), y (m), heading (rad) std devs for vision measurements
         * @return this builder
         */
        public Builder<E, T> withVisionStdDevs(Matrix<N3, N1> vision) {
            if (vision == null) {
                RobotAssertionManager.fail("withVisionStdDevs called with null; keeping previous value");
                return this;
            }
            this.visionStdDevs = vision;
            return this;
        }

        /**
         * @param pose
         *            the pose the estimator starts at (defaults to the origin)
         * @return this builder
         */
        public Builder<E, T> withInitialPose(Pose2d pose) {
            if (pose == null) {
                RobotAssertionManager.fail("withInitialPose called with null; keeping previous value");
                return this;
            }
            this.initialPose = pose;
            return this;
        }

        public XPoseEstimatorConfig<E, T> build() {
            return new XPoseEstimatorConfig<>(this);
        }
    }
}
