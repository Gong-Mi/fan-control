package com.gongmi.fancontrol.ui;

import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Config;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;

public class SettingsActivity extends AppCompatActivity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Config.init(this);
        setContentView(R.layout.activity_settings);

        MaterialSwitch boot = findViewById(R.id.sw_boot);
        MaterialSwitch screenOff = findViewById(R.id.sw_screen_off);
        MaterialSwitch charge = findViewById(R.id.sw_charge);
        Slider interval = findViewById(R.id.slider_interval);
        TextView tvInterval = findViewById(R.id.tv_interval);
        TextView tvVersion = findViewById(R.id.tv_version);

        boot.setChecked(Config.bootStart());
        screenOff.setChecked(Config.screenOffStop());
        charge.setChecked(Config.chargeBoost());

        boot.setOnCheckedChangeListener((v, checked) -> Config.setBootStart(checked));
        screenOff.setOnCheckedChangeListener((v, checked) -> Config.setScreenOffStop(checked));
        charge.setOnCheckedChangeListener((v, checked) -> Config.setChargeBoost(checked));

        long seconds = Math.max(1, Math.min(5, Config.intervalMs() / 1000));
        interval.setValue(seconds);
        tvInterval.setText(seconds + ".0s");
        interval.addOnChangeListener((slider, value, fromUser) -> {
            tvInterval.setText(((int) value) + ".0s");
            if (fromUser) Config.setIntervalMs(((int) value) * 1000L);
        });

        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            tvVersion.setText("Fan Control " + version);
        } catch (PackageManager.NameNotFoundException e) {
            tvVersion.setText("Fan Control");
        }
    }
}
