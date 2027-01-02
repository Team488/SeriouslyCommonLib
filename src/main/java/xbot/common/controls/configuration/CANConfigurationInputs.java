package xbot.common.controls.configuration;

import org.littletonrobotics.junction.LogTable;
import org.littletonrobotics.junction.inputs.LoggableInputs;

/** One robot-loop view. Request IDs describe caller order, independently of background revision changes. */
public final class CANConfigurationInputs implements LoggableInputs {
    private static final long[] EMPTY_LONGS = new long[0];
    private static final String[] EMPTY_STRINGS = new String[0];
    public boolean supported;
    public boolean healthy;
    public boolean ready;
    public boolean synchronizedConfiguration;
    public long desiredRevision;
    public long confirmedRevision = -1;
    public long connectionGeneration;
    public String detail = "Awaiting first configuration input frame";
    public long[] requestIds = EMPTY_LONGS;
    public long[] requestedRevisions = EMPTY_LONGS;
    public long[] outcomeConfirmedRevisions = EMPTY_LONGS;
    public String[] outcomes = EMPTY_STRINGS;
    public String[] outcomeDetails = EMPTY_STRINGS;

    void clearOutcomes() {
        requestIds = EMPTY_LONGS;
        requestedRevisions = EMPTY_LONGS;
        outcomeConfirmedRevisions = EMPTY_LONGS;
        outcomes = EMPTY_STRINGS;
        outcomeDetails = EMPTY_STRINGS;
    }

    @Override
    public void toLog(LogTable table) {
        table.put("Supported", supported);
        table.put("Healthy", healthy);
        table.put("ReadyForControl", ready);
        table.put("Synchronized", synchronizedConfiguration);
        table.put("DesiredRevision", desiredRevision);
        table.put("ConfirmedRevision", confirmedRevision);
        table.put("ConnectionGeneration", connectionGeneration);
        table.put("Detail", detail);
        table.put("RequestIds", requestIds);
        table.put("RequestedRevisions", requestedRevisions);
        table.put("OutcomeConfirmedRevisions", outcomeConfirmedRevisions);
        table.put("Outcomes", outcomes);
        table.put("OutcomeDetails", outcomeDetails);
    }

    @Override
    public void fromLog(LogTable table) {
        supported = table.get("Supported", false);
        healthy = table.get("Healthy", false);
        ready = table.get("ReadyForControl", false);
        synchronizedConfiguration = table.get("Synchronized", false);
        desiredRevision = table.get("DesiredRevision", 0L);
        confirmedRevision = table.get("ConfirmedRevision", -1L);
        connectionGeneration = table.get("ConnectionGeneration", 0L);
        detail = table.get("Detail", "Configuration inputs absent from replay log");
        requestIds = table.get("RequestIds", EMPTY_LONGS);
        requestedRevisions = table.get("RequestedRevisions", EMPTY_LONGS);
        outcomeConfirmedRevisions = table.get("OutcomeConfirmedRevisions", EMPTY_LONGS);
        outcomes = table.get("Outcomes", EMPTY_STRINGS);
        outcomeDetails = table.get("OutcomeDetails", EMPTY_STRINGS);
    }
}
