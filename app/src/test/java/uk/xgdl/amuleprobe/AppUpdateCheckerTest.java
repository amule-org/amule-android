package uk.xgdl.amuleprobe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Guards the ordering used to decide whether a GitHub release is newer. */
public final class AppUpdateCheckerTest {
    @Test public void comparesEachComponentNumerically() {
        assertTrue(AppUpdateChecker.compare("0.1.10", "0.1.9") > 0);
        assertTrue(AppUpdateChecker.compare("0.2.0", "0.1.99") > 0);
        assertTrue(AppUpdateChecker.compare("1.0.0", "0.9.9") > 0);
        assertTrue(AppUpdateChecker.compare("0.1.9", "0.1.10") < 0);
        assertEquals(0, AppUpdateChecker.compare("0.1.11", "0.1.11"));
    }

    @Test public void treatsMissingComponentsAsZero() {
        assertEquals(0, AppUpdateChecker.compare("0.2", "0.2.0"));
        assertTrue(AppUpdateChecker.compare("0.2.1", "0.2") > 0);
    }

    @Test public void ignoresSuffixesAndHugeNumbers() {
        assertEquals(0, AppUpdateChecker.compare("0.1.11-preview", "0.1.11"));
        assertTrue(AppUpdateChecker.compare("0.1.11-preview", "0.1.10") > 0);
        assertTrue(AppUpdateChecker.compare("0.1.99999999999999999999", "0.1.11") > 0);
    }
}
