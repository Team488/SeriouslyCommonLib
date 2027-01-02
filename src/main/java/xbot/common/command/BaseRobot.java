package xbot.common.command;

import java.io.File;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.littletonrobotics.junction.LogFileUtil;
import org.littletonrobotics.junction.LoggedRobot;
import org.littletonrobotics.junction.Logger;
import org.littletonrobotics.junction.wpilog.WPILOGReader;
import org.littletonrobotics.junction.wpilog.WPILOGWriter;

import org.wpilib.command2.Command;
import org.wpilib.command2.CommandScheduler;
import org.wpilib.driverstation.MatchState;
import org.wpilib.driverstation.RobotState;
import org.wpilib.hardware.bus.CANPort;
import org.wpilib.hardware.power.PowerDistribution;
import org.wpilib.preferences.Preferences;
import org.wpilib.system.RobotController;
import org.wpilib.tunable.Tunables;

import xbot.common.advantage.TunableSkippingNT4Publisher;
import xbot.common.controls.sensors.XTimer;
import xbot.common.controls.sensors.XTimerImpl;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.components.BaseComponent;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.properties.TunableManager;
import xbot.common.subsystems.autonomous.AutonomousCommandSelector;
import xbot.common.telemetry.RobotTelemetry;
import xbot.common.telemetry.TelemetryEndpoint;

/**
 * Core Robot class which configures logging, tunables, scheduling, and the injector. Required for a fair amount of
 * CommonLib functionality.
 */
public abstract class BaseRobot extends LoggedRobot {

    // REV PDHs ship with CAN ID 1. The HAL rejects PowerDistribution.DEFAULT_MODULE (-1) when the type is REV.
    private static final int REV_PDH_CAN_ID = 1;

    org.apache.logging.log4j.Logger log;

    protected TunableManager tunableManager;
    protected XScheduler xScheduler;

    // Other than initially creating required systems, you should never use the injector again
    private BaseComponent injectorComponent;

    protected Command autonomousCommand;
    protected AutonomousCommandSelector autonomousCommandSelector;

    protected DevicePolice devicePolice;
    protected DataFrameRegistry deviceDataFrameRegistry;

    /**
     * Selects log replay instead of live desktop simulation. Defaults to simulation. Set before {@link #robotInit()};
     * ignored on real hardware.
     */
    protected boolean useReplay = false;

    public Throwable initException = null;

    // Only set when running through startCompetition(), so unit tests calling robotInit() stay offline.
    private RobotTelemetry telemetry;

    public BaseRobot() {
    }

    public BaseRobot(double loopInterval) {
        super(loopInterval);
    }

    /** Initializes SCL before AdvantageKit starts simulation and the robot loop. */
    @Override
    public void startCompetition() {
        startTelemetry();
        robotInit();
        super.startCompetition();
    }

    private void startTelemetry() {
        if (!isReal() && useReplay) {
            return;
        }
        try {
            TelemetryEndpoint.resolve(Preferences.getString(TelemetryEndpoint.PREFERENCE_KEY, ""), isReal())
                    .ifPresent(endpoint -> telemetry = RobotTelemetry.start(endpoint, RobotController.getTeamNumber(), isReal()));
        } catch (RuntimeException e) {
            // A bad endpoint must never stop the robot from starting.
            LogManager.getLogger(BaseRobot.class).error("Unable to start OpenTelemetry export", e);
        }
    }

    /**
     * AdvantageKit log key prefixes which are exported as OpenTelemetry metrics. Override and add to this list to export
     * more; every distinct key becomes its own metric, so avoid exporting everything.
     */
    protected List<String> getTelemetryMetricPrefixes() {
        return List.of(
                "/SystemStats/",
                "/RealOutputs/LoggedRobot/",
                "/RealOutputs/OutsidePeriodicMs",
                "/RealOutputs/RefreshTunablesMs",
                "/RealOutputs/RefreshDevicesMs",
                "/RealOutputs/SchedulerMs");
    }

    /**
     * Override if you need a different module
     */
    protected void setupInjectionModule() {
        injectorComponent = createDaggerComponent();
    }

