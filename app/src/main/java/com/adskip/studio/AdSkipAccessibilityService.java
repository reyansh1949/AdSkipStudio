package com.adskip.studio;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class AdSkipAccessibilityService extends AccessibilityService {

    private long lastClickTime = 0;
    private static final long CLICK_DELAY = 1200;

    private Set<String> getAllowedPackages() {
        SharedPreferences prefs =
                getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);

        Set<String> saved = prefs.getStringSet(
                "allowed_packages", new HashSet<>());

        return saved == null ? new HashSet<>() : new HashSet<>(saved);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();

        Set<String> allowed = getAllowedPackages();

        // No selected apps: stop the service.
        if (allowed.isEmpty()) {
            disableSelf();
            return;
        }

        AccessibilityServiceInfo info = getServiceInfo();

        if (info != null) {
            info.packageNames = allowed.toArray(new String[0]);
            info.notificationTimeout = 100;
            setServiceInfo(info);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;

        String packageName = event.getPackageName().toString();

        // Check the allowlist BEFORE accessing any screen content.
        if (!getAllowedPackages().contains(packageName)) return;

        SharedPreferences prefs =
                getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);

        if (!prefs.getBoolean("auto_skip_enabled", false)) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastClickTime < CLICK_DELAY) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        try {
            CharSequence rootPackage = root.getPackageName();

            // Ensure the active window belongs to the selected app.
            if (rootPackage == null ||
                    !packageName.equals(rootPackage.toString())) {
                return;
            }

            if (scanNodes(root)) {
                lastClickTime = now;
            }
        } finally {
            root.recycle();
        }
    }

    private boolean scanNodes(AccessibilityNodeInfo node) {
        if (node == null) return false;

        CharSequence textValue = node.getText();
        CharSequence descValue = node.getContentDescription();

        String text = textValue == null ? "" :
                textValue.toString().toLowerCase(Locale.ROOT);

        String desc = descValue == null ? "" :
                descValue.toString().toLowerCase(Locale.ROOT);

        String label = (text + " " + desc).trim();

        // Never click installation or store-related controls.
        if (isForbidden(label)) return false;

        if (node.isVisibleToUser() && node.isClickable()
                && isSkipOrClose(label)) {
            if (node.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);

            if (child != null) {
                boolean clicked = scanNodes(child);
                child.recycle();

                if (clicked) return true;
            }
        }

        return false;
    }

    private boolean isForbidden(String label) {
        return label.contains("install")
                || label.contains("google play")
                || label.contains("play store")
                || label.contains("download")
                || label.contains("get app");
    }

    private boolean isSkipOrClose(String label) {
        return label.equals("skip")
                || label.equals("skip ad")
                || label.equals("skip ads")
                || label.equals("close")
                || label.equals("close ad")
                || label.equals("dismiss")
                || label.equals("dismiss ad")
                || label.equals("×")
                || label.equals("✕")
                || label.equals("x");
    }

    @Override
    public void onInterrupt() {
    }
}
