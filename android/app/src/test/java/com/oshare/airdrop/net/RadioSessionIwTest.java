package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM：STA 频率解析，含 Wi-Fi 7 MLO（`iw dev wlan0 info` 无 channel 行）的情况。 */
public class RadioSessionIwTest {

    private static final String MLO_INFO = "Interface wlan0\n\tifindex 148\n\twdev 0x2300000001\n"
            + "\taddr 02:00:00:00:00:01\n\tssid ExampleAP\n\ttype managed\n\twiphy 35\n"
            + "\ttxpower 23.00 dBm\n";

    @Test
    public void mloInfoWithoutChannelIsAssociated() {
        assertTrue(IwOutput.associatedWithoutChannel(MLO_INFO));
    }

    @Test
    public void legacyOrUnassociatedInfoIsNotFlagged() {
        assertFalse(IwOutput.associatedWithoutChannel(
                "Interface wlan0\n\tssid Home\n\tchannel 36 (5180 MHz), width: 160 MHz\n"));
        assertFalse(IwOutput.associatedWithoutChannel(
                "Interface wlan0\n\tifindex 28\n\ttype managed\n"));
        assertFalse(IwOutput.associatedWithoutChannel(null));
    }

    /**
     * The station's `iw dev wlan0 link` in the shapes phones print it -- the 15T one `Connected to`
     * block per MLO link -- from tools/testdata/iw-link-cases.txt, which the script's and awdld's
     * tests read too: the link that counts is the one the case names (5180 for the 15T's 5180 +
     * 6455 station).
     */
    @Test
    public void everyShapeOfIwLinkPicksTheLinkThatCounts() throws Exception {
        java.io.File testdata = new java.io.File(System.getProperty("user.dir"), "../../tools/testdata");
        int n = 0;
        for (String line : java.nio.file.Files.readAllLines(new java.io.File(testdata, "iw-link-cases.txt").toPath())) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            String file = l.substring(0, l.indexOf("->")).trim();
            int want = Integer.parseInt(l.replaceAll(".* pick=(\\d+).*", "$1"));
            String output = new String(java.nio.file.Files.readAllBytes(new java.io.File(testdata, file).toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(file, want, IwOutput.linkFreq(output));
            n++;
        }
        assertTrue(n >= 5);
    }

    @Test
    public void linkFreqParsesConnectedOutput() {
        assertEquals(5180, IwOutput.linkFreq(
                "Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: ExampleAP\n\tfreq: 5180\n"));
        assertEquals(5745, IwOutput.linkFreq("Connected to aa:bb:cc:dd:ee:ff (on wlan0)\n\tfreq: 5745.0\n"));
    }

    /** iw's per-link lines under MLO (report B's two links: 2.4 GHz first, then ch44 160 MHz). */
    private static String mloLinks(String... channelLines) {
        StringBuilder sb = new StringBuilder("Interface wlan0\n\tifindex 47\n\tssid ExampleAP\n\ttype managed\n"
                + "\twiphy 0\n\tMLD with links:\n");
        int id = 0;
        for (String c : channelLines) {
            sb.append("\t - link ID  ").append(id++).append(" link addr 02:00:00:00:00:0").append(id).append('\n')
                    .append("\t   ").append(c).append('\n');
        }
        return sb.append("\ttxpower 23.00 dBm\n").toString();
    }

    @Test
    public void anMloLinkThatTimeSharesCountsWhateverItsPlace() {
        String b = mloLinks("channel 11 (2462 MHz), width: 20 MHz, center1: 2462 MHz",
                "channel 44 (5220 MHz), width: 160 MHz, center1: 5250 MHz");
        RadioSession.StaRadio r = RadioSession.parseIwStaRadio(b);
        assertEquals(5220, r.mhz);
        assertEquals(160, r.widthMhz);
        assertTrue(RadioSession.isConflicting5g(r.mhz, r.widthMhz));
        // A 6 GHz link first, a conflicting 5 GHz one second.
        r = RadioSession.parseIwStaRadio(mloLinks("channel 37 (6135 MHz), width: 320 MHz, center1: 6105 MHz",
                "channel 36 (5180 MHz), width: 80 MHz, center1: 5210 MHz"));
        assertEquals(5180, r.mhz);
        // 6 GHz with 149 narrower than 80: the narrow 149 decides a transfer.
        r = RadioSession.parseIwStaRadio(mloLinks("channel 37 (6135 MHz), width: 320 MHz, center1: 6105 MHz",
                "channel 149 (5745 MHz), width: 40 MHz, center1: 5755 MHz"));
        assertEquals(5745, r.mhz);
        assertEquals(40, r.widthMhz);
        // Nothing conflicting: the first link, as before.
        r = RadioSession.parseIwStaRadio(mloLinks("channel 37 (6135 MHz), width: 320 MHz, center1: 6105 MHz",
                "channel 1 (2412 MHz), width: 20 MHz, center1: 2412 MHz"));
        assertEquals(6135, r.mhz);
        assertFalse(RadioSession.isConflicting5g(r.mhz, r.widthMhz));
        // A single 6 GHz association: not a conflict (untested on a 6 GHz AP, see StaBand).
        r = RadioSession.parseIwStaRadio("Interface wlan0\n\tssid X\n\tchannel 5 (5975 MHz), width: 160 MHz\n");
        assertEquals(5975, r.mhz);
        assertFalse(RadioSession.isConflicting5g(r.mhz, r.widthMhz));
        // iw dev link with one freq per link.
        assertEquals(5220, IwOutput.linkFreq("Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n"
                + "\tLink 0 BSSID 02:00:00:00:00:03\n\t\tfreq: 2462.0\n"
                + "\tLink 1 BSSID 02:00:00:00:00:04\n\t\tfreq: 5220.0\n"));
        assertEquals(6135, IwOutput.linkFreq("Connected to 02:00:00:00:00:02 (on wlan0)\n\tfreq: 6135.0\n"));
    }

    /**
     * The one rule for "which link counts", as a table: {@code tools/testdata/sta-link-pick.txt},
     * which awdld's stainfo test and AwdlStackScriptTest.theSharedLinkTableIsTheScriptsToo read
     * too. {mhz, width} per link, then {answer}.
     */
    static int[][][] sharedLinkTable() throws java.io.IOException {
        java.io.File f = new java.io.File(System.getProperty("user.dir"), "../../tools/testdata/sta-link-pick.txt");
        java.util.List<int[][]> rows = new java.util.ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            String[] sides = l.split("->");
            String[] links = sides[0].trim().split("\\s+");
            int[][] row = new int[links.length + 1][];
            for (int i = 0; i < links.length; i++) {
                String[] mw = links[i].split("/");
                row[i] = new int[] {Integer.parseInt(mw[0]), Integer.parseInt(mw[1])};
            }
            row[links.length] = new int[] {Integer.parseInt(sides[1].trim())};
            rows.add(row);
        }
        assertTrue(f.getPath(), rows.size() >= 9);
        return rows.toArray(new int[0][][]);
    }

