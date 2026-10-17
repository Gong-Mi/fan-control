package com.gongmi.fancontrol;

import android.app.Application;

import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.util.Logs;

public class FanApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Config.init(this);
        Logs.i("App", "冷启动");
    }
}
