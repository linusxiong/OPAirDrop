package com.oshare.airdrop.net;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * What a test build of this app left behind for settings this app no longer has: enabling the
 * 6 GHz band and setting a country code are not part of this app: they are a matter of the phone's
 * Wi-Fi configuration (the Wi-Fi ini, a framework command), not driver work. Removed once, at the app's start: the 6 GHz
 * choice and its files (the script removes the copies only root can: its state, the boot module's
 * payload), and a stored country choice, after clearing a code that build set in this boot
 * (WifiCountry.forgetTestBuildChoice).
 */
public final class StaleSettings {

    static final String PREFERENCES = "opairdrop";
    /** The 6 GHz setting's keys and files. */
    static final String[] BAND_KEYS = {"wifi.band6", "wifi.band6.confirmed"};
    static final String[] BAND_FILES = {"wifi-band-6ghz", "band-state"};

    private StaleSettings() {
    }

    /**
     * Off the main thread. Runs su only when a test build's country choice is stored -- its one
     * `country clear` ({@link WifiCountry#forgetTestBuildChoice}); otherwise none. The app's start
     * calls it after the runtime files are refreshed, in the same task.
     */
    public static void forget(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        SharedPreferences.Editor edit = null;
        for (String key : BAND_KEYS) {
            if (prefs.contains(key)) {
                edit = (edit == null ? prefs.edit() : edit).remove(key);
            }
        }
        if (edit != null) {
            edit.apply();
        }
        for (String name : BAND_FILES) {
            //noinspection ResultOfMethodCallIgnored
            new File(app.getFilesDir(), name).delete();
        }
        WifiCountry.forgetTestBuildChoice(app);
    }
}
