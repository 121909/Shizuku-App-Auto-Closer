package com.example.lockguard;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import com.example.lockguard.data.AppRepository;
import com.example.lockguard.data.RuleStore;
import com.google.android.material.chip.Chip;
import com.google.android.material.materialswitch.MaterialSwitch;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = {MainActivityTest.ShizukuShadow.class, MonitorServiceTest.StopperShadow.class},
        instrumentedPackages = {"rikka.shizuku", "com.example.lockguard.shizuku"})
@LooperMode(LooperMode.Mode.PAUSED)
public class MainActivityTest {
    @Implements(value = Shizuku.class, isInAndroidSdk = false)
    public static class ShizukuShadow {
        static boolean connected;
        @Implementation public static boolean pingBinder() { return connected; }
        @Implementation public static boolean isPreV11() { return false; }
        @Implementation public static int checkSelfPermission() {
            return connected ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
    }

    private Application context;
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private ServiceController<MonitorService> serviceController;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("lockguard_rules", Context.MODE_PRIVATE).edit().clear().commit();
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        ShizukuShadow.connected = false;
        MonitorServiceTest.StopperShadow.permission = false;
        MonitorServiceTest.StopperShadow.stopped.clear();
        MonitorServiceTest.StopperShadow.duringStop = null;
    }