    @Test
    public void theSharedLinkTable() throws Exception {
        for (int[][] row : sharedLinkTable()) {
            int n = row.length - 1;
            int[] mhz = new int[n];
            int[] width = new int[n];
            for (int i = 0; i < n; i++) {
                mhz[i] = row[i][0];
                width[i] = row[i][1];
            }
            assertEquals(java.util.Arrays.deepToString(row), row[n][0], mhz[StaBand.pickLink(mhz, width)]);
        }
        // 6 GHz channel 2 is not 5 GHz; 5 GHz channel 177 is.
        assertFalse(StaBand.timeShares(5935));
        assertTrue(StaBand.timeShares(5885));
        assertFalse(RadioSession.isConflicting5g(5935, 20));
    }

    /**
     * The 15T with 6 GHz enabled joined its network as MLO 5180 + 6455. Every reader of the
     * station gives the 5 GHz link as the one that time-shares with AWDL, in either order iw prints
     * them: RadioSession's info parse (the transfer's 5 GHz pause), `iw dev wlan0 link`, and the
     * hotspot rules' `iw dev` parse (CoexArbiter), where 6 GHz alone is a third channel too.
     */
    @Test
    public void mloOnFiveAndSixGhzCountsTheFiveGhzLink() {
        String[] infos = {
                "Interface wlan0\n\tssid X\n\ttype managed\n\tMLD with links:\n"
                        + "\t - link ID  0 link addr 02:00:00:00:00:01\n\t   channel 109 (6455 MHz), width: 320 MHz, center1: 6425 MHz\n"
                        + "\t - link ID  1 link addr 02:00:00:00:00:02\n\t   channel 36 (5180 MHz), width: 160 MHz, center1: 5250 MHz\n",
                "Interface wlan0\n\tssid X\n\ttype managed\n\tMLD with links:\n"
                        + "\t - link ID  0 link addr 02:00:00:00:00:02\n\t   channel 36 (5180 MHz), width: 160 MHz, center1: 5250 MHz\n"
                        + "\t - link ID  1 link addr 02:00:00:00:00:01\n\t   channel 109 (6455 MHz), width: 320 MHz, center1: 6425 MHz\n"};
        for (String info : infos) {
            RadioSession.StaRadio sta = RadioSession.parseIwStaRadio(info);
            assertEquals(info, 5180, sta.mhz);
            assertEquals(160, sta.widthMhz);
            assertTrue(RadioSession.isConflicting5g(sta.mhz, sta.widthMhz));
            // The hotspot rules: a 2.4 GHz hotspot next to it is a third channel.
            int[] f = IwOutput.radioFreqs("Interface swlan0\n\ttype AP\n\tchannel 6 (2437 MHz), width: 20 MHz\n" + info);
            assertEquals(2437, f[0]);
            assertEquals(5180, f[1]);
            assertTrue(HotspotState.configuredBandConflicts(true, f[1]));
        }
        assertEquals(5180, IwOutput.linkFreq("Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: X\n"
                + "\tLink 0 BSSID 02:00:00:00:00:03\n\t\tfreq: 6455.0\n\tLink 1 BSSID 02:00:00:00:00:04\n\t\tfreq: 5180.0\n"));
        // 6 GHz with 2.4 GHz: neither is a conflict to the app's rules, but for a 2.4 GHz hotspot the 6 GHz link is a
        // third channel whichever comes first; 2.4 GHz alone is not.
        String sixAnd24 = "Interface wlan0\n\ttype managed\n\tMLD with links:\n"
                + "\t - link ID  0 link addr x\n\t   channel 6 (2437 MHz), width: 20 MHz\n"
                + "\t - link ID  1 link addr y\n\t   channel 109 (6455 MHz), width: 320 MHz\n";
        assertFalse(RadioSession.isConflicting5g(RadioSession.parseIwStaRadio(sixAnd24).mhz, 320));
        assertEquals(6455, IwOutput.radioFreqs(sixAnd24)[1]);
        assertEquals(2437, IwOutput.radioFreqs("Interface wlan0\n\ttype managed\n\tchannel 6 (2437 MHz), width: 20 MHz\n")[1]);
        assertFalse(HotspotState.configuredBandConflicts(true, 2437));
        assertEquals(0, IwOutput.radioFreqs("Interface wlan0\n\ttype managed\n")[1]);
    }

