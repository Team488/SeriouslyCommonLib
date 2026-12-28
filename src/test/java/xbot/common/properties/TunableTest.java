package xbot.common.properties;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.littletonrobotics.junction.LogTable;

import org.wpilib.tunable.MockTunableBackend;
import org.wpilib.tunable.Tunable;
import org.wpilib.tunable.TunableBoolean;
import org.wpilib.tunable.TunableDouble;
import org.wpilib.tunable.TunableRegistry;

import xbot.common.logging.assertion.LoudRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Meters;

public class TunableTest {
    private InMemoryTunablePersistence persistence;
    private TunableManager manager;
    private TunableFactory tunableFactory;
    private MockTunableBackend tunableBackend;

    @BeforeEach
    public void setUp() {
        TunableRegistry.reset();
        tunableBackend = new MockTunableBackend();
        TunableRegistry.registerBackend("", tunableBackend);
        persistence = new InMemoryTunablePersistence();
        manager = new TunableManager(persistence, new InMemoryTunablePersistence(), false);
        tunableFactory = new TunableFactory(manager);
        tunableFactory.setTopLevelPrefix();
    }

    @AfterEach
    public void tearDown() {
        TunableRegistry.reset();
    }

    @Test
    public void defaultsAreReturnedAndPersisted() {
        TunableDouble number = tunableFactory.createDouble("speed", 1.0);
        TunableBoolean bool = tunableFactory.createBoolean("isTrue", true);
        Tunable<String> string = tunableFactory.createString("string", "teststring");

        assertEquals(1.0, number.get(), 0.001);
        assertTrue(bool.get());
        assertEquals("teststring", string.get());
        assertEquals(1.0, persistence.getDouble("/speed"), 0.001);
        assertTrue(persistence.getBoolean("/isTrue"));
        assertEquals("teststring", persistence.getString("/string"));
    }

    @Test
    public void programmaticChangesPersist() {
        TunableDouble number = tunableFactory.createDouble("speed", 1.0);
        TunableBoolean bool = tunableFactory.createBoolean("isTrue", true);
        Tunable<String> string = tunableFactory.createString("string", "teststring");

        number.set(0.5);
        bool.set(false);
        string.set("test2");

        assertEquals(0.5, persistence.getDouble("/speed"), 0.001);
        assertFalse(persistence.getBoolean("/isTrue"));
        assertEquals("test2", persistence.getString("/string"));
    }

    @Test
    public void remoteChangesPersist() {
        TunableDouble number = tunableFactory.createDouble("speed", 1.0);

        tunableBackend.setDouble("/speed", 0.25);
        TunableRegistry.update();

        assertEquals(0.25, number.get(), 0.001);
        assertEquals(0.25, persistence.getDouble("/speed"), 0.001);
    }

    @Test
    public void debugTunablesPublishAndRemoveWithoutBecomingPersistent() {
        TunableDouble debug = tunableFactory.createDouble("debug", 2.0, TunableLevel.Debug);

        assertThrows(IllegalArgumentException.class, () -> tunableBackend.getDouble("/debug"));

        tunableBackend.setBoolean(TunableManager.SHOW_DEBUG_KEY, true);
        TunableRegistry.update();
        assertEquals(2.0, tunableBackend.getDouble("/debug"), 0.001);

        debug.set(3.0);
        assertNull(persistence.getDouble("/debug"));
        tunableBackend.setBoolean(TunableManager.SHOW_DEBUG_KEY, false);
        TunableRegistry.update();
        assertThrows(IllegalArgumentException.class, () -> tunableBackend.getDouble("/debug"));
    }

    @Test
    public void duplicateKeysFailLoudly() {
        tunableFactory.createDouble("duplicate", 1.0);
        assertThrows(RuntimeException.class, () -> tunableFactory.createDouble("duplicate", 2.0));
    }

    @Test
    public void logsOneBatchPerPrefixWithTheExistingKeys() {
        tunableFactory.setPrefix("Drive");
        tunableFactory.createDouble("Gain", 1.5);
        tunableFactory.setTopLevelPrefix();
        tunableFactory.createString("Mode", "closed-loop");
        tunableFactory.setPrefix("Drive");
        tunableFactory.createBoolean("Enabled", true, TunableLevel.Debug);
        tunableFactory.createMeasure("Distance", Meters.of(2.0));

        LogTable table = new LogTable(0);
        List<String> prefixes = new ArrayList<>();
        manager.refreshDataFrame((prefix, inputs) -> {
            prefixes.add(prefix);
            inputs.toLog(table.getSubtable(prefix));
        });

        assertEquals(List.of("TunableMirror/Tunables/", "TunableMirror/Drive/", "TunableMirror/"), prefixes);
        assertEquals(1.5, table.get("TunableMirror/Drive//Gain", 0.0), 0.001);
        assertTrue(table.get("TunableMirror/Drive//Enabled", false));
        assertEquals(2.0, table.getMeasure("TunableMirror/Drive//Distance-in-Meters", Meters.zero()).in(Meters), 0.001);
        assertEquals("closed-loop", table.get("TunableMirror//Mode", ""));
    }

