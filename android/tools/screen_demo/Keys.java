package com.gxatek.cockpit.demo;

/** Чужая служба специальных возможностей: Той не должен убрать её из списка. */
public class Keys extends android.accessibilityservice.AccessibilityService {
    @Override public void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent e) {}
    @Override public void onInterrupt() {}
}
