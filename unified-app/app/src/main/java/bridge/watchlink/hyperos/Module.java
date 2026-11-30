package bridge.watchlink.hyperos;

import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HexFormat;

import dev.wristkit.LinkageDiagnostics;
import dev.wristkit.PlatformProfile;
import io.github.libxposed.api.XposedModule;

/** System-clock bridge, recovered from the previous locally bundled WatchLink engine. */
public final class Module extends XposedModule {
    static final String HEALTH = "com.huawei.health";
    static final String HEALTH_SERVICE = "com.huawei.hwservicesmgr.ExternalPhoneService";
    static final String TAG = "WatchLinkHyperOS";
    private static final String CLOCK_SERVICE = "com.android.deskclock.alarm.alert.AlarmService";
    private static final String CLOCK_CERT = "c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025";
    private static final String HEALTH_CERT = "b92825c2bd5d6d6d1e7f39eecd17843b7d9016f611136b75441bc6f4d3f00f05";

    private boolean initialized;
    private String process;

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        process = param.getProcessName();
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        String packageName = param.getPackageName();
        boolean clock = PlatformProfile.isSystemClockPackage(packageName);
        if (!clock && !HEALTH.equals(packageName)) return;
        if (process == null || (!packageName.equals(process) && !process.startsWith(packageName + ":"))) return;
        if (Build.VERSION.SDK_INT < 34) {
            LinkageDiagnostics.mark("CLOCK_OS_UNSUPPORTED");
            return;
        }
        try {
            Method create = Instrumentation.class.getDeclaredMethod("callApplicationOnCreate", Application.class);
            hook(create).intercept(chain -> {
                Application app = (Application) chain.getArg(0);
                if (!initialized && packageName.equals(app.getPackageName())) {
                    initialized = true;
                    try {
                        installInServiceProcess(app, clock);
                    } catch (Exception | LinkageError error) {
                        LinkageDiagnostics.failure("CLOCK_ENGINE_FAILED", error);
                        Log.w(TAG, "Unable to resolve host clock hooks", error);
                    }
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            LinkageDiagnostics.failure("CLOCK_ENGINE_FAILED", error);
            Log.w(TAG, "Unable to register application hook", error);
        }
    }

    static Method hostMethod(Class<?> owner, String name, Class<?> returnType, boolean staticMethod,
                             Class<?>... parameters) throws ReflectiveOperationException {
        Method method = owner.getDeclaredMethod(name, parameters);
        if (method.getReturnType() != returnType || Modifier.isStatic(method.getModifiers()) != staticMethod) {
            throw new NoSuchMethodException(owner.getName() + "." + name + " has changed");
        }
        method.setAccessible(true);
        return method;
    }

    @androidx.annotation.RequiresApi(34)
    private void installInServiceProcess(Context context, boolean clock) throws ReflectiveOperationException,
            PackageManager.NameNotFoundException {
        String name = context.getPackageName();
        PackageManager pm = context.getPackageManager();
        String service = clock ? CLOCK_SERVICE : HEALTH_SERVICE;
        if (!process.equals(pm.getServiceInfo(new ComponentName(name, service), 0).processName)) return;
        byte[] signer = HexFormat.of().parseHex(clock ? CLOCK_CERT : HEALTH_CERT);
        if (!pm.hasSigningCertificate(name, signer, PackageManager.CERT_INPUT_SHA256)
                && (!clock || !isTrustedSystemClock(context.getApplicationInfo()))) {
            LinkageDiagnostics.mark("CLOCK_HOST_IDENTITY_REJECTED");
            return;
        }
        if (clock) new ClockBridge(this, context, context.getClassLoader()).install();
        else new HealthBridge(this, context, context.getClassLoader()).install();
    }

    private static boolean isTrustedSystemClock(ApplicationInfo info) {
        if ((info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0) return false;
        return PlatformProfile.family() == PlatformProfile.Family.XIAOMI;
    }
}
