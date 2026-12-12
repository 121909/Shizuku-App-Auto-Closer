package com.example.lockguard;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.example.lockguard.data.RuleConfig;
import com.example.lockguard.data.RuleStore;
import com.example.lockguard.shizuku.ShizukuRemoteStopper;

import java.time.LocalTime;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;

public final class MonitorService extends Service {
    public static final String ACTION_START = "com.example.lockguard.action.START";
    public static final String ACTION_STOP = "com.example.lockguard.action.STOP";
    public static final String ACTION_RELOAD = "com.example.lockguard.action.RELOAD";
    public static final String ACTION_RECONCILE = "com.example.lockguard.action.RECONCILE";
    public static final String ACTION_EXECUTE_STOP = "com.example.lockguard.action.EXECUTE_STOP";
    public static final String ACTION_WINDOW_START = "com.example.lockguard.action.WINDOW_START";

    private static final String TAG = "MonitorService";
    private static final String CHANNEL_ID = "lockguard_monitor";
    private static final int NOTIFICATION_ID = 1001;
    private static final int REQ_ALARM_STOP = 2001;
    private static final int REQ_ALARM_WINDOW = 2002;
    private static final long WAKELOCK_TIMEOUT_MS = 15_000L;

    private static volatile boolean serviceActive;
    private static volatile boolean monitoringActive;
    private static final Set<Runnable> stateListeners = new HashSet<>();

    public static void addStateListener(Runnable listener) {
        stateListeners.add(listener);
    }

    public static void removeStateListener(Runnable listener) {
        stateListeners.remove(listener);
    }

    private static void notifyStateChanged() {
        for (Runnable listener : stateListeners) listener.run();
    }

    public static boolean isServiceActive() {
        return serviceActive;
    }

    public static boolean isMonitoringActive() {
        return monitoringActive;
    }

    private final Object lock = new Object();
    private HandlerThread handlerThread;
    private Handler handler;
    private volatile RuleConfig config;
    private RuleConfig appliedWorkerConfig;
    private PackageInstallTracker installTracker;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private final Runnable refreshConfig = () -> applyRunState(false);
    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener = (prefs, key) -> {
        if (RuleStore.isConfigKey(key) && !destroyed) {
            mainHandler.removeCallbacks(refreshConfig);
            mainHandler.post(refreshConfig);
        }
    };
    private Runnable pendingStop;
    private Runnable pendingWindowStart;
    private boolean receiverRegistered;
    private volatile boolean screenLocked;
    /** 标记当前锁屏周期内是否已执行过强行停止，避免同一次锁屏期间无限重复强杀。 */
    private volatile boolean stoppedInCurrentLockSession;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                onScreenOff();
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                onUserUnlocked();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                onScreenOn();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        serviceActive = true;
        handlerThread = new HandlerThread("LockGuardMonitor");
        handlerThread.start();
        handler = new Handler(handlerThread.getLooper());
        installTracker = new PackageInstallTracker(this, handler);
        RuleStore.addListener(this, prefsListener);
        config = RuleStore.load(this);
        startAsForeground(null);
        applyRunState(false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_RELOAD;
        if (ACTION_STOP.equals(action)) RuleStore.setMonitoringEnabled(this, false);
        applyRunState(ACTION_START.equals(action));
        if (!config.shouldRunService()) return START_NOT_STICKY;
        if (ACTION_RECONCILE.equals(action)) installTracker.requestReconcile();
        if (ACTION_EXECUTE_STOP.equals(action) && monitoringActive) {
            handler.post(this::executePendingStopNow);
        } else if (ACTION_WINDOW_START.equals(action) && monitoringActive) {
            evaluateCurrentLockState();
        }
        return START_STICKY;
    }

    /** Receiver lifetimes belong to the main thread; scheduling stays on the worker. */
    private void applyRunState(boolean explicitStart) {
        if (destroyed) return;
        config = RuleStore.load(this);
        if (config.autoAddNewApps) installTracker.start(); else installTracker.stop();
        boolean wasMonitoring = monitoringActive;
        monitoringActive = config.enabled && config.hasTarget();
        if (monitoringActive) {
            registerScreenReceiver();
            ShizukuRemoteStopper.ensureBound(this);
        } else {
            unregisterScreenReceiver();
            if (wasMonitoring) ShizukuRemoteStopper.release(true);
        }
        if (wasMonitoring != monitoringActive) notifyStateChanged();
        handler.post(() -> applyMonitoringConfig(explicitStart));
        if (!config.shouldRunService()) {
            stopForeground(true);
            stopSelf();
        } else {
            updateNotification();
        }
    }

