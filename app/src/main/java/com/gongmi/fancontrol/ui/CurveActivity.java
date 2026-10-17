package com.gongmi.fancontrol.ui;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.gongmi.fancontrol.R;
import com.gongmi.fancontrol.core.Config;
import com.gongmi.fancontrol.core.Curve;
import com.gongmi.fancontrol.service.FanService;

public class CurveActivity extends AppCompatActivity {
    private CurveEditorView editor;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Config.init(this);
        setContentView(R.layout.activity_curve);
        editor = findViewById(R.id.curve_editor);
        editor.setCurve(Config.curve());

        findViewById(R.id.btn_preset_quiet).setOnClickListener(v -> editor.setCurve(Curve.quiet()));
        findViewById(R.id.btn_preset_balanced).setOnClickListener(v -> editor.setCurve(Curve.balanced()));
        findViewById(R.id.btn_preset_perf).setOnClickListener(v -> editor.setCurve(Curve.performance()));
        findViewById(R.id.btn_reset_curve).setOnClickListener(v -> editor.setCurve(Curve.defaults()));

        findViewById(R.id.btn_save_curve).setOnClickListener(v -> {
            Curve c = editor.getCurve();
            String error = c.validate();
            if (error != null) {
                Toast.makeText(this, error, Toast.LENGTH_SHORT).show();
                return;
            }
            Config.setCurveJson(c.serialize());
            if (FanService.isRunning()) {
                startService(new Intent(this, FanService.class)
                        .setAction(FanService.ACTION_RELOAD));
            }
            Toast.makeText(this, "曲线已保存", Toast.LENGTH_SHORT).show();
            finish();
        });
    }
}
