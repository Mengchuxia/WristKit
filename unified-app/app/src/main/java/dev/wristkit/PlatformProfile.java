package dev.wristkit;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.lang.reflect.Method;

/**
 * 厂商适配档案：集中判定联动支持的系统家族、系统组件包名与可用能力。
 *
 * <p>此前品牌判断与包名散落在 {@code SourceSettings}、{@code Module}、{@code UnifiedModule}
 * 与若干 UI 文件里各写一份，新增厂商需要逐处修改且容易漏改。这里收拢为单一事实来源。
 *
 * <p>已支持家族：
 * <ul>
 *   <li><b>小米系</b>（Xiaomi / Redmi / POCO）：超级岛目录可 hook，
 *       系统时钟 {@code com.android.deskclock} 与日历有明确的私有类结构。</li>
 *   <li><b>ColorOS 系</b>（OPPO / OnePlus / realme）：流体云自 ColorOS 16 起对接
 *       Android 16 原生 Live Updates（{@code FLAG_PROMOTED_ONGOING}），
 *       系统时钟 {@code com.coloros.alarmclock}、日历 {@code com.coloros.calendar}。</li>
 * </ul>
 */
public final class PlatformProfile {

    /** 支持的手机家族。 */
    public enum Family {
        XIAOMI("小米 / Redmi / POCO"),
        COLOROS("OPPO / OnePlus / realme"),
        UNSUPPORTED("未支持的机型");

        public final String label;

        Family(String label) {
            this.label = label;
        }
    }

    private static final String[] XIAOMI_BRANDS = {"Xiaomi", "Redmi", "POCO"};
    private static final String[] COLOROS_BRANDS = {"OPPO", "OnePlus", "realme", "oplus"};

    /** ColorOS 时钟历史上出现过两个包名，按安装情况择优。 */
    private static final String[] COLOROS_CLOCK_CANDIDATES = {
            "com.coloros.alarmclock", "com.oplus.alarmclock"
    };
    private static final String[] COLOROS_CALENDAR_CANDIDATES = {
            "com.coloros.calendar", "com.oplus.calendar"
    };

    private static final String XIAOMI_CLOCK = "com.android.deskclock";
    private static final String XIAOMI_CALENDAR = "com.android.calendar";

    private PlatformProfile() {}

    /** 当前设备的家族；不依赖 Context，供 hook 进程内快速判定。 */
    public static Family family() {
        String brand = orEmpty(Build.BRAND);
        String manufacturer = orEmpty(Build.MANUFACTURER);
        if (matches(brand, manufacturer, XIAOMI_BRANDS)) return Family.XIAOMI;
        if (matches(brand, manufacturer, COLOROS_BRANDS)) return Family.COLOROS;
        // 部分 OPPO 系机型的 BRAND 被渠道改写，退回 ROM 系统属性判定。
        if (!oplusRom().isEmpty()) return Family.COLOROS;
        return Family.UNSUPPORTED;
    }

    /** 联动总开关是否允许开启。 */
    public static boolean isSupported() {
        return family() != Family.UNSUPPORTED;
    }

    /** 供 UI 文案使用的家族名。 */
    public static String familyLabel() {
        return family().label;
    }

    /** 系统时钟包名（当前设备实际生效的那个）。 */
    public static String clockPackage(Context context) {
        if (family() == Family.COLOROS) {
            return firstInstalled(context, COLOROS_CLOCK_CANDIDATES, COLOROS_CLOCK_CANDIDATES[0]);
        }
        return XIAOMI_CLOCK;
    }

    /** 系统日历包名（当前设备实际生效的那个）。 */
    public static String calendarPackage(Context context) {
        if (family() == Family.COLOROS) {
            return firstInstalled(context, COLOROS_CALENDAR_CANDIDATES, COLOROS_CALENDAR_CANDIDATES[0]);
        }
        return XIAOMI_CALENDAR;
    }

    /** 供 hook 分发使用：不持有 Context 时按家族取首选包名。 */
    public static String defaultClockPackage() {
        return family() == Family.COLOROS ? COLOROS_CLOCK_CANDIDATES[0] : XIAOMI_CLOCK;
    }

    public static String defaultCalendarPackage() {
        return family() == Family.COLOROS ? COLOROS_CALENDAR_CANDIDATES[0] : XIAOMI_CALENDAR;
    }

    /** 该包名是否是本机任一候选的系统时钟。 */
    public static boolean isSystemClockPackage(String packageName) {
        if (packageName == null) return false;
        if (XIAOMI_CLOCK.equals(packageName)) return true;
        for (String candidate : COLOROS_CLOCK_CANDIDATES) {
            if (candidate.equals(packageName)) return true;
        }
        return false;
    }

    /** 该包名是否是本机任一候选的系统日历。 */
    public static boolean isSystemCalendarPackage(String packageName) {
        if (packageName == null) return false;
        if (XIAOMI_CALENDAR.equals(packageName)) return true;
        for (String candidate : COLOROS_CALENDAR_CANDIDATES) {
            if (candidate.equals(packageName)) return true;
        }
        return false;
    }

