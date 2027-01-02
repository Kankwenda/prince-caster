package com.prince.caster;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Execute les commandes du PC. Actif seulement si l'utilisateur l'a autorise. */
public class ControlService extends AccessibilityService {
    static final byte TOUCH = 10;
    static final byte BUTTON = 11;
    static final byte TEXT = 12;
    static final byte ERASE = 13;
    static final byte ENTER = 14;

    static volatile ControlService instance;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    /** video = taille envoyee au PC, screen = taille reelle de l'ecran. */
    static void run(byte type, byte[] data, int videoW, int videoH, int screenW, int screenH) {
        MAIN.post(() -> {
            ControlService s = instance;
            if (s == null || !ShareService.allowControl || videoW == 0) return;
            try {
                if (type == TOUCH) {
                    ByteBuffer b = ByteBuffer.wrap(data);
                    float scale = Math.min(videoW / (float) screenW, videoH / (float) screenH);
                    float left = (videoW - screenW * scale) / 2;
                    float top = (videoH - screenH * scale) / 2;
                    float[] p = new float[4];
                    for (int i = 0; i < 4; i++) {
                        boolean isX = i % 2 == 0;
                        float v = (b.getFloat() * (isX ? videoW : videoH) - (isX ? left : top)) / scale;
                        p[i] = Math.max(0, Math.min(v, (isX ? screenW : screenH) - 1));
                    }
                    s.touch(p, b.getInt());
                } else if (type == BUTTON && data.length == 1) {
                    int[] actions = {GLOBAL_ACTION_BACK, GLOBAL_ACTION_HOME, GLOBAL_ACTION_RECENTS};
                    if (data[0] >= 0 && data[0] < actions.length) s.performGlobalAction(actions[data[0]]);
                } else if (type == TEXT) {
                    s.type(new String(data, StandardCharsets.UTF_8), false);
                } else if (type == ERASE) {
                    s.type("", true);
                } else if (type == ENTER && Build.VERSION.SDK_INT >= 30) {
                    AccessibilityNodeInfo node = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (node != null) {
                        node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                    }
                }
            } catch (Exception ignored) {
                // Commande invalide : on l'ignore.
            }
        });
    }

    private void touch(float[] p, int duration) {
        Path path = new Path();
        path.moveTo(p[0], p[1]);
        if (p[0] != p[2] || p[1] != p[3]) path.lineTo(p[2], p[3]);
        int ms = Math.max(30, Math.min(duration, 3000));
        dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, ms)).build(), null, null);
    }

    private void type(String added, boolean erase) {
        AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        // Les mots de passe ne se saisissent que sur le telephone.
        if (node == null || !node.isEditable() || node.isPassword()) return;
        CharSequence old = node.getText();
        if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText()) old = null;
        StringBuilder text = new StringBuilder(old == null ? "" : old);
        if (erase) {
            if (text.length() == 0) return;
            text.setLength(text.offsetByCodePoints(text.length(), -1));
        } else {
            text.append(added);
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }
}