    private void applyMonitoringConfig(boolean explicitStart) {
        if (destroyed) return;
        RuleConfig next = config;
        RuleConfig previous = appliedWorkerConfig;
        appliedWorkerConfig = next;
        if (!next.enabled || !next.hasTarget()) {
            cancelPendingStop();
            cancelWindowStartCheck();
            return;
        }
        boolean reschedule = explicitStart || previous == null || !previous.enabled || !previous.hasTarget()
                || previous.startMinuteOfDay != next.startMinuteOfDay
                || previous.endMinuteOfDay != next.endMinuteOfDay
                || previous.delayMinutes != next.delayMinutes
                || previous.cancelOnUnlock != next.cancelOnUnlock;
        if (reschedule) {
            stoppedInCurrentLockSession = false;
            cancelPendingStop();
            cancelWindowStartCheck();
            evaluateCurrentLockState();
        }
        updateNotification();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        serviceActive = false;
        boolean wasMonitoring = monitoringActive;
        monitoringActive = false;
        RuleStore.removeListener(this, prefsListener);
        mainHandler.removeCallbacks(refreshConfig);
        installTracker.stop();
        unregisterScreenReceiver();
        handler.removeCallbacksAndMessages(null);
        cancelPendingStop();
        cancelWindowStartCheck();
        if (wasMonitoring) ShizukuRemoteStopper.release(true);
        handlerThread.quitSafely();
        notifyStateChanged();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void registerScreenReceiver() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterScreenReceiver() {
        if (!receiverRegistered) {
            return;
        }
        unregisterReceiver(receiver);
        receiverRegistered = false;
    }

    private void onScreenOff() {
        handler.post(() -> {
            screenLocked = true;
            stoppedInCurrentLockSession = false;
            evaluateLockedStateAndSchedule();
        });
    }

    private void onScreenOn() {
        handler.post(() -> {
            KeyguardManager km = getSystemService(KeyguardManager.class);
            boolean locked = km != null && km.isKeyguardLocked();
            if (!locked) {
                handleUnlockedInternal();
            }
        });
    }

    private void onUserUnlocked() {
        handler.post(this::handleUnlockedInternal);
    }

    private void handleUnlockedInternal() {
        screenLocked = false;
        stoppedInCurrentLockSession = false;
        cancelWindowStartCheck();
        RuleConfig snapshot = RuleStore.load(this);
        if (snapshot.enabled && snapshot.cancelOnUnlock) {
            cancelPendingStop();
        }
        updateNotification();
    }

    private void evaluateCurrentLockState() {
        handler.post(() -> {
            KeyguardManager keyguardManager = getSystemService(KeyguardManager.class);
            PowerManager powerManager = getSystemService(PowerManager.class);
            boolean interactive = powerManager == null || powerManager.isInteractive();
            boolean keyguardLocked = keyguardManager != null && keyguardManager.isKeyguardLocked();
            boolean locked = !interactive || keyguardLocked;
            screenLocked = locked;
            if (!locked) {
                stoppedInCurrentLockSession = false;
                cancelWindowStartCheck();
                updateNotification();
                return;
            }
            evaluateLockedStateAndSchedule();
        });
    }

    private void evaluateLockedStateAndSchedule() {
        if (destroyed || config == null || !config.enabled || !config.hasTarget() || !config.isWindowValid()) {
            updateNotification();
            return;
        }
        if (stoppedInCurrentLockSession) {
            updateNotification();
            return;
        }
        LocalTime now = LocalTime.now();
        if (!config.isWithinWindow(now)) {
            scheduleWindowStartCheck(now, config.startMinuteOfDay);
            updateNotification();
            return;
        }
        cancelWindowStartCheck();
        schedulePendingStop();
        updateNotification();
    }

    private void schedulePendingStop() {
        RuleConfig cfg = config;
        if (destroyed || cfg == null || !cfg.enabled || !cfg.hasTarget() || stoppedInCurrentLockSession) {
            return;
        }
        long delayMs = Math.max(1, cfg.delayMinutes) * 60L * 1000L;
        Runnable stopTask = this::executePendingStopNow;
        synchronized (lock) {
            if (pendingStop != null) {
                return;
            }
            pendingStop = stopTask;
            handler.postDelayed(stopTask, delayMs);
            scheduleStopAlarm(delayMs);
        }
    }

    private void executePendingStopNow() {
        synchronized (lock) {
            if (pendingStop != null) {
                handler.removeCallbacks(pendingStop);
                pendingStop = null;
            }
            cancelStopAlarm();
        }
        RuleConfig snapshot = RuleStore.load(this);
        if (destroyed || stoppedInCurrentLockSession || !snapshot.enabled || !snapshot.hasTarget()) {
            updateNotification();
            return;
        }
        if (snapshot.cancelOnUnlock && !screenLocked) {
            updateNotification();
            return;
        }
        // 执行时复查时间窗：与调度时的校验保持一致，窗口外不执行
        LocalTime now = LocalTime.now();
        if (!snapshot.isWithinWindow(now)) {
            if (screenLocked) {
                scheduleWindowStartCheck(now, snapshot.startMinuteOfDay);
            }
            updateNotification();
            return;
        }
        if (!ShizukuRemoteStopper.hasShizukuPermission()) {
            updateNotification();
            return;
        }

        PowerManager.WakeLock wakeLock = acquireTempWakeLock();
        try {
            int successCount = 0;
            int totalCount = snapshot.packageNames.size();
            for (String packageName : snapshot.packageNames) {
                boolean ok = ShizukuRemoteStopper.forceStop(this, packageName);
                if (ok) {
                    successCount++;
                }
                Log.i(TAG, "forceStop(" + packageName + ")=" + ok);
            }
            stoppedInCurrentLockSession = true;
            RuleStore.recordExecution(this, successCount, totalCount);
        } finally {
            releaseTempWakeLock(wakeLock);
        }
        updateNotification();
    }

    /**
     * 若锁屏发生时还未进入设定时间窗（例如 22:50 锁屏，规则为 23:00-07:00），
     * 则精准预约时间窗起点的唤醒检查，替代原先每 60 秒轮询。
     */
    private void scheduleWindowStartCheck(LocalTime now, int startMinuteOfDay) {
        cancelWindowStartCheck();
        int nowSeconds = now.toSecondOfDay();
        int startSeconds = startMinuteOfDay * 60;
        int diffSeconds = startSeconds - nowSeconds;
        if (diffSeconds <= 0) {
            diffSeconds += 24 * 3600;
        }
        long delayMs = (diffSeconds + 1L) * 1000L;
        pendingWindowStart = this::evaluateCurrentLockState;
        handler.postDelayed(pendingWindowStart, delayMs);

        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            long triggerAt = SystemClock.elapsedRealtime() + delayMs;
            am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    getServicePendingIntent(ACTION_WINDOW_START, REQ_ALARM_WINDOW));
        }
    }

    private void cancelWindowStartCheck() {
        if (pendingWindowStart != null) {
            handler.removeCallbacks(pendingWindowStart);
            pendingWindowStart = null;
        }
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            am.cancel(getServicePendingIntent(ACTION_WINDOW_START, REQ_ALARM_WINDOW));
        }
    }

    private void scheduleStopAlarm(long delayMs) {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am == null) {
            return;
        }
        long triggerAt = SystemClock.elapsedRealtime() + delayMs;
        PendingIntent pi = getServicePendingIntent(ACTION_EXECUTE_STOP, REQ_ALARM_STOP);
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
    }

    private void cancelStopAlarm() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            am.cancel(getServicePendingIntent(ACTION_EXECUTE_STOP, REQ_ALARM_STOP));
        }
    }

    private PendingIntent getServicePendingIntent(String action, int requestCode) {
        Intent intent = new Intent(this, MonitorService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, requestCode, intent, flags);
    }

    private PowerManager.WakeLock acquireTempWakeLock() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "LockGuard::ForceStopWakeLock");
                wl.setReferenceCounted(false);
                wl.acquire(WAKELOCK_TIMEOUT_MS);
                return wl;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void releaseTempWakeLock(PowerManager.WakeLock wakeLock) {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private void cancelPendingStop() {
        synchronized (lock) {
            if (pendingStop != null) {
                handler.removeCallbacks(pendingStop);
                pendingStop = null;
            }
            cancelStopAlarm();
        }
    }

    private void startAsForeground(String status) {
        createChannel();
        Notification notification = buildNotification(status);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification() {
        if (destroyed || config == null || !config.shouldRunService()) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            String status = buildStatusText();
            boolean hasPending;
            synchronized (lock) {
                hasPending = pendingStop != null;
            }
            if (hasPending && screenLocked && config != null && config.enabled && config.hasTarget()) {
                status = status + " | " + getString(R.string.monitor_waiting_stop);
            }
            nm.notify(NOTIFICATION_ID, buildNotification(status));
        }
    }

    private Notification buildNotification(String status) {
        RuleConfig snapshot = config;
        boolean autoOnly = snapshot != null && snapshot.autoAddNewApps
                && !(snapshot.enabled && snapshot.hasTarget());
        String title = getString(autoOnly ? R.string.auto_add_notification_title : R.string.monitor_notification_title);
        String text = status == null ? buildStatusText() : status;
        Intent openApp = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openApp, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private String buildStatusText() {
        RuleConfig cfg = RuleStore.load(this);
        if (!cfg.enabled || !cfg.hasTarget()) {
            return getString(cfg.autoAddNewApps ? R.string.auto_add_notification_status : R.string.monitor_status_closed);
        }
        String text = String.format(Locale.getDefault(), getString(R.string.monitor_status_format),
                cfg.formatTargets(),
                cfg.formatWindow(),
                cfg.formatDelay(),
                cfg.cancelOnUnlock ? "是" : "否");
        if (!ShizukuRemoteStopper.hasShizukuPermission()) {
            text = text + " | " + getString(R.string.monitor_shizuku_missing);
        }
        String lastExec = RuleStore.getLastExecutionSummary(this);
        if (lastExec != null) {
            text = text + "\n" + getString(R.string.last_execution_prefix, lastExec);
        }
        return text;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.monitor_notification_channel),
                NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }
}
