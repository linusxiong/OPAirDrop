package com.oshare.airdrop.net;

/**
 * 「STA 与 ch149 上的 AWDL 抢同一个 MAC」这一个判据，纯函数，可在 JVM 单测里跑。
 *
 * <p>两个功能共用它：传输期的「大文件独占 5G」（{@link RadioSession}）与空闲时的「空闲让路 Wi-Fi」
 * （{@link AwdlPower}）。两份判据会各说各话，所以只留一份。
 *
 * <p>冲突：149 以外的 5 GHz（含 DFS，固件跑 MCC；ch36 + ch149 这一对在一加 15T 上实测也没拆成 SBS），
 * 或同在 149 但 STA 频宽窄于 80 MHz（把 80 MHz 接收从 ~80 MB/s 拖到 ~15 MB/s）。
 * 不冲突：2.4 GHz（DBS）、149 上 80 MHz 及以上（SCC）、未连接。6 GHz 暂按不冲突处理：
 * 没有实测，宁可不藏手机（待用 6 GHz AP 看 {@code OPAIRSHARECOEXHW} 与测速后再定）。
 */
final class StaBand {

    private StaBand() {}

    static boolean conflicting5g(int mhz, int widthMhz) {
        if (mhz < 5000 || mhz >= 5955) {
            return false;
        }
        return mhz != 5745 || (widthMhz > 0 && widthMhz < 80);
    }
}
