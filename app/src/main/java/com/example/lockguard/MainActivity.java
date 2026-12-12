package com.example.lockguard;

import android.Manifest;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.lockguard.data.AppRepository;
import com.example.lockguard.data.RuleConfig;
import com.example.lockguard.data.RuleStore;
import com.example.lockguard.data.TargetApp;
import com.example.lockguard.shizuku.ShizukuRemoteStopper;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuProvider;

public final class MainActivity extends AppCompatActivity {
    private static final int REQ_SHIZUKU = 1001;

    private TextView statusView;
    private TextView statusBadgeView;
    private TextView shizukuView;
    private TextView lastExecView;
    private TextView selectedAppView;
    private MaterialButton toggleMonitorButton;
    private MaterialButton startTimeButton;
    private MaterialButton endTimeButton;
    private EditText delayEdit;
    private MaterialSwitch cancelOnUnlockSwitch;
    private MaterialSwitch autoAddNewAppsSwitch;
    private View permissionActionRow;
    private MaterialButton requestShizukuButton;
    private MaterialButton requestNotificationButton;
    private View notificationSpacer;
    private MaterialButton reconnectButton;
    private View reconnectSpacer;
    private EditText searchEdit;
    private ImageButton clearSearchButton;
    private Chip onlySelectedChip;
    private Chip showSystemChip;
    private Chip selectVisibleChip;
    private Chip clearSelectedChip;
    private RecyclerView appList;
    private AppAdapter adapter;

    private final LinkedHashSet<String> selectedPackages = new LinkedHashSet<>();
    private final Map<String, String> selectedLabels = new HashMap<>();
    private int startMinute = 23 * 60;
    private int endMinute = 7 * 60;
    private int delayMinutes = 10;
    private boolean cancelOnUnlock = true;
    private boolean pendingStartAfterPermission;
    private boolean loadingConfig;
    private boolean observing;
    private boolean targetsDirty;
    private boolean rulesDirty;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService appLoader = Executors.newSingleThreadExecutor();
    private final ArrayList<TargetApp> loadedApps = new ArrayList<>();
    private final Set<String> pendingTargetLoads = new HashSet<>();
    private int appsGeneration;
    private boolean fullLoadInFlight;
    private final Runnable refreshServiceState = this::refreshMonitoringStatus;
    private final Runnable serviceStateListener = () -> {
        uiHandler.removeCallbacks(refreshServiceState);
        uiHandler.post(refreshServiceState);
    };
    private final Runnable refreshConfig = () -> {
        if (!observing) return;
        RuleConfig config = RuleStore.load(this);
        if (rulesDirty) applyRuleControls(config);
        if (targetsDirty) applyTargets(config);
        rulesDirty = false;
        targetsDirty = false;
        refreshMonitoringStatus();
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener = (prefs, key) -> {
        if (!observing) return;
        targetsDirty |= RuleStore.isTargetsKey(key);
        rulesDirty |= RuleStore.isRuleKey(key);
        if (targetsDirty || rulesDirty || RuleStore.isExecutionKey(key)) {
            uiHandler.removeCallbacks(refreshConfig);
            uiHandler.post(refreshConfig);
        }
    };

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = this::updatePermissionUi;
    private final Shizuku.OnBinderDeadListener binderDeadListener = this::updatePermissionUi;
    private final Shizuku.OnRequestPermissionResultListener permissionResultListener = this::onShizukuPermissionResult;

    private final ActivityResultLauncher<String> notificationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                updatePermissionUi();
                if (!granted) {
                    toast(getString(R.string.toast_notification_denied));
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        bindViews();
        setupRecycler();
        loadSavedConfig();
        setupListeners();
        updatePermissionUi();
        maybeRequestNotificationPermission();

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionResultListener);
    }

    @Override
    protected void onStart() {
        super.onStart();
        observing = true;
        RuleStore.addListener(this, prefsListener);
        MonitorService.addStateListener(serviceStateListener);
        fullLoadInFlight = true;
        loadSavedConfig();
        loadApps();
    }

