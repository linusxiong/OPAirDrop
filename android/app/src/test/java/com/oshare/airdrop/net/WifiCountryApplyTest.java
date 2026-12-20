package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.oshare.airdrop.L10n;

import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * {@link WifiCountry#choose}, driven end to end: the page's call, {@link DriverSetup#country},
 * {@code su} (a fake that runs the command), and the real {@code tools/awdl-stack.sh} entered as
 * the app enters it ({@code country set <CC>}, not sourced), on a fake phone whose {@code cmd
 * wifi} and {@code iw} behave like the framework and the driver. What comes back goes through
 * DriverSetup's root and busy checks into the stored choice -- the path that read every non-zero
 * answer of {@code country} as "root denied".
 */
public class WifiCountryApplyTest {

    private File root;
    private File files;
    private File lock;
    private TestContext ctx;
    private Process holder;
    private long unitBefore;

    @Before
    public void setUp() throws Exception {
        // The script, run for real, reads this boot's id from /proc.
        assumeTrue("needs a Linux boot id", new File("/proc/sys/kernel/random/boot_id").isFile());
        L10n.setOverride(L10n.Lang.EN);
        root = Files.createTempDirectory("opairdrop-country").toFile();
        files = dir(root, "files");
        File kernel = dir(files, "kernel");
        File script = new File(System.getProperty("user.dir"), "../../tools/awdl-stack.sh").getCanonicalFile();
        assertTrue(script.getPath(), script.isFile());
        Files.copy(script.toPath(), new File(kernel, "awdl-stack.sh").toPath());
        lock = new File(kernel, "state/stack.lock");
        File bin = dir(root, "bin");
        String r = root.getPath();
        String shell = BootModuleManagerTest.shell();
        write(new File(bin, "sh"), "#!/bin/sh\nexec '" + ("sh".equals(shell) ? "/bin/sh" : shell) + "' \"$@\"\n");
        write(new File(bin, "id"), "#!/bin/sh\necho 0\n");
        write(new File(bin, "getprop"), "#!/bin/sh\nexit 0\n");
        write(new File(bin, "sleep"), "#!/bin/sh\nexit 0\n");
        // The framework: its country in fw, pushed to the driver (drv) as Wi-Fi is on.
        write(new File(root, "fw"), "CN\n");
        write(new File(root, "drv"), "CN\n");
        write(new File(bin, "cmd"), "#!/bin/sh\necho \"cmd $*\" >> '" + r + "/cmd.log'\n"
                + "[ \"$1\" = wifi ] || exit 0\n"
                + "case \"$2 $3\" in\n"
                + "  'force-country-code enabled')\n"
                + "    if [ -f '" + r + "/refuse-output' ]; then cat '" + r + "/refuse-output'; exit 255; fi\n"
                + "    echo \"$4\" > '" + r + "/fw' ;;\n"
                + "  'force-country-code disabled') echo CN > '" + r + "/fw' ;;\n"
                + "  'get-country-code'*) echo \"Wifi Country Code = $(cat '" + r + "/fw')\"; exit 0 ;;\n"
                + "  *) exit 0 ;;\n"
                + "esac\n"
                + "cp '" + r + "/fw' '" + r + "/drv'\nexit 0\n");
        // The driver: 149 disabled under JP, 6 GHz enabled under US. With take-lock present, the
        // first `iw reg get` (the wait for the driver, outside the script's lock) hands the stack
        // lock to the holder process: another stack operation began meanwhile.
        write(new File(bin, "iw"), "#!/bin/sh\ncase \"$*\" in\n"
                + "  'dev wlan0 info') printf 'Interface wlan0\\n\\ttype managed\\n\\twiphy 0\\n' ;;\n"
                + "  'reg get')\n"
                + "    if [ -f '" + r + "/take-lock' ]; then rm -f '" + r + "/take-lock'\n"
                + "      mkdir '" + lock + "' && echo \"$(cat '" + r + "/holder') wake\" > '" + lock + "/pid'; fi\n"
                + "    c=$(cat '" + r + "/drv'); printf 'global\\ncountry %s: DFS-FCC\\n\\nphy#0 (self-managed)\\ncountry %s: DFS-FCC\\n' $c $c ;;\n"
                + "  'phy#0 info') c=$(cat '" + r + "/drv')\n"
                + "    printf '\\t\\t\\t* 5180.0 MHz [36] (24.0 dBm)\\n'\n"
                + "    if [ \"$c\" = JP ]; then printf '\\t\\t\\t* 5745.0 MHz [149] (disabled)\\n'; else printf '\\t\\t\\t* 5745.0 MHz [149] (30.0 dBm)\\n'; fi\n"
                + "    if [ \"$c\" = US ]; then printf '\\t\\t\\t* 5955.0 MHz [1] (24.0 dBm) (no IR)\\n\\t\\t\\t* 5975.0 MHz [5] (24.0 dBm)\\n';"
                + " else printf '\\t\\t\\t* 5955.0 MHz [1] (disabled)\\n'; fi ;;\n"
                + "esac\nexit 0\n");
        // su -c <command>, with the fakes first in PATH; `deny` is a root manager saying no.
        File su = new File(bin, "su");
        write(su, "#!/bin/sh\n[ \"$1\" = -c ] || exit 1\n"
                + "if [ -f '" + r + "/deny' ]; then echo 'Permission denied'; exit 1; fi\n"
                + "PATH='" + bin + "':$PATH; export PATH\nexec /bin/sh -c \"$2\"\n");
        java.lang.reflect.Field cached = Su.class.getDeclaredField("cachedSuBin");
        cached.setAccessible(true);
        cached.set(null, su.getPath());
        unitBefore = WifiCountry.busyRetryUnitMs;
        WifiCountry.busyRetryUnitMs = 100L;
        ctx = new TestContext(files);
    }

    @After
    public void tearDown() throws Exception {
        if (root == null) {
            return;
        }
        releaseLock();
        WifiCountry.busyRetryUnitMs = unitBefore;
        Su.resetSuCache();
        L10n.clearOverride();
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
            walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
        }
    }

    /** rc 31: the script undid the code; the choice goes back to the system's, and no re-apply sets it again. */
    @Test
    public void aCodeThatDisablesAirDropsChannelIsUndoneAndForgotten() throws Exception {
        WifiCountry.Outcome o = WifiCountry.choose(ctx, "jp");
        assertEquals(cmdLog(), WifiCountry.REFUSED_AWDL_CHANNEL_RC, o.code);
        assertEquals("", o.refused);
        assertEquals("refused-awdl-channel", o.status.step);
        assertTrue(o.status.sentence("JP"), o.status.sentence("JP").startsWith("AirDrop's channel 149"));
        assertEquals("", WifiCountry.chosen(ctx));
        assertFalse(ctx.prefs.getBoolean(WifiCountry.KEY_CLEAR_OWED, true));
        assertEquals("", WifiCountry.lastProblem(ctx));
        assertEquals("CN", read(new File(root, "fw")));
        String log = cmdLog();
        assertTrue(log, log.indexOf("force-country-code enabled JP") < log.indexOf("force-country-code disabled"));
        // An app start, a driver boot or stop: nothing sets it again.
        WifiCountry.reapplySoon(ctx, "app start");
        WifiCountry.reapplySoon(ctx, "driver boot rc=0", true);
        assertEquals(log, cmdLog());
    }

    /** rc 30: the framework said no; nothing changed, the choice stays, and it is not called a root problem. */
    @Test
    public void aFrameworkThatRefusesIsTheScriptsAnswer() throws Exception {
        write(new File(root, "refuse-output"), "Unknown command: force-country-code\n");
        WifiCountry.Outcome o = WifiCountry.choose(ctx, "US");
        assertEquals(cmdLog(), 30, o.code);
        assertEquals("", o.refused);
        assertEquals("framework-refused", o.status.step);
        assertTrue(o.status.sentence("US"), o.status.sentence("US").startsWith("The system refused"));
        assertEquals("US", WifiCountry.chosen(ctx));
        assertEquals("", WifiCountry.lastProblem(ctx));
        assertEquals("CN", read(new File(root, "fw")));
    }

    /** rc 23 at the change: nothing asked of the framework, said as busy, and the same apply runs again. */
    @Test
    public void aBusyStackIsAnsweredAndTheChoiceAppliedOnceItIsFree() throws Exception {
        holdLock();
        WifiCountry.Outcome o = WifiCountry.choose(ctx, "US");
        assertEquals(DriverSetup.STACK_BUSY_RC, o.code);
        assertTrue(o.refused, o.refused.contains("driver is being installed"));
        assertEquals("", WifiCountry.lastProblem(ctx));
        assertEquals("US", WifiCountry.chosen(ctx));
        assertFalse(cmdLog(), cmdLog().contains("force-country-code"));
        releaseLock();
        assertTrue("the retry set US: " + cmdLog(), waitFor(() -> "US".equals(read(new File(root, "drv")))));
        assertTrue(cmdLog(), cmdLog().contains("cmd wifi force-country-code enabled US"));
        assertEquals("US", WifiCountry.chosen(ctx));
    }

    /**
     * rc 23 at `undo-pending`: the code was set, it disables 5745, and the lock was taken before it
     * could be undone. The retry undoes it (31) and the choice follows the system again.
     */
    @Test
    public void anUndoTheLockPostponedIsMadeByTheRetry() throws Exception {
        holder = new ProcessBuilder("/bin/sh", "-c", "/bin/sleep 60; :", "awdl-stack.sh").start();
        write(new File(root, "holder"), holder.pid() + "\n");
        write(new File(root, "take-lock"), "");
        WifiCountry.Outcome o = WifiCountry.choose(ctx, "JP");
        assertEquals(cmdLog(), DriverSetup.STACK_BUSY_RC, o.code);
        assertEquals("undo-pending", o.status.step);
        assertEquals("disabled", o.status.awdl5745);
        assertEquals("JP", read(new File(root, "fw")));
        assertEquals("", WifiCountry.lastProblem(ctx));
        releaseLock();
        assertTrue("the retry undid JP: " + cmdLog(), waitFor(() -> WifiCountry.chosen(ctx).isEmpty()));
        assertEquals("CN", read(new File(root, "fw")));
        assertTrue(cmdLog(), cmdLog().contains("cmd wifi force-country-code disabled"));
    }

    /** A root manager that says no is still that: the script never ran, and the page says why. */
    @Test
    public void rootDeniedIsStillRootDenied() throws Exception {
        write(new File(root, "deny"), "");
        WifiCountry.Outcome o = WifiCountry.choose(ctx, "US");
        assertTrue(o.refused, o.refused.startsWith("Root permission denied or expired"));
        assertEquals(o.refused, WifiCountry.lastProblem(ctx));
        assertEquals("US", WifiCountry.chosen(ctx));
        assertFalse(new File(root, "cmd.log").exists());
    }

    @Test
    public void busyRetriesBackOffAndStop() {
        assertEquals(3_000L, WifiCountry.busyRetryDelayMs(1, 3_000L));
        assertEquals(24_000L, WifiCountry.busyRetryDelayMs(4, 3_000L));
        assertEquals(30_000L, WifiCountry.busyRetryDelayMs(WifiCountry.BUSY_TRIES_MAX, 3_000L));
    }

    // ------------------------------------------------------------------ fixtures

    /** Another stack operation holds the lock: a live process whose command line names the script. */
    private void holdLock() throws IOException {
        holder = new ProcessBuilder("/bin/sh", "-c", "/bin/sleep 60; :", "awdl-stack.sh").start();
        assertTrue(lock.mkdirs());
        write(new File(lock, "pid"), holder.pid() + " wake\n");
    }

    /** The holder is gone; the script takes its lock over as a stale one. */
    private void releaseLock() throws InterruptedException {
        if (holder != null) {
            holder.destroy();
            holder.waitFor();
            holder = null;
        }
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    private static boolean waitFor(Check check) throws Exception {
        for (int i = 0; i < 300; i++) {
            if (check.ok()) {
                return true;
            }
            Thread.sleep(50L);
        }
        return check.ok();
    }

    private String cmdLog() throws IOException {
        File f = new File(root, "cmd.log");
        return f.isFile() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
    }

    private static File dir(File parent, String name) {
        File d = new File(parent, name);
        assertTrue(d.isDirectory() || d.mkdirs());
        return d;
    }

    private static void write(File f, String text) throws IOException {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        assertTrue(f.setExecutable(true));
    }

    /** The app's context as far as the country code uses it: its files directory and its preferences. */
    static final class TestContext extends ContextWrapper {
        final File files;
        final MapPrefs prefs = new MapPrefs();

        TestContext(File files) {
            super(null);
            this.files = files;
        }

        @Override
        public android.content.Context getApplicationContext() {
            return this;
        }

        @Override
        public File getFilesDir() {
            return files;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return prefs;
        }

        @Override
        public android.content.res.AssetManager getAssets() {
            // No APK: the payload is what files/kernel already holds, as after an unpack.
            throw new android.content.res.Resources.NotFoundException("no assets off the phone");
        }
    }

    /** SharedPreferences in a map; apply() and commit() both write at once. */
    static final class MapPrefs implements SharedPreferences {
        final Map<String, Object> values = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public Map<String, ?> getAll() {
            return new HashMap<>(values);
        }

        @Override
        public String getString(String key, String def) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : def;
        }

        @SuppressWarnings("unchecked")
        @Override
        public Set<String> getStringSet(String key, Set<String> def) {
            Object v = values.get(key);
            return v instanceof Set ? (Set<String>) v : def;
        }

        @Override
        public int getInt(String key, int def) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : def;
        }

        @Override
        public long getLong(String key, long def) {
            Object v = values.get(key);
            return v instanceof Long ? (Long) v : def;
        }

        @Override
        public float getFloat(String key, float def) {
            Object v = values.get(key);
            return v instanceof Float ? (Float) v : def;
        }

        @Override
        public boolean getBoolean(String key, boolean def) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : def;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new MapEditor();
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {
        }

        final class MapEditor implements Editor {
            private final Map<String, Object> put = new HashMap<>();
            private final java.util.List<String> gone = new java.util.ArrayList<>();
            private boolean clear;

            @Override
            public Editor putString(String key, String value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor putStringSet(String key, Set<String> value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor putInt(String key, int value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor putLong(String key, long value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor putFloat(String key, float value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor putBoolean(String key, boolean value) {
                put.put(key, value);
                return this;
            }

            @Override
            public Editor remove(String key) {
                gone.add(key);
                return this;
            }

            @Override
            public Editor clear() {
                clear = true;
                return this;
            }

            @Override
            public boolean commit() {
                apply();
                return true;
            }

            @Override
            public void apply() {
                if (clear) {
                    values.clear();
                }
                for (String k : gone) {
                    values.remove(k);
                }
                for (Map.Entry<String, Object> e : put.entrySet()) {
                    if (e.getValue() == null) {
                        values.remove(e.getKey());
                    } else {
                        values.put(e.getKey(), e.getValue());
                    }
                }
            }
        }
    }
}
