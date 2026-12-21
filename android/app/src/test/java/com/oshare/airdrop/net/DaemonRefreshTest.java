package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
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

    /**
     * The runtime files are written atomically: through a temp name and a rename over the old
     * file, so a shell that opened the old script keeps reading the old one whole, the new one is
     * there whole or not at all, and a write that fails leaves the old file and no temp behind.
     */
    @Test
    public void aRuntimeFileIsReplacedWholeOrNotAtAll() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("opairdrop-atomic").toFile();
        try {
            java.io.File target = new java.io.File(dir, "awdl-stack.sh");
            java.nio.file.Files.write(target.toPath(), "old script\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (java.io.InputStream reader = new java.io.FileInputStream(target)) {
                DriverSetup.writeAtomically(() -> new java.io.ByteArrayInputStream(
                        "new script\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)), target, true);
                assertEquals("old script\n", new String(reader.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            assertEquals("new script\n", new String(java.nio.file.Files.readAllBytes(target.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(target.canExecute());
            // A source that fails half-way: the file stays as it was, no temp is left.
            try {
                DriverSetup.writeAtomically(() -> new java.io.InputStream() {
                    private int n;

                    @Override
                    public int read() throws java.io.IOException {
                        if (n++ < 4) {
                            return 'x';
                        }
                        throw new java.io.IOException("asset gone");
                    }
                }, target, true);
                org.junit.Assert.fail("the failed write should throw");
            } catch (java.io.IOException expected) {
                // as the asset manager would
            }
            assertEquals("new script\n", new String(java.nio.file.Files.readAllBytes(target.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(1, dir.list().length);
        } finally {
            for (java.io.File f : dir.listFiles()) {
                f.delete();
            }
            dir.delete();
        }
    }
}