    /**
     * The 15T on one 6 GHz link, 6455 (iw-link/15t-6455.txt; `iw dev` with its channel line, or the
     * 15T's associated shape with none). The app's rules leave it alone (whether a 6 GHz station
     * time-shares with AWDL is being measured, see StaBand): no transfer pause, no idle
     * hold. For a 2.4 GHz hotspot it is a third channel next to 149 (the hotspot rules); with no
     * channel line `iw dev` names no station channel and the rules read the framework's frequency
     * (CoexArbiter.isConfiguredHotspotConflict), which is 6455 for a single link.
     */
    @Test
    public void aStationOnOneSixGhzLinkIsAThirdChannelOnlyNextToAHotspot() throws Exception {
        java.io.File testdata = new java.io.File(System.getProperty("user.dir"), "../../tools/testdata");
        String link = new String(java.nio.file.Files.readAllBytes(new java.io.File(testdata, "iw-link/15t-6455.txt").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(6455, IwOutput.linkFreq(link));
        String head = "Interface wlan0\n\tifindex 739\n\twdev 0x1\n\taddr 02:00:5e:10:20:40\n\tssid example-net\n"
                + "\ttype managed\n\twiphy 0\n";
        String info = head + "\tchannel 101 (6455 MHz), width: 80 MHz, center1: 6465 MHz\n\ttxpower 23.00 dBm\n";
        RadioSession.StaRadio r = RadioSession.parseIwStaRadio(info);
        assertEquals(6455, r.mhz);
        assertEquals(80, r.widthMhz);
        assertFalse(RadioSession.isConflicting5g(r.mhz, r.widthMhz));
        assertFalse(StaBand.timeShares(6455));
        assertFalse(StaBand.mayTimeShare(true, true, 6455, false));
        String ap = "Interface swlan0\n\tifindex 742\n\ttype AP\n\tchannel 6 (2437 MHz), width: 20 MHz, center1: 2437 MHz\n";
        int[] f = IwOutput.radioFreqs(ap + info);
        assertEquals(2437, f[0]);
        assertEquals(6455, f[1]);
        assertTrue(HotspotState.configuredBandConflicts(true, f[1]));
        assertTrue(HotspotState.configuredBandConflicts(false, f[1]));
        // The 15T's associated shape: no channel line, not "not associated".
        String bare = head + "\ttxpower 23.00 dBm\n";
        assertTrue(IwOutput.associatedWithoutChannel(bare));
        assertEquals(null, RadioSession.parseIwStaRadio(bare));
        assertEquals(0, IwOutput.radioFreqs(ap + bare)[1]);
        assertTrue(HotspotState.configuredBandConflicts(true, 6455));
    }

    @Test
    public void linkFreqZeroWhenNotConnected() {
        assertEquals(0, IwOutput.linkFreq("Not connected.\n"));
        assertEquals(0, IwOutput.linkFreq(null));
    }
}
