package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;
import org.xander.edt.storagebridge.core.ReceiveRetryPolicy;

public final class ReceiveRetryPolicyTest {
    @Test public void newerProvenHeadAllowsFreshReceiveBeforeMerge() {
        assertTrue(ReceiveRetryPolicy.canRefresh(34451, 34452, true, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(34451, 34451, true, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(34451, -1, true, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(-1, 34452, true, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(34451, 34450, true, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(34451, 34452, false, false));
        assertFalse(ReceiveRetryPolicy.canRefresh(34451, 34452, true, true));
    }
}
