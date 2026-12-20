package com.icaroerasmo.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UtilitiesTest {

    private final Utilities utilities = new Utilities();

    @Test
    void formatsZeroMillisAsEmptyString() {
        assertEquals("", utilities.getFullTimeAmount(0));
    }

    @Test
    void formatsSingularUnits() {
        assertEquals("1 second", utilities.getFullTimeAmount(1000));
        assertEquals("1 millisecond", utilities.getFullTimeAmount(1));
    }

    @Test
    void formatsPluralUnits() {
        assertEquals("2 seconds", utilities.getFullTimeAmount(2000));
        assertEquals("2 milliseconds", utilities.getFullTimeAmount(2));
    }

    @Test
    void formatsCombinedUnits() {
        // 1 day + 1 hour + 1 minute + 1 second = 90.061.000 ms
        assertEquals("1 day, 1 hour, 1 minute, 1 second",
                utilities.getFullTimeAmount(90061000));
        assertEquals("1 minute, 1 second, 1 millisecond",
                utilities.getFullTimeAmount(61001));
        assertEquals("1 second, 500 milliseconds",
                utilities.getFullTimeAmount(1500));
    }

    @Test
    void formatsMultipleDaysAndHours() {
        // 2 days + 3 hours = 183.600.000 ms
        assertEquals("2 days, 3 hours", utilities.getFullTimeAmount(183600000));
    }

    @Test
    void trimsTrailingSeparatorWhenHigherUnitsMissing() {
        // 0 days/hours/minutes, 0 seconds, 500 ms
        assertEquals("500 milliseconds", utilities.getFullTimeAmount(500));
    }

    @Test
    void killProcessIsNullSafe() {
        utilities.killProcess(null);
    }

    @Test
    void killProcessForceKillsProcessThatIgnoresTerminate() {
        StubProcess process = new StubProcess(false);

        utilities.killProcess(process);

        assertTrue(process.destroyed);
        assertTrue(process.forciblyDestroyed);
    }

    @Test
    void killProcessDoesNotForceKillProcessThatExitsOnTerminate() {
        StubProcess process = new StubProcess(true);

        utilities.killProcess(process);

        assertTrue(process.destroyed);
        assertFalse(process.forciblyDestroyed);
    }

    /** Process stand-in whose exit after the terminate signal is controlled by the test. */
    private static class StubProcess extends Process {
        private final boolean exitsOnTerminate;
        private boolean destroyed;
        private boolean forciblyDestroyed;

        private StubProcess(boolean exitsOnTerminate) {
            this.exitsOnTerminate = exitsOnTerminate;
        }

        @Override
        public void destroy() {
            destroyed = true;
        }

        @Override
        public Process destroyForcibly() {
            forciblyDestroyed = true;
            return this;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            return exitsOnTerminate && destroyed;
        }

        @Override
        public int waitFor() {
            return 0;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public java.io.OutputStream getOutputStream() {
            return java.io.OutputStream.nullOutputStream();
        }

        @Override
        public java.io.InputStream getInputStream() {
            return java.io.InputStream.nullInputStream();
        }

        @Override
        public java.io.InputStream getErrorStream() {
            return java.io.InputStream.nullInputStream();
        }
    }
}
