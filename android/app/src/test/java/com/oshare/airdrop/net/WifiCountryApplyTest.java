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
 * The country code, read only, driven end to end: {@link WifiCountry}'s calls, {@link
 * DriverSetup#country}, {@code su} (a fake that runs the command), and the real {@code
 * tools/awdl-stack.sh} entered as the app enters it ({@code country status|clear}, not sourced),
 * on a fake phone whose {@code cmd wifi} and {@code iw} behave like the framework and the driver.
 * Setting a code is not part of this app (a matter of the phone's Wi-Fi configuration): what is left is the status the
 * page shows, and the one-time cleanup after a test build that could set one.
 */
public class WifiCountryApplyTest {

    private File root;
    private File files;
    private TestContext ctx;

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
        // The driver: 149 disabled under JP, 6 GHz enabled under US.
        write(new File(bin, "iw"), "#!/bin/sh\ncase \"$*\" in\n"
                + "  'dev wlan0 info') printf 'Interface wlan0\\n\\ttype managed\\n\\twiphy 0\\n' ;;\n"
                + "  'reg get') c=$(cat '" + r + "/drv'); printf 'global\\ncountry %s: DFS-FCC\\n\\nphy#0 (self-managed)\\ncountry %s: DFS-FCC\\n' $c $c ;;\n"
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
        ctx = new TestContext(files);
    }

    @After
    public void tearDown() throws Exception {
        if (root == null) {
            return;
        }
        Su.resetSuCache();
        rootKnown(false, false);
        L10n.clearOverride();
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
            walk.sorted(Comparator.reverseOrder()).map(java.nio.file.Path::toFile).forEach(File::delete);
        }
    }

    /** The record a test build kept when it set {@code cc} in this boot (the script's country-forced). */
    private void testBuildSet(String cc) throws Exception {
        String boot = new String(Files.readAllBytes(new File("/proc/sys/kernel/random/boot_id").toPath()),
                StandardCharsets.UTF_8).trim();
        write(new File(dir(files, "kernel/state"), "country-forced"), boot + " " + cc + "\n");
        write(new File(root, "fw"), cc + "\n");
        write(new File(root, "drv"), cc + "\n");
    }

    /**
     * A test build set US in this boot and stored the choice: the first start of this build
     * clears it once -- the framework's override goes, the record goes -- and forgets the choice;
     * a second start runs nothing.
     */
    @Test
    public void aTestBuildsCodeIsClearedOnceAndTheChoiceForgotten() throws Exception {
        testBuildSet("US");
        ctx.prefs.edit().putString("wifi.country", "US").putBoolean("wifi.country.confirmed", true).apply();
        assertTrue(WifiCountry.forgetTestBuildChoice(ctx));
        assertTrue(cmdLog(), cmdLog().contains("cmd wifi force-country-code disabled"));
        assertEquals("CN", read(new File(root, "fw")));
        assertFalse(new File(files, "kernel/state/country-forced").exists());
        for (String key : WifiCountry.TEST_BUILD_KEYS) {
            assertFalse(key, ctx.prefs.contains(key));
        }
        assertEquals("cleared", WifiCountry.readCurrent(ctx).step);
        String before = cmdLog();
        assertFalse(WifiCountry.forgetTestBuildChoice(ctx));
        assertEquals(before, cmdLog());
    }

    /**
     * A choice stored, but the code on the phone is not one this app set (the phone's own configuration's, or
     * ours from an earlier boot): nothing is cleared, and the choice is forgotten all the same.
     */
    @Test
    public void aCodeThisAppDidNotSetIsNeverCleared() throws Exception {
        write(new File(root, "fw"), "US\n");
        write(new File(root, "drv"), "US\n");
        ctx.prefs.edit().putString("wifi.country", "US").apply();
        assertTrue(WifiCountry.forgetTestBuildChoice(ctx));
        assertFalse(cmdLog(), cmdLog().contains("force-country-code disabled"));
        assertEquals("US", read(new File(root, "fw")));
        assertEquals("clear-not-ours", WifiCountry.readCurrent(ctx).step);
        assertFalse(ctx.prefs.contains("wifi.country"));
        // No choice stored at all: not even su.
        File log = new File(root, "cmd.log");
        assertTrue(log.delete());
        assertFalse(WifiCountry.forgetTestBuildChoice(ctx));
        assertFalse(log.exists());
        // The test build set US in this boot, then something else forced JP: the record is
        // ours, the code in effect is not -- nothing cleared, JP stays, the record goes.
        testBuildSet("US");
        write(new File(root, "fw"), "JP\n");
        write(new File(root, "drv"), "JP\n");
        ctx.prefs.edit().putString("wifi.country", "US").apply();
        assertTrue(WifiCountry.forgetTestBuildChoice(ctx));
        assertFalse(cmdLog(), cmdLog().contains("force-country-code disabled"));
        assertEquals("JP", read(new File(root, "fw")));
        assertEquals("clear-not-ours", WifiCountry.readCurrent(ctx).step);
        assertFalse(new File(files, "kernel/state/country-forced").exists());
    }

    /** Root denied at that one start: the choice is forgotten anyway (a reboot clears the framework's override). */
    @Test
    public void rootDeniedStillForgetsTheChoice() throws Exception {
        testBuildSet("US");
        ctx.prefs.edit().putBoolean("wifi.country.clear_owed", true).apply();
        write(new File(root, "deny"), "");
        assertTrue(WifiCountry.forgetTestBuildChoice(ctx));
        assertFalse(ctx.prefs.contains("wifi.country.clear_owed"));
        assertEquals("US", read(new File(root, "fw")));
    }

    /**
     * The page's status, read when it is shown: whatever set the code (the system, another
     * module), the line says whether AirDrop's channel 149 is usable -- plainly when it is not.
     * Read again only once it is a minute old.
     */
    /** What RootInfo's probe found, as the home page leaves it. */
    private static void rootKnown(boolean checked, boolean granted) throws Exception {
        java.lang.reflect.Field cached = RootInfo.class.getDeclaredField("cached");
        cached.setAccessible(true);
        cached.set(null, new RootInfo.Snapshot(checked, granted, "", ""));
    }

    /**
     * Opening the page reads through su only once root is known to be granted: not before the
     * probe has answered, not when it said no -- the root manager's prompt is not raised for a
     * page. A read that gives no status says so instead of "Reading…".
     */
    @Test
    public void thePageReadsThroughSuOnlyWithRootGranted() throws Exception {
        java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        rootKnown(false, false);
        WifiCountry.refreshIfStale(ctx, read::countDown);
        rootKnown(true, false);
        WifiCountry.refreshIfStale(ctx, read::countDown);
        assertFalse(read.await(1, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(new File(root, "cmd.log").exists());
        assertTrue(WifiCountry.pageLine(null, true, false, "").contains("Without root access"));
        // Granted, but su refuses this time: said, not "Reading…".
        rootKnown(true, true);
        write(new File(root, "deny"), "");
        WifiCountry.refreshIfStale(ctx, read::countDown);
        assertTrue(read.await(20, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(WifiCountry.unreadable().isEmpty());
        String line = WifiCountry.pageLine(WifiCountry.readCurrent(ctx), true, true, WifiCountry.unreadable());
        assertTrue(line, line.startsWith("Could not read the country code: "));
    }

    @Test
    public void thePageReadsTheStatusAndSaysWhenAirDropsChannelIsNotUsable() throws Exception {
        rootKnown(true, true);
        write(new File(root, "fw"), "JP\n");
        write(new File(root, "drv"), "JP\n");
        java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        WifiCountry.refreshIfStale(ctx, read::countDown);
        assertTrue(read.await(20, java.util.concurrent.TimeUnit.SECONDS));
        WifiCountry.Status st = WifiCountry.readCurrent(ctx);
        assertEquals("JP", st.effective);
        assertFalse(st.airdropChannelUsable());
        assertEquals("Country JP: AirDrop's channel 149 (5745 MHz) is disabled under this code, so AirDrop cannot work",
                st.sentence());
        // Fresh: not read again.
        java.util.concurrent.CountDownLatch again = new java.util.concurrent.CountDownLatch(1);
        WifiCountry.refreshIfStale(ctx, again::countDown);
        assertFalse(again.await(1, java.util.concurrent.TimeUnit.SECONDS));
        // `country set` is not this stack's any more: refused, nothing changed.
        DriverSetup.Result r = DriverSetup.country(ctx, "set US");
        assertEquals(2, r.code());
        assertTrue(String.join("\n", r.lines()), String.join("\n", r.lines()).contains("COUNTRY_SET_NOT_HERE"));
        assertEquals("JP", read(new File(root, "fw")));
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
