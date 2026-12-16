package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

public class KernelPayloadTest {
    /** Same shape as what stageKernelAssets writes for the two packs in kernel/packs. */
    static final String TSV = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16*\treplace\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\tSnapdragon 8 Elite Gen 5\n"
            + "sun\tsun\tSM8750\t6.6.*-android15*\tnone\tqca_cld3_peach_v2.ko\twonder.ko\topairshare_wonder_provider.ko\tmac80211.ko\t\tSnapdragon 8 Elite\n";

    static List<KernelPayload.Pack> packs() {
        return KernelPayload.parse(TSV);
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

    /** The 15 and 15T: same board, SoC and chip; told apart by model and KMI generation. */
    static final String TSV_15 = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\tmodels\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16-5*\treplace\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\t15T\tPLZ110\n"
            + "canoe-op15\tcanoe\tSM8850\t6.12.*-android16-6*\treplace\tqca_cld3_peach_v2.canoe-op15.ko\twonder.canoe-op15.ko\t\t\t\t15\tPLK110 CPH2745 CPH2747 CPH2749\n";

    @Test
    public void selectsByModelWhenThePackNamesOne() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV_15);
        assertEquals(Arrays.asList("PLZ110"), p.get(0).models);
        assertEquals("canoe", KernelPayload.select(p, "canoe", "", "SM8850", "PLZ110",
                "6.12.38-android16-5-gbe6292a1543d-ab14525421-4k").id);
        assertEquals("canoe-op15", KernelPayload.select(p, "canoe", "", "SM8850", "PLK110",
                "6.12.69-android16-6-g5fd39602326e-ab16372235-4k").id);
        assertEquals("canoe-op15", KernelPayload.select(p, "canoe", "", "SM8850", "cph2747",
                "6.12.58-android16-6").id);
        // A 15 on an android16-5 build has no pack: the 15T one was built against other modules.
        assertNull(KernelPayload.select(p, "canoe", "", "SM8850", "PLK110", "6.12.38-android16-5"));
        // Another SM8850 phone (OPPO) is not tried either.
        assertNull(KernelPayload.select(p, "canoe", "", "SM8850", "PMA120", "6.12.69-android16-6"));
        // Model unknown: a model-restricted pack never matches.
        assertNull(KernelPayload.select(p, "canoe", "", "SM8850", "6.12.38-android16-5"));
        assertEquals(1, KernelPayload.platformCandidates(p, "canoe", "", "SM8850", "PLZ110").size());
        assertTrue(KernelPayload.platformCandidates(p, "canoe", "", "SM8850", "PMA120").isEmpty());
        // An 11-column row (an older index) still parses, with no model limit.
        assertTrue(packs().get(0).models.isEmpty());
        assertTrue(packs().get(0).modelMatches("anything"));
    }

    @Test
    public void unpacksOnlyTheSelectedPacksModules() {
        KernelPayload.Pack canoe = packs().get(0);
        KernelPayload.Pack sun = packs().get(1);
        assertTrue(KernelPayload.wanted("awdl-stack.sh", canoe));
        assertTrue(KernelPayload.wanted("pack-sun.env", canoe));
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
