package com.example.lockguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import com.example.lockguard.data.AppRepository;
import com.example.lockguard.data.RuleStore;

import java.util.Collections;
import java.util.List;

final class PackageInstallTracker {
    private final Context context;
    private final Handler worker;
    private final Object lifecycleLock = new Object();
    private Object token;
    private boolean registered;
    private boolean reconcileQueued;
    private long activeEpoch = -1L;

    PackageInstallTracker(Context context, Handler worker) {
        this.context = context.getApplicationContext();
        this.worker = worker;
    }

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !Intent.ACTION_PACKAGE_ADDED.equals(intent.getAction())
                    || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
            Uri data = intent.getData();
            if (data == null || !"package".equals(data.getScheme())) return;
            String pkg = data.getSchemeSpecificPart();
            if (pkg == null || pkg.isEmpty() || context.getPackageName().equals(pkg)) return;
            RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
            if (!state.enabled) return;
            synchronized (lifecycleLock) {
                if (!registered) return;
                Object requestToken = token;
                worker.postAtTime(() -> {
                    AppRepository.InstalledApp app = AppRepository.loadInstalledApp(PackageInstallTracker.this.context, pkg);
                    if (app != null && !app.isSystemApp) {
                        submit(requestToken, state.epoch, Collections.singletonList(app), true);
                    }
                }, requestToken, SystemClock.uptimeMillis());
            }
        }
    };

    /** Called on the service main thread. Registration precedes the initial reconciliation. */
    void start() {
        RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
        if (!state.enabled) return;
        synchronized (lifecycleLock) {
            if (registered && activeEpoch == state.epoch) return;
            if (registered) {
                worker.removeCallbacksAndMessages(token);
                reconcileQueued = false;
            } else {
                IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
                filter.addDataScheme("package");
                ContextCompat.registerReceiver(context, packageReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
                registered = true;
            }
            activeEpoch = state.epoch;
            token = new Object();
        }
        requestReconcile();
    }

    void stop() {
        synchronized (lifecycleLock) {
            if (!registered) return;
            context.unregisterReceiver(packageReceiver);
            registered = false;
            worker.removeCallbacksAndMessages(token);
            token = null;
            reconcileQueued = false;
        }
    }

    void requestReconcile() {
        RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
        if (!state.enabled) return;
        synchronized (lifecycleLock) {
            if (!registered || reconcileQueued) return;
            reconcileQueued = true;
            Object requestToken = token;
            worker.postAtTime(() -> {
                List<AppRepository.InstalledApp> apps = AppRepository.loadInstalledApps(context);
                synchronized (lifecycleLock) {
                    if (token != requestToken) return;
                    reconcileQueued = false;
                    submit(requestToken, state.epoch, apps, false);
                }
            }, requestToken, SystemClock.uptimeMillis());
        }
    }

    private void submit(Object requestToken, long epoch, List<AppRepository.InstalledApp> apps, boolean live) {
        synchronized (lifecycleLock) {
            if (registered && token == requestToken) {
                RuleStore.applyDiscoveredInstalls(context, epoch, apps, live);
            }
        }
    }
}
