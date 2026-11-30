package dev.wristkit.wristlive;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

import io.github.libxposed.api.XposedInterface;

/**
 * Seedling 数据层只读探针（方案 C 的自验证）。
 *
 * <p>背景：渲染层（A）只能读到拼好的文本，语义要靠正则猜。而
 * {@code com.oplus.pantanal.seedling} 这套 SDK 实际是编译进 SystemUI 的，
 * 里面带着 {@code JsonToSeedlingCardConvertor} / {@code ByteArrayToCardEventConvertor}
 * / {@code SeedlingCardCache} —— 如果卡片正文真的以 JSON 形态在 SystemUI 里流转，
 * 这里就是比渲染树更早、更结构化的观察点。
 *
 * <p>本类<b>只观察，不干预</b>：不修改参数、不修改返回值、不做 IO，
 * 每条链路最多打 10 行日志就静默。SystemUI 崩了会连带整机 shell 重启，
 * 所以这里所有异常都必须吞掉。
 */
public final class SeedlingDataProbe {
    private static final String TAG = "FitSeedlingProbe";

    /** 每个类最多挂多少个方法，防止把整个 convertor 包铺满。 */
    private static final int MAX_HOOKS_PER_CLASS = 24;
    /** 每个方法最多打多少行日志，防止渲染期刷屏。 */
    private static final int MAX_LOGS_PER_METHOD = 10;
    /** 单次解压上限，超过就放弃（防止在 SystemUI 主线程上卡住）。 */
    private static final int MAX_INFLATE = 64 * 1024;

    private static final Map<String, Integer> hits = new ConcurrentHashMap<>();

    private SeedlingDataProbe() {}

    /**
     * 挂载全部观察点。类不存在时安静跳过——不同 ColorOS 版本里这些包可能搬家。
     */
    public static void install(XposedInterface module, ClassLoader loader) {
        String[] targets = {
                "com.oplus.pantanal.seedling.convertor.JsonToSeedlingCardConvertor",
                "com.oplus.pantanal.seedling.convertor.ByteArrayToCardEventConvertor",
                "com.oplus.pantanal.seedling.convertor.WidgetCodeToSeedlingCardConvertor",
                "com.oplus.pantanal.seedling.cache.SeedlingCardCache",
                "com.oplus.pantanal.seedling.translator.SeedlingDataTranslator",
                "com.oplus.pantanal.seedling.update.ISeedlingDataProcessor",
                "com.oplus.pantanal.seedling.bean.SeedlingCard",
        };
        int classes = 0;
        int methods = 0;
        for (String name : targets) {
            int count = probe(module, loader, name);
            if (count >= 0) classes++;
            methods += count;
        }
        Log.i(TAG, "probe ready classes=" + classes + " methods=" + methods);
    }

