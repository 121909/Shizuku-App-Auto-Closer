package com.example.lockguard;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import com.example.lockguard.data.AppRepository;
import com.example.lockguard.data.RuleStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;
import java.util.Collections;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class PackageInstallTrackerTest {
    private Application context;
    private HandlerThread thread;
    private PackageInstallTracker tracker;
    private long since;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("lockguard_rules", Context.MODE_PRIVATE).edit().clear().commit();
        RuleStore.setAutoAddNewApps(context, true);
        since = RuleStore.getAutoAddState(context).enabledSince;
        thread = new HandlerThread("InstallTest");
        thread.start();
        shadowOf(thread.getLooper()).pause();
        tracker = new PackageInstallTracker(context, new Handler(thread.getLooper()));
    }

    @After public void tearDown() throws Exception {
        tracker.stop();
        thread.quitSafely();
        thread.join(2000);
    }

    static void install(Context context, String pkg, String label, long time, int flags, boolean launcher) {
        PackageInfo info = new PackageInfo();
        info.packageName = pkg;
        info.firstInstallTime = time;
        info.lastUpdateTime = time;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = pkg;
        info.applicationInfo.flags = flags;
        info.applicationInfo.enabled = true;
        info.applicationInfo.nonLocalizedLabel = label;
        info.applicationInfo.sourceDir = "/tmp/" + pkg + ".apk";
        info.applicationInfo.publicSourceDir = info.applicationInfo.sourceDir;
        shadowOf(context.getPackageManager()).installPackage(info);
        if (launcher) addLauncher(context, info, label, "Main");
    }

    static void addLauncher(Context context, PackageInfo pkg, String label, String name) {
        ResolveInfo resolve = new ResolveInfo();
        resolve.activityInfo = new ActivityInfo();
        resolve.activityInfo.name = pkg.packageName + "." + name;
        resolve.activityInfo.packageName = pkg.packageName;
        resolve.activityInfo.applicationInfo = pkg.applicationInfo;
        resolve.activityInfo.enabled = true;
        resolve.nonLocalizedLabel = label;
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(context.getPackageManager()).addResolveInfoForIntent(launcher, resolve);
        shadowOf(context.getPackageManager()).addResolveInfoForIntent(new Intent(launcher).setPackage(pkg.packageName), resolve);
    }

    private void drain() {
        shadowOf(Looper.getMainLooper()).idle();
        shadowOf(thread.getLooper()).idle();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void event(String pkg, boolean replacing) {
        context.sendBroadcast(new Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:" + pkg))
                .putExtra(Intent.EXTRA_REPLACING, replacing));
    }

    @Test @Config(sdk = {26, 33, 34})
    public void freshInstallAddsOnePairedLabelAndMultipleLaunchersAreDeduplicated() throws Exception {
        tracker.start(); drain();
        install(context, "app.b", "Beta", since + 1, 0, true);
        PackageInfo info = context.getPackageManager().getPackageInfo("app.b", 0);
        addLauncher(context, info, "Other Activity", "Other");
        event("app.b", false); event("app.b", false);
        tracker.requestReconcile(); drain();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
        assertEquals(Collections.singletonList("Beta"), RuleStore.load(context).appLabels);
        assertFalse(RuleStore.load(context).enabled);
        assertEquals(1, AppRepository.loadInstalledApps(context).size());
    }

    @Test public void replacingEventCannotSelectUnselectedOrManuallyRemovedApp() {
        tracker.start(); drain();
        install(context, "app.b", "Beta", since + 1, 0, true);
        event("app.b", true); drain();
        assertFalse(RuleStore.load(context).hasTarget());
        event("app.b", false); drain();
        RuleStore.setTargetSelected(context, "app.b", "", false);
        event("app.b", true); tracker.requestReconcile(); drain();
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void filtersSelfSystemUpdatedSystemNoLauncherAndDisabledLauncher() {
        tracker.start(); drain();
        install(context, context.getPackageName(), "Self", since + 1, 0, true);
        install(context, "system.app", "System", since + 1, ApplicationInfo.FLAG_SYSTEM, true);
        install(context, "updated.app", "Updated", since + 1, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP, true);
        install(context, "plugin.app", "Plugin", since + 1, 0, false);
        install(context, "disabled.app", "Disabled", since + 1, 0, true);
        context.getPackageManager().setComponentEnabledSetting(
                new ComponentName("disabled.app", "disabled.app.Main"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0);
        for (String pkg : Arrays.asList(context.getPackageName(), "system.app", "updated.app", "plugin.app", "disabled.app")) {
            event(pkg, false);
        }
        drain();
        assertFalse(RuleStore.load(context).hasTarget());
        assertNull(AppRepository.loadInstalledApp(context, "plugin.app"));
        assertNull(AppRepository.loadInstalledApp(context, "missing.app"));
    }

    @Test public void malformedIntentsAndRemovedPackageAreIgnored() {
        tracker.start(); drain();
        install(context, "app.b", "Beta", since + 1, 0, true);
        BroadcastReceiver receiver = ReflectionHelpers.getField(tracker, "packageReceiver");
        receiver.onReceive(context, null);
        receiver.onReceive(context, new Intent(Intent.ACTION_PACKAGE_REMOVED, Uri.parse("package:app.b")));
        receiver.onReceive(context, new Intent(Intent.ACTION_PACKAGE_ADDED));
        receiver.onReceive(context, new Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("https:app.b")));
        receiver.onReceive(context, new Intent(Intent.ACTION_PACKAGE_ADDED, new Uri.Builder().scheme("package").build()));
        event("removed.app", false); drain();
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void reconcileRecoversMissedInstallWithoutTreatingUpdatesAsNew() throws Exception {
        install(context, "old.app", "Old", since - 1, 0, true);
        install(context, "new.app", "New", since, 0, true);
        PackageInfo old = context.getPackageManager().getPackageInfo("old.app", 0);
        old.lastUpdateTime = since + 9999;
        shadowOf(context.getPackageManager()).installPackage(old);
        tracker.start(); tracker.requestReconcile(); tracker.requestReconcile(); drain();
        assertEquals(Collections.singletonList("new.app"), RuleStore.load(context).packageNames);
        RuleStore.setTargetSelected(context, "new.app", "", false);
        tracker.stop(); tracker.start(); drain();
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void stopAndEpochChangesInvalidateQueuedQueries() {
        tracker.start(); drain();
        install(context, "app.b", "Beta", since + 1, 0, true);
        event("app.b", false); shadowOf(Looper.getMainLooper()).idle();
        RuleStore.setAutoAddNewApps(context, false);
        drain();
        assertFalse(RuleStore.load(context).hasTarget());
        RuleStore.setAutoAddNewApps(context, true);
        event("app.b", false); shadowOf(Looper.getMainLooper()).idle();
        RuleStore.setAutoAddNewApps(context, false);
        RuleStore.setAutoAddNewApps(context, true);
        drain();
        assertFalse(RuleStore.load(context).hasTarget());
        event("app.b", false); shadowOf(Looper.getMainLooper()).idle();
        tracker.stop(); drain();
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void reopeningDoesNotAddClosedPeriodAppsAndKeepsEarlierTargets() {
        tracker.start(); drain();
        install(context, "app.b", "Beta", since, 0, true);
        event("app.b", false); drain();
        RuleStore.setAutoAddNewApps(context, false); tracker.stop();
        install(context, "closed.app", "Closed", since - 1, 0, true);
        RuleStore.setAutoAddNewApps(context, true); tracker.start(); drain();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
    }

    @Test public void newEpochReconcilesEvenIfDisableAndEnableCallbacksCoalesce() {
        tracker.start(); drain();
        RuleStore.setAutoAddNewApps(context, false);
        RuleStore.setAutoAddNewApps(context, true);
        long nextSince = RuleStore.getAutoAddState(context).enabledSince;
        install(context, "app.b", "Beta", nextSince, 0, true);
        tracker.start(); drain();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
    }

    @Test public void startStopAreIdempotentAndDestroyedTrackerDoesNotUpdate() {
        int baseline = shadowOf(context).getRegisteredReceivers().size();
        tracker.start(); tracker.start();
        assertEquals(baseline + 1, shadowOf(context).getRegisteredReceivers().size());
        drain(); tracker.stop(); tracker.stop();
        assertEquals(baseline, shadowOf(context).getRegisteredReceivers().size());
        install(context, "app.b", "Beta", since + 1, 0, true);
        event("app.b", false); drain();
        assertFalse(RuleStore.load(context).hasTarget());
        tracker.start(); drain();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
    }

    @Test public void clearAndTemporaryLauncherAbsenceDoNotForgetInstallation() throws Exception {
        install(context, "app.b", "Beta", since, 0, true);
        tracker.start(); drain();
        RuleStore.clearTargetsAndDisableMonitoring(context);
        ComponentName launcher = new ComponentName("app.b", "app.b.Main");
        context.getPackageManager().setComponentEnabledSetting(launcher,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0);
        tracker.requestReconcile(); drain();
        context.getPackageManager().setComponentEnabledSetting(launcher,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0);
        tracker.stop(); tracker.start(); drain();
        event("app.b", false); drain();
        assertFalse(RuleStore.load(context).hasTarget());
        PackageInfo info = context.getPackageManager().getPackageInfo("app.b", 0);
        info.firstInstallTime = since + 5000;
        shadowOf(context.getPackageManager()).installPackage(info);
        event("app.b", false); drain();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
    }
}
