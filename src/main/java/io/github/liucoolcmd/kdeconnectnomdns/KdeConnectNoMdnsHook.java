package io.github.liucoolcmd.kdeconnectnomdns;

import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Disables KDE Connect Android's mDNS (NsdManager) advertising and discovery so
 * that Android's system NsdService does not hold a permanent Wi-Fi MulticastLock
 * (nor periodic kdeConnectMdnsMulticastLock acquisitions).
 *
 * Native UDP 1716 broadcast discovery, custom IP pairing, and persistent TCP 1716
 * connections remain completely untouched.
 */
public final class KdeConnectNoMdnsHook implements IXposedHookLoadPackage {

    private static final String TAG = "KdeConnectNoMdns";
    private static final String TARGET_PKG = "org.kde.kdeconnect_tp";
    private static final String TARGET_CLASS = "org.kde.kdeconnect.backends.lan.MdnsDiscovery";

    private static final String[] METHODS_TO_SUPPRESS = new String[] {
        "startAnnouncing",
        "stopAnnouncing",
        "startDiscovering",
        "stopDiscovering"
    };

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }

        final Class<?> mdnsClass = XposedHelpers.findClassIfExists(TARGET_CLASS, lpparam.classLoader);
        if (mdnsClass == null) {
            logWarn("Class not found: " + TARGET_CLASS + " (KDE Connect internals may have changed)");
            return;
        }

        int hooked = 0;
        for (final String methodName : METHODS_TO_SUPPRESS) {
            try {
                final AtomicBoolean loggedOnce = new AtomicBoolean(false);
                XposedHelpers.findAndHookMethod(mdnsClass, methodName, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        if (loggedOnce.compareAndSet(false, true)) {
                            logInfo("Suppressed MdnsDiscovery." + methodName + "()");
                        }
                        return null;
                    }
                });
                hooked++;
            } catch (Throwable t) {
                logWarn("Failed to hook " + TARGET_CLASS + "." + methodName + "(): " + t);
            }
        }

        logInfo("Initialized for " + TARGET_PKG + " (" + hooked + "/" + METHODS_TO_SUPPRESS.length + " hooks active)");
    }

    private static void logInfo(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log(TAG + ": " + msg);
    }

    private static void logWarn(String msg) {
        Log.w(TAG, msg);
        XposedBridge.log(TAG + " [WARN]: " + msg);
    }
}
