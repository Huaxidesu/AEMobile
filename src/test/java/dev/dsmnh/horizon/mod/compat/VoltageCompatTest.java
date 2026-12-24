package dev.dsmnh.horizon.mod.compat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VoltageCompatTest {

    @Test
    public void legacyRosterIsSpreadAcrossHundredTicks() {
        SuTabReporter.LegacyRotation rotation = new SuTabReporter.LegacyRotation();
        int[] visits = new int[100];
        for (int tick = 0; tick < 100; tick++) {
            assertEquals(1, rotation.budget(100));
            visits[rotation.next(100)]++;
        }
        for (int n : visits) assertEquals(1, n);
        assertEquals(0, rotation.budget(0));
        int calls = 0;
        for (int tick = 0; tick < 100; tick++) calls += rotation.budget(3);
        assertEquals(3, calls);
    }

    @Test
    public void onlyLegacyRefreshNeedsTabPolling() {
        assertFalse(new GtnChatCompat.VoltageAccess(Managed.class).needsPolling());
        assertTrue(new GtnChatCompat.VoltageAccess(Legacy.class).needsPolling());
        assertFalse(new GtnChatCompat.VoltageAccess(Object.class).needsPolling());
    }

    @Test
    public void revisionCanBeReadWithoutCallingRefresh() {
        assertEquals(34L, new GtnChatCompat.VoltageAccess(Managed.class).revision());
    }

    public static class Legacy {
        public static String label(java.util.UUID id) { return ""; }
        public static int refresh(net.minecraft.entity.player.EntityPlayer player) { throw new AssertionError(); }
    }

    public static class Managed extends Legacy {
        public static long displayRevision() { return 34L; }
    }
}