    /**
     * Returns the {@link BaseComponent} instance used for dependency injection
     */
    protected abstract BaseComponent createDaggerComponent();

    /**
     * Get the dependency injection component
     *
     * @return an implementation of BaseComponent that will be used throughout the robot.
     */
    protected BaseComponent getInjectorComponent() {
        return injectorComponent;
    }

    /**
     * This function is run when the robot is first started up and should be used for any initialization code.
     */
    public void robotInit() {
        initException = null;
        try {
            Logger.recordMetadata("ProjectName", "XbotProject"); // Set a metadata value
            if (isReal() || !useReplay) {
                var logDirectory = new File("/U/logs");
                if (logDirectory.exists() && logDirectory.isDirectory() && logDirectory.canWrite()) {
                    Logger.addDataReceiver(new WPILOGWriter("/U/logs")); // Log to a USB stick with label LOGSDRIVE plugged into the inner usb port
                }

                if (!RobotState.isFMSAttached()) {
                    // Publish data to NetworkTables if we're not on a real field

                    // Publish data to NetworkTables, but skip the AKit-side mirror of tunable
                    // values (they're in the on-disk WPILOG for replay, and the editable surface
                    // for dashboards lives at /Tunables/...).
                    Logger.addDataReceiver(new TunableSkippingNT4Publisher());
                }

                // Log power distribution data from the configured module
                Logger.enablePowerDistributionLogging(
                        new PowerDistribution(CANPort.CAN_S0, REV_PDH_CAN_ID, PowerDistribution.ModuleType.REV));
            } else {
                setUseTiming(false); // Run as fast as possible
                String logPath = LogFileUtil.findReplayLog(); // Pull the replay log from AdvantageScope (or prompt the user)
                Logger.setReplaySource(new WPILOGReader(logPath)); // Read replay log
                Logger.addDataReceiver(new WPILOGWriter(LogFileUtil.addPathSuffix(logPath, "_sim"))); // Save outputs to a new log
            }

            if (telemetry != null) {
                Logger.addDataReceiver(telemetry.createMetricsReceiver(getTelemetryMetricPrefixes()));
            }

            Logger.start(); // Start logging! No more data receivers, replay sources, or metadata values may be added.

            log = LogManager.getLogger(BaseRobot.class);
            log.info("========== BASE ROBOT INITIALIZING ==========");
            setupInjectionModule();
            RobotAssertionManager.configure(injectorComponent.robotAssertionHandler());
            log.info("========== INJECTOR CREATED ==========");
            this.initializeSystems();
            log.info("========== SYSTEMS INITIALIZED ==========");
            Tunables.publish("Scheduler", CommandScheduler.getInstance());

            devicePolice = injectorComponent.devicePolice();
            deviceDataFrameRegistry = injectorComponent.dataFrameRegistry();
        } catch (Exception e) {
            this.initException = e;
            throw e;
        }
    }

    protected String getEnableTypeString() {
        if (!RobotState.isEnabled()) {
            return "disabled";
        }

        if (RobotState.isAutonomous()) {
            return "auto";
        }

        if (RobotState.isTeleop()) {
            return "teleop";
        }

        if (RobotState.isUtility()) {
            return "utility";
        }

        return "enabled/unknown";
    }

    protected void updateLoggingContext() {
        String dsStatus = RobotState.isDSAttached() ? "DS" : "no DS";
        String fmsStatus = RobotState.isFMSAttached() ? "FMS" : "no FMS";
        String matchStatus = MatchState.getMatchType().toString() + " " + MatchState.getMatchNumber() + " " + MatchState.getReplayNumber();
        String enableStatus = getEnableTypeString();
        String matchContext = dsStatus + ", " + fmsStatus + ", " + enableStatus + ", " + matchStatus;
    }

    protected void initializeSystems() {
        updateLoggingContext();
        // override with additional systems (but call this one too)
        XTimerImpl timerimpl = injectorComponent.timerImplementation();
        XTimer.setImplementation(timerimpl);

        tunableManager = injectorComponent.tunableManager();
        xScheduler = injectorComponent.scheduler();
        xScheduler.reset();
        // All this does is set the timeout period for the scheduler - the actual loop still runs at 50hz.
        CommandScheduler.getInstance().setPeriod(0.05);
        autonomousCommandSelector = injectorComponent.autonomousCommandSelector();
    }

