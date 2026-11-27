package com.adskip.studio;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.Locale;

public class AdSkipAccessibilityService extends AccessibilityService {

    private long lastClickTime = 0;
    private static final long CLICK_DELAY = 1200;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        SharedPreferences prefs =
                getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);

        if (!prefs.getBoolean("auto_skip_enabled", false)) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastClickTime < CLICK_DELAY) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        try {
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

        if (isForbidden(label)) return false;

        if (node.isVisibleToUser() && node.isClickable()
                && isSkipOrClose(label)) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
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