    /** @return 挂上的方法数；类不存在时返回 -1。 */
    private static int probe(XposedInterface module, ClassLoader loader, String name) {
        Class<?> type;
        try {
            type = Class.forName(name, false, loader);
        } catch (Throwable error) {
            Log.i(TAG, "absent " + name);
            return -1;
        }
        dumpShape(type);
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (count >= MAX_HOOKS_PER_CLASS) break;
            if (Modifier.isAbstract(method.getModifiers())) continue;
            if (!interesting(method)) continue;
            if (hook(module, method, name)) count++;
        }
        return count;
    }

    /**
     * 只挑「可能在搬运正文」的方法：
     * 参数或返回值带 {@code byte[]} / {@code SeedlingCard} / {@code CardEvent}，
     * 或者名字里有 convert / translate / cache / put / get。
     */
    private static boolean interesting(Method method) {
        String name = method.getName().toLowerCase(Locale.ROOT);
        if (name.startsWith("access$") || "equals".equals(name)
                || "hashcode".equals(name) || "tostring".equals(name)) return false;
        // widgetCode 拆字段的叫法，一次卡片解析会打十几行，没有信息量。
        if (name.startsWith("getvalue")) return false;
        for (Class<?> param : method.getParameterTypes()) {
            if (param == byte[].class) return true;
            String type = param.getName();
            if (type.contains("SeedlingCard") || type.contains("CardEvent")) return true;
        }
        String ret = method.getReturnType().getName();
        if (ret.contains("SeedlingCard") || ret.contains("CardEvent")) return true;
        return name.contains("convert") || name.contains("translate")
                || name.contains("cache") || name.contains("put") || name.contains("get");
    }

    private static boolean hook(XposedInterface module, Method method, String owner) {
        String id = simple(owner) + "#" + method.getName();
        try {
            module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result;
                        try {
                            result = chain.proceed();
                        } catch (Throwable error) {
                            // 原方法自己的异常交给它自己走，探针不参与。
                            throw error;
                        }
                        try {
                            report(id, chain, result);
                        } catch (Throwable ignored) {
                            // 观察失败绝不影响 SystemUI。
                        }
                        return result;
                    });
            Log.i(TAG, "hook " + id + signature(method));
            return true;
        } catch (Throwable error) {
            Log.i(TAG, "skip " + id + " (" + error.getClass().getSimpleName() + ")");
            return false;
        }
    }

    private static void report(String id, XposedInterface.Chain chain, Object result) {
        Integer seen = hits.get(id);
        int count = seen == null ? 0 : seen;
        if (count >= MAX_LOGS_PER_METHOD) return;
        hits.put(id, count + 1);

        StringBuilder sb = new StringBuilder(id).append(" => ").append(preview(result));
        int argc = chain.getArgs().size();
        for (int i = 0; i < argc; i++) {
            sb.append(" | a").append(i).append('=').append(preview(chain.getArg(i)));
        }
        Log.i(TAG, sb.toString());
    }

    /**
     * 把任意值压成一行。{@code byte[]} 优先按压缩格式探测再解成文本——
     * 这一步是为了回答「正文到底是明文 JSON 还是压缩/加密的」。
     *
     * <p>对象一律走字段反射而不是 toString：{@code SeedlingCard} 的 toString
     * 是手写的，只覆盖元数据，正文所在的 {@code extraData} 不会出现在里面。
     */
    private static String preview(Object value) {
        if (value == null) return "null";
        try {
            if (value instanceof byte[]) {
                byte[] raw = (byte[]) value;
                String head = "byte[" + raw.length + "]";
                if (raw.length > 2 && (raw[0] & 0xff) == 0x1f && (raw[1] & 0xff) == 0x8b) {
                    return head + " gzip=" + clip(inflate(raw, true));
                }
                if (raw.length > 2 && (raw[0] & 0xff) == 0x78) {
                    return head + " zlib=" + clip(inflate(raw, false));
                }
                return head + " utf8=" + clip(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
            }
            if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
                return clip(String.valueOf(value));
            }
            if (value instanceof android.os.Bundle) {
                return clip(bundle((android.os.Bundle) value));
            }
            if (value instanceof Map) {
                return clip(String.valueOf(value));
            }
            return clip(fieldsOf(value));
        } catch (Throwable error) {
            return value.getClass().getSimpleName();
        }
    }

    /** Bundle 按 key 展开，压缩过的 byte[] 也顺手解一把。 */
    private static String bundle(android.os.Bundle bundle) {
        StringBuilder sb = new StringBuilder("Bundle{");
        try {
            for (String key : bundle.keySet()) {
                if (sb.length() > 1) sb.append(", ");
                sb.append(key).append('=').append(preview(bundle.get(key)));
            }
        } catch (Throwable ignored) {
            // 单个 key 失败不影响其它。
        }
        return sb.append('}').toString();
    }

    /** 反射读一个对象的全部实例字段（含父类），这样 toString 漏掉的字段也能看到。 */
    private static String fieldsOf(Object value) {
        StringBuilder sb = new StringBuilder(value.getClass().getSimpleName()).append('{');
        Class<?> type = value.getClass();
        int depth = 0;
        while (type != null && depth < 4) {
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (Throwable error) {
                break;
            }
            for (Field field : fields) {
                if (field.isSynthetic()) continue;
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object inner = field.get(value);
                    if (inner == null) continue;
                    if (sb.length() > 1) sb.append(", ");
                    sb.append(field.getName()).append('=');
                    if (inner instanceof CharSequence || inner instanceof Number
                            || inner instanceof Boolean) {
                        sb.append(inner);
                    } else {
                        sb.append(preview(inner));
                    }
                    if (sb.length() > 1200) return sb.append("…").toString();
                } catch (Throwable ignored) {
                    // 单个字段读不到就跳过。
                }
            }
            type = type.getSuperclass();
            depth++;
        }
        return sb.append('}').toString();
    }

    private static String inflate(byte[] raw, boolean gzip) {
        if (raw.length > MAX_INFLATE) return "(too large " + raw.length + ")";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            if (gzip) {
                try (GZIPInputStream stream = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                    int read;
                    while ((read = stream.read(buffer)) > 0) out.write(buffer, 0, read);
                }
            } else {
                Inflater inflater = new Inflater();
                inflater.setInput(raw);
                int read;
                while (!inflater.finished() && (read = inflater.inflate(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
                inflater.end();
            }
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable error) {
            return "(inflate failed " + error.getClass().getSimpleName() + ")";
        }
    }

    /** 打一次类的形状：字段 + 方法签名，供后续精确落点用。 */
    private static void dumpShape(Class<?> type) {
        StringBuilder fields = new StringBuilder("fields ").append(simple(type.getName())).append(':');
        try {
            for (Field field : type.getDeclaredFields()) {
                if (field.isSynthetic()) continue;
                fields.append(' ').append(field.getType().getSimpleName())
                        .append(' ').append(field.getName());
            }
        } catch (Throwable ignored) {
            // 字段读不到不影响方法探针。
        }
        Log.i(TAG, fields.toString());
        try {
            for (Method method : type.getDeclaredMethods()) {
                if (method.isSynthetic()) continue;
                Log.i(TAG, "  " + signature(method));
            }
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    private static String signature(Method method) {
        StringBuilder sb = new StringBuilder(simple(method.getReturnType().getName()))
                .append(' ').append(method.getName()).append('(');
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(simple(params[i].getName()));
        }
        return sb.append(')').toString();
    }

    /** 去掉包名前缀和 L/; 包装，日志里只留可读部分。 */
    private static String simple(String name) {
        if (name == null) return "?";
        String text = name.replace('/', '.');
        if (text.startsWith("L") && text.endsWith(";")) text = text.substring(1, text.length() - 1);
        int dot = text.lastIndexOf('.');
        return dot >= 0 ? text.substring(dot + 1) : text;
    }

    private static String clip(String text) {
        if (text == null) return "";
        String flat = text.replace('\n', ' ').replace('\r', ' ');
        return flat.length() <= 900 ? flat : flat.substring(0, 900) + "…";
    }
}