    @Override
    protected void onStop() {
        observing = false;
        RuleStore.removeListener(this, prefsListener);
        MonitorService.removeStateListener(serviceStateListener);
        uiHandler.removeCallbacksAndMessages(null);
        appsGeneration++;
        pendingTargetLoads.clear();
        fullLoadInFlight = false;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        appLoader.shutdownNow();
        super.onDestroy();
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionResultListener);
    }

    private void bindViews() {
        statusView = findViewById(R.id.statusView);
        statusBadgeView = findViewById(R.id.statusBadgeView);
        shizukuView = findViewById(R.id.shizukuView);
        lastExecView = findViewById(R.id.lastExecView);
        selectedAppView = findViewById(R.id.selectedAppView);
        toggleMonitorButton = findViewById(R.id.toggleMonitorButton);
        startTimeButton = findViewById(R.id.startTimeButton);
        endTimeButton = findViewById(R.id.endTimeButton);
        delayEdit = findViewById(R.id.delayEdit);
        cancelOnUnlockSwitch = findViewById(R.id.cancelOnUnlockSwitch);
        autoAddNewAppsSwitch = findViewById(R.id.autoAddNewAppsSwitch);
        permissionActionRow = findViewById(R.id.permissionActionRow);
        requestShizukuButton = findViewById(R.id.requestShizukuButton);
        requestNotificationButton = findViewById(R.id.requestNotificationButton);
        notificationSpacer = findViewById(R.id.notificationSpacer);
        reconnectButton = findViewById(R.id.reconnectButton);
        reconnectSpacer = findViewById(R.id.reconnectSpacer);
        searchEdit = findViewById(R.id.searchEdit);
        clearSearchButton = findViewById(R.id.clearSearchButton);
        onlySelectedChip = findViewById(R.id.onlySelectedChip);
        showSystemChip = findViewById(R.id.showSystemChip);
        selectVisibleChip = findViewById(R.id.selectVisibleChip);
        clearSelectedChip = findViewById(R.id.clearSelectedChip);
        appList = findViewById(R.id.appList);
    }

    private void setupRecycler() {
        adapter = new AppAdapter(this::onAppSelected);
        appList.setLayoutManager(new LinearLayoutManager(this));
        appList.setItemAnimator(null);
        appList.setAdapter(adapter);
    }

    private void setupListeners() {
        toggleMonitorButton.setOnClickListener(v -> {
            if (isMonitoringUiActive()) {
                stopMonitoring();
            } else {
                startMonitoring();
            }
        });
        startTimeButton.setOnClickListener(v -> pickTime(true));
        endTimeButton.setOnClickListener(v -> pickTime(false));
        requestShizukuButton.setOnClickListener(v -> onShizukuAction());
        requestNotificationButton.setOnClickListener(v -> maybeRequestNotificationPermission());
        reconnectButton.setOnClickListener(v -> restartForReconnect());

        delayEdit.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (loadingConfig) return;
                int parsed = parseIntSafe(s.toString(), -1);
                if (parsed >= 1) {
                    delayMinutes = parsed;
                    RuleStore.setDelayMinutes(MainActivity.this, parsed);
                }
            }
        });

        cancelOnUnlockSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (loadingConfig) return;
            cancelOnUnlock = isChecked;
            RuleStore.setCancelOnUnlock(this, isChecked);
        });
        autoAddNewAppsSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (loadingConfig) return;
            RuleConfig config = RuleStore.setAutoAddNewApps(this, isChecked);
            ensureServiceForConfig(config, MonitorService.ACTION_RECONCILE);
            refreshMonitoringStatus();
        });

        searchEdit.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                boolean hasText = s != null && s.length() > 0;
                clearSearchButton.setVisibility(hasText ? View.VISIBLE : View.GONE);
                updateAppFilter();
            }
        });

        clearSearchButton.setOnClickListener(v -> searchEdit.setText(""));
        onlySelectedChip.setOnCheckedChangeListener((buttonView, isChecked) -> updateAppFilter());
        showSystemChip.setOnCheckedChangeListener((buttonView, isChecked) -> updateAppFilter());
        selectVisibleChip.setOnClickListener(v -> selectAllVisibleApps());
        clearSelectedChip.setOnClickListener(v -> confirmClearSelected());
    }

    private boolean isMonitoringUiActive() {
        return MonitorService.isMonitoringActive();
    }

    private void updateAppFilter() {
        String query = searchEdit.getText() == null ? "" : searchEdit.getText().toString();
        adapter.setFilter(query, showSystemChip.isChecked(), onlySelectedChip.isChecked());
    }

    private void loadSavedConfig() {
        RuleConfig config = RuleStore.load(this);
        applyRuleControls(config);
        loadingConfig = true;
        delayEdit.setText(String.valueOf(config.delayMinutes));
        loadingConfig = false;
        applyTargets(config);
        targetsDirty = false;
        rulesDirty = false;
    }

    private void applyRuleControls(RuleConfig config) {
        loadingConfig = true;
        startMinute = config.startMinuteOfDay;
        endMinute = config.endMinuteOfDay;
        startTimeButton.setText(getString(R.string.label_start_time_btn, formatMinute(startMinute)));
        endTimeButton.setText(getString(R.string.label_end_time_btn, formatMinute(endMinute)));
        if (delayMinutes != config.delayMinutes) {
            delayEdit.setText(String.valueOf(config.delayMinutes));
        }
        delayMinutes = config.delayMinutes;
        cancelOnUnlock = config.cancelOnUnlock;
        cancelOnUnlockSwitch.setChecked(cancelOnUnlock);
        autoAddNewAppsSwitch.setChecked(config.autoAddNewApps);
        loadingConfig = false;
    }

    private void applyTargets(RuleConfig config) {
        selectedPackages.clear();
        selectedPackages.addAll(config.packageNames);
        selectedLabels.clear();
        for (int i = 0; i < config.packageNames.size(); i++) {
            selectedLabels.put(config.packageNames.get(i), config.appLabels.get(i));
        }
        for (TargetApp app : loadedApps) {
            if (selectedPackages.contains(app.packageName)) selectedLabels.put(app.packageName, app.label);
        }
        updateSelectedSummaryUi();
        adapter.setSelectedPackages(selectedPackages, false);
        adapter.notifyDataSetChanged();
        loadMissingTargets();
    }

    private void loadApps() {
        fullLoadInFlight = true;
        int generation = ++appsGeneration;
        Context context = getApplicationContext();
        WeakReference<MainActivity> activity = new WeakReference<>(this);
        Handler main = uiHandler;
        appLoader.execute(() -> {
            List<TargetApp> apps = AppRepository.loadLaunchableApps(context);
            deliverApps(activity, main, generation, apps, true, null);
        });
    }

    private void loadMissingTargets() {
        if (!observing || fullLoadInFlight) return;
        Set<String> known = new HashSet<>();
        for (TargetApp app : loadedApps) known.add(app.packageName);
        ArrayList<String> missing = new ArrayList<>();
        for (String pkg : selectedPackages) {
            if (!known.contains(pkg) && pendingTargetLoads.add(pkg)) missing.add(pkg);
        }
        if (missing.isEmpty()) return;
        int generation = appsGeneration;
        Context context = getApplicationContext();
        WeakReference<MainActivity> activity = new WeakReference<>(this);
        Handler main = uiHandler;
        appLoader.execute(() -> {
            ArrayList<TargetApp> apps = new ArrayList<>();
            for (String pkg : missing) {
                TargetApp app = AppRepository.loadTargetApp(context, pkg);
                if (app != null) apps.add(app);
            }
            deliverApps(activity, main, generation, apps, false, missing);
        });
    }

    private static void deliverApps(WeakReference<MainActivity> activity, Handler main, int generation,
            List<TargetApp> apps, boolean full, List<String> requested) {
        main.post(() -> {
            MainActivity owner = activity.get();
            if (owner == null || !owner.observing || owner.isDestroyed() || generation != owner.appsGeneration) return;
            if (full) {
                owner.loadedApps.clear();
                owner.fullLoadInFlight = false;
            } else {
                owner.pendingTargetLoads.removeAll(requested);
            }
            Set<String> known = new HashSet<>();
            for (TargetApp app : owner.loadedApps) known.add(app.packageName);
            for (TargetApp app : apps) if (known.add(app.packageName)) owner.loadedApps.add(app);
            // Always read selection after the query, never capture the old UI selection.
            RuleConfig latest = RuleStore.load(owner);
            owner.selectedPackages.clear();
            owner.selectedPackages.addAll(latest.packageNames);
            owner.selectedLabels.clear();
            for (int i = 0; i < latest.packageNames.size(); i++) {
                owner.selectedLabels.put(latest.packageNames.get(i), latest.appLabels.get(i));
            }
            for (TargetApp app : owner.loadedApps) {
                if (owner.selectedPackages.contains(app.packageName)) owner.selectedLabels.put(app.packageName, app.label);
            }
            owner.adapter.submit(owner.loadedApps, owner.selectedPackages);
            owner.updateSelectedSummaryUi();
            if (full) owner.loadMissingTargets();
        });
    }

    private void onAppSelected(TargetApp app, boolean selected) {
        if (loadingConfig) return;
        RuleConfig config = RuleStore.setTargetSelected(this, app.packageName, app.label, selected);
        applyTargets(config);
        refreshMonitoringStatus();
    }

    private void selectAllVisibleApps() {
        if (loadingConfig) return;
        List<TargetApp> visible = adapter.getVisibleApps();
        if (visible.isEmpty()) return;
        applyTargets(RuleStore.addTargets(this, visible));
        toast(getString(R.string.toast_selected_visible, visible.size()));
    }

    private void confirmClearSelected() {
        if (selectedPackages.isEmpty()) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_clear_title)
                .setMessage(getString(R.string.dialog_clear_message, selectedPackages.size()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_confirm, (dialog, which) -> clearAllSelected())
                .show();
    }

    private void clearAllSelected() {
        RuleConfig config = RuleStore.clearTargetsAndDisableMonitoring(this);
        applyTargets(config);
        refreshMonitoringStatus();
        pendingStartAfterPermission = false;
        toast(getString(R.string.toast_cleared_all));
    }

    private void updateSelectedSummaryUi() {
        int count = selectedPackages.size();
        onlySelectedChip.setText(count > 0
                ? getString(R.string.label_only_selected_count, count)
                : getString(R.string.label_only_selected));
        clearSelectedChip.setEnabled(count > 0);

        if (count == 0) {
            selectedAppView.setText(R.string.selected_none);
            return;
        }
        if (count == 1) {
            String pkg = selectedPackages.iterator().next();
            String label = selectedLabels.get(pkg);
            String name = (label == null || label.isEmpty()) ? pkg : label;
            selectedAppView.setText(getString(R.string.selected_summary_one, name));
            return;
        }
        StringBuilder names = new StringBuilder();
        int shown = 0;
        for (String pkg : selectedPackages) {
            if (shown >= 3) {
                names.append(getString(R.string.selected_more));
                break;
            }
            if (shown > 0) {
                names.append("、");
            }
            String label = selectedLabels.get(pkg);
            names.append(label == null || label.isEmpty() ? pkg : label);
            shown++;
        }
        selectedAppView.setText(getString(R.string.selected_summary_multi, count, names.toString()));
    }

    private void pickTime(boolean start) {
        int minute = start ? startMinute : endMinute;
        int hour = minute / 60;
        int min = minute % 60;
        new TimePickerDialog(this, (view, pickedHour, pickedMinute) -> {
            int total = pickedHour * 60 + pickedMinute;
            if (start) {
                startMinute = total;
                startTimeButton.setText(getString(R.string.label_start_time_btn, formatMinute(total)));
            } else {
                endMinute = total;
                endTimeButton.setText(getString(R.string.label_end_time_btn, formatMinute(total)));
            }
            if (loadingConfig) return;
            if (start) RuleStore.setStartMinute(this, total); else RuleStore.setEndMinute(this, total);
        }, hour, min, true).show();
    }

    private void startMonitoring() {
        delayMinutes = parseIntSafe(delayEdit.getText() == null ? "" : delayEdit.getText().toString(), delayMinutes);
        cancelOnUnlock = cancelOnUnlockSwitch.isChecked();

        if (!validateConfig()) {
            return;
        }

        if (!ensureShizukuPermission()) {
            pendingStartAfterPermission = true;
            return;
        }

        RuleConfig config = RuleStore.setMonitoringEnabled(this, true);
        adapter.setSelectedPackages(config.packageNames, true);
        ensureServiceForConfig(config, MonitorService.ACTION_START);
        refreshMonitoringStatus();
        pendingStartAfterPermission = false;
    }

    private void stopMonitoring() {
        RuleConfig config = RuleStore.setMonitoringEnabled(this, false);
        ensureServiceForConfig(config, MonitorService.ACTION_STOP);
        applyMonitoringStatusUi(false, R.string.status_monitor_stopped);
        pendingStartAfterPermission = false;
    }

    private void ensureServiceForConfig(RuleConfig config, String action) {
        if (!MonitorService.isServiceActive() && config.shouldRunService()
                || MonitorService.isServiceActive() && (MonitorService.ACTION_START.equals(action)
                || MonitorService.ACTION_RECONCILE.equals(action))) {
            ContextCompat.startForegroundService(this, new Intent(this, MonitorService.class).setAction(action));
        }
        // A live service observes all other incremental changes, including STOP.
    }

    private boolean validateConfig() {
        if (selectedPackages.isEmpty()) {
            toast(getString(R.string.toast_select_first));
            return false;
        }
        if (startMinute == endMinute) {
            toast(getString(R.string.toast_same_time));
            return false;
        }
        if (delayMinutes < 1) {
            toast(getString(R.string.toast_delay_min));
            return false;
        }
        return true;
    }

    /** Shizuku 按钮的上下文动作：未连接时打开 Shizuku 应用，已连接时请求授权。 */
    private void onShizukuAction() {
        if (!Shizuku.pingBinder()) {
            if (!isShizukuInstalled()) {
                shizukuView.setText(R.string.shizuku_not_installed);
                return;
            }
            try {
                Intent intent = getPackageManager()
                        .getLaunchIntentForPackage(ShizukuProvider.MANAGER_APPLICATION_ID);
                if (intent != null) {
                    startActivity(intent);
                    return;
                }
            } catch (Throwable ignore) {
            }
            shizukuView.setText(R.string.shizuku_open_failed);
            return;
        }
        ensureShizukuPermission();
    }

    private void restartForReconnect() {
        toast(getString(R.string.shizuku_restarting));
        Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(intent);
        }
        finishAffinity();
        Runtime.getRuntime().exit(0);
    }

    private boolean isShizukuInstalled() {
        try {
            getPackageManager().getPackageInfo(ShizukuProvider.MANAGER_APPLICATION_ID, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean ensureShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            shizukuView.setText(isShizukuInstalled()
                    ? R.string.shizuku_not_connected
                    : R.string.shizuku_not_installed);
            updatePermissionUi();
            return false;
        }
        try {
            if (Shizuku.isPreV11()) {
                shizukuView.setText(R.string.shizuku_old_version);
                return false;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                shizukuView.setText(R.string.shizuku_granted);
                return true;
            }
            Shizuku.requestPermission(REQ_SHIZUKU);
            shizukuView.setText(R.string.shizuku_requesting);
            return false;
        } catch (Throwable t) {
            shizukuView.setText(R.string.shizuku_waiting);
            return false;
        }
    }

    private void onShizukuPermissionResult(int requestCode, int grantResult) {
        if (requestCode != REQ_SHIZUKU) {
            return;
        }
        updatePermissionUi();
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            if (pendingStartAfterPermission) {
                startMonitoring();
            }
        } else {
            pendingStartAfterPermission = false;
            shizukuView.setText(R.string.shizuku_denied);
        }
    }

    private void updatePermissionUi() {
        boolean connected = Shizuku.pingBinder();
        boolean shizukuGranted = false;
        if (connected) {
            try {
                if (Shizuku.isPreV11()) {
                    shizukuView.setText(R.string.shizuku_old_version);
                } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    shizukuView.setText(R.string.shizuku_granted);
                    shizukuGranted = true;
                } else {
                    shizukuView.setText(R.string.shizuku_connected_needs_permission);
                }
            } catch (Throwable t) {
                shizukuView.setText(R.string.shizuku_waiting);
            }
        } else if (!isShizukuInstalled()) {
            shizukuView.setText(R.string.shizuku_not_installed);
        } else {
            shizukuView.setText(R.string.shizuku_not_connected);
        }

        boolean notificationGranted = isNotificationPermissionGranted();
        boolean showShizukuBtn = !shizukuGranted;
        boolean showReconnectBtn = !connected && isShizukuInstalled();
        boolean showNotifBtn = !notificationGranted;

        requestShizukuButton.setVisibility(showShizukuBtn ? View.VISIBLE : View.GONE);
        requestShizukuButton.setText(connected
                ? R.string.btn_shizuku_grant
                : (isShizukuInstalled() ? R.string.btn_shizuku_open : R.string.btn_shizuku_grant));

        reconnectButton.setVisibility(showReconnectBtn ? View.VISIBLE : View.GONE);
        reconnectSpacer.setVisibility(showShizukuBtn && showReconnectBtn ? View.VISIBLE : View.GONE);

        requestNotificationButton.setVisibility(showNotifBtn ? View.VISIBLE : View.GONE);
        notificationSpacer.setVisibility((showShizukuBtn || showReconnectBtn) && showNotifBtn
                ? View.VISIBLE : View.GONE);

        permissionActionRow.setVisibility((showShizukuBtn || showReconnectBtn || showNotifBtn)
                ? View.VISIBLE : View.GONE);
    }

    /** Only the actual force-stop state may display the running badge. */
    private void refreshMonitoringStatus() {
        if (MonitorService.isMonitoringActive()) {
            applyMonitoringStatusUi(true, R.string.status_monitor_running);
            return;
        }
        if (selectedPackages.isEmpty()) {
            applyMonitoringStatusUi(false, R.string.status_select_app);
            return;
        }
        RuleConfig cfg = RuleStore.load(this);
        applyMonitoringStatusUi(false, cfg.enabled
                ? R.string.status_monitor_not_running
                : R.string.status_monitor_stopped);
    }

    private void applyMonitoringStatusUi(boolean running, int statusResId) {
        statusView.setText(statusResId);
        statusBadgeView.setText(running ? R.string.badge_running : R.string.badge_stopped);
        statusBadgeView.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(
                this, running ? R.color.status_running_bg : R.color.status_stopped_bg)));
        statusBadgeView.setTextColor(ContextCompat.getColor(
                this, running ? R.color.status_running_text : R.color.status_stopped_text));

        if (running) {
            toggleMonitorButton.setText(R.string.btn_stop);
            toggleMonitorButton.setBackgroundTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.btn_stop_bg)));
            toggleMonitorButton.setTextColor(ContextCompat.getColor(this, R.color.btn_stop_text));
        } else {
            toggleMonitorButton.setText(R.string.btn_start);
            toggleMonitorButton.setBackgroundTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.md_theme_light_primary)));
            toggleMonitorButton.setTextColor(ContextCompat.getColor(this, android.R.color.white));
        }

        String lastExec = RuleStore.getLastExecutionSummary(this);
        if (lastExec != null) {
            lastExecView.setText(getString(R.string.last_execution_prefix, lastExec));
            lastExecView.setVisibility(View.VISIBLE);
        } else {
            lastExecView.setVisibility(View.GONE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionUi();
        RuleConfig config = RuleStore.load(this);
        if (config.shouldRunService()) {
            if (config.autoAddNewApps || !MonitorService.isServiceActive()) {
                ensureServiceForConfig(config, config.autoAddNewApps
                        ? MonitorService.ACTION_RECONCILE : MonitorService.ACTION_RELOAD);
            }
        }
        refreshMonitoringStatus();
    }

    private boolean isNotificationPermissionGranted() {
        if (Build.VERSION.SDK_INT < 33) {
            return true;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void maybeRequestNotificationPermission() {
        if (!isNotificationPermissionGranted()) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
        }
    }

    private static String formatMinute(int minuteOfDay) {
        int hour = minuteOfDay / 60;
        int minute = minuteOfDay % 60;
        return String.format(Locale.getDefault(), "%02d:%02d", hour, minute);
    }

    private static int parseIntSafe(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception ignore) {
            return fallback;
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private abstract static class SimpleWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
    }
}
