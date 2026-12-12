package com.example.lockguard.data;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RuleStore {
    private static final Object LOCK = new Object();
    private static final String PREFS = "lockguard_rules";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_PACKAGES = "packages";
    private static final String KEY_LABELS = "labels";
    private static final String KEY_START = "start";
    private static final String KEY_END = "end";
    private static final String KEY_DELAY = "delay";
    private static final String KEY_CANCEL = "cancel";
    private static final String KEY_AUTO_ADD = "auto_add_new_apps";
    private static final String KEY_EPOCH = "auto_add_epoch";
    private static final String KEY_ENABLED_SINCE = "auto_add_enabled_since";
    private static final String KEY_SEEN = "auto_add_seen_installs";
    private static final String KEY_LAST_EXEC_TIME = "last_exec_time";
    private static final String KEY_LAST_EXEC_SUCCESS = "last_exec_success";
    private static final String KEY_LAST_EXEC_TOTAL = "last_exec_total";

    private RuleStore() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static RuleConfig load(Context context) {
        synchronized (LOCK) {
            return loadLocked(prefs(context));
        }
    }

    private static RuleConfig loadLocked(SharedPreferences prefs) {
        return new RuleConfig(
                prefs.getBoolean(KEY_ENABLED, false),
                prefs.getBoolean(KEY_AUTO_ADD, false),
                readStringArray(prefs.getString(KEY_PACKAGES, null)),
                readStringArray(prefs.getString(KEY_LABELS, null)),
                clampMinute(prefs.getInt(KEY_START, 23 * 60)),
                clampMinute(prefs.getInt(KEY_END, 7 * 60)),
                Math.max(1, prefs.getInt(KEY_DELAY, 10)),
                prefs.getBoolean(KEY_CANCEL, true));
    }

    public static final class AutoAddState {
        public final boolean enabled;
        public final long epoch;
        public final long enabledSince;

        private AutoAddState(SharedPreferences prefs) {
            enabled = prefs.getBoolean(KEY_AUTO_ADD, false);
            epoch = prefs.getLong(KEY_EPOCH, 0L);
            enabledSince = prefs.getLong(KEY_ENABLED_SINCE, 0L);
        }
    }

    public static AutoAddState getAutoAddState(Context context) {
        synchronized (LOCK) {
            return new AutoAddState(prefs(context));
        }
    }

    public static RuleConfig setAutoAddNewApps(Context context, boolean value) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            if (prefs.getBoolean(KEY_AUTO_ADD, false) != value) {
                SharedPreferences.Editor editor = prefs.edit()
                        .putBoolean(KEY_AUTO_ADD, value)
                        .putLong(KEY_EPOCH, prefs.getLong(KEY_EPOCH, 0L) + 1L);
                if (value) {
                    editor.putLong(KEY_ENABLED_SINCE, System.currentTimeMillis())
                            .putString(KEY_SEEN, "{}");
                }
                editor.apply();
            }
            return loadLocked(prefs);
        }
    }

    public static RuleConfig setMonitoringEnabled(Context context, boolean value) {
        return setBoolean(context, KEY_ENABLED, value);
    }

    public static RuleConfig setCancelOnUnlock(Context context, boolean value) {
        return setBoolean(context, KEY_CANCEL, value);
    }

    private static RuleConfig setBoolean(Context context, String key, boolean value) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            prefs.edit().putBoolean(key, value).apply();
            return loadLocked(prefs);
        }
    }

    public static RuleConfig setStartMinute(Context context, int minute) {
        return setInt(context, KEY_START, clampMinute(minute));
    }

    public static RuleConfig setEndMinute(Context context, int minute) {
        return setInt(context, KEY_END, clampMinute(minute));
    }

    public static RuleConfig setDelayMinutes(Context context, int value) {
        return setInt(context, KEY_DELAY, Math.max(1, value));
    }

    private static RuleConfig setInt(Context context, String key, int value) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            prefs.edit().putInt(key, value).apply();
            return loadLocked(prefs);
        }
    }

    public static RuleConfig setTargetSelected(Context context, String pkg, String label, boolean selected) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            LinkedHashMap<String, String> targets = readTargetsLocked(prefs);
            if (selected) {
                targets.put(pkg, label == null ? "" : label);
            } else {
                targets.remove(pkg);
            }
            SharedPreferences.Editor editor = prefs.edit();
            writeTargetsLocked(editor, targets);
            if (targets.isEmpty()) editor.putBoolean(KEY_ENABLED, false);
            editor.apply();
            return loadLocked(prefs);
        }
    }

    public static RuleConfig addTargets(Context context, List<TargetApp> apps) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            LinkedHashMap<String, String> targets = readTargetsLocked(prefs);
            for (TargetApp app : apps) targets.put(app.packageName, app.label);
            SharedPreferences.Editor editor = prefs.edit();
            writeTargetsLocked(editor, targets);
            editor.apply();
            return loadLocked(prefs);
        }
    }

    public static RuleConfig clearTargetsAndDisableMonitoring(Context context) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            prefs.edit().putString(KEY_PACKAGES, "[]").putString(KEY_LABELS, "[]")
                    .putBoolean(KEY_ENABLED, false).apply();
            return loadLocked(prefs);
        }
    }

    /** Queries happen outside this transaction; an epoch is checked again at commit time. */
    public static boolean applyDiscoveredInstalls(Context context, long epoch,
            List<AppRepository.InstalledApp> candidates, boolean fromLiveAddedEvent) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            if (!prefs.getBoolean(KEY_AUTO_ADD, false) || prefs.getLong(KEY_EPOCH, 0L) != epoch) {
                return false;
            }
            JSONObject seen = readSeen(prefs.getString(KEY_SEEN, null));
            long enabledSince = prefs.getLong(KEY_ENABLED_SINCE, 0L);
            LinkedHashMap<String, String> targets = readTargetsLocked(prefs);
            boolean seenChanged = false;
            boolean targetsChanged = false;
            for (AppRepository.InstalledApp app : candidates) {
                if (app.isSystemApp || context.getPackageName().equals(app.packageName)) continue;
                if (seen.has(app.packageName)
                        && seen.optLong(app.packageName) == app.firstInstallTime) continue;
                try {
                    seen.put(app.packageName, app.firstInstallTime);
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
                seenChanged = true;
                if ((fromLiveAddedEvent || app.firstInstallTime >= enabledSince)
                        && !targets.containsKey(app.packageName)) {
                    targets.put(app.packageName, app.label);
                    targetsChanged = true;
                }
            }
            if (seenChanged) {
                SharedPreferences.Editor editor = prefs.edit().putString(KEY_SEEN, seen.toString());
                if (targetsChanged) writeTargetsLocked(editor, targets);
                editor.apply();
            }
            return targetsChanged;
        }
    }

    private static LinkedHashMap<String, String> readTargetsLocked(SharedPreferences prefs) {
        RuleConfig config = loadLocked(prefs);
        LinkedHashMap<String, String> targets = new LinkedHashMap<>();
        for (int i = 0; i < config.packageNames.size(); i++) {
            targets.put(config.packageNames.get(i), config.appLabels.get(i));
        }
        return targets;
    }

    private static void writeTargetsLocked(SharedPreferences.Editor editor, Map<String, String> targets) {
        JSONArray packages = new JSONArray();
        JSONArray labels = new JSONArray();
        for (Map.Entry<String, String> entry : targets.entrySet()) {
            packages.put(entry.getKey());
            labels.put(entry.getValue());
        }
        editor.putString(KEY_PACKAGES, packages.toString()).putString(KEY_LABELS, labels.toString());
    }

    public static void addListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener);
    }

    public static void removeListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    public static boolean isTargetsKey(String key) {
        return KEY_PACKAGES.equals(key) || KEY_LABELS.equals(key);
    }

    public static boolean isRuleKey(String key) {
        return KEY_ENABLED.equals(key) || KEY_START.equals(key) || KEY_END.equals(key)
                || KEY_DELAY.equals(key) || KEY_CANCEL.equals(key) || KEY_AUTO_ADD.equals(key);
    }

    public static boolean isConfigKey(String key) {
        return isRuleKey(key) || isTargetsKey(key) || KEY_EPOCH.equals(key);
    }

    public static boolean isExecutionKey(String key) {
        return KEY_LAST_EXEC_TIME.equals(key) || KEY_LAST_EXEC_SUCCESS.equals(key)
                || KEY_LAST_EXEC_TOTAL.equals(key);
    }

    public static void recordExecution(Context context, int successCount, int totalCount) {
        synchronized (LOCK) {
            prefs(context).edit().putLong(KEY_LAST_EXEC_TIME, System.currentTimeMillis())
                    .putInt(KEY_LAST_EXEC_SUCCESS, successCount).putInt(KEY_LAST_EXEC_TOTAL, totalCount).apply();
        }
    }

    public static String getLastExecutionSummary(Context context) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            long timestamp = prefs.getLong(KEY_LAST_EXEC_TIME, 0L);
            if (timestamp <= 0L) return null;
            int success = prefs.getInt(KEY_LAST_EXEC_SUCCESS, 0);
            int total = prefs.getInt(KEY_LAST_EXEC_TOTAL, 0);
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault());
            return String.format(java.util.Locale.getDefault(), "%s (已关闭 %d/%d)",
                    sdf.format(new java.util.Date(timestamp)), success, total);
        }
    }

    private static int clampMinute(int minute) {
        return Math.max(0, Math.min(1439, minute));
    }

    private static JSONObject readSeen(String json) {
        if (json != null) {
            try {
                return new JSONObject(json);
            } catch (JSONException ignore) {
            }
        }
        return new JSONObject();
    }

    private static ArrayList<String> readStringArray(String json) {
        ArrayList<String> values = new ArrayList<>();
        if (json != null && !json.isEmpty()) {
            try {
                JSONArray array = new JSONArray(json);
                for (int i = 0; i < array.length(); i++) values.add(array.optString(i, ""));
            } catch (JSONException ignore) {
            }
        }
        return values;
    }
}
