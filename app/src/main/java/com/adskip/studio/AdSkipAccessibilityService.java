package com.adskip.studio;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.SystemClock;
import android.os.Build;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.view.Display;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class AdSkipAccessibilityService extends AccessibilityService {

    private static final String TAG = "AdSkip";
    private static final long CLICK_DELAY_MS = 1500L;
    private static final int MAX_DEPTH = 18;
    private long lastClickTime = 0L;
    private long lastScreenshotTime = 0L;
    private boolean screenshotInFlight = false;
    private final Executor ocrExecutor = Executors.newSingleThreadExecutor();
    private TextRecognizer textRecognizer;

    private Set<String> getAllowedPackages() {
        SharedPreferences prefs = getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);
        Set<String> saved = prefs.getStringSet("allowed_packages", new HashSet<>());
        return saved == null ? new HashSet<>() : new HashSet<>(saved);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        Set<String> allowed = getAllowedPackages();

        if (allowed.isEmpty()) {
            Log.i(TAG, "No apps selected; service will remain idle.");
            return;
        }

        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.packageNames = allowed.toArray(new String[0]);
            info.eventTypes =
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    | AccessibilityEvent.TYPE_VIEW_CLICKED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.notificationTimeout = 120;
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            setServiceInfo(info);
        }
        Log.i(TAG, "Service connected for " + allowed.size() + " selected apps.");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;

        String packageName = event.getPackageName().toString();
        if (!getAllowedPackages().contains(packageName)) return;

        SharedPreferences prefs = getSharedPreferences("AdSkipPrefs", MODE_PRIVATE);
        if (!prefs.getBoolean("auto_skip_enabled", false)) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastClickTime < CLICK_DELAY_MS) return;

        // OCR screenshot recognition is supported by Android 11+ AccessibilityService.
        // Keep it rate-limited and only run for explicitly selected apps.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !screenshotInFlight && now - lastScreenshotTime >= 1800L) {
            captureAndRecognizeScreen(packageName, now);
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        try {
            CharSequence rootPackage = root.getPackageName();
            if (rootPackage == null || !packageName.equals(rootPackage.toString())) return;

            if (scanNodes(root, 0)) {
                lastClickTime = now;
                Log.i(TAG, "A visible Skip/Close control was activated in an allowed app.");
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not inspect the current accessibility window.", e);
        } finally {
            root.recycle();
        }
    }

    private boolean scanNodes(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return false;

        if (isSafeSkipControl(node)) {
            AccessibilityNodeInfo target = findClickableTarget(node);
            if (target != null) {
                try {
                    Rect bounds = new Rect();
                    target.getBoundsInScreen(bounds);
                    boolean onScreen = bounds.width() > 0 && bounds.height() > 0
                            && bounds.right > 0 && bounds.bottom > 0;
                    if (onScreen && target.isEnabled()
                            && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true;
                    }
                } finally {
                    target.recycle();
                }
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean clicked = false;
                try {
                    clicked = scanNodes(child, depth + 1);
                } finally {
                    child.recycle();
                }
                if (clicked) return true;
            }
        }
        return false;
    }


    private void captureAndRecognizeScreen(String expectedPackage, long requestTime) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || screenshotInFlight) return;

        screenshotInFlight = true;
        lastScreenshotTime = requestTime;

        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, ocrExecutor,
                    new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    Bitmap bitmap = null;
                    HardwareBuffer buffer = null;
                    try {
                        buffer = result.getHardwareBuffer();
                        if (buffer == null) return;

                        bitmap = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (bitmap == null) return;

                        final Bitmap image = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                        InputImage input = InputImage.fromBitmap(image, 0);

                        textRecognizer.process(input)
                                .addOnSuccessListener(ocrExecutor, text -> {
                                    try {
                                        if (!getAllowedPackages().contains(expectedPackage)) return;
                                        SharedPreferences prefs = getSharedPreferences(
                                                "AdSkipPrefs", MODE_PRIVATE);
                                        if (!prefs.getBoolean("auto_skip_enabled", false)) return;
                                        activateOcrSkipIfPresent(expectedPackage, text);
                                    } finally {
                                        image.recycle();
                                    }
                                })
                                .addOnFailureListener(ocrExecutor, error -> {
                                    Log.w(TAG, "On-device OCR failed.", error);
                                    image.recycle();
                                });
                    } catch (Exception e) {
                        Log.w(TAG, "Could not process screenshot for OCR.", e);
                        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                    } finally {
                        if (buffer != null) buffer.close();
                        screenshotInFlight = false;
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    screenshotInFlight = false;
                    Log.d(TAG, "Screenshot unavailable; accessibility text scan remains active. Code="
                            + errorCode);
                }
            });
        } catch (SecurityException | IllegalStateException e) {
            screenshotInFlight = false;
            Log.w(TAG, "Screenshot capture is unavailable on this device/window.", e);
        }
    }

    private void activateOcrSkipIfPresent(String expectedPackage, Text recognized) {
        if (recognized == null) return;

        for (Text.TextBlock block : recognized.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                String label = normalize(line.getText());
                if (!isSkipOrClose(label) || isForbidden(label)) continue;

                Rect textBounds = line.getBoundingBox();
                if (textBounds == null) continue;

                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) return;
                try {
                    CharSequence activePackage = root.getPackageName();
                    if (activePackage == null
                            || !expectedPackage.equals(activePackage.toString())
                            || !getAllowedPackages().contains(expectedPackage)) {
                        return;
                    }

                    if (clickNodeMatchingOcrBounds(root, textBounds, 0)) {
                        lastClickTime = SystemClock.elapsedRealtime();
                        Log.i(TAG, "OCR recognized and activated a visible Skip Ad control.");
                        return;
                    }
                } finally {
                    root.recycle();
                }
            }
        }
    }

    private boolean clickNodeMatchingOcrBounds(AccessibilityNodeInfo node,
                                                Rect ocrBounds, int depth) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return false;

        Rect nodeBounds = new Rect();
        node.getBoundsInScreen(nodeBounds);

        // Require an actual clickable UI node that overlaps the OCR text region.
        if (node.isClickable() && node.isEnabled()
                && Rect.intersects(nodeBounds, ocrBounds)
                && nodeBounds.width() > 0 && nodeBounds.height() > 0) {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String textLabel = normalize(text);
            String descLabel = normalize(desc);
            String className = node.getClassName() == null ? ""
                    : node.getClassName().toString().toLowerCase(Locale.ROOT);
            long nodeArea = (long) nodeBounds.width() * nodeBounds.height();
            long textArea = Math.max(1L,
                    (long) ocrBounds.width() * ocrBounds.height());

            // OCR can identify text that is absent from the accessibility label.
            // In that case, require a button-like node tightly surrounding the OCR text.
            boolean labeledControl = isSkipOrClose(textLabel) || isSkipOrClose(descLabel);
            boolean buttonLike = className.contains("button")
                    || className.contains("imagebutton");
            boolean tightButtonBounds = nodeArea <= textArea * 16L;
            if (labeledControl || (buttonLike && tightButtonBounds)) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean clicked;
                try {
                    clicked = clickNodeMatchingOcrBounds(child, ocrBounds, depth + 1);
                } finally {
                    child.recycle();
                }
                if (clicked) return true;
            }
        }
        return false;
    }

    private boolean isSafeSkipControl(AccessibilityNodeInfo node) {
        if (!node.isEnabled()) return false;

        String text = normalize(node.getText());
        String description = normalize(node.getContentDescription());
        String viewId = normalize(node.getViewIdResourceName());

        // Never activate install/download/store calls-to-action.
        if (isForbidden(text) || isForbidden(description)) return false;

        // Exact visible labels only: no countdowns, guessed coordinates, or generic ad-area taps.
        if (isSkipOrClose(text) || isSkipOrClose(description)) return true;

        // Resource IDs are considered only when the node is a real clickable control.
        if (node.isClickable() && isButtonClass(node)
                && (viewId.contains("skip_ad") || viewId.contains("skipad")
                || viewId.contains("close_ad") || viewId.contains("closead"))) {
            return true;
        }
        return false;
    }

    private AccessibilityNodeInfo findClickableTarget(AccessibilityNodeInfo node) {
        if (node.isClickable()) return AccessibilityNodeInfo.obtain(node);

        AccessibilityNodeInfo parent = node.getParent();
        int levels = 0;
        while (parent != null && levels++ < 4) {
            if (parent.isVisibleToUser() && parent.isEnabled() && parent.isClickable()) {
                return parent; // caller recycles the returned node
            }
            AccessibilityNodeInfo next = parent.getParent();
            parent.recycle();
            parent = next;
        }
        if (parent != null) parent.recycle();
        return null;
    }

    private boolean isButtonClass(AccessibilityNodeInfo node) {
        CharSequence className = node.getClassName();
        if (className == null) return false;
        String value = className.toString().toLowerCase(Locale.ROOT);
        return value.contains("button") || value.contains("imagebutton");
    }

    private String normalize(CharSequence value) {
        return value == null ? "" : value.toString()
                .trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private boolean isForbidden(String label) {
        return label.contains("install") || label.contains("google play")
                || label.contains("play store") || label.contains("download")
                || label.contains("get app") || label.contains("learn more")
                || label.contains("shop now") || label.contains("buy now");
    }

    private boolean isSkipOrClose(String label) {
        return label.equals("skip") || label.equals("skip ad")
                || label.equals("skip ads") || label.equals("close ad")
                || label.equals("dismiss ad");
    }

    @Override
    public void onInterrupt() {
        Log.i(TAG, "Accessibility service interrupted.");
    }

    @Override
    public void onDestroy() {
        if (textRecognizer != null) {
            textRecognizer.close();
            textRecognizer = null;
        }
        super.onDestroy();
    }
}
