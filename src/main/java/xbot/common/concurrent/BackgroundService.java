package xbot.common.concurrent;

/**
 * A background component whose lifetime is owned by a {@link BackgroundServiceRegistry}. Register only after
 * initializing every field used by lifecycle callbacks: registration may start the service immediately. Constructors
 * must not start workers directly; the registry starts them. Lifecycle and input-publication methods run on the
 * registry's owning robot thread.
 */
public interface BackgroundService extends AutoCloseable {
    /** Starts background work without waiting for devices or queued work to finish. Not called during replay. */
    void start();

    /**
     * Publishes one input frame on the robot thread, or loads its recorded frame during replay. Do not perform blocking
     * work here. Services without loop inputs can keep this default.
     *
     * @return whether publication succeeded
     */
    default boolean refreshDataFrame() {
        return true;
    }

    /**
     * Signals workers to stop and invalidates observers without waiting for running work. The registry signals every
     * service before calling any close method. Services without workers may keep this default.
     */
    default void requestStop() {
    }

    /** Releases resources within a finite budget. Do not dispose resources still used by a running callback. */
    @Override
    void close();
}
