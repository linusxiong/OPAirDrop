package com.oshare.airdrop.net;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * What a test build of this app left behind for a setting this app no longer has: enabling the
 * 6 GHz band is configuration (the Wi-Fi ini), not driver work, and lives in a separate module.
 * Its choice and its files are removed once, at the app's start; the script removes the copies
 * only root can (its state, the boot module's payload).
 */
public final class StaleSettings {

    static final String PREFERENCES = "opairdrop";
    /** The 6 GHz setting's keys and files. */
    static final String[] BAND_KEYS = {"wifi.band6", "wifi.band6.confirmed"};
    static final String[] BAND_FILES = {"wifi-band-6ghz", "band-state"};

    private StaleSettings() {
    }

    /** Off the main thread; no su. */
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
    }
}
