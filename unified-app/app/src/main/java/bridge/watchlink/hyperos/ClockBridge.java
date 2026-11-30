package bridge.watchlink.hyperos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.util.UUID;

import dev.wristkit.LinkageDiagnostics;
import io.github.libxposed.api.XposedInterface;

@RequiresApi(34)
final class ClockBridge {
    private static final String ALARM_ALERT = "com.android.deskclock.ALARM_ALERT";

    private record Ring(Object service, Object alarm, Wire.Session session) {}

    private final Context app;
    private final ClassLoader loader;
    private final Module module;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private Ring active;
    private Method currentAlarm;
    private Method finishUi;
    private Method isRinging;
    private Method label;
    private Method nativeDismiss;
    private Method nativeSnooze;
    private Method resetSnoozeCount;
    private Method snoozeMinutes;
    private Field time;

    ClockBridge(Module module, Context app, ClassLoader loader) {
        this.module = module;
        this.app = app;
        this.loader = loader;
    }

    void install() throws ReflectiveOperationException {
        Class<?> alarm = loader.loadClass("com.android.deskclock.Alarm");
        Class<?> service = loader.loadClass("com.android.deskclock.alarm.alert.AlarmService");
        Class<?> helper = loader.loadClass("com.android.deskclock.util.AlarmHelper");
        Class<?> util = loader.loadClass("com.android.deskclock.util.Util");
        currentAlarm = Module.hostMethod(service, "getCurrentAlarm", alarm, true);
        isRinging = Module.hostMethod(service, "isAlarmAlert", boolean.class, false);
        try {
            label = Module.hostMethod(alarm, "getLabelOrDefault", String.class, false, Context.class);
        } catch (NoSuchMethodException ignored) {
            label = Module.hostMethod(alarm, "getLabel", String.class, false, Context.class);
        }
        snoozeMinutes = Module.hostMethod(util, "getSnoozeMinutes", int.class, true, Context.class);
        nativeSnooze = Module.hostMethod(helper, "snoozeAlarm", void.class, true, Context.class, alarm);
        nativeDismiss = Module.hostMethod(helper, "dismissAlarm", void.class, true, Context.class, alarm);
        finishUi = Module.hostMethod(helper, "notifyToFinishAlertUI", void.class, true, Context.class);
        try {
            Class<?> settings = loader.loadClass("com.android.deskclock.settings.AlarmSettingsActivity");
            resetSnoozeCount = Module.hostMethod(settings, "resetSnoozeRepeatCountRemind", void.class, true);
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            Log.i(Module.TAG, "Optional snooze-count reset unavailable");
        }
        time = alarm.getField("time");
        if (time.getType() != long.class || Modifier.isStatic(time.getModifiers())) {
            throw new NoSuchFieldException("Alarm.time has changed");
        }
        Method start = findStart(service, alarm);
        Method destroy = Module.hostMethod(service, "onDestroy", void.class, false);
        XposedInterface.HookHandle startHandle = module.hook(start).intercept(chain -> {
            Object result = chain.proceed();
            Object target = chain.getThisObject();
            Object argument = chain.getArg(0);
            if (!"onStartCommand".equals(start.getName())) {
                main.post(() -> start(target, argument));
            } else if (argument instanceof Intent && ALARM_ALERT.equals(((Intent) argument).getAction())) {
                main.post(() -> start(target, null));
            }
            return result;
        });
        XposedInterface.HookHandle destroyHandle = null;
        try {
            destroyHandle = module.hook(destroy).intercept(chain -> {
                Object target = chain.getThisObject();
                try {
                    return chain.proceed();
                } finally {
                    main.post(() -> {
                        if (active != null && active.service() == target) close(active);
                    });
                }
            });
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (Wire.from(this, Module.HEALTH)) applyReply(intent);
                }
            }, new IntentFilter(Wire.REPLY), Context.RECEIVER_EXPORTED);
            LinkageDiagnostics.mark("CLOCK_READY");
        } catch (LinkageError | RuntimeException error) {
            if (destroyHandle != null) destroyHandle.unhook();
            startHandle.unhook();
            throw error;
        }
    }

    private static Method findStart(Class<?> service, Class<?> alarm) throws ReflectiveOperationException {
        try {
            return Module.hostMethod(service, "handleAlarm", void.class, false, alarm, boolean.class);
        } catch (NoSuchMethodException ignored) {
            try {
                return Module.hostMethod(service, "handleAlarm", void.class, false, alarm);
            } catch (NoSuchMethodException fallback) {
                return Module.hostMethod(service, "onStartCommand", int.class, false, Intent.class, int.class, int.class);
            }
        }
    }

    private void start(Object service, Object expectedAlarm) {
        try {
            Object alarm = currentAlarm.invoke(null);
            if (alarm == null || (expectedAlarm != null && expectedAlarm != alarm)
                    || !Boolean.TRUE.equals(isRinging.invoke(service))) return;
            if (active != null && active.alarm() == alarm) return;
            if (active != null) close(active);
            Wire.Session session = new Wire.Session(random.nextInt(Integer.MAX_VALUE - 1) + 1,
                    UUID.randomUUID().toString(), SystemClock.elapsedRealtime());
            Context context = (Context) service;
            Wire.send(app, session.message(Wire.EVENT, Module.HEALTH, Wire.OPEN)
                    .putExtra("time", time.getLong(alarm))
                    .putExtra("label", (String) label.invoke(alarm, context))
                    .putExtra("minutes", (Integer) snoozeMinutes.invoke(null, context)));
            active = new Ring(service, alarm, session);
            LinkageDiagnostics.mark("CLOCK_CAPTURED");
        } catch (Exception | LinkageError error) {
            LinkageDiagnostics.failure("CLOCK_CAPTURE_FAILED", error);
            Log.w(Module.TAG, "Clock could not open session", error);
        }
    }

    private void applyReply(Intent intent) {
        Ring ring = active;
        if (ring == null) return;
        try {
            if (!ring.session().equals(Wire.Session.read(intent)) || !ring.session().fresh()
                    || currentAlarm.invoke(null) != ring.alarm() || !Boolean.TRUE.equals(isRinging.invoke(ring.service()))) return;
            Context context = (Context) ring.service();
            switch (intent.getIntExtra("op", 0)) {
                case Wire.SNOOZE:
                    nativeSnooze.invoke(null, context, ring.alarm());
                    break;
                case Wire.DISMISS:
                    nativeDismiss.invoke(null, context, ring.alarm());
                    if (resetSnoozeCount != null) resetSnoozeCount.invoke(null);
                    break;
                default:
                    return;
            }
            finishUi.invoke(null, context);
            close(ring);
            LinkageDiagnostics.mark("CLOCK_WATCH_ACTION_APPLIED");
        } catch (Exception | LinkageError error) {
            LinkageDiagnostics.failure("CLOCK_WATCH_ACTION_FAILED", error);
            Log.w(Module.TAG, "Clock could not apply watch action", error);
        }
    }

    private void close(Ring ring) {
        if (active != ring) return;
        active = null;
        try {
            Wire.send(app, ring.session().message(Wire.EVENT, Module.HEALTH, Wire.CLOSE));
            LinkageDiagnostics.mark("CLOCK_ENDED");
        } catch (RuntimeException error) {
            LinkageDiagnostics.failure("CLOCK_CLOSE_FAILED", error);
            Log.w(Module.TAG, "Clock could not send close", error);
        }
    }
}
