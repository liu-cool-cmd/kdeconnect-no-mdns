package io.github.liucoolcmd.kdeconnectnomdns;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Disables KDE Connect Android's mDNS (NsdManager) advertising and discovery so
 * that Android's system NsdService does not hold a permanent Wi-Fi MulticastLock
 * (nor periodic kdeConnectMdnsMulticastLock acquisitions).
 *
 * Defense-in-depth (v1.1.0):
 *  1. Primary hooks suppress MdnsDiscovery lifecycle methods cleanly.
 *  2. Fallback hooks on public android.net.nsd.NsdManager.registerService() and
 *     discoverServices() (scoped strictly to org.kde.kdeconnect_tp) intercept
 *     _kdeconnect service registrations if KDE Connect refactors MdnsDiscovery.
 *  3. Self-check alert: completely silent when healthy (4/4 primary hooks active
 *     and fallback never triggered). If degraded or fallback fires, posts a
 *     dismissible notification on a dedicated channel (24h / reboot cooldown,
 *     tappable to open Releases) plus a rate-limited Toast when opening the UI.
 */
public final class KdeConnectNoMdnsHook implements IXposedHookLoadPackage {

    private static final String TAG = "KdeConnectNoMdns";
    private static final String TARGET_PKG = "org.kde.kdeconnect_tp";
    private static final String TARGET_CLASS = "org.kde.kdeconnect.backends.lan.MdnsDiscovery";
    private static final String SERVICE_TYPE_TOKEN = "_kdeconnect";
    private static final String RELEASES_URL = "https://github.com/liu-cool-cmd/kdeconnect-no-mdns/releases";

    private static final String PREFS_NAME = "kdeconnect_no_mdns_state";
    private static final String KEY_LAST_NOTIFY_MS = "last_notify_ms";
    private static final String KEY_LAST_BOOT_COUNT = "last_boot_count";
    private static final String KEY_LAST_VERSION_CODE = "last_version_code";
    private static final String KEY_LAST_REASON = "last_reason";

    private static final String ALERT_CHANNEL_ID = "kdeconnect_no_mdns_alert";
    private static final String ALERT_CHANNEL_NAME = "KDE Connect No-mDNS Alerts";
    private static final int ALERT_NOTIFICATION_ID = 0x4B444501;

    private static final long NOTIFY_COOLDOWN_MS = 24L * 60L * 60L * 1000L;
    private static final long TOAST_COOLDOWN_MS = 5L * 60L * 1000L;

    private static final String[] METHODS_TO_SUPPRESS = new String[] {
        "startAnnouncing",
        "stopAnnouncing",
        "startDiscovering",
        "stopDiscovering"
    };

