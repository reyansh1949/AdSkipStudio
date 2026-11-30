package com.adskip.studio;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Path;
import android.os.SystemClock;
import android.os.Build;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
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
    private volatile boolean screenshotInFlight = false;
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

        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            // Receive events so changed app selections take effect without restarting
            // the service. No window content is inspected unless the package is
            // explicitly present in the user's allow-list below.
            info.packageNames = null;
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

            boolean adContext = hasAdContext(root, 0);
            Log.d(TAG, "Scan: package=" + packageName
                    + ", adContext=" + adContext);
            if (scanNodes(root, 0, adContext)) {
                lastClickTime = now;
                Log.i(TAG, "A visible Skip/Close control was activated in an allowed app.");
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not inspect the current accessibility window.", e);
        } finally {
            root.recycle();
        }
    }

    private boolean scanNodes(AccessibilityNodeInfo node, int depth, boolean adContext) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return false;

        String debugText = normalize(node.getText());
        String debugDesc = normalize(node.getContentDescription());
        String debugId = normalize(node.getViewIdResourceName());

        if (isSkipOrClose(debugText, adContext)
                || isSkipOrClose(debugDesc, adContext)
                || debugId.contains("skip") || debugId.contains("close")) {
            Log.d(TAG, "Candidate: adContext=" + adContext
                    + ", clickable=" + node.isClickable()
                    + ", enabled=" + node.isEnabled()
                    + ", text=" + debugText
                    + ", description=" + debugDesc
                    + ", viewId=" + debugId);
        }

        if (isSafeSkipControl(node, adContext)) {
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
                    clicked = scanNodes(child, depth + 1, adContext);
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
                    Bitmap wrapped = null;
                    Bitmap image = null;
                    HardwareBuffer buffer = null;
                    boolean handedToMlKit = false;
                    try {
                        buffer = result.getHardwareBuffer();
                        if (buffer == null) return;

                        wrapped = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                        if (wrapped == null) return;

                        image = wrapped.copy(Bitmap.Config.ARGB_8888, false);
                        if (image == null) return;

                        final Bitmap inputBitmap = image;
                        InputImage input = InputImage.fromBitmap(inputBitmap, 0);

                        textRecognizer.process(input)
                                .addOnSuccessListener(ocrExecutor, text -> {
                                    try {
                                        if (!getAllowedPackages().contains(expectedPackage)) return;
                                        SharedPreferences prefs = getSharedPreferences(
                                                "AdSkipPrefs", MODE_PRIVATE);
                                        if (!prefs.getBoolean("auto_skip_enabled", false)) return;
                                        activateOcrSkipIfPresent(expectedPackage, text);
                                    } finally {
                                        if (!inputBitmap.isRecycled()) inputBitmap.recycle();
                                        screenshotInFlight = false;
                                    }
                                })
                                .addOnFailureListener(ocrExecutor, error -> {
                                    Log.w(TAG, "On-device OCR failed.", error);
                                    if (!inputBitmap.isRecycled()) inputBitmap.recycle();
                                    screenshotInFlight = false;
                                });
                        handedToMlKit = true;
                    } catch (Exception e) {
                        Log.w(TAG, "Could not process screenshot for OCR.", e);
                    } finally {
                        // Release the HardwareBuffer-backed bitmap before closing its buffer.
                        if (wrapped != null && !wrapped.isRecycled()) {
                            wrapped.recycle();
                        }
                        if (buffer != null) buffer.close();

                        if (!handedToMlKit) {
                            if (image != null && !image.isRecycled()) image.recycle();
                            screenshotInFlight = false;
                        }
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
                if (isForbidden(label)) continue;
                if (!isSkipOrClose(label, true)) continue;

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

                    boolean adContext = hasAdContext(root, 0)
                            || hasOcrAdContext(recognized);
                    if (!isSkipOrClose(label, adContext)) continue;
                    if (clickNodeMatchingOcrBounds(root, textBounds, 0, adContext)) {
                        lastClickTime = SystemClock.elapsedRealtime();
                        Log.i(TAG, "OCR activated a visible Skip/Close control.");
                        return;
                    }

                    if (label.equals("close") && adContext && tapOcrClose(textBounds)) {
                        lastClickTime = SystemClock.elapsedRealtime();
                        Log.i(TAG, "Gesture tapped the OCR-confirmed visible Close control.");
                        return;
                    }
                } finally {
                    root.recycle();
                }
            }
        }
    }

    private boolean tapOcrClose(Rect bounds) {
        if (bounds == null || bounds.isEmpty()) return false;

        int width = getResources().getDisplayMetrics().widthPixels;
        int height = getResources().getDisplayMetrics().heightPixels;
        if (width <= 0 || height <= 0 || bounds.left < 0 || bounds.top < 0
                || bounds.right > width || bounds.bottom > height) {
            Log.d(TAG, "Ignoring OCR Close bounds outside display: " + bounds);
            return false;
        }

        Path path = new Path();
        path.moveTo(bounds.exactCenterX(), bounds.exactCenterY());
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 100))
                .build();
        return dispatchGesture(gesture, null, null);
    }

    private boolean clickNodeMatchingOcrBounds(AccessibilityNodeInfo node,
                                                Rect ocrBounds, int depth,
                                                boolean adContext) {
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
            // Require the clickable node itself to have a recognized skip/close label.
            boolean labeledControl =
                    isSkipOrClose(textLabel, adContext) || isSkipOrClose(descLabel, adContext);
            if (labeledControl) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean clicked;
                try {
                    clicked = clickNodeMatchingOcrBounds(child, ocrBounds, depth + 1, adContext);
                } finally {
                    child.recycle();
                }
                if (clicked) return true;
            }
        }
        return false;
    }

    private boolean isSafeSkipControl(AccessibilityNodeInfo node, boolean adContext) {
        if (!node.isEnabled()) return false;

        String text = normalize(node.getText());
        String description = normalize(node.getContentDescription());
        String viewId = normalize(node.getViewIdResourceName());

        // Never activate install/download/store calls-to-action.
        if (isForbidden(text) || isForbidden(description)) return false;

        // Exact visible labels only: no countdowns, guessed coordinates, or generic ad-area taps.
        if (isSkipOrClose(text, adContext) || isSkipOrClose(description, adContext)) return true;

        // Accept only identifiable ad-specific resource IDs in confirmed ad context.
        if (node.isClickable() && isButtonClass(node) && adContext) {
            return viewId.contains("skip_ad")
                    || viewId.contains("skipad")
                    || viewId.contains("close_ad")
                    || viewId.contains("closead")
                    || viewId.contains("ad_close")
                    || viewId.contains("close_button")
                    || viewId.contains("dismiss_ad");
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

    private boolean isSkipOrClose(String label, boolean adContext) {
        if (label.equals("skip ad") || label.equals("skip ads")
                || label.equals("close ad") || label.equals("dismiss ad")
                || label.equals("skip advertisement")
                || label.equals("close advertisement")
                || label.equals("विज्ञापन छोड़ें") || label.equals("विज्ञापन बंद करें")) {
            return true;
        }
        // A generic "Skip" or "Close" is ambiguous in ordinary app screens.
        return adContext && (label.equals("skip") || label.equals("close")
                || label.equals("dismiss") || label.equals("बंद करें"));
    }

    private boolean hasAdContext(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return false;

        if (containsAdCue(normalize(node.getText()))
                || containsAdCue(normalize(node.getContentDescription()))) {
            return true;
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean found;
                try {
                    found = hasAdContext(child, depth + 1);
                } finally {
                    child.recycle();
                }
                if (found) return true;
            }
        }
        return false;
    }

    private boolean hasOcrAdContext(Text recognized) {
        if (recognized == null) return false;
        for (Text.TextBlock block : recognized.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                if (containsAdCue(normalize(line.getText()))) return true;
            }
        }
        return false;
    }

    private boolean containsAdCue(String value) {
        if (value == null || value.isEmpty()) return false;
        return value.matches(".*\\bad\\b.*")
                || value.contains("advertisement")
                || value.contains("sponsored")
                || value.contains("विज्ञापन")
                || value.contains("विज्ञापित");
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
