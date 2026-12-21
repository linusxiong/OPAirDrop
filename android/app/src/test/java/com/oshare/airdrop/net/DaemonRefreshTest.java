package com.oshare.airdrop.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

/** When a daemon still running the previous build is due its replacement, and when that is done. */
public class DaemonRefreshTest {

    @Test
    public void aNewAwdldUnpackedMakesTheReplacementDueUntilItIsDone() throws Exception {
        File files = Files.createTempDirectory("opairdrop-refresh").toFile();
        WifiCountryApplyTest.TestContext ctx = new WifiCountryApplyTest.TestContext(files);
        assertFalse(DaemonRefresh.pending(ctx));
        // The script and the pack descriptions alone: the daemon's image is still the packaged one.
        assertFalse(DaemonRefresh.noteUnpacked(ctx, Arrays.asList("awdl-stack.sh", "packs.tsv")));
        assertFalse(DaemonRefresh.noteUnpacked(ctx, Collections.emptyList()));
        assertFalse(DaemonRefresh.pending(ctx));
        assertTrue(DaemonRefresh.noteUnpacked(ctx, Arrays.asList("awdl-stack.sh", "awdld")));
        assertTrue(DaemonRefresh.pending(ctx));
        DaemonRefresh.clear(ctx);
        assertFalse(DaemonRefresh.pending(ctx));
        files.delete();
    }

    /** Asleep with no transfer and no driver operation: now. Anything else: the next sleep. */
    @Test
    public void aRefreshRunsAsleepOnlyWhenNothingIsUnderWay() {
        assertTrue(DaemonRefresh.refreshAsleepNow(true, true, false, false));
        assertFalse(DaemonRefresh.refreshAsleepNow(false, true, false, false));
        assertFalse(DaemonRefresh.refreshAsleepNow(true, false, false, false));
        assertFalse(DaemonRefresh.refreshAsleepNow(true, true, true, false));
        assertFalse(DaemonRefresh.refreshAsleepNow(true, true, false, true));
        assertFalse(DaemonRefresh.done(null));
        assertFalse(DaemonRefresh.done(Collections.singletonList("DAEMON_STALE pid=1 (running a, packaged b) and the"
                + " stack is awake: replaced at the next sleep")));
    }
}