    @Test
    public void rewritesOnlyChangedTunablesAfterTheFirstWrite() {
        tunableFactory.setPrefix("Drive");
        var gain = tunableFactory.createDouble("Gain", 1.5);
        tunableFactory.createBoolean("Enabled", true);
        var distance = tunableFactory.createMeasure("Distance", Meters.of(2.0));
        tunableFactory.setPrefix("Arm");
        tunableFactory.createString("Mode", "hold");

        assertEquals(Set.of("TunableMirror/Tunables//ShowDebugTunables", "TunableMirror/Drive//Gain", "TunableMirror/Drive//Enabled",
                "TunableMirror/Drive//Distance-in-Meters", "TunableMirror/Arm//Mode"), writtenKeys());
        assertEquals(Set.of(), writtenKeys());

        gain.set(1.5);
        assertEquals(Set.of(), writtenKeys());

        gain.set(2.5);
        distance.set(Meters.of(3.0));
        LogTable table = new LogTable(0);
        List<String> prefixes = new ArrayList<>();
        manager.refreshDataFrame((prefix, inputs) -> {
            prefixes.add(prefix);
            inputs.toLog(table.getSubtable(prefix));
        });

        assertEquals(List.of("TunableMirror/Drive/"), prefixes);
        assertEquals(Set.of("/TunableMirror/Drive//Gain", "/TunableMirror/Drive//Distance-in-Meters"), table.getAll(false).keySet());
        assertEquals(2.5, table.get("TunableMirror/Drive//Gain", 0.0), 0.001);
        assertEquals(3.0, table.getMeasure("TunableMirror/Drive//Distance-in-Meters", Meters.zero()).in(Meters), 0.001);
    }

    @Test
    public void keepsChangesPendingUntilTheLoggerWritesThem() {
        var gain = tunableFactory.createDouble("Gain", 1.0);
        gain.set(4.0);

        // AdvantageKit skips toLog while the logger is not running.
        manager.refreshDataFrame((prefix, inputs) -> {
        });

        LogTable table = new LogTable(0);
        manager.refreshDataFrame((prefix, inputs) -> inputs.toLog(table.getSubtable(prefix)));
        assertEquals(4.0, table.get("TunableMirror//Gain", 0.0), 0.001);
    }

    private Set<String> writtenKeys() {
        LogTable table = new LogTable(0);
        manager.refreshDataFrame((prefix, inputs) -> inputs.toLog(table.getSubtable(prefix)));
        Set<String> keys = new HashSet<>();
        for (String key : table.getAll(false).keySet()) {
            keys.add(key.substring(1));
        }
        return keys;
    }

    @Test
    public void replaysSharedPrefixWithoutWritingPersistenceOrResettingMissingValues() {
        TunableManager replayManager = new TunableManager(persistence, new InMemoryTunablePersistence(), true);
        TunableFactory replayFactory = new TunableFactory(replayManager);
        replayFactory.setPrefix("Drive");
        var gain = replayFactory.createDouble("Gain", 1.0);
        var enabled = replayFactory.createBoolean("Enabled", false);
        var mode = replayFactory.createString("Mode", "default");

        LogTable table = new LogTable(0);
        table.put("TunableMirror/Drive//Mode", "manual");
        replayManager.refreshDataFrame((prefix, inputs) -> inputs.fromLog(table.getSubtable(prefix)));

        LogTable nextFrame = new LogTable(20_000);
        nextFrame.put("TunableMirror/Drive//Gain", 2.5);
        nextFrame.put("TunableMirror/Drive//Enabled", true);
        replayManager.refreshDataFrame((prefix, inputs) -> inputs.fromLog(nextFrame.getSubtable(prefix)));

        assertEquals(2.5, gain.get(), 0.001);
        assertTrue(enabled.get());
        assertEquals("manual", mode.get());
        assertNull(persistence.getDouble("/Drive/Gain"));
        assertNull(persistence.getBoolean("/Drive/Enabled"));
        assertNull(persistence.getString("/Drive/Mode"));
    }

    @Test
    public void replayConstructionAndSetsDoNotWritePersistence() {
        InMemoryTunablePersistence replayPersistence = new InMemoryTunablePersistence();
        TunableManager replayManager = new TunableManager(replayPersistence, new InMemoryTunablePersistence(), true);
        TunableFactory replayFactory = new TunableFactory(replayManager);
        replayFactory.setTopLevelPrefix();

        TunableDouble replayValue = replayFactory.createDouble("replay", 4.0);
        replayValue.set(8.0);

        assertEquals(4.0, replayValue.get(), 0.001);
        assertNull(replayPersistence.getDouble("/replay"));
    }
}
