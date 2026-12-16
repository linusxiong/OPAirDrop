package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.L10n;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Test;

public class KernelPayloadTest {
    /** Same shape as what stageKernelAssets writes for two packs without a model list. */
    static final String TSV = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16*\treplace\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\tSnapdragon 8 Elite Gen 5\n"
            + "sun\tsun\tSM8750\t6.6.*-android15*\tnone\tqca_cld3_peach_v2.ko\twonder.ko\topairshare_wonder_provider.ko\tmac80211.ko\t\tSnapdragon 8 Elite\n";

    static List<KernelPayload.Pack> packs() {
        return KernelPayload.parse(TSV);
    }

    @After
    public void tearDown() {
        L10n.clearOverride();
    }

    @Test
    public void parsesRowsAndSkipsJunk() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV + "\n#comment\nbroken\trow\n");
        assertEquals(2, p.size());
        KernelPayload.Pack canoe = p.get(0);
        assertEquals("canoe", canoe.id);
        assertEquals(Arrays.asList("canoe"), canoe.boards);
        assertEquals("replace", canoe.factoryWonder);
        assertEquals(Arrays.asList("qca_cld3_peach_v2.canoe.ko", "wonder.canoe.ko"),
                Arrays.asList(canoe.modules().toArray()));
        assertEquals(4, p.get(1).modules().size());
        assertEquals("SM8850 / canoe", canoe.platformLabel());
        // An 11-column row (an older index): no models, no driver version.
        assertTrue(canoe.models.isEmpty());
        assertEquals("", canoe.driverVersion);
    }

    @Test
    public void selectsByBoardOrSocAndKernel() {
        List<KernelPayload.Pack> p = packs();
        assertEquals("canoe", KernelPayload.select(p, "canoe", "", "SM8850",
                "6.12.38-android16-5-g844001fb8721-ab14552068-4k").id);
        assertEquals("canoe", KernelPayload.select(p, "", "", "sm8850",
                "6.12.38-android16-5").id);
        assertEquals("sun", KernelPayload.select(p, "sun", "", "",
                "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k").id);
        assertEquals("sun", KernelPayload.select(p, "", "sun", "", "6.6.30-android15-8").id);
        assertEquals("sun", KernelPayload.select(p, "qcom", "", "SM8750", "6.6.30-android15-8").id);
        // Right platform, wrong kernel (an OTA moved the GKI): no pack.
        assertNull(KernelPayload.select(p, "sun", "", "SM8750", "6.6.118-android16-1"));
        assertNull(KernelPayload.select(p, "canoe", "", "SM8850", "6.6.30-android15-8"));
        assertNull(KernelPayload.select(p, "pineapple", "pineapple", "SM8650", "6.1.75-android14-11"));
        assertNull(KernelPayload.select(p, "", "", "", ""));
        assertEquals(1, KernelPayload.platformCandidates(p, "canoe", "", "").size());
        assertTrue(KernelPayload.platformCandidates(p, "pineapple", "", "SM8650").isEmpty());
    }

    /** The 15T and 15 packs as kernel/packs has them, plus a 15T build for KMI 6 with its driver version. */
    static final String TSV_15 = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\tmodels\tdriver_version\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16-5*\tauto\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\t15T\tPLZ110\t5.2.1.144V\n"
            + "op15-kmi5\tcanoe\tSM8850\t6.12.*-android16-5*\tauto\tqca_cld3_peach_v2.op15-kmi5.ko\twonder.op15-kmi5.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t5.2.1.137C\n"
            + "op15-kmi6\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.op15-kmi6.ko\twonder.op15-kmi6.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t\n"
            + "op15-kmi6a17\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.op15-kmi6a17.ko\twonder.op15-kmi6a17.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t5.2.1.137C\n"
            + "t15-kmi6\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.t15-kmi6.ko\twonder.t15-kmi6.ko\t\t\t\t15T\tPLZ110\t5.2.1.144V\n";

    static List<String> ids(List<KernelPayload.Pack> packs) {
        List<String> out = new ArrayList<>();
        for (KernelPayload.Pack p : packs) {
            out.add(p.id);
        }
        return out;
    }

    @Test
    public void parsesTheOptionalDriverVersion() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        assertEquals("5.2.1.144V", p.get(0).driverVersion);
        assertEquals("", p.get(2).driverVersion);
        assertEquals(Arrays.asList("PLZ110"), p.get(0).models);
    }

    /** The model is a preference: packs naming it first, then the others, id order within each. */
    @Test
    public void candidatesAreNamedFirstThenCompatInIdOrder() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        String kmi6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        // The 15T on ColorOS 17 (the 2026-12-16 report): its own KMI 6 pack first, then the 15's.
        assertEquals(Arrays.asList("t15-kmi6", "op15-kmi6", "op15-kmi6a17"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", kmi6)));
        // The 15 on the same kernel: its two packs first, then the 15T's as compat.
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "cph2747", kmi6)));
        // A phone no pack names (an OPPO Find X9 Ultra): every pack for its kernel, id order.
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6)));
        assertEquals(Arrays.asList("canoe", "op15-kmi5"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", "6.12.38-android16-5")));
        // The model never shuts a pack out any more (it used to: PMA120 got nothing).
        assertEquals("op15-kmi6", KernelPayload.select(p, "canoe", "", "SM8850", "PMA120", kmi6).id);
        // Unknown model: all compat.
        assertEquals("canoe", KernelPayload.select(p, "canoe", "", "SM8850", "6.12.38-android16-5").id);
        // Still nothing for a kernel generation no pack covers.
        assertTrue(KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", "6.12.80-android16-7").isEmpty());
        assertEquals(KernelPayload.Tier.NAMED, p.get(0).tierFor("plz110"));
        assertEquals(KernelPayload.Tier.COMPAT, p.get(0).tierFor("PMA120"));
        assertEquals(KernelPayload.Tier.COMPAT, packs().get(0).tierFor("anything"));
    }

    /** Within the compat tier, a pack from the factory driver's qcacld version goes first. */
    @Test
    public void compatPacksFromTheFactoryDriverVersionComeFirst() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        String kmi6 = "6.12.69-android16-6";
        assertEquals(Arrays.asList("t15-kmi6", "op15-kmi6", "op15-kmi6a17"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6, "5.2.1.144v")));
        assertEquals(Arrays.asList("op15-kmi6a17", "op15-kmi6", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6, "5.2.1.137C")));
        // Unknown, or no pack with that version: id order.
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6, "")));
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6, "5.2.1.150A")));
        // A named pack stays first whatever the version says.
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6, "5.2.1.144V")));
    }

    @Test
    public void supportHasFourStates() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        assertEquals(KernelPayload.Support.OTHER_PLATFORM,
                KernelPayload.support(p, "sun", "", "SM8750", "PJZ110", "6.6.66-android15-8"));
        assertEquals(KernelPayload.Support.NO_PACK_FOR_KERNEL,
                KernelPayload.support(p, "canoe", "", "SM8850", "PLZ110", "6.12.80-android16-7-gabc-4k"));
        assertEquals(KernelPayload.Support.SUPPORTED,
                KernelPayload.support(p, "canoe", "", "SM8850", "PLZ110", "6.12.38-android16-5"));
        assertEquals(KernelPayload.Support.COMPAT,
                KernelPayload.support(p, "canoe", "", "SM8850", "PMA120", "6.12.69-android16-6"));
        // The 15T on ColorOS 17 used to read "only for SM8850"; with t15-kmi6 out it is compat.
        assertEquals(KernelPayload.Support.COMPAT, KernelPayload.support(
                KernelPayload.parse(TSV_15.substring(0, TSV_15.indexOf("t15-kmi6"))),
                "canoe", "", "SM8850", "PLZ110", "6.12.69-android16-6-g5fd39602326e-ab16372235-4k"));
    }

    @Test
    public void theChipRowSaysFourDifferentThingsInEveryLanguage() {
        String kernel = "6.12.80-android16-7-g0123456789ab-ab1-4k";
        for (L10n.Lang lang : L10n.Lang.values()) {
            L10n.setOverride(lang);
            Set<String> subtitles = new HashSet<>();
            Set<String> pills = new HashSet<>();
            for (KernelPayload.Support s : KernelPayload.Support.values()) {
                KernelPayload.ChipStatus c = KernelPayload.chipStatus(s, "SM8850 · canoe", kernel);
                assertFalse(lang + " " + s, c.pill.isEmpty());
                assertTrue(lang + " " + s + ": " + c.subtitle, c.subtitle.startsWith("SM8850 · canoe"));
                subtitles.add(c.subtitle);
                pills.add(c.pill);
            }
            assertEquals(lang + ": four sentences", 4, subtitles.size());
            assertEquals(lang + ": four pills", 4, pills.size());
            // Only the other-platform state may say "for SM8850 only".
            for (KernelPayload.Support s : KernelPayload.Support.values()) {
                String sub = KernelPayload.chipStatus(s, "SM8850 · canoe", kernel).subtitle;
                assertEquals(lang + " " + s + ": " + sub, s == KernelPayload.Support.OTHER_PLATFORM,
                        sub.substring("SM8850 · canoe".length()).contains("SM8850"));
            }
            String noPack = KernelPayload.chipStatus(KernelPayload.Support.NO_PACK_FOR_KERNEL,
                    "SM8850 · canoe", kernel).subtitle;
            assertTrue(lang + ": " + noPack, noPack.contains("6.12-android16-7"));
        }
        L10n.setOverride(L10n.Lang.ZH_CN);
        assertEquals("ok", KernelPayload.chipStatus(KernelPayload.Support.SUPPORTED, "SM8850", "").tone);
        assertEquals("warn", KernelPayload.chipStatus(KernelPayload.Support.COMPAT, "SM8850", "").tone);
        assertEquals("bad", KernelPayload.chipStatus(KernelPayload.Support.NO_PACK_FOR_KERNEL, "SM8850", "").tone);
        assertEquals("bad", KernelPayload.chipStatus(KernelPayload.Support.OTHER_PLATFORM, "SM8750", "").tone);
        assertEquals("SM8850 · canoe · 内核 6.12-android16-7 暂未适配", KernelPayload.chipStatus(
                KernelPayload.Support.NO_PACK_FOR_KERNEL, "SM8850 · canoe", kernel).subtitle);
        assertNotEquals("", KernelPayload.chipStatus(KernelPayload.Support.COMPAT, "", "").subtitle);
        assertEquals("6.12-android16-6", KernelPayload.kernelLabel("6.12.69-android16-6-g5fd39602326e-ab16372235-4k"));
        assertEquals("5.10.1", KernelPayload.kernelLabel("5.10.1"));
    }

    /** A compat pack loads at boot only once it was installed by hand on this kernel and build. */
    @Test
    public void autoloadWantsANamedPackOrAVerifiedCompatOne() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        String kmi6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        String build = "OPPO/PMA120/OP5D:16/BP2A/V.1:user/release-keys";
        List<KernelPayload.Pack> compat = KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6);
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", "", kmi6, build));
        String marker = KernelPayload.compatLine("op15-kmi6a17", kmi6, build);
        assertEquals("pack=op15-kmi6a17 kernel=" + kmi6 + " build=" + build, marker);
        assertTrue(KernelPayload.autoloadAllowed(compat, "PMA120", marker + "\n", kmi6, build));
        // Another build, another kernel, or a pack that is not a candidate: nothing at boot.
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", marker, kmi6, build + "2"));
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", marker,
                "6.12.70-android16-6-g1-ab2-4k", build));
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120",
                KernelPayload.compatLine("canoe", kmi6, build), kmi6, build));
        // A named pack needs no marker.
        List<KernelPayload.Pack> named = KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6);
        assertTrue(KernelPayload.autoloadAllowed(named, "PLK110", "", kmi6, build));
        assertFalse(KernelPayload.autoloadAllowed(new ArrayList<>(), "PLK110", marker, kmi6, build));
    }

    @Test
    public void unpacksOnlyTheSelectedPacksModules() {
        KernelPayload.Pack canoe = packs().get(0);
        KernelPayload.Pack sun = packs().get(1);
        assertTrue(KernelPayload.wanted("awdl-stack.sh", canoe));
        assertTrue(KernelPayload.wanted("pack-sun.env", canoe));
        assertTrue(KernelPayload.wanted("pack-symbols.txt", canoe));
        assertTrue(KernelPayload.wanted("qca_cld3_peach_v2.canoe.ko", canoe));
        assertFalse(KernelPayload.wanted("qca_cld3_peach_v2.ko", canoe));
        assertFalse(KernelPayload.wanted("mac80211.ko", canoe));
        assertTrue(KernelPayload.wanted("mac80211.ko", sun));
        assertFalse(KernelPayload.wanted("wonder.canoe.ko", sun));
        assertFalse(KernelPayload.wanted("wonder.ko", null));
        assertTrue(KernelPayload.wanted("awdld", null));
    }

    @Test
    public void globMatchesLikeShellCase() {
        assertTrue(KernelPayload.globToRegex("6.6.*-android15*").matcher("6.6.30-android15-8").matches());
        assertFalse(KernelPayload.globToRegex("6.6.*-android15*").matcher("6.6x30-android15").matches());
        assertTrue(KernelPayload.globToRegex("6.1?.*").matcher("6.12.38").matches());
        assertEquals("SM8850 / canoe, SM8750 / sun", KernelPayload.describePlatforms(packs()));
        assertEquals("6.12.*-android16*, 6.6.*-android15*", KernelPayload.describeKernels(packs()));
    }
}
