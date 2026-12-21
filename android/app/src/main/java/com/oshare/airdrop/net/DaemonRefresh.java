package com.oshare.airdrop.net;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collection;
import java.util.List;

/**
 * A daemon left running the previous build after an app update.
 *
 * <p>An update replaces {@code files/kernel/awdld} (the unpack deletes the old file and writes a
 * new one), and the {@code awdld} that was running goes on running the old image -- every zero-su
 * wake and sleep goes through it, and nothing restarted it but a person's uninstall and install
 * or a reboot (device phase 5: a daemon of the previous build ran the new script for a whole
 * session). So once an unpack has written a new {@code awdld}, the daemon is replaced at the first
 * safe moment ({@link AwdlPower}):
 * <ul>
 *   <li>asleep, with no transfer: the script's {@code daemon-refresh} stops it if it is not the
 *       packaged binary (it compares the running image with the file), and the next wake -- the
 *       su one, since no daemon answers -- starts the packaged one;</li>
 *   <li>awake: the next sleep goes through su, whose {@code sleep} stops the daemon.</li>
 * </ul>
 * The flag survives the app's process (an update kills it; the daemon, root's, lives on).
 */
public final class DaemonRefresh {

    private static final String PREFS = "daemon_refresh";
    private static final String KEY_PENDING = "pending";

    /** The script's words for a refresh that is done: replaced, already current, or none running. */
    static final String[] DONE = {"DAEMON_REFRESHED ", "DAEMON_CURRENT ", "DAEMON_REFRESH_NONE "};

    private DaemonRefresh() {
    }

    public static boolean pending(Context context) {
        return prefs(context).getBoolean(KEY_PENDING, false);
    }

    static void clear(Context context) {
        prefs(context).edit().putBoolean(KEY_PENDING, false).apply();
    }

    /** After an unpack: {@code written} the files it wrote. A new {@code awdld} makes a refresh due. */
    static boolean noteUnpacked(Context context, Collection<String> written) {
        if (written == null || !written.contains("awdld")) {
            return false;
        }
        prefs(context).edit().putBoolean(KEY_PENDING, true).apply();
        return true;
    }

    /** Whether the script's answer says the daemon is the packaged one now (or there is none). */
    static boolean done(List<String> lines) {
        if (lines == null) {
            return false;
        }
        for (String line : lines) {
            for (String word : DONE) {
                if (line != null && line.startsWith(word)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether to refresh now, asleep: a refresh is due, the stack sleeps, nothing is being sent or
     * received, and no driver operation is running. Awake, the next sleep does it instead.
     */
    static boolean refreshAsleepNow(boolean pending, boolean sleeping, boolean transferBusy, boolean driverBusy) {
        return pending && sleeping && !transferBusy && !driverBusy;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
