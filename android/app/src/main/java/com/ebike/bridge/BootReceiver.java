package com.ebike.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** 开机 / 应用更新后自动拉起桥接前台服务，用户无需手动打开 App。 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "EbikeBridge";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            return;
        }
        try {
            Intent svc = new Intent(context, BridgeService.class);
            svc.putExtra("origin", "开机自启(" + a + ")");
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            Log.i(TAG, "auto-start BridgeService on " + a);
        } catch (Exception e) {
            Log.e(TAG, "auto-start fail", e);
        }
    }
}
