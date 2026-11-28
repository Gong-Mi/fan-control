package com.gongmi.fancontrol.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.core.Telemetry;
import com.gongmi.fancontrol.ui.MainActivity;

public class FanWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        Telemetry.Snapshot s = Telemetry.get();
        for (int id : ids) {
            manager.updateAppWidget(id, render(context, s.rpm, s.pwm, s.temp, s.mode));
        }
    }

    public static void updateAll(Context context, int rpm, int pwm, int temp, int mode) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        if (manager == null) return;
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, FanWidget.class));
        if (ids == null || ids.length == 0) return;
        RemoteViews views = render(context, rpm, pwm, temp, mode);
        for (int id : ids) manager.updateAppWidget(id, views);
    }

    private static RemoteViews render(Context context, int rpm, int pwm, int temp, int mode) {
        RemoteViews v = new RemoteViews(context.getPackageName(), R.layout.widget_fan);
        v.setTextViewText(R.id.widget_mode, modeName(mode));
        v.setTextViewText(R.id.widget_rpm, rpm > 0 ? rpm + " rpm" : "--");
        v.setTextViewText(R.id.widget_temp, (temp > 0 ? temp + "°C" : "--") + " · "
                + (pwm >= 0 ? pwm + "%" : "--"));
        Intent open = new Intent(context, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(context, 20, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.widget_mode, pi);
        v.setOnClickPendingIntent(R.id.widget_rpm, pi);
        v.setOnClickPendingIntent(R.id.widget_temp, pi);
        return v;
    }

    private static String modeName(int mode) {
        switch (mode) {
            case Config.MODE_MANUAL: return "手动";
            case Config.MODE_SYSTEM: return "系统";
            default: return "自动";
        }
    }
}
