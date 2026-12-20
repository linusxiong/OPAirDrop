package com.oshare.airdrop.net;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parsers for `iw` output, kept free of Android classes so they run in JVM tests.
 *
 * <p>Wi-Fi 7 MLO: on the OnePlus 15T, `iw dev wlan0 info` prints `ssid` but no `channel` line
 * while associated (measured 2026-12-14). `iw dev wlan0 link` still prints `freq:`.
 */
final class IwOutput {
    private static final Pattern LINK_FREQ = Pattern.compile("freq:\\s*(\\d{4})");
    private static final Pattern CHANNEL_FREQ = Pattern.compile("\\((\\d{4})\\s*MHz\\)");

    private IwOutput() {}

    /** `iw dev <if> info` says associated (ssid present) but carries no channel line. */
    static boolean associatedWithoutChannel(String infoOutput) {
        return infoOutput != null && infoOutput.contains("\tssid ")
                && !infoOutput.contains("channel");
    }

    /**
     * Frequency from `iw dev <if> link`; 0 when not connected or unparsable. With MLO it can name
     * one `freq:` per link; the one that counts is {@link StaBand#pickLink}'s, not the first.
     */
    static int linkFreq(String linkOutput) {
        if (linkOutput == null || !linkOutput.contains("Connected to")) {
            return 0;
        }
        Matcher m = LINK_FREQ.matcher(linkOutput);
        java.util.List<Integer> found = new java.util.ArrayList<>();
        while (m.find()) {
            try {
                found.add(Integer.parseInt(m.group(1)));
            } catch (NumberFormatException ignored) {
                // not a frequency
            }
        }
        if (found.isEmpty()) {
            return 0;
        }
        int[] mhz = new int[found.size()];
        for (int i = 0; i < mhz.length; i++) {
            mhz[i] = found.get(i);
        }
        return mhz[StaBand.pickLink(mhz, null)];
    }

    /**
     * A station channel that is a third one next to a 2.4 GHz hotspot and AWDL's 149: 5 GHz other
     * than 5745, or 6 GHz. The hotspot rules' question (CoexArbiter, HotspotState), not the
     * time-sharing one ({@link StaBand#timeShares}, where 6 GHz does not count).
     */
    static boolean anotherBand(int mhz) {
        return mhz >= 5180 && mhz != 5745;
    }

    /**
     * {apFreq, staFreq} from `iw dev`: the first AP channel; and of the station's channels -- one
     * per link under Wi-Fi 7 MLO, in whatever order iw prints them (5180 + 6455 on the 15T) -- the
     * first that time-shares with AWDL ({@link StaBand#timeShares}), else the first on
     * {@link #anotherBand} (6 GHz), else the first one. 0 for none.
     */
    static int[] radioFreqs(String iwDev) {
        int ap = 0;
        int sta = 0;
        int staOther = 0;
        int staShares = 0;
        String type = "";
        if (iwDev != null) {
            for (String line : iwDev.split("\n")) {
                String t = line.trim();
                if (t.startsWith("Interface ")) {
                    type = "";
                } else if (t.startsWith("type ")) {
                    type = t.substring(5).trim();
                } else if (t.startsWith("channel ")) {
                    Matcher m = CHANNEL_FREQ.matcher(t);
                    if (!m.find()) {
                        continue;
                    }
                    int f = Integer.parseInt(m.group(1));
                    if ("AP".equals(type) && ap == 0) {
                        ap = f;
                    } else if ("managed".equals(type)) {
                        if (sta == 0) {
                            sta = f;
                        }
                        if (staOther == 0 && anotherBand(f)) {
                            staOther = f;
                        }
                        if (staShares == 0 && StaBand.timeShares(f)) {
                            staShares = f;
                        }
                    }
                }
            }
        }
        return new int[] {ap, staShares != 0 ? staShares : staOther != 0 ? staOther : sta};
    }
}
