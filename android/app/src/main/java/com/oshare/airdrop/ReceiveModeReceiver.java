package com.oshare.airdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.oshare.airdrop.net.CoexArbiter;
import com.oshare.airdrop.net.HotspotState;

/**
 * 接收来自控制中心展开面板的模式切换（所有人 10 分钟 / 接收关闭）。
 *
 * <p>面板优先走 {@link ReceiveModeService} 的绑定通道；广播只是绑定失败时的退路。应用被后台
 * 冻结时广播会被延迟投递，所以带时间戳的旧指令（超过 {@link #STALE_MS}）一律丢弃，免得过后
 * 才到的「接收关闭」把用户后来的操作盖掉。不带时间戳的是旧版 SystemUI 钩子发的，照旧执行。
 */
public final class ReceiveModeReceiver extends BroadcastReceiver {

    private static final String TAG = "OPAirDrop";
    public static final String ACTION_SET_RECEIVE_MODE = "com.oshare.airdrop.ACTION_SET_RECEIVE_MODE";
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_EVERYONE_10M = "EVERYONE_10M";
    public static final String MODE_OFF = "OFF";

    /** 面板发指令时的墙钟毫秒；0 表示旧版钩子，没带。 */
    public static final String EXTRA_AT = "at";

    /** 指令从面板发出到这里超过这么久，就当作被冻结积压的旧指令。 */
    static final long STALE_MS = 5_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_SET_RECEIVE_MODE.equals(intent.getAction())) {
            return;
        }
        applyMode(context.getApplicationContext(), intent.getStringExtra(EXTRA_MODE),
                intent.getLongExtra(EXTRA_AT, 0L), "broadcast");
    }

    /** 面板来的一条模式指令，广播与绑定两条通道共用。 */
    static void applyMode(Context app, String mode, long at, String via) {
        if (isStale(at, System.currentTimeMillis())) {
            Log.i(TAG, "tile-panel| ignored stale mode=" + mode + " via=" + via
                    + " (" + (System.currentTimeMillis() - at) + " ms old)");
            return;
        }
        Log.i(TAG, "tile-panel| set mode=" + mode + " via=" + via);

        if (MODE_EVERYONE_10M.equals(mode)) {
            if (HotspotState.active(app)) {
                Log.i(TAG, "tile-panel| hotspot active -> requesting coex resolve");
                CoexArbiter.requestResolve(app, () -> {
                    if (!HotspotState.active(app)) {
                        ReceiveService.enable(app, ReceiveService.DEFAULT_WINDOW_MINUTES);
                        ReceiveService.poke(app);
                    }
                    AirdropTile.refresh(app);
                });
                AirdropTile.refresh(app);
                return;
            }
            ReceiveService.enable(app, ReceiveService.DEFAULT_WINDOW_MINUTES);
            ReceiveService.poke(app);
            AirdropTile.refresh(app);
        } else if (MODE_OFF.equals(mode)) {
            ReceiveService.setManual(app, false);
            ReceiveService.apply(app);
            AirdropTile.refresh(app);
        }
    }

    /** {@code at} 为 0（旧版钩子没带）时不算旧；否则与 {@code now} 相差超过 {@link #STALE_MS} 就算。 */
    static boolean isStale(long at, long now) {
        return at > 0L && Math.abs(now - at) > STALE_MS;
    }
}
