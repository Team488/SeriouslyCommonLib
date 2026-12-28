package xbot.common.advantage;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests for AKitLogger. These tests are not comprehensive, but they do test the main functionality of the logger.
 */
public class AKitLoggerTest {
    @Test
    public void testWithLogLevelInvocations() {
        AKitLogger logger = new AKitLogger("TestLogger");

        AtomicInteger infoLogCount = new AtomicInteger();
        AtomicInteger debugLogCount = new AtomicInteger();

        AKitLogger.setGlobalLogLevel(AKitLogger.LogLevel.INFO);
        logger.withLogLevel(AKitLogger.LogLevel.DEBUG, () -> {
            debugLogCount.getAndIncrement();
            fail("This should not be hit because the log level is DEBUG");
        });
        logger.withLogLevel(AKitLogger.LogLevel.INFO, infoLogCount::getAndIncrement);

        AKitLogger.setGlobalLogLevel(AKitLogger.LogLevel.DEBUG);
        logger.withLogLevel(AKitLogger.LogLevel.DEBUG, debugLogCount::getAndIncrement);
        logger.withLogLevel(AKitLogger.LogLevel.INFO, infoLogCount::getAndIncrement);

        assertEquals(1, debugLogCount.get());
        assertEquals(2, infoLogCount.get());
    }

    @Test
    public void testSetLogLevel() {
        AKitLogger logger = new AKitLogger("TestLogger");

        logger.setLogLevel(AKitLogger.LogLevel.DEBUG);
        assertEquals(AKitLogger.LogLevel.DEBUG, logger.getLogLevel());

        logger.setLogLevel(AKitLogger.LogLevel.INFO);
        assertEquals(AKitLogger.LogLevel.INFO, logger.getLogLevel());
    }

    @Test
    public void reusesQualifiedKeysUntilPrefixChanges() {
        var logger = new AKitLogger("Drive/");
        String qualifiedKey = logger.resolveKey("Speed");
        assertEquals("Drive/Speed", qualifiedKey);
        assertSame(qualifiedKey, logger.resolveKey(new String("Speed")));

        logger.setPrefix("Drive/");
        assertSame(qualifiedKey, logger.resolveKey("Speed"));

        logger.setPrefix("Steering/");
        String newKey = logger.resolveKey("Speed");
        assertEquals("Steering/Speed", newKey);
        assertSame(newKey, logger.resolveKey("Speed"));
    }

    @Test
    public void unprefixedKeysPassThroughAndNullsKeepTheirPreviousSpelling() {
        var logger = new AKitLogger("");
        String key = new String("Speed");
        assertSame(key, logger.resolveKey(key));
        assertEquals("null", logger.resolveKey(null));

        logger.setPrefix((String) null);
        assertEquals("nullSpeed", logger.resolveKey(key));
    }

    @Test
    public void dynamicKeysBeyondTheCacheLimitAreNotRetained() {
        var logger = new AKitLogger("Drive/");
        String stableKey = logger.resolveKey("Speed");
        for (int i = 0; i < 1_000; i++) {
            logger.resolveKey("Dynamic/" + i);
        }

        String overflowKey = logger.resolveKey("Dynamic/Overflow");
        assertEquals("Drive/Dynamic/Overflow", overflowKey);
        assertNotSame(overflowKey, logger.resolveKey("Dynamic/Overflow"));
        assertSame(stableKey, logger.resolveKey("Speed"));
    }
}
