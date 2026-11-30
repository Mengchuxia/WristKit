package dev.wristkit;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import dev.wristkit.wristlive.CalendarAlarmBridge;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class UnifiedModule extends XposedModule {
    static final String TAG = "HealthUnified";
    private static final String PHONE_SERVICE = DetailTrimModule.HOST + ":PhoneService";

    private XposedModuleInterface.ModuleLoadedParam loadedParam;
    private String processName = "";
    private DetailTrimModule nativeEngine;
    private XposedModule watchLinkModule;
    private dev.wristkit.wristlive.WristLiveBridge wristLive;
    private dev.wristkit.wristlive.DndSyncBridge dndSync;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        loadedParam = param;
        processName = param.getProcessName();
        LinkageDiagnostics.install(this, processName);
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String pkg = param.getPackageName();
        // ColorOS 流体云的卡片内容只存在于 SystemUI 的 Seedling 通道里，通知侧拿不到。
        // 这条分支必须最先判断，且只在该进程内挂 hook。
        if ("com.android.systemui".equals(pkg)) {
            if (param.isFirstPackage() && "com.android.systemui".equals(processName)) {
                dev.wristkit.wristlive.SeedlingBridge.install(this, param.getClassLoader());
            }
            return;
        }
        if (CalendarAlarmBridge.CALENDAR.equals(pkg) && param.isFirstPackage()
                && CalendarAlarmBridge.CALENDAR.equals(processName)
                && PlatformProfile.supportsAlarmLinkage()) {
            try {
                CalendarAlarmBridge.installCalendar(this, param.getClassLoader());
            } catch (ReflectiveOperationException | RuntimeException error) {
                LinkageDiagnostics.failure("CALENDAR_HOOK_FAILED", error);
                Log.w(TAG, "Xiaomi Calendar version is unsupported", error);
            }
            return;
        }
        if (DetailTrimModule.HOST.equals(pkg) || "com.miui.notification".equals(pkg)) {
            if (wristLive == null) {
                wristLive = new dev.wristkit.wristlive.WristLiveBridge();
                wristLive.attachFramework(this, () -> {});
                if (loadedParam != null) wristLive.onModuleLoaded(loadedParam);
            }
            wristLive.onPackageReady(param);
        }
        if (DetailTrimModule.HOST.equals(pkg) && PlatformProfile.supportsDndLinkage()) {
            if (dndSync == null) {
                dndSync = new dev.wristkit.wristlive.DndSyncBridge();
                dndSync.attachFramework(this, () -> {});
                if (loadedParam != null) dndSync.onModuleLoaded(loadedParam);
            }
            dndSync.onPackageReady(param);
        }
        if (DetailTrimModule.HOST.equals(pkg) && param.isFirstPackage()) {
            if (DetailTrimModule.HOST.equals(processName)) startNativeEngine(param);
            if (!PHONE_SERVICE.equals(processName)) return;
            // 闹钟／日历联动仅小米系提供；OPPO 系实测无法可靠捕获响铃，已整体移除。
            if (!PlatformProfile.supportsAlarmLinkage()) return;
            if (isWatchLinkEnabled()) {
                startWatchLink(param);
            } else {
                LinkageDiagnostics.mark("CLOCK_DISABLED");
                Log.i(TAG, "WatchLink disabled by user config");
            }
            return;
        }
        // 系统时钟桥仅小米系安装（私有类直调）；OPPO 系闹钟联动已移除。
        if (PlatformProfile.supportsAlarmLinkage()
                && PlatformProfile.isSystemClockPackage(pkg) && param.isFirstPackage()) {
            startWatchLink(param);
        }
        // 灰度探针：勾了作用域且接入了流体云 SDK 的应用，直接回传明文结构化数据。
        // 实测这条通路只能拿到元数据（正文走 Binder 回调异步回传），当前主通路是
        // SystemUI 侧的渲染文本，因此这里默认关闭——它会给每个勾选的应用都挂上
        // ContentProvider#call，属于纯开销。需要复测时用 setprop 打开。
        if (param.isFirstPackage() && !DetailTrimModule.HOST.equals(pkg)
                && dev.wristkit.wristlive.DebugSwitches.probes()) {
            try {
                dev.wristkit.wristlive.SeedlingSourceBridge.tryInstall(
                        this, param.getClassLoader(), pkg);
            } catch (Throwable error) {
                Log.w(TAG, "Seedling source probe unavailable for " + pkg, error);
            }
        }
    }

    private void startNativeEngine(XposedModuleInterface.PackageReadyParam param) {
        try {
            DiagLogger.markFramework("LSPosed / libxposed API " + getApiVersion() + " (" + getFrameworkName() + " " + getFrameworkVersion() + ")");
            if (nativeEngine == null) {
                nativeEngine = new DetailTrimModule();
                nativeEngine.attachFramework(this, () -> {});
                if (loadedParam != null) nativeEngine.onModuleLoaded(loadedParam);
            }
            nativeEngine.onPackageReady(param);
        } catch (Throwable t) {
            DiagLogger.warn("Native trim engine start failed", t);
            Log.e(TAG, "Native trim engine start failed", t);
        }
    }

    private void startWatchLink(XposedModuleInterface.PackageReadyParam param) {
        try {
            if (watchLinkModule == null) {
                watchLinkModule = new bridge.watchlink.hyperos.Module();
                watchLinkModule.attachFramework(this, () -> {});
                if (loadedParam != null) watchLinkModule.onModuleLoaded(loadedParam);
                if (PHONE_SERVICE.equals(processName)) {
                    try {
                        CalendarAlarmBridge.installWatchLink(this, bridge.watchlink.hyperos.Module.class.getClassLoader());
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        LinkageDiagnostics.failure("CALENDAR_RECEIVER_FAILED", error);
                        Log.w(TAG, "WatchLink calendar adapter unavailable", error);
                    }
                }
            }
            if (watchLinkModule != null) {
                watchLinkModule.onPackageReady(param);
                Log.i(TAG, "WatchLink engine dispatched for " + param.getPackageName());
            }
        } catch (Throwable t) {
            LinkageDiagnostics.failure("CLOCK_ENGINE_FAILED", t);
            Log.e(TAG, "WatchLink engine start failed", t);
        }
    }

    private boolean isWatchLinkEnabled() {
        try {
            File cfg = new File("/data/user/" + (android.os.Process.myUid() / 100000) + "/com.huawei.health/no_backup/huawei_trim/config.json");
            if (!cfg.isFile()) {
                cfg = new File("/data/data/com.huawei.health/no_backup/huawei_trim/config.json");
            }
            if (!cfg.isFile() || cfg.length() > 131072) return true;
            JSONObject doc = new JSONObject(new String(
                    Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8));
            JSONObject layout = doc.optJSONObject("layout");
            return layout == null || layout.optBoolean("watchlink.enabled", true);
        } catch (Throwable ignored) {
            return true;
        }
    }
}
