package com.oshare.airdrop.net;

/**
 * 「STA 与 ch149 上的 AWDL 抢同一个 MAC」的判据，纯函数，可在 JVM 单测里跑。
 *
 * <p>两个功能共用这一份频段规则，但问的不是同一个问题：
 *
 * <ul>
 *   <li>{@link #timeShares}：手机自己的 Wi-Fi 会不会因为 AWDL 醒着而被分时（MCC）。149 以外的
 *       5 GHz（含 DFS）都会：ch36 + ch149 这一对在一加 15T 上实测也没拆成 SBS，网速从 ~690 Mbps
 *       掉到 100–390。同在 149 上是同信道（SCC），不分时，频宽多少都一样。「空闲让路 Wi-Fi」
 *       （{@link AwdlPower}）只认这一条。</li>
 *   <li>{@link #conflicting5g}：大文件传输值不值得临时断开 Wi-Fi（{@link RadioSession}）。在
 *       {@link #timeShares} 之上再加「同在 149 但 STA 频宽窄于 80 MHz」：那会把 80 MHz 接收从
 *       ~80 MB/s 拖到 ~15 MB/s，是 AWDL 传输速度的问题，不是 Wi-Fi 网速的问题。</li>
 * </ul>
 *
 * <p>不分时：2.4 GHz（DBS）、未连接。6 GHz 暂按不分时处理：没有实测，宁可不藏手机（待用 6 GHz AP
 * 看 {@code OPAIRSHARECOEXHW} 与测速后在这里一处改）。
 */
final class StaBand {

    private StaBand() {}

    /**
     * STA 落在这个频率上时，AWDL 醒着会让固件在一个 MAC 上分时跑两条信道：5 GHz（5000–5924 MHz，
     * 最高是 177 信道 5885 MHz）里 5745 以外的。6 GHz 从 2 信道 5935 MHz 算起，不在其中。
     */
    static boolean timeShares(int mhz) {
        return mhz >= 5000 && mhz < 5925 && mhz != 5745;
    }

    /** 大文件传输期是否值得临时断开 Wi-Fi：分时，或同在 149 但频宽窄于 80 MHz。 */
    static boolean conflicting5g(int mhz, int widthMhz) {
        return timeShares(mhz) || (mhz == 5745 && widthMhz > 0 && widthMhz < 80);
    }

    /**
     * MLO：STA 同时连着几条链路（报告 B：2462 + 5220），{@code iw} 按链路各给一个频率。该看哪一条：
     * 会分时的那条优先，其次同在 149 却窄于 80 MHz 的（{@link #conflicting5g} 的规则：80 MHz 及更宽、
     * 或频宽不知道，都不算冲突），都没有就第一条。awdld 的 {@code stainfo::pick} 和脚本的
     * {@code pick_sta_link} 是同一条规则，三边的测试读同一张表（{@code tools/testdata/sta-link-pick.txt}）。以前一律取第一条，2.4 GHz 或
     * 6 GHz 排在前面时，同时存在的冲突 5 GHz 链路就被看漏了。{@code widthMhz} 可为 null（不知道）。
     * 返回下标；没有频率时为 -1。
     */
    static int pickLink(int[] mhz, int[] widthMhz) {
        if (mhz == null || mhz.length == 0) {
            return -1;
        }
        for (int i = 0; i < mhz.length; i++) {
            if (timeShares(mhz[i])) {
                return i;
            }
        }
        for (int i = 0; i < mhz.length; i++) {
            int w = widthMhz != null && i < widthMhz.length ? widthMhz[i] : 0;
            if (conflicting5g(mhz[i], w)) {
                return i;
            }
        }
        return 0;
    }

    /**
     * 不用 root 就能排除的情形：系统说 Wi-Fi 没开、没连上、或连在一个不分时的频率上，就不必为
     * 「空闲让路」去跑 {@code su iw}。系统读不出频率（{@code <= 0}）、或 MLO 有一条链路在 5 GHz
     * 时说不准，交给 root 读数去定。
     */
    static boolean mayTimeShare(boolean wifiEnabled, boolean associated, int frameworkMhz,
            boolean anyMloLinkOn5g) {
        if (!wifiEnabled || !associated) {
            return false;
        }
        if (anyMloLinkOn5g || frameworkMhz <= 0) {
            return true;
        }
        return timeShares(frameworkMhz);
    }

    /** 一次 root 读数在系统报的状态不变时能复用多久。 */
    static final long REUSE_MS = 5 * 60_000L;
    /**
     * root 没读出频率（{@code su} 超时、或 iw 说没关联）而系统说可能在 5 GHz：两边对不上，
     * 只信它 60 秒。按 5 分钟缓存的话，一次失败的读数会让规则白白停掉 5 分钟。
     */
    static final long FAILED_REUSE_MS = 60_000L;

    /** root 读到 {@code mhz} 之后，这个结论能复用多久。 */
    static long reuseMs(int mhz) {
        return mhz > 0 ? REUSE_MS : FAILED_REUSE_MS;
    }

    /**
     * 系统报的 STA 状态的指纹，用来判断「变没变」。
     *
     * <p>有 MLO 链路时只用链路（频段/信道/状态）：多链路关联下 {@code getFrequency()} 可能跟着
     * 信号最强的那条链路来回跳，拿它做指纹会让每一拍都重跑一次 root 读数。链路顺序不算变化。
     * 没有 MLO 链路时就用系统报的频率。
     */
    static String fingerprint(int frameworkMhz, String[] mloLinks) {
        if (mloLinks != null && mloLinks.length > 0) {
            String[] sorted = mloLinks.clone();
            java.util.Arrays.sort(sorted);
            return "mlo:" + String.join("|", sorted);
        }
        return "f:" + frameworkMhz;
    }

    /**
     * 最近一次 STA 结论，连同当时系统报的指纹与它能复用多久。指纹没变且没过期时直接复用，
     * 不再跑 root 读数；指纹一变就重读。不可变，可跨线程发布。
     */
    static final class Verdict {
        final String fingerprint;
        final long at;
        final int mhz;
        final int widthMhz;
        final boolean timeShares;
        final long lifetimeMs;

        Verdict(String fingerprint, long at, int mhz, int widthMhz, boolean timeShares,
                long lifetimeMs) {
            this.fingerprint = fingerprint;
            this.at = at;
            this.mhz = mhz;
            this.widthMhz = widthMhz;
            this.timeShares = timeShares;
            this.lifetimeMs = lifetimeMs;
        }

        /** 一次 root 读数的结论：分时与否、能复用多久都由读到的频率定。 */
        static Verdict fromRoot(String fingerprint, long at, int mhz, int widthMhz) {
            return new Verdict(fingerprint, at, mhz, widthMhz, timeShares(mhz), reuseMs(mhz));
        }

        boolean usable(String currentFingerprint, long now) {
            return fingerprint != null && fingerprint.equals(currentFingerprint)
                    && now >= at && now - at < lifetimeMs;
        }
    }
}
