package com.example.lockguard;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlarmManager;
import android.app.Application;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import com.example.lockguard.data.AppRepository;
import com.example.lockguard.data.RuleStore;
import com.example.lockguard.shizuku.ShizukuRemoteStopper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = MonitorServiceTest.StopperShadow.class,
        instrumentedPackages = {"com.example.lockguard.shizuku"})
@LooperMode(LooperMode.Mode.PAUSED)
public class MonitorServiceTest {
    @Implements(value = ShizukuRemoteStopper.class, isInAndroidSdk = false)
    public static class StopperShadow {
        static boolean permission;
        static int binds;
        static int releases;
        static final List<String> stopped = new ArrayList<>();
        static Runnable duringStop;
        @Implementation public static boolean hasShizukuPermission() { return permission; }
        @Implementation public static boolean ensureBound(Context context) { binds++; return permission; }
        @Implementation public static void release(boolean remove) { releases++; }
        @Implementation public static boolean forceStop(Context context, String pkg) {
            stopped.add(pkg);
            if (duringStop != null) { Runnable action = duringStop; duringStop = null; action.run(); }
            return true;
        }
    }

    private Application context;
    private ServiceController<MonitorService> controller;
    private MonitorService service;
    private Handler worker;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("lockguard_rules", Context.MODE_PRIVATE).edit().clear().commit();
        StopperShadow.permission = false; StopperShadow.binds = 0; StopperShadow.releases = 0;
        StopperShadow.stopped.clear(); StopperShadow.duringStop = null;
        shadowOf(context.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
    }

