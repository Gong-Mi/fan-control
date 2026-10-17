package com.gongmi.fancontrol;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.service.FanService;
import com.gongmi.fancontrol.util.Logs;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Config.init(context);
        if (!Config.bootStart()) return;
        try {
            FanService.start(context);
            Logs.i("Boot", "开机启动控制服务");
        } catch (Exception e) {
            Logs.e("Boot", "启动失败: " + e);
        }
    }
}