    private volatile Context appContext;
    private volatile boolean primaryDegraded = false;
    private volatile int primaryHookedCount = 0;
    private volatile String primaryDegradedDetail = "";
    private volatile boolean fallbackActive = false;
    private final AtomicBoolean fallbackTriggered = new AtomicBoolean(false);
    private final AtomicLong lastToastRealtimeMs = new AtomicLong(0L);

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }

        installPrimaryHooks(lpparam.classLoader);
        installNsdFallbackHooks();
        installLifecycleHooks();
    }

    private void installPrimaryHooks(ClassLoader classLoader) {
        final Class<?> mdnsClass = XposedHelpers.findClassIfExists(TARGET_CLASS, classLoader);
        if (mdnsClass == null) {
            primaryDegraded = true;
            primaryHookedCount = 0;
            primaryDegradedDetail = "MdnsDiscovery class not found";
            logWarn(primaryDegradedDetail + " (KDE Connect internals may have changed)");
            return;
        }

        int hooked = 0;
        final List<String> failed = new ArrayList<>();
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
                failed.add(methodName);
                logWarn("Failed to hook " + TARGET_CLASS + "." + methodName + "(): " + t);
            }
        }

        primaryHookedCount = hooked;
        if (hooked < METHODS_TO_SUPPRESS.length) {
            primaryDegraded = true;
            primaryDegradedDetail = "MdnsDiscovery " + hooked + "/" + METHODS_TO_SUPPRESS.length
                    + " hooked (missing: " + joinList(failed) + ")";
            logWarn("Primary hooks degraded: " + primaryDegradedDetail);
        } else {
            logInfo("Initialized for " + TARGET_PKG + " (" + hooked + "/" + METHODS_TO_SUPPRESS.length + " primary hooks active)");
        }
    }

    private void installNsdFallbackHooks() {
        int totalOverloads = 0;
        totalOverloads += hookNsdMethod("registerService", true);
        totalOverloads += hookNsdMethod("discoverServices", false);
        fallbackActive = totalOverloads > 0;
        if (!fallbackActive) {
            logWarn("Fallback NsdManager hooks could not be installed");
        }
    }

    private int hookNsdMethod(final String methodName, final boolean isRegister) {
        try {
            final AtomicBoolean loggedOnce = new AtomicBoolean(false);
            final Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                    NsdManager.class,
                    methodName,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!matchesKdeConnectNsdArgs(param.args, isRegister)) {
                                return;
                            }
                            param.setResult(null);
                            final boolean firstTrigger = fallbackTriggered.compareAndSet(false, true);
                            if (loggedOnce.compareAndSet(false, true)) {
                                logWarn("Fallback intercepted NsdManager." + methodName
                                        + "() for _kdeconnect — primary hook was bypassed");
                            }
                            if (firstTrigger) {
                                final Context ctx = appContext;
                                if (ctx != null) {
                                    maybeNotifyDegraded(ctx, true);
                                }
                            }
                        }
                    });
            return hooks != null ? hooks.size() : 0;
        } catch (Throwable t) {
            logWarn("Failed to hook NsdManager." + methodName + ": " + t);
            return 0;
        }
    }

    private static boolean matchesKdeConnectNsdArgs(Object[] args, boolean isRegister) {
        if (args == null) {
            return false;
        }
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            if (arg instanceof NsdServiceInfo) {
                if (containsToken(((NsdServiceInfo) arg).getServiceType())) {
                    return true;
                }
            } else if (!isRegister && arg instanceof String) {
                if (containsToken((String) arg)) {
                    return true;
                }
            } else {
                // Support Android 15+ AdvertisingRequest / DiscoveryRequest without hard SDK coupling
                final String clsName = arg.getClass().getName();
                if (clsName.contains("AdvertisingRequest") || clsName.contains("DiscoveryRequest")) {
                    try {
                        Method m = arg.getClass().getMethod("getServiceInfo");
                        Object info = m.invoke(arg);
                        if (info instanceof NsdServiceInfo && containsToken(((NsdServiceInfo) info).getServiceType())) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        Method m = arg.getClass().getMethod("getServiceType");
                        Object st = m.invoke(arg);
                        if (st instanceof String && containsToken((String) st)) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsToken(String value) {
        return value != null && value.toLowerCase(Locale.US).contains(SERVICE_TYPE_TOKEN);
    }

    private void installLifecycleHooks() {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Context) {
                        final Context ctx = ((Context) param.thisObject).getApplicationContext();
                        if (ctx != null) {
                            appContext = ctx;
                            if (isAlertActive()) {
                                maybeNotifyDegraded(ctx, false);
                            }
                        }
                    }
                }
            });
        } catch (Throwable t) {
            logWarn("Failed to hook Application.onCreate: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isAlertActive()) {
                        return;
                    }
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    final Activity act = (Activity) param.thisObject;
                    final Context ctx = act.getApplicationContext();
                    if (ctx != null) {
                        appContext = ctx;
                        maybeNotifyDegraded(ctx, false);
                        maybeShowDegradedToast(ctx);
                    }
                }
            });
        } catch (Throwable t) {
            logWarn("Failed to hook Activity.onResume: " + t);
        }
    }

    private boolean isAlertActive() {
        return primaryDegraded || fallbackTriggered.get();
    }

    private void maybeNotifyDegraded(final Context ctx, final boolean urgent) {
        try {
            final SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            final long now = System.currentTimeMillis();
            final int bootCount = getBootCount(ctx);
            final long versionCode = getAppVersionCode(ctx);
            final String versionName = getAppVersionName(ctx);
            final String reasonKey = buildReasonKey();

            final long lastNotifyMs = prefs.getLong(KEY_LAST_NOTIFY_MS, 0L);
            final int lastBootCount = prefs.getInt(KEY_LAST_BOOT_COUNT, Integer.MIN_VALUE);
            final long lastVersionCode = prefs.getLong(KEY_LAST_VERSION_CODE, -1L);
            final String lastReason = prefs.getString(KEY_LAST_REASON, "");

            final boolean bootChanged = (bootCount >= 0 && bootCount != lastBootCount);
            final boolean versionChanged = (versionCode != lastVersionCode);
            final boolean reasonEscalated = !reasonKey.equals(lastReason);
            final boolean cooldownExpired = (now - lastNotifyMs) >= NOTIFY_COOLDOWN_MS || now < lastNotifyMs;

            if (!urgent && !bootChanged && !versionChanged && !reasonEscalated && !cooldownExpired) {
                return;
            }
            if (urgent && !reasonEscalated && !cooldownExpired && !bootChanged && !versionChanged) {
                return;
            }

            final NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        ALERT_CHANNEL_ID,
                        ALERT_CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Alerts when a KDE Connect update breaks No-mDNS hooks. Disable this channel to silence alerts.");
                nm.createNotificationChannel(ch);
            }

            final String title = "KDE Connect No-mDNS Hook Alert";
            final String body = buildAlertBody(versionName);

            final Intent viewIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL));
            viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            final PendingIntent pi = PendingIntent.getActivity(ctx, ALERT_NOTIFICATION_ID, viewIntent, piFlags);

            int smallIcon = ctx.getApplicationInfo() != null ? ctx.getApplicationInfo().icon : 0;
            if (smallIcon == 0) {
                smallIcon = android.R.drawable.stat_sys_warning;
            }

            final Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(ctx, ALERT_CHANNEL_ID)
                    : new Notification.Builder(ctx);

            builder.setSmallIcon(smallIcon)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(pi);

            nm.notify(ALERT_NOTIFICATION_ID, builder.build());

            prefs.edit()
                    .putLong(KEY_LAST_NOTIFY_MS, now)
                    .putInt(KEY_LAST_BOOT_COUNT, bootCount)
                    .putLong(KEY_LAST_VERSION_CODE, versionCode)
                    .putString(KEY_LAST_REASON, reasonKey)
                    .apply();

            logWarn("Posted degraded alert notification (" + reasonKey + ") for KDE Connect v" + versionName);
        } catch (Throwable t) {
            logWarn("Failed to post alert notification: " + t);
        }
    }

    private void maybeShowDegradedToast(final Context ctx) {
        final long now = android.os.SystemClock.elapsedRealtime();
        final long prev = lastToastRealtimeMs.get();
        if (prev != 0L && (now - prev) < TOAST_COOLDOWN_MS) {
            return;
        }
        if (!lastToastRealtimeMs.compareAndSet(prev, now)) {
            return;
        }
        final String msg = fallbackActive
                ? "KDE Connect No-mDNS: primary hook degraded, NsdManager fallback active"
                : "KDE Connect No-mDNS: hook degraded, please check for module update";
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private String buildReasonKey() {
        return (primaryDegraded ? "P:" + primaryHookedCount : "P:ok")
                + "|"
                + (fallbackTriggered.get() ? "F:hit" : "F:idle");
    }

    private String buildAlertBody(String versionName) {
        final StringBuilder sb = new StringBuilder();
        sb.append("KDE Connect v").append(versionName).append(": ");
        if (primaryDegraded) {
            sb.append(primaryDegradedDetail).append(". ");
        }
        if (fallbackTriggered.get()) {
            sb.append("NsdManager fallback intercepted _kdeconnect registration. ");
        } else if (fallbackActive) {
            sb.append("NsdManager fallback is active to block Wi-Fi MulticastLock. ");
        } else {
            sb.append("Wi-Fi MulticastLock may return. ");
        }
        sb.append("Tap to check Releases.");
        return sb.toString();
    }

    private static int getBootCount(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    @SuppressWarnings("deprecation")
    private static long getAppVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String getAppVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "unknown";
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String joinList(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(items.get(i));
        }
        return sb.toString();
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
