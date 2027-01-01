package xbot.common.controls.configuration;

import java.util.List;

/** Per-bus snapshots are individually coherent, not a simultaneous cross-bus observation. */
public record CANRequestServiceMetrics(boolean running, int workerThreadCount, List<CANWorkerMetrics> buses) {
    public CANRequestServiceMetrics {
        buses = List.copyOf(buses);
    }
}
