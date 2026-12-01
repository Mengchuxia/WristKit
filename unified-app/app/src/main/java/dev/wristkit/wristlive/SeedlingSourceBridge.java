package dev.wristkit.wristlive;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * 应用侧 Seedling 探针（方案 B）。
 *
 * <p>ColorOS 的流体云卡片由应用通过泛在服务 SDK 提交。加密只发生在系统内部 IPC
 * （SystemUI 侧 {@code receiveUIData} 收到的已经是 {@code yyy##} 密文），
 * <b>应用进程里构造的 {@code SeedlingCardOptions} 仍是明文</b>。
 *
 * <p>因此在应用进程拦截提交动作，能直接拿到模板与全部字段，比在 SystemUI 读渲染文本
 * 更完整也更稳：{@code SeedlingCardOptions} 是给开发者用的公开 API，不像 ULE 内部类名
 * 会随版本改名。
 *
 * <p>该探针是「灰度」的：只有用户在 LSPosed 里勾了作用域的应用才会注入，
 * 没勾的应用自动回落到 {@link SeedlingBridge} 的渲染文本通路。
 */
public final class SeedlingSourceBridge {
    private static final String TAG = "FitSeedlingSrc";
    private static final String HOST = "com.huawei.health";

    /** 与 SystemUI 侧共用同一个广播通道，宿主只需一处接收。 */
    private static final String ACTION_CARD = SeedlingBridge.ACTION_CARD;
    private static final String EXTRA_CARD = SeedlingBridge.EXTRA_CARD;

    /** 单个载荷上限，防止 Binder 事务超限。 */
    private static final int MAX_TEXT = 20 * 1024;
    /** 同一张卡的提交节流：倒计时期间应用可能高频提交。 */
    private static final long GAP_MS = 200L;
    /** 反射 dump 的递归深度上限。 */
    private static final int MAX_DEPTH = 4;

    private static boolean installed;
    private static final Map<String, Long> lastSent = new LinkedHashMap<>();
    /** 日志节流账本（quiet() 用）：热路径同 key 2 秒一条。 */
    private static final Map<String, Long> lastLog = new LinkedHashMap<>();
    /** 已经动态挂过 hook 的 Provider 类，避免重复。 */
    private static final java.util.Set<String> providerHooked = new java.util.HashSet<>();
    /** 保留一份 module 引用，供运行期懒挂载 Provider 子类使用。 */
    private static XposedInterface moduleRef;

    private SeedlingSourceBridge() {}

    /**
     * 尝试在本进程挂载。应用没接入流体云 SDK 时会安静退出。
     *
     * @param loader 应用自己的 ClassLoader
     */
    public static void tryInstall(XposedInterface module, ClassLoader loader, String packageName) {
        if (installed || loader == null) return;
        installed = true;
        moduleRef = module;

        int count = 0;
        // 0. Provider 通路（最先挂，因为它不依赖任何 Seedling 类名）。
        //    实测提交流程：应用 SeedlingClient.d(String, byte[]) 里只有
        //    `decision_card_config.componentName=<包名>.ClockSeedlingCardProvider`，
        //    **卡片正文不在里面**；系统要渲染时反过来调应用的
        //    SeedlingCardWidgetProvider#onCardCreate/#onUpdateData/#call 取数据。
        //    这个基类每个应用都自己继承并重写，所以只能从框架层的
        //    ContentProvider#call 抹进去，再由它把子类的方法补挂。
        count += hookProviderEntry(module, loader, packageName);

        Class<?> client = load(loader, "com.oplus.pantanal.seedling.client.SeedlingClient");
        Class<?> builder = load(loader, "com.oplus.smartenginehelper.dsl.DSLBuilder");
        Class<?> coder = load(loader, "com.oplus.smartenginehelper.dsl.DSLCoder");
        if (client == null && builder == null && coder == null) {
            // 不是流体云应用，Provider 探针留着即可（无害，只有类名匹配时才有日志）。
            if (count == 0) installed = false;
            Log.i(TAG, "provider probe only pkg=" + packageName + " hooks=" + count);
            return;
        }
        // 1. 首选：DSL 引擎的 build()。实测实现是
        //    `jsonObject.toString().getBytes(UTF_8)` —— 明文、未压缩，
        //    拿到的就是驱动手机渲染的那棵树，字段语义无需再猜。
        if (builder != null) count += hookBuild(module, builder, packageName);
        if (coder != null) count += hookBuild(module, coder, packageName);

        // 2. 提交入口：参数里带 Seedling 类型的方法。
        if (client != null) count += hookSubmit(module, client, packageName);
        // 2b. 真正的数据提交口。实测签名是 `d(String, byte[]) -> SeedlingCard`：
        //     参数里只有 String 和 byte[]，没有任何 Seedling 类型名，
        //     按类型名筛会整条漏掉（本机曾因此 hooks=8 却零回调）。
        if (client != null) count += hookPayload(module, client, packageName);

        // 3. 数据载体。实测 ColorOS 16 的类路径与文档不同，逐个候选尝试：
        //    SeedlingCard 载卡片内容（widgetCode / extraData / desc），
        //    SeedlingCardOptions 载卡片设置项（pageId / grade / dataSourcePkgName 等）。
        //    两者都是 Kotlin data class，toString 已经把所有字段拼好，一处覆盖全部结构。
        // 3. 卡片内容载体。`SeedlingCard` 载内容（widgetCode / extraData / desc）。
        //    `SeedlingCardOptions` 只载设置项（pageId / grade / remindType），
        //    实测每 200ms 被 toString 一次却完全不含正文，留着只会刷屏，故不再挂。
        for (String name : new String[]{"com.oplus.pantanal.seedling.bean.SeedlingCard"}) {
            Class<?> bean = load(loader, name);
            if (bean != null) count += hookToString(module, bean, packageName);
        }

        Log.i(TAG, "seedling source ready pkg=" + packageName + " hooks=" + count
                + " classes=" + (client != null ? "client" : "")
                + (builder != null ? ",builder" : "") + (coder != null ? ",coder" : ""));
    }

    /**
     * 从框架层 {@code ContentProvider#call} 抹进流体云的数据通路。
     *
     * <p>为什么必须走框架层：卡片数据由应用自己的
     * {@code XxxSeedlingCardProvider} 提供，而这个类每个应用都继承
     * {@code com.oplus.pantanal.seedling.SeedlingCardWidgetProvider} 后<b>重写</b>
     * 了 {@code onCardCreate/onUpdateData}。hook 基类不会拦到子类 override，
     * 而子类名各应用不同、无法预先枚举，所以只能在 {@code call} 触发时
     * 从 {@code this} 拿到真实子类，再补挂它的方法。
     */
    private static int hookProviderEntry(XposedInterface module, ClassLoader loader, String packageName) {
        Class<?> provider = load(loader, "android.content.ContentProvider");
        if (provider == null) return 0;
        int count = 0;
        for (Method method : provider.getDeclaredMethods()) {
            if (!"call".equals(method.getName())) continue;
            if (method.getParameterCount() < 2) continue;
            try {
                module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object self = chain.getThisObject();
                            String cls = self == null ? "" : self.getClass().getName();
                            if (!cls.toLowerCase(java.util.Locale.ROOT).contains("seedling")) {
                                return chain.proceed();
                            }
                            // 首次见到这个 Provider：把它的回调补挂上。
                            try {
                                hookProviderClass(module, self.getClass(), packageName);
                            } catch (Throwable error) {
                                Log.w(TAG, "provider class hook failed", error);
                            }
                            Object result = chain.proceed();
                            // provider call 每次数据刷新都触发（时钟卡实测每秒级），
                            // 日志按类节流 + 截断，避免 SystemUI 里刷出兆级 logcat。
                            if (!quiet("pc:" + cls)) {
                                Log.i(TAG, "provider call " + cls + " " + clip(describe(chain)));
                                if (result instanceof android.os.Bundle) {
                                    Log.i(TAG, "provider result " + clip(bundleText((android.os.Bundle) result)));
                                }
                            }
                            return result;
                        });
                count++;
            } catch (Throwable error) {
                Log.w(TAG, "provider entry hook skipped", error);
            }
        }
        return count;
    }

    /** 补挂具体 Provider 子类的数据回调；只挂一次。 */
    private static void hookProviderClass(XposedInterface module, Class<?> type, String packageName) {
        if (!providerHooked.add(type.getName())) return;
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            String name = method.getName();
            if (!"onCardCreate".equals(name) && !"onUpdateData".equals(name)
                    && !"onShow".equals(name)) continue;
            try {
                module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            // 必须在 proceed 之后读：SeedlingCard 是可变的，
                            // 应用正是在这个回调里把 widgetCode/extraData 填进去。
                            try {
                                int size = chain.getArgs().size();
                                for (int i = 0; i < size; i++) {
                                    Object arg = chain.getArg(i);
                                    if (arg == null) continue;
                                    String argType = arg.getClass().getName();
                                    if (!argType.contains("SeedlingCard")) continue;
                                    emit(packageName, "card:" + name, arg, null);
                                    if (!quiet("card:" + packageName + ':' + name)) {
                                        Log.i(TAG, "card " + name + " fields="
                                                + clip(extractCard(arg).toString()));
                                    }
                                }
                            } catch (Throwable error) {
                                Log.w(TAG, "card capture failed", error);
                            }
                            return result;
                        });
                count++;
            } catch (Throwable error) {
                Log.w(TAG, "provider hook skipped " + name, error);
            }
        }
        Log.i(TAG, "provider hooked " + type.getName() + " methods=" + count);
    }

    /** 只取卡片载体里我们关心的那几项，避免整棵对象图刷屏。 */
    private static JSONObject extractCard(Object card) {
        JSONObject out = new JSONObject();
        for (String name : new String[]{"getWidgetCode", "getExtraData", "getDesc",
                "getServiceId", "getCardId", "getCardUniqueKey", "getCardSize"}) {
            try {
                Method method = card.getClass().getMethod(name);
                Object value = method.invoke(card);
                if (value != null) out.put(name.substring(3), clip(String.valueOf(value)));
            } catch (Throwable ignored) {
                // 该字段不存在，跳过。
            }
        }
        return out;
    }

    private static String describe(XposedInterface.Chain chain) {
        StringBuilder sb = new StringBuilder();
        int size = chain.getArgs().size();
        for (int i = 0; i < size; i++) {
            Object arg = chain.getArg(i);
            if (sb.length() > 0) sb.append(' ');
            if (arg instanceof android.os.Bundle) {
                sb.append("bundle=").append(bundleText((android.os.Bundle) arg));
            } else {
                sb.append(String.valueOf(arg));
            }
        }
        return sb.toString();
    }

    private static String bundleText(android.os.Bundle bundle) {
        if (bundle == null) return "null";
        StringBuilder sb = new StringBuilder("{");
        try {
            for (String key : bundle.keySet()) {
                Object value;
                try {
                    value = bundle.get(key);
                } catch (Throwable error) {
                    continue;
                }
                if (sb.length() > 1) sb.append(", ");
                sb.append(key).append('=');
                if (value instanceof byte[]) {
                    byte[] raw = (byte[]) value;
                    String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
                    sb.append("byte[").append(raw.length).append("]")
                            .append(text.startsWith("{") ? text : clip2(text, 600));
                } else if (value instanceof android.os.Bundle) {
                    sb.append(bundleText((android.os.Bundle) value));
                } else {
                    sb.append(String.valueOf(value));
                }
            }
        } catch (Throwable ignored) {
            // 单个字段失败不影响其它。
        }
        return sb.append('}').toString();
    }

    /**
     * 拦截 DSL 引擎的 {@code build()}，直接从返回值取明文 DSL。
     *
     * <p>这里是<b>最终渲染树</b>的出口：{@code TextEntity} 的 text/textSize、
     * {@code ProgressEntity} 的 progress/max、步进器的 step/fromNumber/duration
     * 都在里面，比 {@code SeedlingCard} 的 widgetCode + extraData 更接近显示结果。
     *
     * <p>{@code DSLCoder} 是增量更新通道（按 View id 改单个属性），
     * 倒计时期间应用会高频调用，因此按包名节流后再发。
     */
    private static int hookBuild(XposedInterface module, Class<?> type, String packageName) {
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (!"build".equals(method.getName())) continue;
            if (method.getParameterCount() != 0) continue;
            if (!byte[].class.equals(method.getReturnType())) continue;
            try {
                module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            try {
                                if (result instanceof byte[]) {
                                    emitDsl(packageName, type.getSimpleName(), (byte[]) result);
                                }
                            } catch (Throwable ignored) {
                                // 探针失败不影响应用。
                            }
                            return result;
                        });
                count++;
            } catch (Throwable error) {
                Log.w(TAG, "build hook skipped on " + type.getSimpleName(), error);
            }
        }
        return count;
    }

    /** DSL 是明文 JSON，直接转型后广播；宿主侧按语义解析，不做文本猜测。 */
    private static void emitDsl(String packageName, String engine, byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > MAX_TEXT) return;
        long now = SystemClock.elapsedRealtime();
        String key = packageName + ":dsl";
        Long last = lastSent.get(key);
        if (last != null && now - last < GAP_MS) return;
        lastSent.put(key, now);

        String text;
        try {
            text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return;
        }
        // 只接受对象形态，避免把二进制误当 DSL。
        String head = text.trim();
        if (!head.startsWith("{")) return;
        // 再确认它真的是渲染树。SeedlingClient 提交的载荷也是明文 JSON，但内容只有
        // card_unique_key / service_id / decision_card_config 这类索引字段，没有节点结构；
        // 转发过去宿主只会白解析一遍，日志里还会刷 "DSL unparsable"。
        if (!head.contains("\"children\"") && !head.contains("\"type\"")) return;

        JSONObject payload = new JSONObject();
        try {
            payload.put("event", "dsl");
            payload.put("packageName", packageName);
            payload.put("engine", engine);
            payload.put("dsl", text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text);

            Context context = appContext();
            String json = payload.toString();
            if (context == null) {
                Log.i(TAG, "dsl pkg=" + packageName + " engine=" + engine + " bytes=" + text.length());
                return;
            }
            context.sendBroadcast(new Intent(ACTION_CARD)
                    .setPackage(HOST)
                    .putExtra(EXTRA_CARD, json));
            Log.i(TAG, "dsl pkg=" + packageName + " engine=" + engine + " bytes=" + text.length());
        } catch (Throwable error) {
            Log.w(TAG, "emitDsl failed", error);
        }
    }

    /**
     * 拦截 {@code SeedlingClient} 里「吃 byte[] 并返回卡片」的方法 —— 实测就是
     * {@code d(String, byte[])}。这是应用把卡片数据交给系统的最后一站。
     *
     * <p>它之所以容易漏：参数是 {@code String} 和 {@code byte[]}，方法名被混淆成单字母，
     * 完全不含 {@code Seedling} 字样。只能按「有 byte[] 参数 + 返回 SeedlingCard」来认。
     *
     * <p>拿到的 byte[] 可能是明文 JSON，也可能是 {@code yyy##} 密文，两种都先记下来再判断。
     */
    private static int hookPayload(XposedInterface module, Class<?> client, String packageName) {
        int count = 0;
        for (Method method : client.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())) continue;
            int index = firstByteArrayIndex(method);
            if (index < 0) continue;
            if (!returnsCard(method)) continue;
            final int argIndex = index;
            try {
                module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result;
                            try {
                                emitPayload(packageName, method.getName(), argIndex,
                                        (byte[]) chain.getArg(argIndex));
                            } catch (Throwable error) {
                                Log.w(TAG, "payload capture failed", error);
                            }
                            result = chain.proceed();
                            return result;
                        });
                count++;
                Log.i(TAG, "payload hook " + method.getName() + " arg=" + argIndex);
            } catch (Throwable error) {
                Log.w(TAG, "payload hook skipped " + method.getName(), error);
            }
        }
        return count;
    }

    private static int firstByteArrayIndex(Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (byte[].class.equals(types[i])) return i;
        }
        return -1;
    }

    /** 返回值是 SeedlingCard 才算提交类方法，避免把校验/查询也当成提交。 */
    private static boolean returnsCard(Method method) {
        String name = method.getReturnType().getName();
        return name.contains("SeedlingCard");
    }

    /**
     * 处理一份提交载荷：明文 JSON 直接交给 DSL 解析，密文只记录特征用于取证。
     *
     * <p>不在这里做解密 —— 如果这里是密文，就说明应用侧也拿不到明文，
     * 必须回落到 SystemUI 的渲染文本通路。
     */
    private static void emitPayload(String packageName, String method, int index, byte[] raw) {
        if (raw == null || raw.length == 0) return;
        long now = SystemClock.elapsedRealtime();
        String key = packageName + ":payload";
        Long last = lastSent.get(key);
        if (last != null && now - last < GAP_MS) return;
        lastSent.put(key, now);

        String text;
        try {
            text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return;
        }
        String head = text.trim();
        boolean json = head.startsWith("{") || head.startsWith("[");
        // 完整打出内容：这一步是为了确认「提交参数」里到底有没有卡片正文，
        // 只有看清了才能决定是解析它、还是改去 hook 时钟自己的数据提供方。
        Log.i(TAG, "payload method=" + method + " arg=" + index + " bytes=" + raw.length
                + " json=" + json + " body=" + clip2(head, 3200));
        if (json) emitDsl(packageName, "seedling", raw);
    }

    private static String clip2(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 应用进程的全局 Context，DSL 引擎对象本身不带 Context。 */
    private static Context appContext() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Method current = thread.getDeclaredMethod("currentApplication");
            Object app = current.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
            // 没有可用 Context。
        }
        return null;
    }

    /** 提交方法的参数里出现 Seedling 相关类型即可认定是建卡/更新卡入口。 */
    private static int hookSubmit(XposedInterface module, Class<?> client, String packageName) {
        int count = 0;
        for (Method method : client.getDeclaredMethods()) {
            if (!hasSeedlingArgument(method)) continue;
            final int argc = method.getParameterCount();
            try {
                module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                publish(packageName, chain, argc);
                            } catch (Throwable error) {
                                Log.w(TAG, "submit capture failed", error);
                            }
                            return chain.proceed();
                        });
                count++;
            } catch (Throwable error) {
                Log.w(TAG, "hook skipped: " + method.getName(), error);
            }
        }
        return count;
    }

    /**
     * {@code SeedlingCardOptions} 是运行时可变的数据载体，字段会被原地改写。
     * 在 toString 阶段抓取可以拿到提交前的最终值。
     */
    private static int hookToString(XposedInterface module, Class<?> options, String packageName) {
        try {
            Method toString = options.getDeclaredMethod("toString");
            toString.setAccessible(true);
            module.hook(toString)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            emit(packageName, "options", chain.getThisObject(), result);
                        } catch (Throwable ignored) {
                            // 探针失败不影响应用。
                        }
                        return result;
                    });
            return 1;
        } catch (Throwable error) {
            Log.w(TAG, "toString hook unavailable", error);
            return 0;
        }
    }

    private static boolean hasSeedlingArgument(Method method) {
        for (Class<?> type : method.getParameterTypes()) {
            String name = type.getName();
            if (name.contains("seedling") || name.contains("Seedling")) return true;
        }
        return false;
    }

    /** 把一次提交里的所有 Seedling 参数打包成一条广播。 */
    private static void publish(String packageName, XposedInterface.Chain chain, int argc) {
        for (int i = 0; i < argc; i++) {
            Object arg = chain.getArg(i);
            if (arg == null) continue;
            String type = arg.getClass().getName();
            if (!type.contains("Seedling") && !type.contains("seedling")) continue;
            emit(packageName, "submit", arg, null);
        }
        // 有些实现把 options 放在 this 上（Builder 模式），一并尝试。
        Object self = chain.getThisObject();
        if (self != null && self.getClass().getName().contains("Seedling")) {
            emit(packageName, "self", self, null);
        }
    }

    /** 反射读取对象的基本类型字段，递归展开嵌套结构。 */
    private static void emit(String packageName, String source, Object value, Object text) {
        if (value == null && text == null) return;
        JSONObject payload = new JSONObject();
        try {
            long now = SystemClock.elapsedRealtime();
            String key = packageName + ":" + source;
            Long last = lastSent.get(key);
            if (last != null && now - last < GAP_MS) return;
            lastSent.put(key, now);

            payload.put("event", "source");
            payload.put("from", source);
            payload.put("packageName", packageName);
            if (text != null) payload.put("text", clip(String.valueOf(text)));
            if (value != null) {
                JSONObject fields = new JSONObject();
                walk(value, fields, 0);
                if (fields.length() > 0) payload.put("fields", fields);
            }
            String json = payload.toString();
            if (json.length() > MAX_TEXT) return;

            Context context = hostContext(value);
            if (context == null) {
                // 拿不到 Context 时退化为日志取证，仍能看到字段结构（截断防刷屏）。
                Log.i(TAG, "source " + source + " pkg=" + packageName + " json=" + clip(json));
                return;
            }
            context.sendBroadcast(new Intent(ACTION_CARD)
                    .setPackage(HOST)
                    .putExtra(EXTRA_CARD, json));
            Log.i(TAG, "source " + source + " pkg=" + packageName + " bytes=" + json.length());
        } catch (Throwable error) {
            Log.w(TAG, "emit failed", error);
        }
    }

    /** 从任意对象里拿到能发广播的 Context（反射取 getContext 一类的方法）。 */
    private static Context hostContext(Object value) {
        if (value instanceof Context) return (Context) value;
        for (Method method : value.getClass().getMethods()) {
            if (method.getParameterCount() != 0) continue;
            String name = method.getName();
            if (!name.equals("getContext") && !name.equals("getApplicationContext")
                    && !name.equals("getHost")) continue;
            try {
                Object result = method.invoke(value);
                if (result instanceof Context) return (Context) result;
            } catch (Throwable ignored) {
                // 下一个候选。
            }
        }
        // 兜底：通过 ActivityThread 拿应用 Context。
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Method current = thread.getDeclaredMethod("currentApplication");
            Object app = current.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
            // 没有可用 Context。
        }
        return null;
    }

    /** 只取 String / Number / Boolean，其它类型继续往下钻一层。 */
    private static void walk(Object node, JSONObject out, int depth) {
        if (node == null || depth > MAX_DEPTH || out.length() > 64) return;
        Class<?> type = node.getClass();
        if (type.isPrimitive() || node instanceof String || node instanceof Number
                || node instanceof Boolean || node instanceof Character) {
            return;
        }
        for (Method method : type.getMethods()) {
            if (method.getParameterCount() != 0) continue;
            if (Modifier.isStatic(method.getModifiers())) continue;
            String name = method.getName();
            boolean getter = name.startsWith("get") && name.length() > 3;
            boolean isBool = name.startsWith("is") && name.length() > 2;
            if (!getter && !isBool) continue;
            // getClass/getDeclaringClass 这类反射元数据入口不取：
            // 枚举的 getDeclaringClass 会一路爬进 ClassLoader，
            // 实测把整棵类加载器对象图打进 fields（单卡多 KB 噪声、白耗 CPU）。
            if ("getClass".equals(name) || "getDeclaringClass".equals(name)
                    || "getClassLoader".equals(name) || "getSuperclass".equals(name)) continue;
            Object result;
            try {
                result = method.invoke(node);
            } catch (Throwable ignored) {
                continue;
            }
            if (result == null) continue;
            String key = getter ? decap(name.substring(3)) : decap(name.substring(2));
            try {
                if (result instanceof String) {
                    out.put(key, clip((String) result));
                } else if (result instanceof Number || result instanceof Boolean) {
                    out.put(key, result);
                } else if (result instanceof Enum) {
                    // 枚举只取名字标量，绝不递归（递归=类加载器噪声，同上）。
                    out.put(key, ((Enum<?>) result).name());
                } else if (result instanceof Class) {
                    out.put(key, ((Class<?>) result).getSimpleName());
                } else if (result instanceof ClassLoader || result instanceof Package) {
                    // 反射元数据不进 fields。
                } else if (result instanceof java.util.Collection) {
                    out.put(key, clip(String.valueOf(result)));
                } else if (!(result instanceof android.os.Bundle)) {
                    JSONObject nested = new JSONObject();
                    walk(result, nested, depth + 1);
                    if (nested.length() > 0) out.put(key, nested);
                }
            } catch (Throwable ignored) {
                // 单个字段失败不影响其它。
            }
        }
    }

    private static String decap(String name) {
        if (name.isEmpty()) return name;
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static String clip(String text) {
        if (text == null) return "";
        // 1200 字符足够看清字段名/结构；此前 4000 × 每卡多字段，
        // 日志行单条就能到几十 KB（logcat 环形缓冲与 CPU 都是白烧）。
        return text.length() <= 1200 ? text : text.substring(0, 1200);
    }

    /** 同一 key 2 秒内只放行一条日志：热路径（provider call / card 回调）不刷屏。 */
    private static boolean quiet(String key) {
        long now = SystemClock.elapsedRealtime();
        Long last = lastLog.put(key, now);
        return last != null && now - last < 2_000L;
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
