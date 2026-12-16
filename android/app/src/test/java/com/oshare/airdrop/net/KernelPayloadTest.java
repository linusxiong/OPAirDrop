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

    /**
     * The 15T and 15 packs as kernel/packs has them (only canoe tested, on the 15T), plus an
     * untested 15T build for KMI 6 with its driver version.
     */
    static final String TSV_15 = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\tmodels\tdriver_version\tverified\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16-5*\tauto\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\t15T\tPLZ110\t5.2.1.144V\tPLZ110\n"
            + "op15-kmi5\tcanoe\tSM8850\t6.12.*-android16-5*\tauto\tqca_cld3_peach_v2.op15-kmi5.ko\twonder.op15-kmi5.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t5.2.1.137C\t\n"
            + "op15-kmi6\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.op15-kmi6.ko\twonder.op15-kmi6.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t\t\n"
            + "op15-kmi6a17\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.op15-kmi6a17.ko\twonder.op15-kmi6a17.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\t5.2.1.137C\t\n"
            + "t15-kmi6\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.t15-kmi6.ko\twonder.t15-kmi6.ko\t\t\t\t15T\tPLZ110\t5.2.1.144V\t\n";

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
        assertEquals(Arrays.asList("PLZ110"), p.get(0).verified);
        assertTrue(p.get(1).verified.isEmpty());
        // A 13-column row (before `verified`): nothing verified.
        assertTrue(KernelPayload.parse("x\tcanoe\tSM8850\t*\tnone\tq.ko\tw.ko\t\t\t\tt\tPLZ110\t5.2.1.144V\n")
                .get(0).verified.isEmpty());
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

    /** Within each tier, a pack from the factory driver's qcacld version goes first. */
    @Test
    public void packsFromTheFactoryDriverVersionComeFirstInEachTier() {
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
        // A named pack stays ahead of every compat one whatever the version says...
        assertEquals(Arrays.asList("op15-kmi6", "op15-kmi6a17", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6, "5.2.1.144V")));
        // ...and within the named tier, the factory's version goes first too.
        assertEquals(Arrays.asList("op15-kmi6a17", "op15-kmi6", "t15-kmi6"),
                ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6, "5.2.1.137C")));
    }

    /**
     * The packs this APK really carries (packs.tsv as stageKernelAssets wrote it from
     * kernel/packs): the orders the driver versions are there for.
     */
    @Test
    public void theBundledPacksPutTheFactoryVersionFirst() throws Exception {
        java.io.File tsv = new java.io.File("build/kernelAssets/kernel/packs.tsv");
        assertTrue(tsv.getAbsolutePath(), tsv.isFile());
        List<KernelPayload.Pack> p = KernelPayload.parse(new String(
                java.nio.file.Files.readAllBytes(tsv.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        String kmi5 = "6.12.38-android16-5-gbe6292a1543d-ab14525421-4k";
        String kmi6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        // A 15T or Find N6 on 140W firmware (the 15T's 16.0.5.701): n6-kmi5 first...
        assertEquals("n6-kmi5", KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", kmi5, "5.2.1.140W").get(0).id);
        assertEquals("n6-kmi5", KernelPayload.candidates(p, "canoe", "", "SM8850", "PLP110", kmi5, "5.2.1.140W").get(0).id);
        // ...and on 144V firmware, canoe first.
        assertEquals("canoe", KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", kmi5, "5.2.1.144V").get(0).id);
        assertEquals("canoe", KernelPayload.candidates(p, "canoe", "", "SM8850", "CPH2765", kmi5, "5.2.1.144V").get(0).id);
        // A OnePlus 15 on ColorOS 17 (144V): x9u-kmi6a17 before its own 137C pack.
        List<String> op15 = ids(KernelPayload.candidates(p, "canoe", "", "SM8850", "CPH2747", kmi6, "5.2.1.144V"));
        assertEquals("x9u-kmi6a17", op15.get(0));
        assertTrue(op15.toString(), op15.indexOf("x9u-kmi6a17") < op15.indexOf("op15-kmi6"));
        // The 15 on 16.0.10.601 (137C): its own pack first.
        assertEquals("op15-kmi6", KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6, "5.2.1.137C").get(0).id);
        // A tablet on a 144V 16.x build: x9u-kmi6 (the tablets' kernel tree, 144V) before the
        // tablets' own 140W pack; on a 140W build, pad-kmi6.
        assertEquals("x9u-kmi6", KernelPayload.candidates(p, "canoe", "", "SM8850", "OPD2513",
                "6.12.58-android16-6-gb191ae497114-4k", "5.2.1.144V").get(0).id);
        assertEquals("pad-kmi6", KernelPayload.candidates(p, "canoe", "", "SM8850", "OPD2511",
                "6.12.58-android16-6-gb191ae497114-4k", "5.2.1.140W").get(0).id);
        // The two a17 packs that could never be chosen are gone.
        assertFalse(ids(p).contains("op15-kmi6a17"));
        assertFalse(ids(p).contains("pad-kmi6a17"));
        assertEquals(7, p.size());
        // Every known SM8850 model is named by x9u-kmi6a17; only canoe is tested, on the 15T.
        for (String model : new String[] {"PLK110", "CPH2745", "CPH2747", "CPH2749", "PLZ110", "PLP110",
                "PLP120", "CPH2765", "PMA110", "PMA120", "CPH2841", "OPD2511", "OPD2513", "OPD2514",
                "RMX5200", "RMX5210"}) {
            KernelPayload.Pack x = p.stream().filter(q -> q.id.equals("x9u-kmi6a17")).findFirst().get();
            assertTrue(model, x.namesModel(model));
        }
        for (KernelPayload.Pack q : p) {
            assertFalse(q.id + " has a driver_version", q.driverVersion.isEmpty());
            assertEquals(q.id, q.id.equals("canoe") ? Arrays.asList("PLZ110") : java.util.Collections.emptyList(),
                    q.verified);
        }
    }

    @Test
    public void supportHasFiveStates() {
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
        // The tap-free check at start found that no candidate fits: it says so instead.
        assertEquals(KernelPayload.Support.MISMATCH,
                KernelPayload.support(p, "canoe", "", "SM8850", "PMA120", "6.12.69-android16-6", false));
        assertEquals(KernelPayload.Support.MISMATCH,
                KernelPayload.support(p, "canoe", "", "SM8850", "PLZ110", "6.12.38-android16-5", false));
        assertEquals(KernelPayload.Support.COMPAT,
                KernelPayload.support(p, "canoe", "", "SM8850", "PMA120", "6.12.69-android16-6", true));
        // A verdict means nothing where there are no candidates.
        assertEquals(KernelPayload.Support.NO_PACK_FOR_KERNEL,
                KernelPayload.support(p, "canoe", "", "SM8850", "PMA120", "6.12.80-android16-7", false));
        assertEquals("roms|1|a,b", KernelPayload.fitKey("roms", 1, KernelPayload.parse(
                "b\tx\tX\t*\tnone\tq.ko\tw.ko\t\t\t\tt\na\tx\tX\t*\tnone\tq2.ko\tw2.ko\t\t\t\tt\n")));
    }

    @Test
    public void theChipRowSaysFiveDifferentThingsInEveryLanguage() {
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
            assertEquals(lang + ": five sentences", 5, subtitles.size());
            assertEquals(lang + ": five pills", 5, pills.size());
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
        assertEquals("bad", KernelPayload.chipStatus(KernelPayload.Support.MISMATCH, "SM8850", "").tone);
        assertEquals("SM8850 · canoe · 随包驱动和这个系统版本对不上，暂不支持", KernelPayload.chipStatus(
                KernelPayload.Support.MISMATCH, "SM8850 · canoe", kernel).subtitle);
        assertEquals("SM8850 · canoe · 内核 6.12-android16-7 暂未适配", KernelPayload.chipStatus(
                KernelPayload.Support.NO_PACK_FOR_KERNEL, "SM8850 · canoe", kernel).subtitle);
        assertNotEquals("", KernelPayload.chipStatus(KernelPayload.Support.COMPAT, "", "").subtitle);
        assertEquals("6.12-android16-6", KernelPayload.kernelLabel("6.12.69-android16-6-g5fd39602326e-ab16372235-4k"));
        assertEquals("5.10.1", KernelPayload.kernelLabel("5.10.1"));
    }

    /**
     * The OnePlus 15R, Ace 6T and realme Neo 8 report board canoe but are probably SM8845: they
     * get compat packs by the board, and nothing on the chip row calls them SM8850.
     */
    @Test
    public void anSm8845OnCanoeIsACompatCandidateAndIsNeverCalledSm8850() throws Exception {
        java.io.File tsv = new java.io.File("build/kernelAssets/kernel/packs.tsv");
        List<KernelPayload.Pack> p = KernelPayload.parse(new String(
                java.nio.file.Files.readAllBytes(tsv.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        String kmi6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        List<KernelPayload.Pack> c = KernelPayload.candidates(p, "canoe", "", "SM8845", "CPH2769", kmi6, "5.2.1.144V");
        // Compat + factory version first (modcheck then takes x9u-kmi6a17 on a 17 build).
        assertEquals(Arrays.asList("x9u-kmi6", "x9u-kmi6a17"), ids(c).subList(0, 2));
        for (KernelPayload.Pack q : c) {
            assertEquals(q.id, KernelPayload.Tier.COMPAT, q.tierFor("CPH2769"));
        }
        assertEquals(KernelPayload.Support.COMPAT,
                KernelPayload.support(p, "canoe", "", "SM8845", "PLR110", kmi6));
        assertTrue(KernelPayload.autoloadPacks(c, "CPH2769", "", kmi6, "b").isEmpty());
        // A different board with SM8845 is not ours.
        assertEquals(KernelPayload.Support.OTHER_PLATFORM,
                KernelPayload.support(p, "sun", "", "SM8845", "X", kmi6));
        for (L10n.Lang lang : L10n.Lang.values()) {
            L10n.setOverride(lang);
            for (KernelPayload.Support s : new KernelPayload.Support[] {KernelPayload.Support.COMPAT,
                    KernelPayload.Support.MISMATCH, KernelPayload.Support.NO_PACK_FOR_KERNEL}) {
                String sub = KernelPayload.chipStatus(s, "SM8845 · canoe", kmi6).subtitle;
                assertTrue(lang + " " + s + ": " + sub, sub.startsWith("SM8845 · canoe"));
                assertFalse(lang + " " + s + ": " + sub, sub.contains("SM8850"));
            }
        }
    }

    /**
     * The boot autoload loads straight away only a pack verified on this model; any other pack,
     * named or compat, once it was installed by hand on this exact kernel and build.
     */
    @Test
    public void autoloadWantsAVerifiedPackOrARecordedManualInstall() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        String kmi5 = "6.12.38-android16-5-gbe6292a1543d-ab14525421-4k";
        String kmi6 = "6.12.69-android16-6-g5fd39602326e-ab16372235-4k";
        String build = "OPPO/PMA120/OP5D:16/BP2A/V.1:user/release-keys";
        // The 15T on KMI 5: canoe lists it in devices.verified.
        List<KernelPayload.Pack> t15k5 = KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", kmi5);
        assertTrue(KernelPayload.autoloadAllowed(t15k5, "plz110", "", kmi5, build));
        assertTrue(KernelPayload.anyVerified(t15k5, "PLZ110"));
        // The 15T on KMI 6: t15-kmi6 names it but nobody tested it, and canoe's verification
        // is canoe's (another kernel). It waits for a manual install.
        List<KernelPayload.Pack> t15k6 = KernelPayload.candidates(p, "canoe", "", "SM8850", "PLZ110", kmi6);
        assertFalse(KernelPayload.anyVerified(t15k6, "PLZ110"));
        assertFalse(KernelPayload.autoloadAllowed(t15k6, "PLZ110", "", kmi6, build));
        assertTrue(KernelPayload.autoloadAllowed(t15k6, "PLZ110",
                KernelPayload.installLine("t15-kmi6", kmi6, build), kmi6, build));
        // A named but untested 15 pack: same rule (1.0.7.1 loaded it at boot without asking).
        List<KernelPayload.Pack> op15 = KernelPayload.candidates(p, "canoe", "", "SM8850", "PLK110", kmi6);
        assertFalse(KernelPayload.autoloadAllowed(op15, "PLK110", "", kmi6, build));
        // Compat (an OPPO Find X9 Ultra, PMA120): after a manual install of op15-kmi6a17 on
        // exactly this kernel and build.
        List<KernelPayload.Pack> compat = KernelPayload.candidates(p, "canoe", "", "SM8850", "PMA120", kmi6);
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", "", kmi6, build));
        String record = KernelPayload.installLine("op15-kmi6a17", kmi6, build);
        assertEquals("pack=op15-kmi6a17 kernel=" + kmi6 + " build=" + build, record);
        assertTrue(KernelPayload.autoloadAllowed(compat, "PMA120", record + "\n", kmi6, build));
        // Another build, another kernel, or a pack that is not a candidate: nothing at boot.
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", record, kmi6, build + "2"));
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120", record,
                "6.12.70-android16-6-g1-ab2-4k", build));
        assertFalse(KernelPayload.autoloadAllowed(compat, "PMA120",
                KernelPayload.installLine("canoe", kmi6, build), kmi6, build));
        assertFalse(KernelPayload.autoloadAllowed(new ArrayList<>(), "PLZ110", record, kmi6, build));
        // The packs whose modules the boot payload carries: exactly the ones allowed at boot.
        assertEquals(Arrays.asList("op15-kmi6a17"), ids(KernelPayload.autoloadPacks(compat, "PMA120", record, kmi6, build)));
        assertTrue(KernelPayload.autoloadPacks(compat, "PMA120", "", kmi6, build).isEmpty());
        assertEquals(Arrays.asList("canoe"), ids(KernelPayload.autoloadPacks(t15k5, "PLZ110", "", kmi5, build)));
        assertEquals(Arrays.asList("canoe", "op15-kmi5"), ids(KernelPayload.autoloadPacks(t15k5, "PLZ110",
                KernelPayload.installLine("op15-kmi5", kmi5, build), kmi5, build)));
        assertTrue(p.get(0).verifiedFor("PLZ110"));
        assertFalse(p.get(4).verifiedFor("PLZ110"));
        assertFalse(p.get(0).verifiedFor(""));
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
