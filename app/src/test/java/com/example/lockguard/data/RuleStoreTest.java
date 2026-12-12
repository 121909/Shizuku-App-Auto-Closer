package com.example.lockguard.data;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RuleStoreTest {
    private Context context;
    private SharedPreferences prefs;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("lockguard_rules", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
    }

    private AppRepository.InstalledApp app(String pkg, long time) {
        return new AppRepository.InstalledApp(pkg, "Label " + pkg, time, false);
    }

    @Test public void oldPreferencesPreserveRulesAndDefaultAutoAddOff() {
        prefs.edit().putBoolean("enabled", true)
                .putString("packages", new JSONArray(Collections.singletonList("a")).toString())
                .putString("labels", new JSONArray(Collections.singletonList("Alpha")).toString())
                .putInt("start", 100).putInt("end", 400)
                .putInt("delay", 17).putBoolean("cancel", false).commit();
        RuleConfig cfg = RuleStore.load(context);
        assertFalse(cfg.autoAddNewApps);
        assertTrue(cfg.enabled);
        assertTrue(cfg.shouldRunService());
        assertEquals(Collections.singletonList("a"), cfg.packageNames);
        assertEquals(Collections.singletonList("Alpha"), cfg.appLabels);
        assertEquals(100, cfg.startMinuteOfDay);
        assertEquals(400, cfg.endMinuteOfDay);
        assertEquals(17, cfg.delayMinutes);
        assertFalse(cfg.cancelOnUnlock);
        RuleStore.setMonitoringEnabled(context, false);
        assertFalse(RuleStore.load(context).shouldRunService());
        RuleStore.setAutoAddNewApps(context, true);
        assertTrue(RuleStore.load(context).shouldRunService());
    }

    @Test public void toggleIsIdempotentAndNeverRemovesTargets() {
        RuleStore.setTargetSelected(context, "a", "Alpha", true);
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState first = RuleStore.getAutoAddState(context);
        RuleStore.applyDiscoveredInstalls(context, first.epoch,
                Collections.singletonList(app("b", first.enabledSince)), false);
        String seen = prefs.getString("auto_add_seen_installs", "");
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState same = RuleStore.getAutoAddState(context);
        assertEquals(first.epoch, same.epoch);
        assertEquals(first.enabledSince, same.enabledSince);
        assertEquals(seen, prefs.getString("auto_add_seen_installs", ""));
        RuleStore.setAutoAddNewApps(context, false);
        assertEquals(Arrays.asList("a", "b"), RuleStore.load(context).packageNames);
        assertEquals(first.epoch + 1, RuleStore.getAutoAddState(context).epoch);
        RuleStore.setAutoAddNewApps(context, true);
        assertEquals(first.epoch + 2, RuleStore.getAutoAddState(context).epoch);
        assertEquals("{}", prefs.getString("auto_add_seen_installs", ""));
    }

    @Test public void reconcileDoesNotSelectExistingAppsButSelectsInclusiveBoundary() throws Exception {
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
        assertTrue(RuleStore.applyDiscoveredInstalls(context, state.epoch,
                Arrays.asList(app("old", state.enabledSince - 1), app("new", state.enabledSince)), false));
        assertEquals(Collections.singletonList("new"), RuleStore.load(context).packageNames);
        assertEquals(Arrays.asList("Label new"), RuleStore.load(context).appLabels);
        JSONObject seen = new JSONObject(prefs.getString("auto_add_seen_installs", "{}"));
        assertEquals(state.enabledSince - 1, seen.getLong("old"));
        assertEquals(state.enabledSince, seen.getLong("new"));
    }

    @Test public void manualRemovalAndClearWinOverDuplicateLiveOrReconcile() {
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
        AppRepository.InstalledApp b = app("b", state.enabledSince);
        assertTrue(RuleStore.applyDiscoveredInstalls(context, state.epoch, Collections.singletonList(b), true));
        assertFalse(RuleStore.applyDiscoveredInstalls(context, state.epoch, Arrays.asList(b, b), false));
        RuleStore.setTargetSelected(context, "b", "", false);
        assertFalse(RuleStore.applyDiscoveredInstalls(context, state.epoch, Collections.singletonList(b), true));
        assertFalse(RuleStore.load(context).hasTarget());
        AppRepository.InstalledApp reinstall = app("b", state.enabledSince + 1000);
        assertTrue(RuleStore.applyDiscoveredInstalls(context, state.epoch, Collections.singletonList(reinstall), false));
        RuleStore.setMonitoringEnabled(context, true);
        RuleStore.clearTargetsAndDisableMonitoring(context);
        RuleConfig cleared = RuleStore.load(context);
        assertFalse(cleared.enabled);
        assertTrue(cleared.autoAddNewApps);
        assertTrue(cleared.shouldRunService());
        assertFalse(RuleStore.applyDiscoveredInstalls(context, state.epoch, Collections.singletonList(reinstall), false));
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void liveInstallUsesEventEvenWhenInstallWallClockIsOld() {
        RuleStore.setAutoAddNewApps(context, true);
        long epoch = RuleStore.getAutoAddState(context).epoch;
        assertTrue(RuleStore.applyDiscoveredInstalls(context, epoch, Collections.singletonList(app("a", 1L)), true));
        assertEquals(Collections.singletonList("a"), RuleStore.load(context).packageNames);
    }

    @Test public void staleEpochRejectedAfterDisableAndReenableAndClosedPeriodIsNotAdded() {
        RuleStore.setAutoAddNewApps(context, true);
        long epoch = RuleStore.getAutoAddState(context).epoch;
        RuleStore.setAutoAddNewApps(context, false);
        assertFalse(RuleStore.applyDiscoveredInstalls(context, epoch, Collections.singletonList(app("b", 1)), true));
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState latest = RuleStore.getAutoAddState(context);
        assertFalse(RuleStore.applyDiscoveredInstalls(context, epoch, Collections.singletonList(app("b", 1)), true));
        assertFalse(RuleStore.applyDiscoveredInstalls(context, latest.epoch,
                Collections.singletonList(app("closed", latest.enabledSince - 1)), false));
        assertFalse(RuleStore.load(context).hasTarget());
    }

    @Test public void reinstallRetainedTargetHasOnlyOnePairedLabelAndSystemTargetsSurvive() {
        RuleStore.setTargetSelected(context, "system", "System", true);
        RuleStore.setTargetSelected(context, "b", "Manual B", true);
        RuleStore.setAutoAddNewApps(context, true);
        RuleStore.AutoAddState state = RuleStore.getAutoAddState(context);
        RuleStore.applyDiscoveredInstalls(context, state.epoch, Arrays.asList(
                app("b", state.enabledSince), app("b", state.enabledSince + 1),
                new AppRepository.InstalledApp("system2", "System 2", state.enabledSince, true),
                app(context.getPackageName(), state.enabledSince)), true);
        assertEquals(Arrays.asList("system", "b"), RuleStore.load(context).packageNames);
        assertEquals(Arrays.asList("System", "Manual B"), RuleStore.load(context).appLabels);
    }

    @Test public void concurrentInstallsAndUserChangesCannotLoseUpdates() throws Exception {
        RuleStore.setTargetSelected(context, "a", "Alpha", true);
        RuleStore.setAutoAddNewApps(context, true);
        long epoch = RuleStore.getAutoAddState(context).epoch;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<?> b = pool.submit(() -> { await(go); RuleStore.applyDiscoveredInstalls(context, epoch,
                    Collections.singletonList(app("b", 10)), true); });
            Future<?> c = pool.submit(() -> { await(go); RuleStore.applyDiscoveredInstalls(context, epoch,
                    Collections.singletonList(app("c", 20)), true); });
            Future<?> ui = pool.submit(() -> { await(go); RuleStore.setDelayMinutes(context, 37);
                RuleStore.setStartMinute(context, 100); RuleStore.setEndMinute(context, 500);
                RuleStore.setCancelOnUnlock(context, false); RuleStore.setTargetSelected(context, "a", "", false); });
            go.countDown();
            b.get(5, TimeUnit.SECONDS); c.get(5, TimeUnit.SECONDS); ui.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        RuleConfig cfg = RuleStore.load(context);
        assertEquals(new HashSet<>(Arrays.asList("b", "c")), new HashSet<>(cfg.packageNames));
        assertEquals(37, cfg.delayMinutes);
        assertEquals(100, cfg.startMinuteOfDay);
        assertEquals(500, cfg.endMinuteOfDay);
        assertFalse(cfg.cancelOnUnlock);
        JSONArray pkgs = new JSONArray(prefs.getString("packages", "[]"));
        JSONArray labels = new JSONArray(prefs.getString("labels", "[]"));
        for (int i = 0; i < pkgs.length(); i++) assertEquals("Label " + pkgs.getString(i), labels.getString(i));
    }

    @Test public void visibleSelectAllIsUnionAndParameterUpdatesDoNotWriteTargets() {
        RuleStore.setTargetSelected(context, "external", "External", true);
        RuleStore.addTargets(context, Arrays.asList(new TargetApp("A", "a", null, false)));
        RuleStore.setDelayMinutes(context, 0);
        RuleStore.setStartMinute(context, -20);
        RuleStore.setEndMinute(context, 2000);
        RuleStore.setMonitoringEnabled(context, true);
        RuleStore.setMonitoringEnabled(context, false);
        RuleConfig cfg = RuleStore.load(context);
        assertEquals(Arrays.asList("external", "a"), cfg.packageNames);
        assertEquals(Arrays.asList("External", "A"), cfg.appLabels);
        assertEquals(1, cfg.delayMinutes);
        assertEquals(0, cfg.startMinuteOfDay);
        assertEquals(1439, cfg.endMinuteOfDay);
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
