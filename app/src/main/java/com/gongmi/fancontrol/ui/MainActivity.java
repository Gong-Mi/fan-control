package com.gongmi.fancontrol.ui;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.core.Curve;
import com.gongmi.fancontrol.core.Telemetry;
import com.gongmi.fancontrol.core.Thermal;
import com.gongmi.fancontrol.service.FanService;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.slider.Slider;

public class MainActivity extends AppCompatActivity implements Telemetry.Listener {
    private FanGaugeView gauge;
    private MaterialButtonToggleGroup modeGroup;
    private MaterialButton btnPower;
    private TextView tvServiceState, tvTempSlot, tvTempValue, tvCurveTarget, tvManualValue, tvStatus;
    private View cardManual;
    private Slider sliderPwm;
    private CurvePreviewView curvePreview;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean suppressMode;
    private boolean uiReady;
    private boolean sliderTouching;
    private int renderedMode = -1;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Config.init(this);
        setContentView(R.layout.activity_main);

        gauge = findViewById(R.id.gauge);
        modeGroup = findViewById(R.id.mode_group);
        btnPower = findViewById(R.id.btn_power);
        tvServiceState = findViewById(R.id.tv_service_state);
        tvTempSlot = findViewById(R.id.tv_temp_slot);
        tvTempValue = findViewById(R.id.tv_temp_value);
        tvCurveTarget = findViewById(R.id.tv_curve_target);
        tvManualValue = findViewById(R.id.tv_manual_value);
        tvStatus = findViewById(R.id.tv_status);
        tvStatus.setOnClickListener(v -> retryRoot());
        cardManual = findViewById(R.id.card_manual);
        sliderPwm = findViewById(R.id.slider_pwm);
        curvePreview = findViewById(R.id.curve_preview);

        findViewById(R.id.btn_settings).setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        findViewById(R.id.btn_edit_curve).setOnClickListener(v ->
                startActivity(new Intent(this, CurveActivity.class)));
        findViewById(R.id.btn_temp_slot).setOnClickListener(v -> chooseTempSlot());

        setupModeGroup();
        setupSlider();
        setupPresets();
        setupPower();

