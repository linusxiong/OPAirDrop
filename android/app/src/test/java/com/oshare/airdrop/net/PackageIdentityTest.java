package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.BuildConfig;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The installed package name and the boot-module id are written in more than one language:
 * build.gradle (applicationId), tools/awdl-stack.sh (APP=, BOOT_MODULE_ID=) and Java
 * (BootModuleManager.MODULE_ID). They must agree, or the stack script looks in another app's
 * data directory and the app manages a module the script does not read.
 */
public class PackageIdentityTest {

    /** Gradle runs unit tests from android/app; the script lives at the repo root. */
    private static String stackScript() throws IOException {
        File f = new File("../../tools/awdl-stack.sh");
        assertTrue("stack script not found from " + new File(".").getAbsolutePath(), f.isFile());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String shellAssignment(String script, String name) {
        Matcher m = Pattern.compile("(?m)^" + name + "=([A-Za-z0-9._]+)\\s*$").matcher(script);
        assertTrue(name + "= not found in awdl-stack.sh", m.find());
        return m.group(1);
    }

    @Test
    public void stackScriptUsesTheInstalledPackage() throws IOException {
        assertEquals(BuildConfig.APPLICATION_ID, shellAssignment(stackScript(), "APP"));
    }

    @Test
    public void stackScriptReadsTheModuleTheAppManages() throws IOException {
        assertEquals(BootModuleManager.MODULE_ID, shellAssignment(stackScript(), "BOOT_MODULE_ID"));
    }

    @Test
    public void componentClassesStayInTheJavaNamespace() throws IOException {
        // Components keep their com.oshare.airdrop.* class names whatever the package is called.
        assertEquals("com.oshare.airdrop", shellAssignment(stackScript(), "APP_CLASSES"));
    }

    @Test
    public void legacyCleanupNeverTargetsThisApp() {
        assertTrue(!BootModuleManager.LEGACY_PACKAGE.equals(BuildConfig.APPLICATION_ID));
        assertTrue(!BootModuleManager.LEGACY_MODULE_DIR.endsWith("/" + BootModuleManager.MODULE_ID));
    }
}
