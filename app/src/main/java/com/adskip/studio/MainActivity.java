
package com.adskip.studio;

import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Switch;
import android.widget.CheckBox;
import android.widget.ScrollView;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private SharedPreferences prefs;
    private TextView statusText;
    private LinearLayout appList;
    private final List<CheckBox> appChecks = new ArrayList<>();

    private static final String PREF_APPS = "allowed_packages";

    private boolean isSensitivePackage(String p) {
        String s = p.toLowerCase();

        String[] blocked = {
            "googlepay", "gpay", "phonepe",
            "paytm", "bhim", "mobikwik",
            "freecharge", "amazonpay",
             "paypal", "bank", "banking", "sbi", "hdfc", "icici",
            "axis", "kotak", "canara", "pnb", "unionbank",
            "wallet", "password", "authenticator"
        };

        for (String item : blocked) {
            if (s.contains(item)) return true;
        }

        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 30, 24, 24);
        root.setBackgroundColor(Color.rgb(245, 247, 250));

        TextView title = new TextView(this);
        title.setText("AdSkip Studio");
        title.setTextSize(28);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.rgb(30, 50, 90));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("App-Specific Ad Skip Assistant");
        subtitle.setTextSize(14);
        subtitle.setPadding(0, 8, 0, 18);
        root.addView(subtitle);

        Switch autoSwitch = new Switch(this);
        autoSwitch.setText("Auto Skip");
        autoSwitch.setTextSize(18);
        autoSwitch.setChecked(
            prefs.getBoolean("auto_skip_enabled", false)
        );
        root.addView(autoSwitch);

        autoSwitch.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit()
                .putBoolean("auto_skip_enabled", checked)
                .apply();
            updateStatus();
        });

        TextView heading = new TextView(this);
        heading.setText("Select Apps");
        heading.setTextSize(20);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setPadding(0, 24, 0, 8);
        root.addView(heading);

        TextView warning = new TextView(this);
        warning.setText(
            "Only apps selected below will be monitored. " +
            "Sensitive apps are excluded where recognized."
        );
        warning.setTextSize(13);
        warning.setTextColor(Color.DKGRAY);
        root.addView(warning);

        ScrollView scroll = new ScrollView(this);
        appList = new LinearLayout(this);
        appList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(appList);

        LinearLayout.LayoutParams scrollParams =
            new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1
            );
        scrollParams.topMargin = 12;
        root.addView(scroll, scrollParams);

        loadApps();

        Button saveButton = new Button(this);
        saveButton.setText("Save App Selection");
        root.addView(saveButton);

        saveButton.setOnClickListener(v -> saveApps());

        Button permissionButton = new Button(this);
        permissionButton.setText("Enable Accessibility Service");
        root.addView(permissionButton);

        permissionButton.setOnClickListener(v ->
            startActivity(
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            )
        );

        statusText = new TextView(this);
        statusText.setTextSize(14);
        statusText.setPadding(0, 15, 0, 10);
        root.addView(statusText);

        TextView info = new TextView(this);
        info.setText(
            "AdSkip only checks selected apps for visible Skip or Close controls.\n" +
            "On Android 11+, OCR may inspect screenshots locally for visible Skip Ad labels.\n" +
            "Screenshots are not uploaded. Accessibility access must be enabled by you."
        );
        info.setTextSize(12);
        info.setTextColor(Color.GRAY);
        info.setPadding(0, 12, 0, 0);
        root.addView(info);

        setContentView(root);
        updateStatus();
    }

    private void loadApps() {
        appList.removeAllViews();
        appChecks.clear();

        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);

        PackageManager pm = getPackageManager();
        List<ResolveInfo> apps =
            pm.queryIntentActivities(intent, 0);

        Collections.sort(apps, Comparator.comparing(
            a -> a.loadLabel(pm).toString().toLowerCase()
        ));

        Set<String> saved = prefs.getStringSet(
            PREF_APPS, new HashSet<>()
        );

        for (ResolveInfo app : apps) {
            String packageName =
                app.activityInfo.packageName;

            if (packageName.equals(getPackageName())) continue;
            if (isSensitivePackage(packageName)) continue;

            String label = app.loadLabel(pm).toString();

            CheckBox check = new CheckBox(this);
            check.setText(label);
            check.setTextSize(16);
            check.setPadding(4, 8, 4, 8);
            check.setTag(packageName);
            check.setChecked(saved.contains(packageName));

            appList.addView(check);
            appChecks.add(check);
        }

        if (appChecks.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No eligible launcher apps found.");
            appList.addView(empty);
        }
    }

    private void saveApps() {
        Set<String> selected = new HashSet<>();

        for (CheckBox check : appChecks) {
            if (check.isChecked()) {
                selected.add((String) check.getTag());
            }
        }

        prefs.edit()
            .putStringSet(PREF_APPS, selected)
            .apply();

        Toast.makeText(
            this,
            selected.size() + " apps saved. Restart Accessibility Service to apply changes.",
            Toast.LENGTH_LONG
        ).show();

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
             enabled.contains(
                getPackageName() +
                "/com.adskip.studio.AdSkipAccessibilityService"
             ));
    }

    private void updateStatus() {
        if (statusText == null) return;

        boolean enabled = isAccessibilityEnabled();
        boolean auto =
            prefs.getBoolean("auto_skip_enabled", false);

        Set<String> selected =
            prefs.getStringSet(PREF_APPS, new HashSet<>());

        statusText.setText(
            "Accessibility: " +
            (enabled ? "Enabled" : "Not enabled") +
            "\nAuto Skip: " + (auto ? "ON" : "OFF") +
            "\nSelected Apps: " + selected.size()
        );
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }
}
	
