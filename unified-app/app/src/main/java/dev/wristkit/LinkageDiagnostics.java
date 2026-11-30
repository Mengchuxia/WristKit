package dev.wristkit;

import android.app.Application;
import android.content.Context;
import android.os.Process;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import io.github.libxposed.api.XposedInterface;

/** Process-local diagnostics. Callers supply only fixed event codes and optional exception types. */
public final class LinkageDiagnostics {
    private static final int MAX_PENDING = 160;
    private static final int MAX_BYTES = 96 * 1024;
    private static final long QUIET_MS = 10_000;
    private static final ArrayDeque<String> pending = new ArrayDeque<>();
    private static final Map<String, Long> recent = new LinkedHashMap<>();
    private static final ThreadPoolExecutor writer = new ThreadPoolExecutor(
            0, 1, 2, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
                Thread thread = new Thread(task, "HealthDiagnostics");
                thread.setPriority(Thread.MIN_PRIORITY);
                thread.setDaemon(true);
                return thread;
            });
    private static File file;
    private static int pid;
    private static boolean writing;
    private static long retryAfter;

    private LinkageDiagnostics() {}

    static void install(XposedInterface framework, String process) {
        if (!isTrackedProcess(process)) return;

        mark("PROCESS_ENTRY");
        try {
            framework.hook(Application.class.getDeclaredMethod("attach", Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        start((Context) chain.getArgs().get(0), process);
                        return result;
                    });
        } catch (ReflectiveOperationException | RuntimeException error) {
            failure("DIAGNOSTICS_HOOK_FAILED", error);
        }
    }

    /** 需要采集轨迹的进程：华为宿主、系统时钟（按家族）、系统日历与小米通知管理。 */
    private static boolean isTrackedProcess(String process) {
        if (process == null) return false;
        if ("com.huawei.health".equals(process)
                || "com.huawei.health:PhoneService".equals(process)
                || "com.huawei.health:DaemonService".equals(process)
                || "com.miui.notification".equals(process)) return true;
        return PlatformProfile.isSystemClockPackage(process)
                || PlatformProfile.isSystemCalendarPackage(process);
    }

    static synchronized void start(Context context, String process) {
        if (file != null) return;
        pid = Process.myPid();
        file = new File(context.getNoBackupFilesDir(), "huawei_trim/trace-" + process.replace(':', '_') + ".log");
        mark("PROCESS_ATTACHED");
    }

    public static void mark(String code) {
        record(code, "");
    }

    public static void failure(String code, Throwable error) {
        String detail = " error=" + error.getClass().getSimpleName();
        StackTraceElement[] stack = error.getStackTrace();
        if (stack.length > 0) {
            StackTraceElement frame = stack[0];
            // Only take module source locations; third-party exception messages are never stored.
            if (frame.getClassName().startsWith("dev.wristkit.")) {
                detail += " at=" + frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber();
            }
        }
        record(code, detail);
    }

    private static synchronized void record(String code, String detail) {
        long now = System.currentTimeMillis();
        Long last = recent.get(code);
        boolean rateLimited = code.startsWith("LIVE_") || code.startsWith("TRIM_RULE_") || code.contains("FAILED");
        if (rateLimited && last != null && now >= last && now - last < QUIET_MS) return;
        if (recent.size() >= MAX_PENDING && last == null) recent.remove(recent.keySet().iterator().next());
        recent.put(code, now);
        if (pending.size() == MAX_PENDING) pending.removeFirst();
        pending.addLast(now + " " + code + detail);
        if (file != null && !writing && now >= retryAfter) {
            writing = true;
            writer.execute(LinkageDiagnostics::flush);
        }
    }

    private static void flush() {
        while (true) {
            ArrayList<String> batch;
            File destination;
            int processId;
            synchronized (LinkageDiagnostics.class) {
                if (pending.isEmpty()) {
                    writing = false;
                    return;
                }
                batch = new ArrayList<>(pending);
                pending.clear();
                destination = file;
                processId = pid;
            }
            try {
                append(destination, processId, batch);
            } catch (IOException | RuntimeException error) {
                synchronized (LinkageDiagnostics.class) {
                    for (int i = batch.size() - 1; i >= 0 && pending.size() < MAX_PENDING; i--) {
                        pending.addFirst(batch.get(i));
                    }
                    writing = false;
                    retryAfter = System.currentTimeMillis() + 30_000;
                }
                return;
            }
        }
    }

    static void append(File destination, int processId, List<String> batch) throws IOException {
        File directory = destination.getParentFile();
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cannot create trace directory");
        }
        StringBuilder data = new StringBuilder();
        for (String entry : batch) data.append(entry).append(" pid=").append(processId).append('\n');
        byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
        if (destination.length() + bytes.length > MAX_BYTES) {
            File previous = new File(destination.getPath() + ".prev");
            if ((previous.exists() && !previous.delete()) || !destination.renameTo(previous)) {
                throw new IOException("Cannot rotate trace");
            }
        }
        try (FileOutputStream output = new FileOutputStream(destination, true)) {
            output.write(bytes);
        }
    }
}
