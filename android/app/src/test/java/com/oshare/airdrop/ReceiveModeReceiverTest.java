package com.oshare.airdrop;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReceiveModeReceiverTest {

    private static final long NOW = 1_797_380_000_000L;

    @Test
    public void commandWithoutTimestampIsNotStale() {
        // An older SystemUI hook sends no timestamp; it must keep working.
        assertFalse(ReceiveModeReceiver.isStale(0L, NOW));
    }

    @Test
    public void freshCommandIsApplied() {
        assertFalse(ReceiveModeReceiver.isStale(NOW - 200L, NOW));
        assertFalse(ReceiveModeReceiver.isStale(NOW - ReceiveModeReceiver.STALE_MS, NOW));
    }

    @Test
    public void commandHeldByTheFreezerIsDropped() {
        // The 2026-12-15 case: two OFF broadcasts queued while the app was frozen, delivered
        // ~2 minutes later right after a tile tap turned receiving on.
        assertTrue(ReceiveModeReceiver.isStale(NOW - 120_000L, NOW));
        assertTrue(ReceiveModeReceiver.isStale(NOW - ReceiveModeReceiver.STALE_MS - 1L, NOW));
    }

    @Test
    public void clockSkewIntoTheFutureIsAlsoStale() {
        assertTrue(ReceiveModeReceiver.isStale(NOW + 60_000L, NOW));
    }
}
