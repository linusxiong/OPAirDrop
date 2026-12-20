package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** One run of failed wakes, driven the way AwdlPower drives it, across its restart. */
public class WakeRunTest {

    private static final String EALREADY = "link_up: RTNETLINK answers: Operation already in progress";
    private static final String EBUSY = "link_up: RTNETLINK answers: Device or resource busy";
    private static final int LINK_FAILED = 1;

    private static WakeRun.Verdict fail(WakeRun run, String failure, int code, long now) {
        return run.onFailure(failure, code, now, false, false, false);
    }

    @Test
    public void oneRestartPerRunAndItIsCountedWhenItAnswers() {
        WakeRun run = new WakeRun();
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 0L));
        assertEquals(1, run.failures);
        assertEquals(30_000L, run.retryAt);
        // The same way twice: the restart, not yet counted.
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 30_000L));
        assertEquals(1, run.failures);
        long gen = run.generation;
        // It did not bring the link up: this failure is counted now, the outcome kept.
        assertFalse(run.onRestartDone(gen, EALREADY, LINK_FAILED, false, "rc=1, link still down", "slip", 40_000L));
        assertEquals(2, run.failures);
        assertEquals("rc=1, link still down", run.restartOutcome);
        assertEquals(40_000L + 120_000L, run.retryAt);
        // Once per run: the third failure the same way is counted, and that pauses.
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 160_000L));
        assertEquals(3, run.failures);
        assertEquals(-1L, run.backoffMs());
        assertFalse(run.wakeAllowed(Long.MAX_VALUE - 1));
    }

    @Test
    public void aPersonOrAnUpLinkDuringTheRestartIsNotUndoneByItsAnswer() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 1L));
        long gen = run.generation;
        // A person switches receive on (or the link comes up another way) while it runs.
        assertTrue(run.clear());
        assertFalse(run.onRestartDone(gen, EALREADY, LINK_FAILED, false, "rc=1, link still down", "slip", 2L));
        assertEquals(0, run.failures);
        assertFalse(run.restartTried);
        assertNull(run.restartOutcome);
        assertNull(run.firstBeforeRestart);
        assertTrue(run.wakeAllowed(3L));
        // A fresh run, with its own restart.
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 4L));
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 5L));
    }

    /**
     * What AwdlPower does after each answer, across a restart: a person who switches receive on
     * (or opens the send page) while the restart runs is owed a wake once it fails -- their
     * evaluate met WAKING and started nothing.
     */
    @Test
    public void aPersonWhoAskedDuringAFailedRestartGetsAWake() {
        WakeRun run = new WakeRun();
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 0L));
        assertEquals(WakeRun.Next.RETRY, run.next());
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 30_000L));
        long gen = run.generation;
        assertTrue(run.clear());
        assertFalse(run.onRestartDone(gen, EALREADY, LINK_FAILED, false, "rc=1, link still down", "slip", 40_000L));
        assertEquals(WakeRun.Next.EVALUATE, run.next());
        assertTrue(run.wakeAllowed(40_001L));
        // Without the person: counted, backed off, and paused at the third.
        run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        fail(run, EALREADY, LINK_FAILED, 1L);
        run.onRestartDone(run.generation, EALREADY, LINK_FAILED, false, "rc=1", "", 2L);
        assertEquals(WakeRun.Next.RETRY, run.next());
        fail(run, EALREADY, LINK_FAILED, 200_000L);
        assertEquals(WakeRun.Next.PAUSE, run.next());
        // A driver that could not stop holds, whatever the count.
        fail(run, null, DriverSetup.DRIVER_STOP_RC, 200_001L);
        assertEquals(WakeRun.Next.HOLD, run.next());
    }

    @Test
    public void aRestartThatBringsTheLinkUpEndsTheRun() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        fail(run, EALREADY, LINK_FAILED, 1L);
        long gen = run.generation;
        assertTrue(run.onRestartDone(gen, EALREADY, 0, true, "rc=0, link up", "slip", 2L));
        assertEquals(0, run.failures);
        assertFalse(run.restartTried);
        assertTrue(run.generation > gen);
    }

    @Test
    public void aBusyStackLockIsNotTheLinksFailure() {
        WakeRun run = new WakeRun();
        assertEquals(WakeRun.Verdict.IGNORE, fail(run, null, DriverSetup.STACK_BUSY_RC, 0L));
        assertEquals(0, run.failures);
        fail(run, EALREADY, LINK_FAILED, 1L);
        // A busy lock between two same failures neither counts nor breaks the pair.
        assertEquals(WakeRun.Verdict.IGNORE, fail(run, null, DriverSetup.STACK_BUSY_RC, 2L));
        assertEquals(1, run.failures);
        assertEquals(EALREADY, run.lastFailure);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 3L));
    }

    @Test
    public void aRestartRefusedForTheLockDoesNotUseUpTheRunsOne() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        fail(run, EALREADY, LINK_FAILED, 1L);
        run.onRestartDone(run.generation, EALREADY, DriverSetup.STACK_BUSY_RC, false, "rc=23", "", 2L);
        assertFalse(run.restartTried);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 3L));
        // One the script refused for good (rc 25: a restart already made this boot) is used.
        run.onRestartDone(run.generation, EALREADY, DriverSetup.AUTOLOAD_SKIPPED_RC, false, "rc=25", "", 4L);
        assertTrue(run.restartTried);
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 5L));
    }

    /**
     * A restart postponed because its stop found frames still out (rc 27): not made, so not this
     * run's one restart; the failure that asked for it is counted, and the next one the same way
     * may ask again. A second postponement pauses as any third failure does.
     */
    @Test
    public void aPostponedRestartIsNotTheRunsOne() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 1L));
        assertFalse(run.onRestartDone(run.generation, EALREADY, DriverSetup.DRIVER_BUSY_RC, false,
                "rc=27, postponed", "slip", 2L));
        assertFalse(run.restartTried);
        assertEquals(2, run.failures);
        assertEquals(2L + 120_000L, run.retryAt);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 120_002L));
        run.onRestartDone(run.generation, EALREADY, DriverSetup.DRIVER_BUSY_RC, false, "rc=27, postponed", "", 120_003L);
        assertEquals(3, run.failures);
        assertEquals(-1L, run.backoffMs());
    }

    /** The restart's own stop failed (rc 26): no wake failure counted on top, no automatic wake after it. */
    @Test
    public void aRestartWhoseStopFailedEndsTheAutomaticWakes() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        assertEquals(WakeRun.Verdict.RESTART, fail(run, EALREADY, LINK_FAILED, 1L));
        assertFalse(run.onRestartDone(run.generation, EALREADY, DriverSetup.DRIVER_STOP_RC, false,
                "rc=26, the driver could not stop", "slip", 2L));
        assertEquals(1, run.failures);
        assertTrue(run.stopFailed);
        assertFalse(run.wakeAllowed(Long.MAX_VALUE / 2));
        // A person asks (receive on, the send page): the run is theirs again; the script still refuses.
        assertTrue(run.clear());
        assertTrue(run.wakeAllowed(3L));
        assertEquals(WakeRun.Verdict.STOP_FAILED, fail(run, null, DriverSetup.DRIVER_STOP_RC, 4L));
        assertEquals(0, run.failures);
    }

    @Test
    public void twoFailuresWithAWorkingLinkBetweenAreNotInARow() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        // The link came up some other way (reconciled, route repair, a sleep from an up link).
        assertTrue(run.clear());
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 3_600_000L));
        assertEquals(1, run.failures);
        // And two different failures are no pair either.
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EBUSY, LINK_FAILED, 3_600_001L));
    }

    /**
     * The on-demand wake (device phase 3): a failure counted, the retry 30 s later finds nothing
     * that wants AirDrop -- the BLE window closed -- and does nothing. The log says that is what
     * will happen, and when it did; the run is not left half-counted for ever: the count stands
     * (nothing came up between) until the link is next up, and from there a failure is a first.
     */
    @Test
    public void aRetryThatFindsNothingWantedKeepsTheCountOnlyUntilTheLinkIsUp() {
        WakeRun run = new WakeRun();
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 0L));
        assertEquals(WakeRun.Next.RETRY, run.next());
        assertEquals("wake failure #1; in 30s an automatic wake is tried again only if AirDrop is still wanted then;"
                + " the count clears once the link is up", AwdlPower.Policy.retryLine(run.failures, run.backoffMs()));
        // The retry is due, nothing wants AirDrop: no wake, and it says so.
        assertEquals("wake retry due, but nothing wants AirDrop now: no wake; 1 failure stays counted until the link"
                + " is next up or a person asks", AwdlPower.Policy.retryDueLine(1));
        assertTrue(AwdlPower.Policy.retryDueLine(2).contains("; 2 failures stay counted"));
        assertTrue(run.wakeAllowed(30_000L));
        assertEquals(1, run.failures);
        // Hours later the link is up (a wake that worked, the tunnel found up, a sleep from an up link).
        assertTrue(run.clear());
        assertFalse(run.clear());
        // The next failure the same way starts a run of its own: no restart off a morning's failure.
        assertEquals(WakeRun.Verdict.COUNTED, fail(run, EALREADY, LINK_FAILED, 3_600_000L));
        assertEquals(1, run.failures);
        assertEquals(3_600_000L + 30_000L, run.retryAt);
    }

    @Test
    public void theSlipBeforeTheRestartIsKeptOnce() {
        WakeRun run = new WakeRun();
        fail(run, EALREADY, LINK_FAILED, 0L);
        fail(run, EALREADY, LINK_FAILED, 1L);
        run.onRestartDone(run.generation, EALREADY, DriverSetup.STACK_BUSY_RC, false, "rc=23", "first slip", 2L);
        fail(run, EALREADY, LINK_FAILED, 3L);
        run.onRestartDone(run.generation, EALREADY, LINK_FAILED, false, "rc=1", "a later slip", 4L);
        assertEquals("first slip", run.firstBeforeRestart);
    }
}
