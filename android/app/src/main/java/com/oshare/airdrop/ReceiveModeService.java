package com.oshare.airdrop;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;

/**
 * 控制中心展开面板（「所有人（10 分钟）/ 接收关闭」）把模式送进来的通道。
 *
 * <p>面板以前只发广播。ColorOS 的后台冻结（OplusHansManager）冻住本应用时，广播被延迟投递
 * （{@code setDeferPolicy … defer: true}）：选项点了不生效，等应用因为别的事解冻，积压的旧
 * 指令才一起送到，还会盖掉用户之后的操作。直接点磁贴不受影响，因为 SystemUI 要先绑定磁贴
 * 服务，冻结管理器对绑定会立刻解冻（{@code unfreeze … reason: BindService}）。
 *
 * <p>所以面板改为绑定这个服务、用 {@link Messenger} 把模式直接送进来：绑定本身就解冻了进程。
 * 只有 SystemUI 持有 {@code STATUS_BAR_SERVICE}，清单里用它挡住其它应用。
 */
public final class ReceiveModeService extends Service {

    /** 面板发来的唯一消息：data 里带 {@link ReceiveModeReceiver#EXTRA_MODE} 与 {@link ReceiveModeReceiver#EXTRA_AT}。 */
    public static final int MSG_SET_MODE = 1;

    private final Messenger messenger = new Messenger(new Handler(Looper.getMainLooper()) {
        @Override
        public void handleMessage(Message msg) {
            if (msg.what != MSG_SET_MODE) {
                return;
            }
            Bundle data = msg.getData();
            if (data == null) {
                return;
            }
            ReceiveModeReceiver.applyMode(getApplicationContext(),
                    data.getString(ReceiveModeReceiver.EXTRA_MODE),
                    data.getLong(ReceiveModeReceiver.EXTRA_AT, 0L),
                    "bind");
        }
    });

    @Override
    public IBinder onBind(Intent intent) {
        return messenger.getBinder();
    }
}
