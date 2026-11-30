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

    /** 同一张卡的更新节流：流体云在倒计时期间会高频回调。 */
    private static final long UPDATE_GAP_MS = 250L;
    /** 单次广播载荷上限，防止 Binder 事务超限。 */
    private static final int MAX_PAYLOAD = 48 * 1024;

    private static final Map<String, Long> lastSent = new HashMap<>();
    /** 已在探针里的根视图，避免重复起探针。 */
    private static final Map<android.view.View, Boolean> probing =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 纯数字 serviceId 判定，预编译避免每帧重新编译正则。 */
    private static final java.util.regex.Pattern DIGITS =
            java.util.regex.Pattern.compile("\\d{6,}");
    /** {@code ViewTagInfo(...)} 文本里的 serviceId 兜底提取。 */
    private static final java.util.regex.Pattern SID =
            java.util.regex.Pattern.compile("serviceId=(\\d{4,})");
    /** tag 类 → getServiceId 方法，避免每张卡都重新查找。 */
    private static final Map<Class<?>, Method> methodCache =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 采样日志默认关闭：倒计时期间每秒一条 Log.i 在 SystemUI 里是实打实的开销。 */
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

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
            // 数据层只读探针：只在显式开启时安装（SystemUI 常驻进程，默认零开销）。
            if (DebugSwitches.probes()) {
                try {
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
                                if (name.equals("com.oplus.ule.lite.sc")) probeTree(view, name);
                            }
                        } catch (Throwable ignored) {
                            // 探针失败绝不影响 SystemUI。
                        }
                        return result;
                    });
            Log.i(TAG, "ULE view probe ready");
        } catch (Throwable error) {
            Log.w(TAG, "ULE view probe unavailable", error);
        }
    }

    private static void probeTree(android.view.View root, String className) {
        try {
            if (probing.put(root, Boolean.TRUE) != null) return;
            android.content.Context context = root.getContext();
            // serviceId 挂在容器根上、整张卡生命周期内不变，采到一次就够了。
            String serviceId = findServiceId(root);
            Probe probe = new Probe(root, className, serviceId, context);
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
     * 采样卡片里的进度条（ColorOS 流体云用 ProgressBar 画进度，不在 TextView 里）。
     *
     * <p>按类名匹配而不是 {@code instanceof ProgressBar}——ULE 引擎的进度条
     * 可能是自绘子类或包装控件，类名含 "ProgressBar"/"Progress" 即认，
     * 读 {@code getProgress()/getMax()} 换算百分比；max 不合法时试着读字段。
     * 找不到返回 -1。
     */
    private static int collectProgress(android.view.View view, int depth) {
        if (view == null || depth > 12) return -1;
        if (view.getVisibility() == android.view.View.VISIBLE) {
            String name = view.getClass().getSimpleName();
            if (name.contains("Progress") && !name.contains("Text")) {
                try {
                    int max = 0;
                    int cur = 0;
                    if (view instanceof android.widget.ProgressBar) {
                        android.widget.ProgressBar bar = (android.widget.ProgressBar) view;
                        max = bar.getMax();
                        cur = bar.getProgress();
                    } else {
                        java.lang.reflect.Method getMax = view.getClass().getMethod("getMax");
                        java.lang.reflect.Method getProgress = view.getClass().getMethod("getProgress");
                        Object m = getMax.invoke(view);
                        Object c = getProgress.invoke(view);
                        if (m instanceof Integer) max = (Integer) m;
                        if (c instanceof Integer) cur = (Integer) c;
                    }
                    if (max > 0) {
                        int percent = (int) Math.round(cur * 100.0 / max);
                        return Math.max(0, Math.min(100, percent));
                    }
                } catch (Throwable ignored) {
                    // 自绘控件没有 getProgress 就跳过。
                }
            }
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
