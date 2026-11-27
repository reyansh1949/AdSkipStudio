package com.adskip.studio;

import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Switch;
import android.graphics.Color;
import android.graphics.Typeface;

public class MainActivity extends Activity {

    private SharedPreferences prefs;
    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(28, 40, 28, 28);
        root.setBackgroundColor(Color.rgb(245, 247, 250));

        TextView title = new TextView(this);
        title.setText("AdSkip Studio");
        title.setTextSize(28);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.rgb(30, 50, 90));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Automatic Skip & Close Assistant");
        subtitle.setTextSize(14);
        subtitle.setTextColor(Color.DKGRAY);
        subtitle.setPadding(0, 8, 0, 30);
        root.addView(subtitle);

        Switch autoSwitch = new Switch(this);
        autoSwitch.setText("Auto Skip");
        autoSwitch.setTextSize(18);
        autoSwitch.setPadding(0, 15, 0, 15);
        autoSwitch.setChecked(prefs.getBoolean("auto_skip_enabled", false));
        root.addView(autoSwitch);

        autoSwitch.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("auto_skip_enabled", checked).apply();
            updateStatus();
        });

        statusText = new TextView(this);
        statusText.setTextSize(15);
        statusText.setTextColor(Color.rgb(50, 70, 90));
        statusText.setPadding(0, 20, 0, 25);
        root.addView(statusText);

        Button permissionButton = new Button(this);
        permissionButton.setText("Enable Accessibility Service");
        root.addView(permissionButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        permissionButton.setOnClickListener(v -> {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        });

        TextView info = new TextView(this);
        info.setText(
            "AdSkip only targets detected Skip or Close controls.\\n" +
            "It will not click Install or Google Play buttons.\\n\\n" +
            "Accessibility access is optional and must be enabled by you."
        );
        info.setTextSize(13);
        info.setTextColor(Color.GRAY);
        info.setPadding(0, 28, 0, 0);
        root.addView(info);

        setContentView(root);
        updateStatus();
    }

    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        );

        String serviceName = getPackageName() +
                "/.AdSkipAccessibilityService";

        return enabled != null &&
                (enabled.contains(serviceName) ||
                 enabled.contains(getPackageName() + "/com.adskip.studio.AdSkipAccessibilityService"));
    }

    private void updateStatus() {
        if (statusText == null) return;

        boolean enabled = isAccessibilityEnabled();
        boolean auto = prefs.getBoolean("auto_skip_enabled", false);

        statusText.setText(
            "Accessibility: " + (enabled ? "Enabled" : "Not enabled") +
            "\nAuto Skip: " + (auto ? "ON" : "OFF")
        );
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }
}
