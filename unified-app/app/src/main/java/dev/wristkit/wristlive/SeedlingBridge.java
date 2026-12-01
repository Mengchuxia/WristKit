package dev.wristkit.wristlive;

import dev.wristkit.LinkageDiagnostics;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * ColorOS 流体云（Pantanal / Seedling）数据桥。
 *
 * <p>ColorOS 的流体云通知只带一个索引键 {@code op_fluid_serviceId}，真正的卡片内容
 * （标题、正文、倒计时截止时间、进度）并不在通知里，而是由应用通过泛在服务 SDK
 * 提交给 SystemUI 的 {@code SeedlingProvider}。只监听通知，永远只能拿到
 * “时钟正在运行”这种外壳文案——这就是手表卡片内容干瘪的根本原因。
 *
 * <p>本桥挂在 SystemUI 进程，拦截 SeedlingProvider 的卡片生命周期回调，把
 * {@code widgetCode} / {@code extraData} 原样广播给 {@code com.huawei.health}，
 * 由宿主进程解析后更新手表上的同一张卡片。
 *
 * <p>稳定性要求：SystemUI 崩溃会让整机 shell 重启，因此这里所有回调都必须
 * 吞掉异常（{@link XposedInterface.ExceptionMode#PROTECTIVE} + 内层 try/catch），
 * 且只做反射读字段与一次广播，不做 IO、不阻塞主线程。
 */
public final class SeedlingBridge {
    private static final String TAG = "FitSeedling";
    private static final String HOST = "com.huawei.health";

    /** 卡片数据广播（SystemUI → 华为运动健康:DaemonService）。 */
    public static final String ACTION_CARD = "dev.wristkit.FLUID_CARD";
    public static final String EXTRA_CARD = "card";
    /** 重同步广播（宿主 → SystemUI）：宿主接收器就绪后要求所有探针重发快照。 */
    public static final String ACTION_RESYNC = "dev.wristkit.FLUID_RESYNC";

    /** 同一张卡的更新节流：流体云在倒计时期间会高频回调。 */
    private static final long UPDATE_GAP_MS = 250L;
    /** 单次广播载荷上限，防止 Binder 事务超限。 */
    private static final int MAX_PAYLOAD = 48 * 1024;

    private static final Map<String, Long> lastSent = new HashMap<>();
    /** 已在探针里的根视图 → 探针实例，避免重复起探针、供重同步遍历。 */
    private static final Map<android.view.View, Probe> probing =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 重同步接收器只注册一次。 */
    private static boolean resyncRegistered;
    /** 纯数字 serviceId 判定，预编译避免每帧重新编译正则。 */
    private static final java.util.regex.Pattern DIGITS =
            java.util.regex.Pattern.compile("\\d{6,}");
    /** {@code ViewTagInfo(...)} 文本里的 serviceId 兜底提取。 */
    private static final java.util.regex.Pattern SID =
            java.util.regex.Pattern.compile("serviceId=(\\d{4,})");
    /** tag 类 → getServiceId 方法，避免每张卡都重新查找。 */
    private static final Map<Class<?>, Method> methodCache =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** getProgress/getMax 方法可用性缓存（key=view class）。 */
    private static final Map<Class<?>, Boolean> progressMethodCache =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 采样日志默认关闭：倒计时期间每秒一条 Log.i 在 SystemUI 里是实打实的开销。 */
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);
    /**
     * ULE 卡片渲染容器包名前缀（ColorOS 16 实测）。
     *
     * <p>ULE 视图都在 SeedlingSdk 动态插件（/data/user_de/0/com.android.systemui/
     * files/seedlingsdk_plugin/SeedlingSdk.apk）里，类名经 ProGuard 混淆且
     * 每次插件更新都会重排——写死单个类名（曾用 com.oplus.ule.lite.sc）在
     * 插件升级后整批漏采（淘宝闪购履约卡实测全漏）。包名前缀不受混淆影响。
     */
    private static final String ULE_PREFIX = "com.oplus.ule.lite.";

    private SeedlingBridge() {}

    public static void install(XposedInterface module, ClassLoader loader) {
        try {
            Class<?> provider = Class.forName(
                    "com.oplus.systemui.seedlingservice.baseservice.SeedlingProvider", false, loader);
            Class<?> card = Class.forName(
                    "com.oplus.pantanal.seedling.bean.SeedlingCard", false, loader);
            CardReader reader = new CardReader(card);

            hookCreate(module, provider, card, reader);
            hookUpdate(module, provider, card, reader);
            hookLifecycle(module, provider, card, reader, "onHide");
            hookLifecycle(module, provider, card, reader, "onDestroy");
            installViewProbe(module, loader);
            // 结构化数据捕获（常驻，轻量）：hook PantanalUIData.getData() 拿解码后的
            // ui_data JSON——所有卡片通用的内容层，字段一一映射到华为实况。
            installDataCapture(module, loader);
            // 数据层只读探针：只在显式开启时安装（SystemUI 常驻进程，默认零开销）。
            if (DebugSwitches.probes()) {
                try {
                    installDataUtilsProbe(module, loader);
                    SeedlingDataProbe.install(module, loader);
                } catch (Throwable error) {
                    Log.w(TAG, "data probe unavailable", error);
                }
            }
            LinkageDiagnostics.mark("FLUID_BRIDGE_READY");
            Log.i(TAG, "ColorOS fluid card bridge ready, diagnostic probe=" + DebugSwitches.probes());
        } catch (Throwable error) {
            LinkageDiagnostics.failure("FLUID_BRIDGE_FAILED", error);
            Log.w(TAG, "ColorOS fluid card bridge unavailable", error);
        }
    }

    /**
     * DataUtils 解码探针：截获 PantaCard 解码后的 JSON 内容。
     *
     * <p>实测发现 {@code DataUtils.parseOptions} 输出可读 JSON（optionsObject），
     * 说明 {@code yyy#} 编码在管线内部被解码成 JSON。但 {@code SeedlingUIData}
     * 的 title/des/extraData 字段全空——内容 JSON 传给了 ULE 渲染引擎。
     *
     * <p>策略：hook {@code Log.println(int,String,String)}（所有 Log.x(tag,msg) 的
     * 底层漏斗），当 tag 含 "DataUtils" 时从调用栈反查真实类名。拿到类名后
     * hook 其 parse 方法截获解码 JSON——目标结构为 OPPO「意图共享数据结构」
     * （IntelligentIntent）：entityName/primary.title/secondaryData.progress/nodeLabels。
     */
    /** 已挂探针的类名（loadClass 钩子会多次触发，防重复 hook）。 */
    private static final java.util.Set<String> probedClasses =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * 结构化数据捕获（常驻轻量）。
     *
     * <p>解码链（实测）：{@code yyy#} 传输编码 → {@code UIDataProto.mergeFrom}
     * (Protobuf Nano) → {@code data} 字段 = 明文 JSON {@code {options, ui_data}} →
     * {@code PantanalUIData.getData()} 返回该 JSON。{@code ui_data} 是所有卡片通用
     * 的结构化内容层（计时器的 timer_time/描述、配送卡的步骤/进度都在里面）。
     *
     * <p>只 hook {@code getData()} 一个方法，按内容哈希去重后把 {@code ui_data}
     * 广播给宿主——字段级映射取代视图文本猜测。视图探针保留为兜底。
     */
    private static void installDataCapture(XposedInterface module, ClassLoader loader) {
        try {
            Method loadClass = ClassLoader.class.getDeclaredMethod("loadClass", String.class);
            module.hook(loadClass)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String name = (String) chain.getArg(0);
                        Object result = chain.proceed();
                        try {
                            if (result instanceof Class && "pantanal.app.bean.PantanalUIData".equals(name)) {
                                Class<?> cls = (Class<?>) result;
                                Method getData = cls.getDeclaredMethod("getData");
                                module.hook(getData)
                                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                        .intercept(c2 -> {
                                            Object r2 = c2.proceed();
                                            try {
                                                if (r2 instanceof byte[] && ((byte[]) r2).length > 0) {
                                                    publishUiData((byte[]) r2);
                                                }
                                            } catch (Throwable ignored) {
                                            }
                                            return r2;
                                        });
                                Log.i(TAG, "ui_data capture hooked");
                            }
                        } catch (Throwable ignored) {
                        }
                        return result;
                    });
            Log.i(TAG, "ui_data capture ready");
        } catch (Throwable error) {
            Log.w(TAG, "ui_data capture unavailable", error);
        }
    }

    /** 每张卡的最后一次内容哈希（getData 每秒被调多次，只在内容变化时广播）。 */
    private static final java.util.Map<String, Integer> lastDataHash =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    /** 解析 PantanalUIData.getData() 的 JSON，提取 ui_data 广播给宿主。 */
    private static void publishUiData(byte[] raw) {
        try {
            String json = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            int hash = json.hashCode();
            JSONObject root = new JSONObject(json);
            String cardKey = root.optString("card_unique_key");
            if (cardKey.isEmpty()) return;
            // card_unique_key = "10000528&12&30_sid=536878973_rk=..&sk=.."：第一段是
            // cardType（页面模板 ID，同一订单的大卡/中卡/胶囊形态各不相同），
            // _sid= 才是真正的 serviceId。拿 cardType 当 sid 会让同一张订单在
            // 手表上建出多张实况（实测淘宝闪购 10000528+10000532 → 双卡）。
            String serviceId = null;
            java.util.regex.Matcher realSid =
                    java.util.regex.Pattern.compile("_sid=(\\d+)").matcher(cardKey);
            if (realSid.find()) serviceId = realSid.group(1);
            if (serviceId == null) {
                serviceId = cardKey.contains("&")
                        ? cardKey.substring(0, cardKey.indexOf('&')) : cardKey;
            }
            Integer last = lastDataHash.get(cardKey);
            if (last != null && last == hash) return;
            if (lastDataHash.size() > 64) lastDataHash.clear();
            lastDataHash.put(cardKey, hash);
            JSONObject uiData = root.optJSONObject("ui_data");
            if (uiData == null) return;
            String pkg = sourcePkg(root.optJSONObject("options"));
            Context context = currentAppContext();
            if (context == null) return;
            JSONObject payload = new JSONObject();
            payload.put("event", "data");
            payload.put("serviceId", serviceId);
            payload.put("uiData", uiData.toString());
            if (pkg != null) payload.put("pkg", pkg);
            context.sendBroadcast(new Intent(ACTION_CARD)
                    .setPackage(HOST)
                    .putExtra(EXTRA_CARD, payload.toString()));
            Log.i(TAG, "ui_data sid=" + serviceId + " keys=" + uiData.length()
                    + (pkg != null ? " pkg=" + pkg : ""));
        } catch (Throwable ignored) {
            // 解析失败不影响数据流。
        }
    }

    /**
     * 从卡片 options 里抠数据来源包名。
     *
     * <p>ui_data 的 {@code options} 段带 {@code dataSourcePkgName}（实测京东
     * 配送卡 = {@code com.jingdong.app.mall}）。这是场景代发卡唯一可靠的来源
     * 归属——代发方是 {@code com.coloros.sceneservice}，但数据源头是业务应用。
     * 宿主拿它自动入册 OBSERVED，不再依赖「应用先发一条通知」。
     */
    private static String sourcePkg(JSONObject options) {
        if (options == null) return null;
        for (String key : new String[]{"dataSourcePkgName", "sourcePkgName", "pkgName", "packageName"}) {
            String value = options.optString(key, "");
            if (!value.isEmpty() && value.indexOf('.') > 0 && value.length() < 120) return value;
        }
        return null;
    }

    /** SystemUI 进程的 Application Context（钩子回调里懒取）。 */
    private static Context currentAppContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return ((Context) app).getApplicationContext();
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 描述 hook 参数/返回值：byte[] 转可读串，超长截断。 */
    private static String describeArg(Object arg) {
        if (arg == null) return "null";
        if (arg instanceof byte[]) {
            byte[] bytes = (byte[]) arg;
            String s = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                    .replace('\n', ' ').replace('\r', ' ');
            // 非可打印占比高时按 hex 预览（proto 二进制）
            int printable = 0;
            int limit = Math.min(bytes.length, 64);
            for (int i = 0; i < limit; i++) {
                byte b = bytes[i];
                if (b >= 0x20 && b < 0x7f) printable++;
            }
            if (printable < limit / 2) {
                StringBuilder hex = new StringBuilder("bytes[").append(bytes.length).append("] hex=");
                for (int i = 0; i < Math.min(bytes.length, 48); i++) {
                    hex.append(String.format("%02x", bytes[i]));
                }
                return hex.toString();
            }
            s = "bytes[" + bytes.length + "]=\"" + s + "\"";
            return s.length() > 2500 ? s.substring(0, 2500) + "..." : s;
        }
        // proto nano / bean 实例：反射 dump 声明字段
        if (arg.getClass().getName().startsWith("pantanal.")) {
            StringBuilder sb = new StringBuilder(arg.getClass().getSimpleName()).append('{');
            try {
                java.lang.reflect.Field[] fields = arg.getClass().getDeclaredFields();
                for (int i = 0; i < fields.length; i++) {
                    java.lang.reflect.Field f = fields[i];
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object v = f.get(arg);
                    if (i > 0) sb.append(", ");
                    sb.append(f.getName()).append('=');
                    String vs = describeArg(v);
                    sb.append(vs.length() > 200 ? vs.substring(0, 200) + "..." : vs);
                }
            } catch (Throwable ignored) {
                // 反射失败就退回 toString
                return String.valueOf(arg);
            }
            sb.append('}');
            String s = sb.toString();
            return s.length() > 1500 ? s.substring(0, 1500) + "..." : s;
        }
        String s = String.valueOf(arg);
        return s.length() > 500 ? s.substring(0, 500) + "..." : s;
    }

    private static void installDataUtilsProbe(XposedInterface module, ClassLoader loader) {
        // PantaCard SDK 是独立插件，类名不在 SystemUI APK 里（静态搜不到）。
        // hook Log.println 漏斗反查调用者类名。
        try {
            Class<?> logClass = Class.forName("android.util.Log", false, loader);
            // Log.d(tag,msg) → println(LOG_ID_MAIN, DEBUG, tag, msg) → println_native
            // 3 参 println(priority, tag, msg) 是公开漏斗，2 参 d/i/w/e 都汇入它。
            Method println = logClass.getDeclaredMethod(
                    "println", int.class, String.class, String.class);
            module.hook(println)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            String tag = (String) chain.getArg(1);
                            String msg = (String) chain.getArg(2);
                            if (tag != null && (tag.contains("DataUtils") || tag.contains("CardManagerProxy"))) {
                                boolean interesting = tag.contains("DataUtils")
                                        || (msg != null && msg.contains("received data"));
                                if (interesting) {
                                    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                                    StringBuilder caller = new StringBuilder();
                                    caller.append(" [tag=").append(tag).append(']');
                                    for (int i = 0; i < Math.min(20, stack.length); i++) {
                                        caller.append('\n').append("  #").append(i).append(' ')
                                                .append(stack[i].getClassName()).append('.')
                                                .append(stack[i].getMethodName());
                                    }
                                    Log.i(TAG, "DataUtils caller-trace:" + caller);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return result;
                    });
            Log.i(TAG, "DataUtils caller-tracer ready (Log.println)");
        } catch (Throwable error) {
            Log.w(TAG, "DataUtils caller-tracer unavailable", error);
        }

        // PantaCard 解码层目标类（都在插件 ClassLoader 里，SystemUI loader 找不到）。
        // hook ClassLoader.loadClass 发现它们，加载时自动挂方法探针：
        //   - ClientProxyImpl      数据通道入口（yyy# 原始载荷）
        //   - UIDataProto          Protobuf Nano 解码器（parseFrom(byte[])）
        //   - PantanalUIData       解码后的数据 bean（data 字段含结构化内容）
        try {
            Method loadClass = ClassLoader.class.getDeclaredMethod("loadClass", String.class);
            module.hook(loadClass)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String name = (String) chain.getArg(0);
                        Object result = chain.proceed();
                        try {
                            if (result instanceof Class && name != null) {
                                Class<?> cls = (Class<?>) result;
                                boolean target =
                                        name.equals("com.oplus.channel.server.ClientProxyImpl")
                                        || name.equals("pantanal.app.nano.UIDataProto")
                                        || name.equals("pantanal.app.bean.PantanalUIData");
                                if (target && !probedClasses.contains(name)) {
                                    probedClasses.add(name);
                                    Log.i(TAG, "Found " + name + " in " + cls.getClassLoader());
                                    int hooked = 0;
                                    for (Method m : cls.getDeclaredMethods()) {
                                        module.hook(m)
                                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                                .intercept(c2 -> {
                                                    Object r2 = c2.proceed();
                                                    try {
                                                        StringBuilder sb = new StringBuilder();
                                                        sb.append("DECODE.").append(cls.getSimpleName())
                                                                .append('.').append(m.getName()).append('(');
                                                        for (int i = 0; i < m.getParameterCount(); i++) {
                                                            if (i > 0) sb.append(',');
                                                            sb.append(describeArg(c2.getArg(i)));
                                                        }
                                                        sb.append(") -> ").append(describeArg(r2));
                                                        Log.i(TAG, sb.toString());
                                                    } catch (Throwable ignored) {
                                                    }
                                                    return r2;
                                                });
                                        hooked++;
                                    }
                                    Log.i(TAG, name + " hooked (" + hooked + " methods)");
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return result;
                    });
            Log.i(TAG, "Decode-layer discovery hook ready");
        } catch (Throwable error) {
            Log.w(TAG, "Decode-layer discovery unavailable", error);
        }

        // hook JSONObject.getString(String)，按 key 过滤 IntelligentIntent 字段，
        // 命中时 dump 整个 JSON——这就是 yyy# 解码后的内容结构。
        try {
            Class<?> jsonObject = Class.forName("org.json.JSONObject", false, loader);
            Method getString = jsonObject.getDeclaredMethod("getString", String.class);
            module.hook(getString)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            String key = (String) chain.getArg(0);
                            if (key != null && key.length() > 0) {
                                // 只记非系统 key（跳过 android./java. 内部调用）
                                if (!key.startsWith("android") && !key.startsWith("java")
                                        && !key.startsWith("com.android")) {
                                    Log.i(TAG, "JSON.getString(" + key + ")=" + result);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return result;
                    });
            Log.i(TAG, "JSONObject filter hook ready");
        } catch (Throwable error) {
            Log.w(TAG, "JSONObject filter hook unavailable", error);
        }
    }

    /**
     * 渲染结果探针：ColorOS 把卡片内容加密后交给 ULE 引擎，明文只在渲染出的 View 里。
     * 这里挂 {@code View#onAttachedToWindow}，只处理 ULE 相关视图，延迟读全树文本。
     */
    public static void installViewProbe(XposedInterface module, ClassLoader loader) {
        try {
            Class<?> viewClass = Class.forName("android.view.View", false, loader);
            Method attached = viewClass.getDeclaredMethod("onAttachedToWindow");
            module.hook(attached)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                        Object self = chain.getThisObject();
                        if (self instanceof android.view.View) {
                            android.view.View view = (android.view.View) self;
                            String name = view.getClass().getName();
                            if (isUleView(name) && !hasProbedAncestor(view)) probeTree(view, name);
                        }
                        } catch (Throwable ignored) {
                            // 探针失败绝不影响 SystemUI。
                        }
                        return result;
                    });
            Log.i(TAG, "ULE view probe ready");
            // 补漏扫描：挂钩只拦「之后」的挂窗事件。模块更新后 SystemUI 未重启、
            // 或插件类晚于挂钩加载时，已挂窗的 ULE 视图会永远采不到（实测京东卡
            // 就这样整张漏掉）。启动后两次扫描 + 每 15 分钟兜底，把存量视图补挂上。
            // 主通路是事件驱动采样（OnPreDraw），兜底扫描只是保险，
            // 5 分钟一轮纯属白耗电，拉长到 15 分钟。
            android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            handler.postDelayed(SeedlingBridge::sweepUnprobed, 3_000L);
            handler.postDelayed(SeedlingBridge::sweepUnprobed, 30_000L);
            Runnable repeat = new Runnable() {
                @Override public void run() {
                    sweepUnprobed();
                    handler.postDelayed(this, 900_000L);
                }
            };
            handler.postDelayed(repeat, 900_000L);
        } catch (Throwable error) {
            Log.w(TAG, "ULE view probe unavailable", error);
        }
    }

    /**
     * 扫描当前所有挂窗视图，给尚未入探针的 ULE 卡片补挂采样。
     *
     * <p>通过 {@code WindowManagerGlobal.mViews} 拿根视图再逐层下钻，
     * 类名匹配即可，不依赖插件内部类是否加载。失败静默——补漏是兜底，
     * 主通路仍是 {@code onAttachedToWindow} 钩子。
     */
    private static void sweepUnprobed() {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object global = wmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Field field = wmg.getDeclaredField("mViews");
            field.setAccessible(true);
            Object raw = field.get(global);
            if (!(raw instanceof java.util.List)) return;
            for (Object item : (java.util.List<?>) raw) {
                if (item instanceof android.view.View) {
                    collectUle((android.view.View) item, 0);
                }
            }
        } catch (Throwable ignored) {
            // 补漏失败不影响主通路。
        }
    }

    /** ULE 引擎视图判定：包名前缀匹配，插件混淆类名变化免疫。 */
    private static boolean isUleView(String className) {
        return className != null && className.startsWith(ULE_PREFIX);
    }

    /**
     * 祖先防重：同一棵 ULE 视图树只挂一个探针。
     *
     * <p>前缀匹配放开后，树的每一层（根容器、customview、components…）
     * 都会命中——若不防重，一张卡挂 N 个探针 = 同一帧发 N 条重复广播。
     * 根视图（最浅层）先挂，子层看到祖先已在册即跳过；
     * 根 detach 时探针连同注册一起移除，sweep 下轮会重新补挂整棵树。
     */
    private static boolean hasProbedAncestor(android.view.View view) {
        android.view.ViewParent parent = view.getParent();
        while (parent instanceof android.view.View) {
            if (probing.containsKey(parent)) return true;
            parent = ((android.view.View) parent).getParent();
        }
        return false;
    }

    private static void collectUle(android.view.View view, int depth) {
        if (view == null || depth > 24) return;
        try {
            if (isUleView(view.getClass().getName()) && !hasProbedAncestor(view)) {
                probeTree(view, view.getClass().getName());
            }
            if (view instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    collectUle(group.getChildAt(i), depth + 1);
                }
            }
        } catch (Throwable ignored) {
            // 单节点失败不中断整棵树。
        }
    }

    private static void probeTree(android.view.View root, String className) {
        try {
            Probe probe;
            synchronized (probing) {
                if (probing.containsKey(root)) return;
                // serviceId 挂在容器根上、整张卡生命周期内不变，采到一次就够了。
                String serviceId = findServiceId(root);
                probe = new Probe(root, className, serviceId, root.getContext());
                probing.put(root, probe);
            }
            if (DEBUG) {
                Log.i(TAG, "ule probe attached cls=" + className
                        + " sid=" + probe.serviceId + " tag=" + describeTag(root));
            }
            registerResync(root.getContext());
            // 事件驱动采样：ULE 每次让卡片重绘（文本变化、倒计时跳秒、进度刷新）
            // 都会走 OnPreDrawListener。静止的卡片不重绘就完全不耗 CPU，
            // 取代旧的「每 1 秒 postDelayed 无条件遍历」。采样仍有一个最小间隔
            // 兜底（防止动画逐帧触发时采样过密），但那只是时间戳比较。
            android.view.ViewTreeObserver observer = root.getViewTreeObserver();
            if (observer != null && observer.isAlive()) {
                observer.addOnPreDrawListener(probe);
            }
            root.addOnAttachStateChangeListener(probe);
            // 首帧渲染未必完成（ULE 先摆骨架再填字），400ms 后补一次定时机采样。
            root.postDelayed(probe, 400L);
        } catch (Throwable ignored) {
            // 忽略。
        }
    }

    /**
     * 注册重同步接收器：宿主的接收器注册好之后会广播一次，
     * 所有在册探针立刻重发当前快照。防止「文本没变不再播」的首发
     * 撞上宿主重启窗口而永久丢失（实测宿主 10 分钟内重启 3 次）。
     */
    private static void registerResync(android.content.Context context) {
        if (resyncRegistered || context == null) return;
        resyncRegistered = true;
        try {
            context.getApplicationContext().registerReceiver(
                    new android.content.BroadcastReceiver() {
                        @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                            synchronized (probing) {
                                for (Probe probe : probing.values()) probe.resend();
                            }
                        }
                    },
                    new android.content.IntentFilter(ACTION_RESYNC),
                    android.content.Context.RECEIVER_EXPORTED);
            Log.i(TAG, "resync receiver ready");
        } catch (Throwable error) {
            resyncRegistered = false;
            Log.w(TAG, "resync receiver unavailable", error);
        }
    }

    /**
     * 单张 ULE 卡片的采样探针：既是一次性延迟任务，又是重绘驱动的采样入口，
     * 还负责在卡片 detach 时补发 {@code hide} 给宿主。
     */
    private static final class Probe implements Runnable,
            android.view.ViewTreeObserver.OnPreDrawListener,
            android.view.View.OnAttachStateChangeListener {
        /** 采样最小间隔：动画逐帧重绘时把采集压到这个频率以下。 */
        private static final long SAMPLE_FLOOR_MS = 250L;

        private final android.view.View root;
        private final String className;
        private final String serviceId;
        private final android.content.Context context;
        private final StringBuilder buffer = new StringBuilder(512);
        private String lastTree = "";
        private int lastProgress = -1;
        private long lastSampleAt;
        private boolean ended;

        Probe(android.view.View root, String className, String serviceId,
                android.content.Context context) {
            this.root = root;
            this.className = className;
            this.serviceId = serviceId;
            this.context = context;
        }

        /** 重绘驱动的采样入口。 */
        @Override
        public boolean onPreDraw() {
            sample();
            return true; // 绝不吞掉绘制，SystemUI 的一帧不能因探针失败而丢。
        }

        /** 首帧兜底采样（postDelayed 400ms）。 */
        @Override
        public void run() {
            sample();
        }

        /**
         * 重同步：强制把当前快照再播一次。
         *
         * <p>清掉去重状态后立刻采样——宿主接收器刚就绪时正需要这一发，
         * 不能等下一次文本变化（静止卡片可能永远不变）。
         */
        void resend() {
            lastTree = "";
            lastProgress = -1;
            lastSampleAt = 0L;
            sample();
        }

        @Override
        public void onViewAttachedToWindow(android.view.View v) {
            // 被摘下又挂回（下拉通知栏收起再展开）时，重新挂重绘监听。
            android.view.ViewTreeObserver observer = v.getViewTreeObserver();
            if (observer != null && observer.isAlive()) observer.addOnPreDrawListener(this);
        }

        @Override
        public void onViewDetachedFromWindow(android.view.View v) {
            // 卡片从窗口上摘下来了。没有通知载体的卡片（场景服务代发的
            // 京东/快递这类）在宿主那边没有任何收尾信号，只能靠这里告诉它。
            ended = true;
            probing.remove(v);
            if (serviceId == null) return;
            try {
                JSONObject gone = new JSONObject();
                gone.put("event", "hide");
                gone.put("serviceId", serviceId);
                context.sendBroadcast(new Intent(ACTION_CARD)
                        .setPackage(HOST)
                        .putExtra(EXTRA_CARD, gone.toString()));
            } catch (Throwable ignored) {
                // 上报失败不影响 SystemUI。
            }
        }

        private void sample() {
            try {
                if (ended) return;
                long now = SystemClock.uptimeMillis();
                if (now - lastSampleAt < SAMPLE_FLOOR_MS) return;
                lastSampleAt = now;
                if (!root.isAttachedToWindow()) return;
                buffer.setLength(0);
                collectText(root, buffer, 0);
                String text = buffer.toString().trim();
                int progress = collectProgress(root, 0);
                // 文本没变但进度条变了也要播——ColorOS 的进度条是 ProgressBar 画的，
                // 不在 TextView 文本里，只比文本会漏掉纯进度变化。
                if (text.isEmpty() || (text.equals(lastTree) && progress == lastProgress)) return;
                lastTree = text;
                lastProgress = progress;
                if (DEBUG) {
                    Log.i(TAG, "ule " + className + " text=" + text
                            + " progress=" + progress
                            + " tag=" + describeTag(root));
                }
                JSONObject payload = new JSONObject();
                payload.put("event", "view");
                payload.put("text", clip(text));
                if (serviceId != null) payload.put("serviceId", serviceId);
                if (progress >= 0) payload.put("progress", progress);
                context.sendBroadcast(new Intent(ACTION_CARD)
                        .setPackage(HOST)
                        .putExtra(EXTRA_CARD, payload.toString()));
            } catch (Throwable ignored) {
                // 忽略，避免拖垮 SystemUI。
            }
        }
    }

    /** 沿 View 链找能标识卡片身份的 tag，用于把文本贴到正确的卡片上。 */
    private static String findServiceId(android.view.View view) {
        android.view.View node = view;
        for (int depth = 0; depth < 8 && node != null; depth++) {
            String id = idFromTag(node.getTag());
            if (id != null) return id;
            android.view.ViewParent parent = node.getParent();
            node = parent instanceof android.view.View ? (android.view.View) parent : null;
        }
        return null;
    }

    /** tag 可能是纯数字，也可能是 {@code ViewTagInfo(...serviceId=123...)} 这样的对象。 */
    private static String idFromTag(Object tag) {
        if (tag == null) return null;
        String text = String.valueOf(tag);
        if (DIGITS.matcher(text).matches()) return text;
        try {
            // 同类 tag 只查一次方法，避免每张卡都走一遍 getMethod。
            java.lang.reflect.Method method = methodCache.get(tag.getClass());
            if (method == null) {
                method = tag.getClass().getMethod("getServiceId");
                method.setAccessible(true);
                methodCache.put(tag.getClass(), method);
            }
            Object value = method.invoke(tag);
            String id = value == null ? null : String.valueOf(value);
            if (id != null && DIGITS.matcher(id).matches()) return id;
        } catch (Throwable ignored) {
            // 反射不可用时退回正则。
        }
        java.util.regex.Matcher matcher = SID.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String describeTag(android.view.View view) {
        StringBuilder out = new StringBuilder();
        android.view.View node = view;
        for (int depth = 0; depth < 6 && node != null; depth++) {
            Object tag = node.getTag();
            if (tag != null) out.append(node.getClass().getSimpleName()).append('=').append(tag).append(' ');
            android.view.ViewParent parent = node.getParent();
            node = parent instanceof android.view.View ? (android.view.View) parent : null;
        }
        return out.length() == 0 ? "none" : out.toString().trim();
    }

    private static void collectText(android.view.View view, StringBuilder out, int depth) {
        if (view == null || depth > 12 || out.length() > 1500) return;
        if (view.getVisibility() != android.view.View.VISIBLE) return;
        if (view instanceof android.widget.TextView) {
            CharSequence text = ((android.widget.TextView) view).getText();
            if (text != null && text.length() > 0) out.append(text).append('|');
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectText(group.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * 采样卡片里的进度条。
     *
     * <p>三层策略：
     * <ol>
     *   <li>标准 ProgressBar / SeekBar 直接读；</li>
     *   <li>类名含 Progress/SeekBar/Step/Track 的自绘控件走反射；</li>
     *   <li>兜底：任何有 getProgress/getMax 方法的可见控件都试一遍
     *       （ULE 自绘步进器类名不含 Progress 也能采到）。</li>
     * </ol>
     * 找不到返回 -1。
     */
    private static int collectProgress(android.view.View view, int depth) {
        if (view == null || depth > 16) return -1;
        if (view.getVisibility() == android.view.View.VISIBLE) {
            int result = readProgressValue(view);
            if (result >= 0) return result;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                int found = collectProgress(group.getChildAt(i), depth + 1);
                if (found >= 0) return found;
            }
        }
        return -1;
    }

    /** 从单个 View 读进度百分比（0-100）；读不到返回 -1。 */
    private static int readProgressValue(android.view.View view) {
        // 标准 ProgressBar / SeekBar 快速路径。
        if (view instanceof android.widget.ProgressBar) {
            android.widget.ProgressBar bar = (android.widget.ProgressBar) view;
            int max = bar.getMax();
            if (max > 0) {
                int percent = (int) Math.round(bar.getProgress() * 100.0 / max);
                return Math.max(0, Math.min(100, percent));
            }
            return -1;
        }
        // 其它控件：先用类名快速筛选，再试反射。
        String name = view.getClass().getSimpleName();
        boolean nameHint = name.contains("Progress") || name.contains("SeekBar")
                || name.contains("Step") || name.contains("Track")
                || name.contains("Bar") || name.contains("Indicator");
        if (!nameHint) {
            // 不在类名白名单里——用缓存判断这个类有没有 getProgress/getMax。
            Class<?> cls = view.getClass();
            Boolean has = progressMethodCache.get(cls);
            if (has == null) {
                try {
                    cls.getMethod("getProgress");
                    cls.getMethod("getMax");
                    has = true;
                } catch (Throwable ignored) {
                    has = false;
                }
                progressMethodCache.put(cls, has);
            }
            if (!has) return -1;
        }
        try {
            java.lang.reflect.Method getMax = view.getClass().getMethod("getMax");
            java.lang.reflect.Method getProgress = view.getClass().getMethod("getProgress");
            Object m = getMax.invoke(view);
            Object c = getProgress.invoke(view);
            if (m instanceof Integer && c instanceof Integer) {
                int max = (Integer) m;
                int cur = (Integer) c;
                if (max > 0) {
                    int percent = (int) Math.round(cur * 100.0 / max);
                    return Math.max(0, Math.min(100, percent));
                }
            }
        } catch (Throwable ignored) {
            // 自绘控件没有 getProgress 就跳过。
        }
        return -1;
    }

    private static void hookCreate(
            XposedInterface module, Class<?> provider, Class<?> card, CardReader reader) {
        try {
            Method method = provider.getDeclaredMethod("onCardCreate", Context.class, card);
            module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            publish((Context) chain.getArg(0), reader, chain.getArg(1), "show", null);
                        } catch (Throwable error) {
                            Log.w(TAG, "create hook failed", error);
                        }
                        return result;
                    });
        } catch (Throwable error) {
            Log.w(TAG, "onCardCreate hook skipped", error);
        }
    }

    private static void hookUpdate(
            XposedInterface module, Class<?> provider, Class<?> card, CardReader reader) {
        try {
            Method method = provider.getDeclaredMethod("onUpdateData", Context.class, card, Bundle.class);
            module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Bundle data = (Bundle) chain.getArg(2);
                            publish((Context) chain.getArg(0), reader, chain.getArg(1), "update", data);
                        } catch (Throwable error) {
                            Log.w(TAG, "update hook failed", error);
                        }
                        return result;
                    });
        } catch (Throwable error) {
            Log.w(TAG, "onUpdateData hook skipped", error);
        }
    }

    private static void hookLifecycle(
            XposedInterface module, Class<?> provider, Class<?> card, CardReader reader, String name) {
        try {
            Method method = provider.getDeclaredMethod(name, Context.class, card);
            module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            publish((Context) chain.getArg(0), reader, chain.getArg(1), "hide", null);
                        } catch (Throwable error) {
                            Log.w(TAG, "lifecycle hook failed", error);
                        }
                        return result;
                    });
        } catch (Throwable error) {
            Log.w(TAG, name + " hook skipped", error);
        }
    }

    /**
     * 把一张 Seedling 卡片打包广播给宿主。
     *
     * @param event {@code show} 新建、{@code update} 数据更新、{@code hide} 卡片收起
     */
    private static void publish(Context context, CardReader reader, Object card, String event, Bundle data) {
        if (context == null || card == null) return;
        Card value = reader.read(card, data);
        if (value.serviceId.isEmpty() && value.cardId.isEmpty()) return;

        String key = value.serviceId.isEmpty() ? value.cardId : value.serviceId;
        long now = SystemClock.elapsedRealtime();
        if ("update".equals(event)) {
            Long last = lastSent.get(key);
            if (last != null && now - last < UPDATE_GAP_MS) return;
        }
        if ("hide".equals(event)) lastSent.remove(key);
        else lastSent.put(key, now);

        try {
            JSONObject payload = new JSONObject();
            payload.put("event", event);
            payload.put("serviceId", value.serviceId);
            payload.put("cardId", value.cardId);
            payload.put("client", value.client);
            payload.put("host", value.host);
            payload.put("size", value.size);
            if (!value.desc.isEmpty()) payload.put("desc", clip(value.desc));
            if (!value.widget.isEmpty()) payload.put("widget", clip(value.widget));
            if (!value.extra.isEmpty()) payload.put("extra", clip(value.extra));
            if (data != null && !data.isEmpty()) payload.put("data", clip(bundleText(data)));

            // 数据层诊断：dump extraData/widgetCode 原始内容，确认是否可解析 JSON。
            Log.i(TAG, "cardData event=" + event + " sid=" + value.serviceId
                    + " client=" + value.client
                    + " widget=[" + value.widget + "]"
                    + " extraLen=" + value.extra.length()
                    + " extra=" + (value.extra.length() > 4000
                            ? value.extra.substring(0, 4000) + "..." : value.extra));
            if (data != null && !data.isEmpty()) {
                Log.i(TAG, "cardBundle sid=" + value.serviceId + " " + bundleText(data));
            }

            String json = payload.toString();
            Log.i(TAG, "card " + event + " service=" + value.serviceId
                    + " client=" + value.client + " bytes=" + json.length());
            if (json.length() <= MAX_PAYLOAD) Log.i(TAG, "payload " + json);

            context.sendBroadcast(new Intent(ACTION_CARD).setPackage(HOST).putExtra(EXTRA_CARD, json));
        } catch (Throwable error) {
            Log.w(TAG, "publish failed", error);
        }
    }

    private static String clip(String text) {
        return text.length() <= MAX_PAYLOAD / 3 ? text : text.substring(0, MAX_PAYLOAD / 3);
    }

    /** Bundle 转成可读文本；深度截断，避免把 Bitmap/Parcelable 塞进 JSON。 */
    private static String bundleText(Bundle bundle) {
        StringBuilder out = new StringBuilder();
        for (String name : bundle.keySet()) {
            Object value = bundle.get(name);
            if (value == null) continue;
            String type = value.getClass().getSimpleName();
            if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                out.append(name).append('=').append(value).append('\n');
            } else if (value instanceof Bundle) {
                out.append(name).append("={").append(bundleText((Bundle) value)).append("}\n");
            } else {
                out.append(name).append("=(").append(type).append(")\n");
            }
            if (out.length() > MAX_PAYLOAD / 2) break;
        }
        return out.toString();
    }

    /** 反射读取 SeedlingCard；方法逐个探测，缺一个不影响其它字段。 */
    private static final class CardReader {
        private final Method serviceId;
        private final Method cardId;
        private final Method widgetCode;
        private final Method extraData;
        private final Method clientName;
        private final Method host;
        private final Method size;
        private final Method desc;

        CardReader(Class<?> card) {
            serviceId = find(card, "getServiceId");
            cardId = find(card, "getSeedlingCardId", "getCardId");
            widgetCode = find(card, "getWidgetCode");
            extraData = find(card, "getExtraData");
            clientName = find(card, "getClientName$seedling_support_internalRelease", "getClientName");
            host = find(card, "getHost");
            size = find(card, "getSize");
            desc = find(card, "getDesc");
        }

        Card read(Object card, Bundle data) {
            Card value = new Card();
            value.serviceId = text(serviceId, card);
            value.cardId = text(cardId, card);
            value.client = text(clientName, card);
            value.host = text(host, card);
            value.size = text(size, card);
            value.widget = text(widgetCode, card);
            value.extra = text(extraData, card);
            value.desc = text(desc, card);
            // widgetCode/extraData 为空时退回 Bundle 里的初始数据。
            if (value.widget.isEmpty() && data != null) {
                Object init = data.get("initData");
                if (init instanceof String) value.widget = (String) init;
            }
            return value;
        }

        private static Method find(Class<?> owner, String... names) {
            for (String name : names) {
                try {
                    Method method = owner.getMethod(name);
                    method.setAccessible(true);
                    return method;
                } catch (Throwable ignored) {
                    // 尝试下一个候选名。
                }
            }
            return null;
        }

        private static String text(Method method, Object target) {
            if (method == null || target == null) return "";
            try {
                Object value = method.invoke(target);
                return value == null ? "" : String.valueOf(value);
            } catch (Throwable ignored) {
                return "";
            }
        }
    }

    private static final class Card {
        String serviceId = "";
        String cardId = "";
        String client = "";
        String host = "";
        String size = "";
        String widget = "";
        String extra = "";
        String desc = "";
    }
}