    @After public void tearDown() {
        if (controller != null) controller.destroy();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void monitoringRule(boolean auto) {
        RuleStore.setTargetSelected(context, "app.a", "Alpha", true);
        RuleStore.setMonitoringEnabled(context, true);
        int minute = LocalTime.now().getHour() * 60 + LocalTime.now().getMinute();
        RuleStore.setStartMinute(context, minute);
        RuleStore.setEndMinute(context, (minute + 60) % 1440);
        RuleStore.setDelayMinutes(context, 10);
        RuleStore.setAutoAddNewApps(context, auto);
    }

    private void create() {
        controller = Robolectric.buildService(MonitorService.class).create();
        service = controller.get();
        worker = ReflectionHelpers.getField(service, "handler");
        shadowOf(worker.getLooper()).pause();
        drain();
    }

    private void drain() {
        shadowOf(Looper.getMainLooper()).idle();
        shadowOf(worker.getLooper()).idle();
        shadowOf(Looper.getMainLooper()).idle();
        shadowOf(worker.getLooper()).idle();
    }

    private int command(String action) {
        return service.onStartCommand(new Intent(context, MonitorService.class).setAction(action), 0, 1);
    }

    private Notification notification() {
        return shadowOf(context.getSystemService(NotificationManager.class)).getNotification(1001);
    }

    @Test public void autoOnlyWorksWithNoTargetsOrShizukuAndUsesStoppedNotification() {
        RuleStore.setAutoAddNewApps(context, true); create();
        assertTrue(MonitorService.isServiceActive());
        assertFalse(MonitorService.isMonitoringActive());
        assertEquals(Service.START_STICKY, command(MonitorService.ACTION_RELOAD)); drain();
        assertEquals(0, StopperShadow.binds);
        assertEquals(0, StopperShadow.releases);
        assertNull(ReflectionHelpers.getField(service, "pendingStop"));
        assertNull(ReflectionHelpers.getField(service, "pendingWindowStart"));
        assertEquals(context.getString(R.string.auto_add_notification_title),
                notification().extras.getCharSequence(Notification.EXTRA_TITLE));
        assertEquals(context.getString(R.string.auto_add_notification_status),
                notification().extras.getCharSequence(Notification.EXTRA_TEXT));
    }

    @Test public void stoppingMonitoringKeepsAutoAddThenDisablingAutoStopsEverything() {
        monitoringRule(true); create();
        assertTrue(MonitorService.isMonitoringActive());
        assertNotNull(ReflectionHelpers.getField(service, "pendingStop"));
        assertEquals(Service.START_STICKY, command(MonitorService.ACTION_STOP)); drain();
        assertFalse(RuleStore.load(context).enabled);
        assertTrue(MonitorService.isServiceActive());
        assertFalse(MonitorService.isMonitoringActive());
        assertNull(ReflectionHelpers.getField(service, "pendingStop"));
        assertTrue(shadowOf(context.getSystemService(AlarmManager.class)).getScheduledAlarms().isEmpty());
        assertEquals(context.getString(R.string.auto_add_notification_title),
                notification().extras.getCharSequence(Notification.EXTRA_TITLE));
        RuleStore.setAutoAddNewApps(context, false); drain();
        assertEquals(Service.START_NOT_STICKY, command(MonitorService.ACTION_RELOAD));
        assertTrue(shadowOf(service).isStoppedBySelf());
        assertTrue(shadowOf(service).isForegroundStopped());
        assertFalse(ReflectionHelpers.<Boolean>getField(service, "receiverRegistered"));
    }

    @Test public void targetOnlyAndAutoToggleKeepOriginalPendingAlarmAndCountdown() {
        monitoringRule(false); create();
        Object pending = ReflectionHelpers.getField(service, "pendingStop");
        assertNotNull(pending);
        long trigger = shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime;
        RuleStore.setTargetSelected(context, "app.b", "Beta", true); drain();
        command(MonitorService.ACTION_RELOAD); drain();
        RuleStore.setAutoAddNewApps(context, true); drain();
        assertSame(pending, ReflectionHelpers.getField(service, "pendingStop"));
        assertEquals(trigger, shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime);
        RuleStore.setAutoAddNewApps(context, false); drain();
        assertSame(pending, ReflectionHelpers.getField(service, "pendingStop"));
        RuleStore.setDelayMinutes(context, 5); drain();
        assertNotSame(pending, ReflectionHelpers.getField(service, "pendingStop"));
    }

    @Test public void targetOnlyPreservesWindowAlarmToo() {
        monitoringRule(false);
        int minute = LocalTime.now().getHour() * 60 + LocalTime.now().getMinute();
        RuleStore.setStartMinute(context, (minute + 60) % 1440);
        RuleStore.setEndMinute(context, (minute + 120) % 1440);
        create();
        Object pending = ReflectionHelpers.getField(service, "pendingWindowStart");
        long trigger = shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime;
        assertNotNull(pending);
        RuleStore.setTargetSelected(context, "app.b", "Beta", true); drain();
        assertSame(pending, ReflectionHelpers.getField(service, "pendingWindowStart"));
        assertEquals(trigger, shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime);
    }

    @Test public void pendingStopReadsNewestTargetsButOneExecutionUsesOneSnapshot() {
        monitoringRule(false); StopperShadow.permission = true; create();
        RuleStore.setTargetSelected(context, "app.b", "Beta", true); drain();
        StopperShadow.duringStop = () -> RuleStore.setTargetSelected(context, "app.c", "Gamma", true);
        shadowOf(worker.getLooper()).idleFor(java.time.Duration.ofMinutes(10)); drain();
        assertEquals(Arrays.asList("app.a", "app.b"), StopperShadow.stopped);
        assertTrue(RuleStore.getLastExecutionSummary(context).contains("2/2"));
        assertTrue(ReflectionHelpers.<Boolean>getField(service, "stoppedInCurrentLockSession"));
        assertNull(ReflectionHelpers.getField(service, "pendingStop"));
        assertTrue(RuleStore.load(context).packageNames.contains("app.c"));
    }

    @Test public void newInstallAfterExecutionWaitsForNextLockSession() {
        monitoringRule(true); StopperShadow.permission = true; create();
        command(MonitorService.ACTION_EXECUTE_STOP); drain();
        assertEquals(Collections.singletonList("app.a"), StopperShadow.stopped);
        long epoch = RuleStore.getAutoAddState(context).epoch;
        RuleStore.applyDiscoveredInstalls(context, epoch,
                Collections.singletonList(new AppRepository.InstalledApp("app.b", "Beta", 1, false)), true);
        drain(); command(MonitorService.ACTION_RELOAD); drain();
        command(MonitorService.ACTION_EXECUTE_STOP); drain();
        assertEquals(Collections.singletonList("app.a"), StopperShadow.stopped);
        assertNull(ReflectionHelpers.getField(service, "pendingStop"));
        context.sendBroadcast(new Intent(Intent.ACTION_USER_PRESENT)); drain();
        context.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF)); drain();
        assertNotNull(ReflectionHelpers.getField(service, "pendingStop"));
        command(MonitorService.ACTION_EXECUTE_STOP); drain();
        assertEquals(Arrays.asList("app.a", "app.a", "app.b"), StopperShadow.stopped);
    }

    @Test public void repeatedReloadDoesNotDuplicateReceiversAndDestroyUnregisters() {
        monitoringRule(true);
        int baseline = shadowOf(context).getRegisteredReceivers().size();
        create();
        int registered = shadowOf(context).getRegisteredReceivers().size();
        assertEquals(baseline + 2, registered);
        command(MonitorService.ACTION_RELOAD); command(MonitorService.ACTION_RELOAD); drain();
        assertEquals(registered, shadowOf(context).getRegisteredReceivers().size());
        context.sendBroadcast(new Intent(Intent.ACTION_USER_PRESENT)); drain();
        assertFalse(ReflectionHelpers.<Boolean>getField(service, "screenLocked"));
        context.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF)); drain();
        assertTrue(ReflectionHelpers.<Boolean>getField(service, "screenLocked"));
        controller.destroy(); controller = null;
        assertEquals(baseline, shadowOf(context).getRegisteredReceivers().size());
        assertFalse(MonitorService.isServiceActive());
        assertFalse(MonitorService.isMonitoringActive());
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis() + 1, 0, true);
        context.sendBroadcast(new Intent(Intent.ACTION_PACKAGE_ADDED, android.net.Uri.parse("package:app.b")));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(Collections.singletonList("app.a"), RuleStore.load(context).packageNames);
    }

    @Test public void replacingInstallCannotResetExistingCountdownOrSelectNewTarget() {
        monitoringRule(true); create();
        Object pending = ReflectionHelpers.getField(service, "pendingStop");
        long trigger = shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime;
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis(), 0, true);
        context.sendBroadcast(new Intent(Intent.ACTION_PACKAGE_ADDED, android.net.Uri.parse("package:app.b"))
                .putExtra(Intent.EXTRA_REPLACING, true)); drain();
        assertEquals(Collections.singletonList("app.a"), RuleStore.load(context).packageNames);
        assertSame(pending, ReflectionHelpers.getField(service, "pendingStop"));
        assertEquals(trigger, shadowOf(context.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime);
    }

    @Test public void restoringServicePreservesEpochAndReconcilesOnlyNewInstalls() {
        RuleStore.setAutoAddNewApps(context, true);
        long since = RuleStore.getAutoAddState(context).enabledSince;
        PackageInstallTrackerTest.install(context, "old.app", "Old", since - 1, 0, true);
        create();
        long epoch = RuleStore.getAutoAddState(context).epoch;
        controller.destroy(); controller = null;
        PackageInstallTrackerTest.install(context, "app.b", "Beta", since, 0, true);
        create();
        assertEquals(epoch, RuleStore.getAutoAddState(context).epoch);
        assertEquals(since, RuleStore.getAutoAddState(context).enabledSince);
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
        assertFalse(MonitorService.isMonitoringActive());
    }

    @Test public void autoOnlyRestoresForBootAndOwnReplacementButOtherBroadcastsDoNotStartIt() {
        BootReceiver receiver = new BootReceiver();
        receiver.onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNull(shadowOf(context).getNextStartedService());
        RuleStore.setAutoAddNewApps(context, true);
        for (String action : Arrays.asList(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            receiver.onReceive(context, new Intent(action));
            Intent started = shadowOf(context).getNextStartedService();
            assertEquals(MonitorService.class.getName(), started.getComponent().getClassName());
            assertEquals(MonitorService.ACTION_RELOAD, started.getAction());
        }
        receiver.onReceive(context, new Intent(Intent.ACTION_PACKAGE_ADDED));
        assertNull(shadowOf(context).getNextStartedService());
        create();
        assertFalse(MonitorService.isMonitoringActive());
    }
}