    @Override
    public void disabledStart() {
        updateLoggingContext();
        tunableManager.refreshDataFrame();
        log.info("Disabled init (" + getMatchContextString() + ")");
    }

    public void disabledPeriodic() {
        this.sharedPeriodic();
    }

    protected String getMatchContextString() {
        return MatchState.getAlliance().toString() + MatchState.getLocation() + ", " + MatchState.getMatchTime() + "s, "
                + (RobotState.isDSAttached() ? "DS connected" : "DS disconnected") + ", " + (RobotState.isFMSAttached() ? "FMS connected" : "FMS disconnected")
                + ", " + "Is disabled: " + RobotState.isDisabled() + ", " + "Is enabled: " + RobotState.isEnabled() + ", " + "Is auto: "
                + RobotState.isAutonomous() + ", " + "Is teleop: " + RobotState.isTeleop() + ", " + "Is utility: " + RobotState.isUtility() + ", "
                + "Is browned out: " + RobotController.isBrownedOut() + ", " + "Is output enabled: " + RobotController.isSysActive() + ", "
                + "Battery voltage: " + RobotController.getBatteryVoltage();
    }

    @Override
    public void autonomousStart() {
        updateLoggingContext();
        log.info("Autonomous init (" + getMatchContextString() + ")");
        this.autonomousCommand = this.autonomousCommandSelector.getCurrentAutonomousCommand();
        if (this.autonomousCommand != null) {
            log.info("Starting autonomous command: " + this.autonomousCommand);
            CommandScheduler.getInstance().schedule(this.autonomousCommand);
        } else {
            log.warn("No autonomous command set.");
        }
    }

    /**
     * This function is called periodically during autonomous
     */
    public void autonomousPeriodic() {
        this.sharedPeriodic();
    }

    @Override
    public void teleopStart() {
        updateLoggingContext();
        log.info("Teleop init (" + getMatchContextString() + ")");
        if (this.autonomousCommand != null) {
            log.info("Cancelling autonomousCommand.");
            this.autonomousCommand.cancel();
        }
    }

    /**
     * This function is called periodically during operator control
     */
    public void teleopPeriodic() {
        this.sharedPeriodic();
    }

    /**
     * This function is called periodically during utility mode
     */
    @Override
    public void utilityPeriodic() {
    }

    double outsidePeriodicStart = 0;

    protected void sharedPeriodic() {
        double outsidePeriodicEnd = getPerformanceTimestampInMs();
        Logger.recordOutput("OutsidePeriodicMs", outsidePeriodicEnd - outsidePeriodicStart);
        // Get a fresh data frame from all top-level components (typically large subsystems or shared sensors)

        // Refresh tunable replay/logging state ahead of all other systems.
        // use the relevant values.
        double tunableStart = getPerformanceTimestampInMs();
        tunableManager.refreshDataFrame();
        double tunableEnd = getPerformanceTimestampInMs();
        Logger.recordOutput("RefreshTunablesMs", tunableEnd - tunableStart);

        // Then, refresh any Subsystem or other components that implement DataFrameRefreshable.
        double dataFrameStart = getPerformanceTimestampInMs();
        refreshAllDataFrames();
        double dataFrameEnd = getPerformanceTimestampInMs();
        Logger.recordOutput("RefreshDevicesMs", dataFrameEnd - dataFrameStart);

        double schedulerStart = getPerformanceTimestampInMs();
        xScheduler.run();
        double schedulerEnd = getPerformanceTimestampInMs();
        Logger.recordOutput("SchedulerMs", schedulerEnd - schedulerStart);

        outsidePeriodicStart = getPerformanceTimestampInMs();
    }

    public void refreshAllDataFrames() {
        // Devices register themselves with the registry when constructed (in dependency order), so
        // subsystems that derive state from a device (e.g. SwerveModuleSubsystem) are refreshed after
        // the devices they depend on.
        deviceDataFrameRegistry.refreshAll();
    }

    protected double getPerformanceTimestampInMs() {
        return XTimer.getFPGATimestamp() * 1000.0;
    }
}