        sliderPwm.setValue(Config.manualPwm());
        renderManualPwm(Config.manualPwm());
        curvePreview.setCurve(Config.curve());
        askNotificationPermission();
        update(Telemetry.get());
        uiReady = true;
    }

    private void setupModeGroup() {
        modeGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked || suppressMode || !uiReady) return;
            int mode;
            if (checkedId == R.id.btn_manual) mode = Config.MODE_MANUAL;
            else if (checkedId == R.id.btn_system) mode = Config.MODE_SYSTEM;
            else mode = Config.MODE_AUTO;
            startService(sendAction(FanService.ACTION_SET_MODE)
                    .putExtra(FanService.EXTRA_MODE, mode));
        });
    }

    private void setupSlider() {
        sliderPwm.addOnChangeListener((slider, value, fromUser) -> {
            if (!fromUser) return;
            renderManualPwm(Math.round(value));
        });
        sliderPwm.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override public void onStartTrackingTouch(@NonNull Slider slider) {
                sliderTouching = true;
            }

            @Override public void onStopTrackingTouch(@NonNull Slider slider) {
                sliderTouching = false;
                int pwm = Math.round(slider.getValue());
                Config.setManualPwm(pwm);
                Intent i = sendAction(FanService.ACTION_SET_PWM)
                        .putExtra(FanService.EXTRA_PWM, pwm);
                startService(i);
            }
        });
    }

    private void setupPresets() {
        bindPreset(R.id.btn_preset_off, Config.PRESET_OFF);
        bindPreset(R.id.btn_preset_silent, Config.PRESET_SILENT);
        bindPreset(R.id.btn_preset_fast, Config.PRESET_FAST);
        bindPreset(R.id.btn_preset_max, Config.PRESET_MAX);
    }

    private void bindPreset(int viewId, int pwm) {
        findViewById(viewId).setOnClickListener(v -> {
            Config.setManualPwm(pwm);
            sliderPwm.setValue(pwm);
            renderManualPwm(pwm);
            startService(sendAction(FanService.ACTION_SET_PRESET)
                    .putExtra(FanService.EXTRA_PWM, pwm));
        });
    }

    private void setupPower() {
        btnPower.setOnClickListener(v -> {
            if (FanService.isRunning()) {
                FanService.stop(this);
            } else {
                FanService.start(this);
            }
            handler.postDelayed(this::syncPowerButton, 250);
            handler.postDelayed(this::syncPowerButton, 1200);
        });
    }

    private Intent sendAction(String action) {
        return new Intent(this, FanService.class).setAction(action);
    }

    private void chooseTempSlot() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.temp_source)
                .setItems(Thermal.SLOT_NAMES, (dialog, which) -> {
                    Config.setTempSlot(which);
                    tvTempSlot.setText(Thermal.SLOT_NAMES[which]);
                    startService(sendAction(FanService.ACTION_RELOAD));
                })
                .show();
    }

    private void retryRoot() {
        if (!FanService.isRunning()) {
            Toast.makeText(this, "先启动风扇服务", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Telemetry.get().rootOk) {
            Toast.makeText(this, "Root 已授权", Toast.LENGTH_SHORT).show();
            return;
        }
        startService(new Intent(this, FanService.class).setAction(FanService.ACTION_RETRY_ROOT));
        Toast.makeText(this, "正在重试 Root 授权", Toast.LENGTH_SHORT).show();
    }

    private void askNotificationPermission() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        Telemetry.addListener(this);
        update(Telemetry.get());
        syncPowerButton();
    }

    @Override protected void onStop() {
        Telemetry.removeListener(this);
        super.onStop();
    }

    @Override public void onSnapshot(Telemetry.Snapshot snapshot) {
        runOnUiThread(() -> update(snapshot));
    }

    private void update(Telemetry.Snapshot s) {
        gauge.setData(s.rpm, s.pwm, s.temperatureValid ? s.temp : -1);
        tvTempValue.setText(s.temperatureValid ? s.temp + "°" : "--");
        if (s.tempSlot >= 0 && s.tempSlot < Thermal.SLOT_COUNT) {
            tvTempSlot.setText(Thermal.SLOT_NAMES[s.tempSlot]);
        }
        tvCurveTarget.setText(s.temperatureValid && s.targetPwm >= 0
                ? "目标 " + s.targetPwm + "%" : "--");

        curvePreview.setCurve(Config.curve());
        curvePreview.setTemp(s.temperatureValid ? s.temp : -1);

        suppressMode = true;
        if (renderedMode != s.mode) {
            if (s.mode == Config.MODE_MANUAL) modeGroup.check(R.id.btn_manual);
            else if (s.mode == Config.MODE_SYSTEM) modeGroup.check(R.id.btn_system);
            else modeGroup.check(R.id.btn_auto);
            renderedMode = s.mode;
        }
        suppressMode = false;

        cardManual.setVisibility(s.mode == Config.MODE_MANUAL ? View.VISIBLE : View.GONE);
        if (!sliderTouching) {
            int manual = Config.manualPwm();
            if (Math.round(sliderPwm.getValue()) != manual) sliderPwm.setValue(manual);
            renderManualPwm(manual);
        }

        String status = "Root: " + (s.rootOk ? "OK" : "不可用（点此重试）") + "\n"
                + "转速源: " + (s.speedFresh ? "传感器" : "无数据") + "\n"
                + "PWM: " + (s.pwm >= 0 ? s.pwm + "%" : "--")
                + "   目标: " + (s.targetPwm >= 0 ? s.targetPwm + "%" : "--") + "\n"
                + "间隔: " + Config.intervalMs() + "ms\n"
                + "状态: " + s.note;
        tvStatus.setText(status);
        syncPowerButton();
    }

    private void renderManualPwm(int pwm) {
        if (pwm > 0 && pwm < 30) {
            tvManualValue.setText(pwm + "% · 马达电啸刺耳");
            tvManualValue.setTextColor(0xFFFF6E6E);
        } else {
            tvManualValue.setText(pwm + "%");
            tvManualValue.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        }
    }

    private void syncPowerButton() {
        boolean running = FanService.isRunning();
        tvServiceState.setText(running ? R.string.service_running : R.string.service_stopped);
        tvServiceState.setTextColor(ContextCompat.getColor(this,
                running ? R.color.good : R.color.text_secondary));
        btnPower.setText(running ? R.string.stop_service : R.string.start_service);
    }
}
