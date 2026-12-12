package com.yinhai.tvguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启（可在预警设置里关掉）。 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            if (TrafficEngine.get(context).bootEnabled()) {
                MonitorService.start(context);
            }
            // 禁网名单非空且 VPN 已授权过，开机恢复禁网
            if (!TrafficEngine.get(context).blockedPkgs().isEmpty()
                    && android.net.VpnService.prepare(context) == null) {
                context.startService(new Intent(context, BlockVpnService.class));
            }
        }
    }
}