    @After public void tearDown() {
        if (controller != null) controller.pause().stop().destroy();
        if (serviceController != null) serviceController.destroy();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void create() throws Exception {
        controller = Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();
        activity = controller.get(); drainApps();
    }

    private void drainApps() throws Exception {
        ExecutorService executor = ReflectionHelpers.getField(activity, "appLoader");
        for (int i = 0; i < 3; i++) {
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private AppAdapter adapter() {
        return (AppAdapter) ((RecyclerView) activity.findViewById(R.id.appList)).getAdapter();
    }

    private void select(String pkg) {
        RuleStore.setTargetSelected(context, pkg, pkg, true);
    }

    private void external(String pkg, String label) {
        long time = System.currentTimeMillis();
        try {
            time = context.getPackageManager().getPackageInfo(pkg, 0).firstInstallTime;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        RuleStore.applyDiscoveredInstalls(context, RuleStore.getAutoAddState(context).epoch,
                Collections.singletonList(new AppRepository.InstalledApp(pkg, label, time, false)), true);
    }

    private void startService() {
        serviceController = Robolectric.buildService(MonitorService.class).create();
        Handler worker = ReflectionHelpers.getField(serviceController.get(), "handler");
        shadowOf(worker.getLooper()).pause();
        shadowOf(worker.getLooper()).idle();
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void switchPersistsWhileStoppedAndRecreationDoesNotAdvanceEpoch() throws Exception {
        create();
        MaterialSwitch toggle = activity.findViewById(R.id.autoAddNewAppsSwitch);
        assertFalse(toggle.isChecked());
        toggle.setChecked(true);
        assertTrue(RuleStore.load(context).autoAddNewApps);
        assertFalse(RuleStore.load(context).enabled);
        assertFalse(RuleStore.load(context).hasTarget());
        Intent started = shadowOf(context).getNextStartedService();
        assertEquals(MonitorService.ACTION_RECONCILE, started.getAction());
        long epoch = RuleStore.getAutoAddState(context).epoch;
        startService(); drainApps();
        assertTrue(MonitorService.isServiceActive());
        assertFalse(MonitorService.isMonitoringActive());
        assertEquals(activity.getString(R.string.badge_stopped),
                ((TextView) activity.findViewById(R.id.statusBadgeView)).getText().toString());
        assertEquals(activity.getString(R.string.btn_start),
                ((TextView) activity.findViewById(R.id.toggleMonitorButton)).getText().toString());
        controller.pause().stop().destroy(); controller = null;
        create();
        assertTrue(((MaterialSwitch) activity.findViewById(R.id.autoAddNewAppsSwitch)).isChecked());
        assertEquals(epoch, RuleStore.getAutoAddState(context).epoch);
        ((MaterialSwitch) activity.findViewById(R.id.autoAddNewAppsSwitch)).setChecked(false);
        assertFalse(RuleStore.load(context).autoAddNewApps);
    }

    @Test public void liveExternalInstallUpdatesSummaryCountCheckboxAndNewRowWithoutReplacingDraftDelay() throws Exception {
        RuleStore.setAutoAddNewApps(context, true);
        create(); startService();
        EditText delay = activity.findViewById(R.id.delayEdit);
        delay.setText("");
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis() + 1, 0, true);
        context.sendBroadcast(new Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:app.b")));
        shadowOf(Looper.getMainLooper()).idle();
        Handler worker = ReflectionHelpers.getField(serviceController.get(), "handler");
        shadowOf(worker.getLooper()).idle(); drainApps();
        assertEquals(Collections.singletonList("app.b"), RuleStore.load(context).packageNames);
        assertEquals("", delay.getText().toString());
        assertEquals(activity.getString(R.string.selected_summary_one, "Beta"),
                ((TextView) activity.findViewById(R.id.selectedAppView)).getText().toString());
        assertEquals(activity.getString(R.string.label_only_selected_count, 1),
                ((Chip) activity.findViewById(R.id.onlySelectedChip)).getText().toString());
        assertEquals("app.b", adapter().getVisibleApps().get(0).packageName);
        AppAdapter.VH row = adapter().onCreateViewHolder(activity.findViewById(R.id.appList), 0);
        adapter().onBindViewHolder(row, 0);
        assertTrue(row.checkBox.isChecked());
        assertEquals("Beta", row.title.getText().toString());
        RuleStore.setTargetSelected(context, "app.b", "", false); drainApps();
        adapter().onBindViewHolder(row, 0);
        assertFalse(row.checkBox.isChecked());
    }

    @Test public void filtersStayIndependentOfAutoAddAndSelectedCountIncludesHiddenRows() throws Exception {
        RuleStore.setAutoAddNewApps(context, true); create();
        int count = 0;
        for (boolean only : new boolean[] {false, true}) {
            for (boolean system : new boolean[] {false, true}) {
                for (boolean search : new boolean[] {false, true}) {
                    ((Chip) activity.findViewById(R.id.onlySelectedChip)).setChecked(only);
                    ((Chip) activity.findViewById(R.id.showSystemChip)).setChecked(system);
                    ((EditText) activity.findViewById(R.id.searchEdit)).setText(search ? "not-a-match" : "");
                    String pkg = "app.new" + ++count;
                    PackageInstallTrackerTest.install(context, pkg, "New " + count, System.currentTimeMillis() + 1, 0, true);
                    external(pkg, "New " + count); drainApps();
                    assertEquals(count, RuleStore.load(context).packageNames.size());
                    assertEquals(only, ((Chip) activity.findViewById(R.id.onlySelectedChip)).isChecked());
                    assertEquals(system, ((Chip) activity.findViewById(R.id.showSystemChip)).isChecked());
                    assertEquals(search ? 0 : count, adapter().getItemCount());
                    assertEquals(activity.getString(R.string.label_only_selected_count, count),
                            ((Chip) activity.findViewById(R.id.onlySelectedChip)).getText().toString());
                }
            }
        }
    }

    @Test public void staleUiCannotOverwriteExternalTargetWithTimeStopStartOrSelectAll() throws Exception {
        PackageInstallTrackerTest.install(context, "app.a", "Alpha", 1, 0, true);
        select("app.a"); RuleStore.setAutoAddNewApps(context, true);
        create(); startService();
        external("app.b", "Beta"); // Keep the UI's old A-only snapshot until after user changes.
        ((EditText) activity.findViewById(R.id.delayEdit)).setText("27");
        activity.findViewById(R.id.startTimeButton).performClick();
        TimePickerDialog dialog = (TimePickerDialog) ShadowDialog.getLatestDialog();
        ReflectionHelpers.<TimePickerDialog.OnTimeSetListener>getField(dialog, "mTimeSetListener")
                .onTimeSet(null, 22, 15);
        dialog.dismiss();
        activity.findViewById(R.id.selectVisibleChip).performClick();
        assertEquals(Arrays.asList("app.a", "app.b"), RuleStore.load(context).packageNames);
        assertEquals(27, RuleStore.load(context).delayMinutes);
        assertEquals(22 * 60 + 15, RuleStore.load(context).startMinuteOfDay);
        ShizukuShadow.connected = true;
        activity.findViewById(R.id.toggleMonitorButton).performClick();
        serviceController.get().onStartCommand(new Intent(context, MonitorService.class)
                .setAction(MonitorService.ACTION_START), 0, 1);
        drainApps();
        activity.findViewById(R.id.toggleMonitorButton).performClick(); drainApps();
        assertFalse(RuleStore.load(context).enabled);
        assertEquals(Arrays.asList("app.a", "app.b"), RuleStore.load(context).packageNames);
        assertTrue(RuleStore.load(context).autoAddNewApps);
    }

    @Test public void onStartCatchesBackgroundChangesAndResumeRequestsReconcile() throws Exception {
        RuleStore.setAutoAddNewApps(context, true); create();
        while (shadowOf(context).getNextStartedService() != null) {}
        controller.pause().stop();
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis() + 1, 0, true);
        external("app.b", "Beta");
        controller.start().resume().visible(); drainApps();
        assertEquals("app.b", adapter().getVisibleApps().get(0).packageName);
        assertEquals(activity.getString(R.string.selected_summary_one, "Beta"),
                ((TextView) activity.findViewById(R.id.selectedAppView)).getText().toString());
        assertEquals(MonitorService.ACTION_RECONCILE, shadowOf(context).getNextStartedService().getAction());
    }

    @Test public void clearDisablesMonitoringButKeepsAutoAddAndDoesNotRecheckSameInstall() throws Exception {
        RuleStore.setAutoAddNewApps(context, true);
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis() + 1, 0, true);
        external("app.b", "Beta");
        RuleStore.setMonitoringEnabled(context, true); create();
        activity.findViewById(R.id.clearSelectedChip).performClick();
        ((androidx.appcompat.app.AlertDialog) ShadowDialog.getLatestDialog())
                .getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
        drainApps();
        assertFalse(RuleStore.load(context).enabled);
        assertFalse(RuleStore.load(context).hasTarget());
        assertTrue(RuleStore.load(context).autoAddNewApps);
        startService();
        Handler worker = ReflectionHelpers.getField(serviceController.get(), "handler");
        shadowOf(worker.getLooper()).idle(); drainApps();
        assertFalse(RuleStore.load(context).hasTarget());
        assertEquals(activity.getString(R.string.selected_none),
                ((TextView) activity.findViewById(R.id.selectedAppView)).getText().toString());
    }

    @Test public void completedQueriesAndNotificationsCannotUpdateDestroyedActivity() throws Exception {
        RuleStore.setAutoAddNewApps(context, true); create();
        ExecutorService loader = ReflectionHelpers.getField(activity, "appLoader");
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        loader.submit(() -> {
            started.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        PackageInstallTrackerTest.install(context, "app.b", "Beta", System.currentTimeMillis(), 0, true);
        external("app.b", "Beta");
        shadowOf(Looper.getMainLooper()).idle();
        int before = adapter().getItemCount();
        controller.pause().stop().destroy(); controller = null;
        release.countDown();
        assertTrue(loader.awaitTermination(5, TimeUnit.SECONDS));
        select("app.c"); shadowOf(Looper.getMainLooper()).idle();
        assertEquals(before, adapter().getItemCount());
        assertEquals(Arrays.asList("app.b", "app.c"), RuleStore.load(context).packageNames);
    }

    @Test @Config(qualifiers = "w320dp-h640dp-night")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void smallNightLayoutKeepsSwitchAndMultilineSummaryInSeparateFullWidthRows() throws Exception {
        RuntimeEnvironment.setFontScale(1.3f); create();
        View root = activity.findViewById(android.R.id.content);
        root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 320, 640);
        MaterialSwitch toggle = activity.findViewById(R.id.autoAddNewAppsSwitch);
        assertEquals(activity.getString(R.string.label_auto_add_new_apps), toggle.getText().toString());
        assertTrue(toggle.getMeasuredWidth() > 200);
        assertTrue(toggle.getMeasuredHeight() >= toggle.getLayout().getHeight());
        android.view.ViewGroup parent = (android.view.ViewGroup) toggle.getParent();
        TextView summary = (TextView) parent.getChildAt(parent.indexOfChild(toggle) + 1);
        assertEquals(activity.getString(R.string.summary_auto_add_new_apps), summary.getText().toString());
        assertTrue(summary.getLineCount() > 1);
        assertTrue(summary.getMeasuredHeight() >= summary.getLayout().getHeight());
        assertTrue(summary.getTop() >= toggle.getBottom());
    }
}
