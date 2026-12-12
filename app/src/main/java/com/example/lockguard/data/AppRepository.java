package com.example.lockguard.data;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class AppRepository {
    private AppRepository() {}

    public static final class InstalledApp {
        public final String packageName;
        public final String label;
        public final long firstInstallTime;
        public final boolean isSystemApp;

        public InstalledApp(String packageName, String label, long firstInstallTime, boolean isSystemApp) {
            this.packageName = packageName;
            this.label = label == null || label.isEmpty() ? packageName : label;
            this.firstInstallTime = firstInstallTime;
            this.isSystemApp = isSystemApp;
        }
    }

    public static List<TargetApp> loadLaunchableApps(Context context) {
        PackageManager pm = context.getPackageManager();
        ArrayList<TargetApp> result = new ArrayList<>();
        for (ResolveInfo info : queryLaunchers(context, null)) result.add(toTargetApp(pm, info));
        result.sort(Comparator.comparing(app -> app.label, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    public static TargetApp loadTargetApp(Context context, String packageName) {
        List<ResolveInfo> infos = queryLaunchers(context, packageName);
        return infos.isEmpty() ? null : toTargetApp(context.getPackageManager(), infos.get(0));
    }

    /** Launcher metadata only: no Drawable is loaded on the monitoring worker. */
    public static InstalledApp loadInstalledApp(Context context, String packageName) {
        List<ResolveInfo> infos = queryLaunchers(context, packageName);
        return infos.isEmpty() ? null : toInstalledApp(context.getPackageManager(), infos.get(0));
    }

    public static List<InstalledApp> loadInstalledApps(Context context) {
        PackageManager pm = context.getPackageManager();
        ArrayList<InstalledApp> result = new ArrayList<>();
        for (ResolveInfo info : queryLaunchers(context, null)) {
            InstalledApp app = toInstalledApp(pm, info);
            if (app != null && !app.isSystemApp) result.add(app);
        }
        return result;
    }

    private static List<ResolveInfo> queryLaunchers(Context context, String pkg) {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        if (pkg != null) intent.setPackage(pkg);
        List<ResolveInfo> infos = context.getPackageManager().queryIntentActivities(intent, 0);
        ArrayList<ResolveInfo> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo info : infos) {
            if (info.activityInfo == null || !info.activityInfo.enabled) continue;
            ApplicationInfo appInfo = info.activityInfo.applicationInfo;
            String packageName = info.activityInfo.packageName;
            if (appInfo == null || !appInfo.enabled || packageName == null || packageName.isEmpty()
                    || context.getPackageName().equals(packageName)
                    || (pkg != null && !pkg.equals(packageName))) continue;
            try {
                int appState = context.getPackageManager().getApplicationEnabledSetting(packageName);
                int activityState = context.getPackageManager().getComponentEnabledSetting(
                        new android.content.ComponentName(packageName, info.activityInfo.name));
                if (isDisabled(appState) || isDisabled(activityState)) continue;
            } catch (IllegalArgumentException removedDuringQuery) {
                continue;
            }
            if (!seen.add(packageName)) continue;
            result.add(info);
        }
        return result;
    }

    private static boolean isDisabled(int state) {
        return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }

    private static boolean isSystem(ApplicationInfo info) {
        return (info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }

    private static String label(PackageManager pm, ResolveInfo info) {
        CharSequence label = info.loadLabel(pm);
        return label == null || label.length() == 0 ? info.activityInfo.packageName : label.toString();
    }

    private static TargetApp toTargetApp(PackageManager pm, ResolveInfo info) {
        return new TargetApp(label(pm, info), info.activityInfo.packageName, info.loadIcon(pm),
                isSystem(info.activityInfo.applicationInfo));
    }

    private static InstalledApp toInstalledApp(PackageManager pm, ResolveInfo info) {
        try {
            PackageInfo pkg = pm.getPackageInfo(info.activityInfo.packageName, 0);
            return new InstalledApp(pkg.packageName, label(pm, info), pkg.firstInstallTime,
                    isSystem(info.activityInfo.applicationInfo)
                            || (pkg.applicationInfo != null && isSystem(pkg.applicationInfo)));
        } catch (PackageManager.NameNotFoundException removedDuringQuery) {
            return null;
        }
    }
}