    /**
     * 是否存在可 hook 的「实况来源目录」。
     * 小米在 com.miui.notification 里有枚举焦点通知来源的接口；
     * ColorOS 没有对等物，只能依赖用户手动勾选与运行时自动发现。
     */
    public static boolean hasSourceCatalog() {
        return family() == Family.XIAOMI;
    }

    /**
     * 是否支持「媒体播放实况」。
     *
     * <p>小米的媒体超级岛走焦点通知；ColorOS 的媒体流体云由 SystemUI 读 MediaSession
     * 合成、没有可转发的通知，但 SeedlingBridge 探针能直接采到 ULE 渲染树上的媒体卡
     * （{@code 标题|作者|00:56|02:19}）。因此两个平台都支持，只是数据来源不同。
     */
    public static boolean supportsMediaLive() {
        return family() != Family.UNSUPPORTED;
    }

    /** 该机型上媒体实况不可用的原因，供设置页说明；可用时返回空串。 */
    public static String mediaLiveUnavailableReason() {
        return "";
    }

    /** 系统时钟在设置页里的显示名，避免对 ColorOS 用户说「小米」。 */
    public static String clockDisplayName() {
        return family() == Family.COLOROS ? "时钟" : "系统时钟";
    }

    /**
     * 是否支持「闹钟联动」（系统闹钟 + 日历日程同步至手表）。
     *
     * <p>仅小米系提供：{@code ClockBridge} 绑小米时钟私有类，{@code CalendarAlarmBridge}
     * 绑小米日历混淆类，两者都随 ROM 版本变化。OPPO 系（ColorOS）曾做过
     * {@code ColorosClockBridge}（通知通道捕获响铃），但实测响铃通知不带
     * {@code fullScreenIntent}/{@code CATEGORY_ALARM}，一次都没捕获成功，
     * 属于未实现的假功能，已按用户要求整体移除——UI 与注入点同步隐藏。
     */
    public static boolean supportsAlarmLinkage() {
        return family() == Family.XIAOMI;
    }

    /**
     * 是否支持「勿扰联动」（手表 ↔ 手机勿扰双向同步）。
     *
     * <p>仅小米系提供。OPPO 系上手表→手机方向被 {@code OplusAppStartupManager}
     * 自启动管控拦截（模块 Provider 无法被宿主拉起），手机→手表方向也没有回执证据，
     * 从未跑通，已按用户要求整体移除。
     */
    public static boolean supportsDndLinkage() {
        return family() == Family.XIAOMI;
    }

    /**
     * 是否展示「通话状态实况」入口。
     *
     * <p>小米系通话超级岛走焦点通知（{@code miui.focus.param}），与实况窗语义同构，
     * 保留入口。ColorOS 的系统电话未接入流体云（upk 档案无通话模板卡），来电是
     * 全屏界面 + 普通通知，只能转译成兜底文本卡且随通知生灭，可能被全屏来电界面
     * 压制；华为健康自带的消息通知已把来电提醒推到手表（蓝牙原生能力，不走本
     * 模块链路）。未验证且价值重叠，ColorOS 上隐藏入口；转发逻辑保留在 Relay
     * （{@code syncCall} 缺省 false），真机来电验证通过后再放出。
     */
    public static boolean supportsCallLive() {
        return family() == Family.XIAOMI;
    }

    /** 系统是否提供 Android 16 原生 Live Updates 提升标记。 */
    public static boolean supportsPromotedOngoing() {
        return Build.VERSION.SDK_INT >= 36;
    }

    /**
     * 联动所需的系统组件包名集合，供作用域自检与诊断报告比对。
     */
    public static String[] linkagePackages(Context context) {
        return new String[]{
                clockPackage(context),
                calendarPackage(context)
        };
    }

    private static String firstInstalled(Context context, String[] candidates, String fallback) {
        if (context == null) return fallback;
        PackageManager pm = context.getPackageManager();
        for (String candidate : candidates) {
            try {
                pm.getPackageInfo(candidate, 0);
                return candidate;
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                // 继续尝试下一个候选。
            }
        }
        return fallback;
    }

    private static boolean matches(String brand, String manufacturer, String[] names) {
        for (String name : names) {
            if (name.equalsIgnoreCase(brand) || name.equalsIgnoreCase(manufacturer)) return true;
        }
        return false;
    }

    private static String oplusRom() {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Method get = properties.getMethod("get", String.class);
            for (String key : new String[]{"ro.build.version.oplusrom", "ro.build.version.opporom"}) {
                Object value = get.invoke(null, key);
                if (value instanceof String && !((String) value).isEmpty()) return (String) value;
            }
        } catch (Throwable ignored) {
            // 属性不可读时按品牌判定即可。
        }
        return "";
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
