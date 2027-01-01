package xbot.common.advantage;

import java.util.concurrent.ConcurrentHashMap;

import org.littletonrobotics.junction.Logger;
import us.hebi.quickbuf.ProtoMessage;

import org.wpilib.units.Measure;
import org.wpilib.units.Unit;
import org.wpilib.util.WPISerializable;
import org.wpilib.util.protobuf.Protobuf;
import org.wpilib.util.struct.Struct;
import org.wpilib.util.struct.StructSerializable;

import xbot.common.properties.TunablePrefixProvider;

/**
 * AKitLogger is a wrapper around the AdvantageKit Logger that adds some extra functionality, such as log levels and
 * prefixes. The log level functionality allows you to control how much logging is sent to the network table, which can
 * be useful for reducing network traffic. The prefix functionality allows you to easily organize your logs in the
 * network table by subsystem or other categories.
 */
public class AKitLogger {
    public enum LogLevel {
        DEBUG, INFO
    }

    private static final int MAX_CACHED_KEYS = 128;
    private static LogLevel globalLogLevel = LogLevel.INFO;

    private volatile LogKeyPrefix logKeyPrefix;
    private LogLevel logLevel = globalLogLevel;

    /**
     * This controls the log level for all AKitLoggers. This will generally be set to INFO during competitions so that debug
     * logs are not sent to the network table.
     *
     * @param level
     *            new level to set
     */
    public static void setGlobalLogLevel(LogLevel level) {
        globalLogLevel = level;
    }

    public AKitLogger(String prefix) {
        this.logKeyPrefix = new LogKeyPrefix(String.valueOf(prefix));
    }

    public AKitLogger(TunablePrefixProvider parent) {
        this(parent.getPrefix());
    }

    /**
     * Temporarily changes the log level for this logger while running the provided code. This is useful for cases where you
     * want to log something at a different level than the rest of the logger's logs.
     *
     * @param level
     *            log level to use while running the provided code
     * @param loggingCode
     *            code to run with the temporary log level
     */
    public synchronized void withLogLevel(LogLevel level, Runnable loggingCode) {
        LogLevel previousLogLevel = this.logLevel;
        this.logLevel = level;
        if (!this.shouldSkipLogging()) {
            loggingCode.run();
        }
        this.logLevel = previousLogLevel;
    }

    /**
     * Set the log level for this particular logger instance. Log calls made after this will have that level when checking
     * if they should record or not.
     *
     * @param level
     *            new level to set
     * @apiNote Prefer using withLogLevel for temporary log level changes, as it will automatically reset the log level
     *          after the provided code runs, and skips any unnecessary calculations if the log level is not currently being
     *          consumed.
     */
    public void setLogLevel(LogLevel level) {
        this.logLevel = level;
    }

    /**
     * Get the log level for this particular logger instance.
     *
     * @return the log level for this particular logger instance
     */
    public LogLevel getLogLevel() {
        return this.logLevel;
    }

    /**
     * Changes the log prefix. May be needed for subsystems that have the same name, such as multiple instances of the
     * Swerve modules.
     *
     * @param prefix
     *            logging prefix, should end with a "/"
     */
    public void setPrefix(String prefix) {
        String newPrefix = String.valueOf(prefix);
        if (!logKeyPrefix.prefix.equals(newPrefix)) {
            logKeyPrefix = new LogKeyPrefix(newPrefix);
        }
    }

    protected boolean shouldSkipLogging() {
        return this.logLevel == LogLevel.DEBUG && globalLogLevel == LogLevel.INFO;
    }

    String resolveKey(String key) {
        return logKeyPrefix.resolve(String.valueOf(key));
    }

    public void record(String key, byte[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, boolean value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, int value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, long value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, float value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, double value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, String value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public <E extends Enum<E>> void record(String key, E value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public <U extends Unit> void record(String key, Measure<U> value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutputMeasure(resolveKey(key), value);
    }

    public void record(String key, boolean[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, int[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, long[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, float[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, double[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public void record(String key, String[] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    public <T> void record(String key, Struct<T> struct, T value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), struct, value);
    }

    @SuppressWarnings("unchecked")
    public <T> void record(String key, Struct<T> struct, T... value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), struct, value);
    }

    // CHECKSTYLE:OFF
    public <T, MessageType extends ProtoMessage<?>> void record(String key, Protobuf<T, MessageType> proto, T value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), proto, value);
    }

    public <T extends StructSerializable> void recordOutput(String key, T[][] value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    @SuppressWarnings("unchecked")
    public <T extends StructSerializable> void record(String key, T... value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }
    // CHECKSTYLE:ON

    public <T extends WPISerializable> void record(String key, T value) {
        if (this.shouldSkipLogging()) {
            return;
        }
        Logger.recordOutput(resolveKey(key), value);
    }

    private static final class LogKeyPrefix {
        private final String prefix;
        private final ConcurrentHashMap<String, String> keys = new ConcurrentHashMap<>();

        private LogKeyPrefix(String prefix) {
            this.prefix = prefix;
        }

        private String resolve(String key) {
            if (prefix.isEmpty()) {
                return key;
            }
            String cached = keys.get(key);
            if (cached != null) {
                return cached;
            }
            // Keep cache hits lock-free and bound retention when callers generate dynamic keys.
            if (keys.size() < MAX_CACHED_KEYS) {
                synchronized (keys) {
                    if (keys.size() < MAX_CACHED_KEYS) {
                        return keys.computeIfAbsent(key, prefix::concat);
                    }
                }
            }
            return prefix.concat(key);
        }
    }

}
