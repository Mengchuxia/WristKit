package dev.wristkit.wristlive;

import java.lang.reflect.Method;

/**
 * 诊断探针的开关。
 *
 * <p>这些探针（{@code SeedlingDataProbe} 在 SystemUI 里挂 7 个类、45 个方法，
 * {@code SeedlingSourceBridge} 给每个第三方应用挂 {@code ContentProvider#call}）只用于
 * 逆向验证，**对正常功能没有任何贡献**，却要常驻在被注入的进程里。默认必须关闭。
 *
 * <p>需要复测时用 root 打开：
 * <pre>
 * su -c 'setprop persist.sys.wristtrim.probe 1'
 * </pre>
 * 关闭值：{@code setprop persist.sys.wristtrim.probe 0}（或删除该属性）。
 * 属性在进程启动时读取一次并缓存——探针本身是安装期行为，改完需要重启对应进程。
 */
public final class DebugSwitches {
    private static final String PROP = "persist.sys.wristtrim.probe";
    private static volatile Boolean cached;

    private DebugSwitches() {}

    /** 是否安装逆向验证用的探针（默认关闭）。 */
    public static boolean probes() {
        Boolean value = cached;
        if (value != null) return value;
        boolean enabled = false;
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Method get = properties.getMethod("getBoolean", String.class, boolean.class);
            enabled = Boolean.TRUE.equals(get.invoke(null, PROP, false));
        } catch (Throwable ignored) {
            // 拿不到就按关闭处理——探针缺失不影响任何正常功能。
        }
        cached = enabled;
        return enabled;
    }
}
