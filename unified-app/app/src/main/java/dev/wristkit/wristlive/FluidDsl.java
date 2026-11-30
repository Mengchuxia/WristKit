package dev.wristkit.wristlive;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ColorOS 流体云 DSL 的语义解析器。
 *
 * <p>ColorOS 的流体云卡片不是一张图片，也不是一份业务 JSON，而是一棵
 * <b>DSL 元素树</b>：应用用 {@code com.oplus.smartenginehelper.dsl.DSLBuilder}
 * 把 {@link com.oplus.smartenginehelper.entity.TextEntity} / ProgressEntity /
 * ImageEntity 等元素挂到根节点上，{@code build()} 出来就是
 * {@code mJSONObject.toString().getBytes(UTF_8)} —— <b>明文 JSON</b>。
 *
 * <p>打开 SystemUI 日志看到的 {@code yyy##...} 密文是之后泛在服务传输层加的，
 * 与 DSL 本身无关。所以在应用进程里拦 {@code build()} 拿到的就是驱动手机渲染的
 * 同一份字节，字段语义明确，不需要再靠键名候选表猜。
 *
 * <p>本类只做<b>语义提取</b>（哪个是标题、哪个是读数、进度多少、还剩多久），
 * 不做版式复刻 —— 手表没有 ULE 渲染引擎，物理上无法还原布局，
 * 能保证的是「同一份数据源」，不是「同一张图」。
 *
 * <p>字段名依据 ColorOS 16 时钟应用内的 smartenginehelper SDK 实测常量，
 * 例如 TextEntity 写 {@code text/textSize/textColor/textFontWeight}，
 * ProgressEntity 写 {@code progress/max/min/progressType/indeterminate}，
 * 步进器写 {@code step:{fromNumber, duration, stepInfo}}。
 */
final class FluidDsl {
    /** 遍历深度上限，DSL 树一般只有三到四层。 */
    private static final int MAX_DEPTH = 12;
    /** 收集文本节点的上限，防止极端树结构拖慢解析。 */
    private static final int MAX_TEXTS = 64;

    final String title;
    final String body;
    /** 0..100 的进度，-1 表示这张卡没有进度语义。 */
    final int progress;
    /** 截止时间（{@link System#currentTimeMillis()} 基准），0 表示不是倒计时。 */
    final long endAt;
    /** 是否是正计时（步进方向向上）。 */
    final boolean countingUp;

    private FluidDsl(String title, String body, int progress, long endAt, boolean countingUp) {
        this.title = title;
        this.body = body;
        this.progress = progress;
        this.endAt = endAt;
        this.countingUp = countingUp;
    }

    /** 解析失败或没有可用文本时返回 null。 */
    static FluidDsl parse(String json) {
        if (json == null || json.isEmpty()) return null;
        String trimmed = json.trim();
        // build() 输出的是 JSON 对象；个别实现会包一层数组。
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null;
        try {
            Object root = new org.json.JSONTokener(trimmed).nextValue();
            Collector collector = new Collector();
            collector.walk(root, 0);
            return collector.build();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 一个文本节点：文本、字号、出现次序。 */
    private static final class Text {
        final String value;
        final double size;
        final int order;

        Text(String value, double size, int order) {
            this.value = value;
            this.size = size;
            this.order = order;
        }
    }

    private static final class Collector {
        private final List<Text> texts = new ArrayList<>();
        private int order;
        private int progressValue = -1;
        private int progressMax = -1;
        private int progressPercent = -1;
        private long stepFrom = -1;
        private long stepDuration = -1;

        void walk(Object node, int depth) {
            if (node == null || depth > MAX_DEPTH) return;
            if (node instanceof JSONArray) {
                JSONArray array = (JSONArray) node;
                for (int i = 0; i < array.length(); i++) walk(array.opt(i), depth + 1);
                return;
            }
            if (!(node instanceof JSONObject)) return;

            JSONObject object = (JSONObject) node;
            readNode(object);
            // 子节点既可能在 child 数组里，也可能挂在任意嵌套对象下。
            for (String key : new String[]{"child", "children", "view", "views"}) {
                Object nested = object.opt(key);
                if (nested instanceof JSONArray || nested instanceof JSONObject) {
                    walk(nested, depth + 1);
                }
            }
        }

        private void readNode(JSONObject object) {
            // 1. 文本节点。
            String text = stringOrNull(object, "text");
            if (text != null && !text.trim().isEmpty()) {
                double size = number(object, "textSize", 0);
                if (texts.size() < MAX_TEXTS) texts.add(new Text(text.trim(), size, order++));
            }

            // 2. 进度节点：优先用现成的百分比，其次用 progress/max 换算。
            if (object.has("progress")) {
                int progress = (int) number(object, "progress", -1);
                int max = (int) number(object, "max", -1);
                if (progress >= 0) {
                    if (max > 0) {
                        progressPercent = clamp((int) Math.round(progress * 100.0 / max));
                    } else if (progress <= 100) {
                        progressPercent = clamp(progress);
                    }
                    progressValue = progress;
                    progressMax = max;
                }
                if (truthy(object, "indeterminate")) progressPercent = -1;
            }

            // 3. 步进器：应用下发一次 fromNumber + duration，引擎自己跳数字，
            //    这也是 ColorOS 倒计时「不耗数据」的实现方式。
            Object step = object.opt("step");
            if (step instanceof JSONObject) {
                JSONObject info = (JSONObject) step;
                long from = (long) number(info, "fromNumber", -1);
                long duration = (long) number(info, "duration", -1);
                if (from >= 0 && duration > 0) {
                    stepFrom = from;
                    stepDuration = duration;
                }
            }
        }

        FluidDsl build() {
            if (texts.isEmpty()) return null;
            // 字号最大的当作标题，其余按出现次序拼成正文 —— 这是语义映射，
            // 不是还原 ColorOS 的排版。字号缺失时退回出现次序。
            Text primary = texts.get(0);
            for (Text candidate : texts) {
                if (candidate.size > primary.size) primary = candidate;
            }
            StringBuilder rest = new StringBuilder();
            for (Text candidate : texts) {
                if (candidate == primary) continue;
                if (candidate.value.equals(primary.value)) continue;
                if (rest.indexOf(candidate.value) >= 0) continue;
                if (rest.length() > 0) rest.append(' ');
                rest.append(candidate.value);
            }
            String title = primary.value;
            String body = rest.toString().trim();

            // 步进器方向无法从单帧推断：fromNumber 既可能是「起始读数」也可能是
            // 「当前读数」。只在起点读数≈总时长（差值在 10% 内）这种明确情形下
            // 认定是倒计时；其余交给渲染文本路径按读数变化判断，避免把秒表当倒计时。
            long endAt = 0L;
            boolean up = false;
            if (stepFrom >= 0 && stepDuration > 0) {
                long fromMs = stepFrom * 1000L;
                if (fromMs >= stepDuration * 0.9 && fromMs <= stepDuration * 1.1) {
                    endAt = System.currentTimeMillis() + stepDuration;
                }
            }
            int percent = progressPercent >= 0 ? progressPercent : -1;
            return new FluidDsl(title, body, percent, endAt, up);
        }
    }

    private static String stringOrNull(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? (String) value : null;
    }

    private static double number(JSONObject object, String key, double fallback) {
        Object value = object.opt(key);
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value instanceof String) {
            try {
                return Double.parseDouble((String) value);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean truthy(JSONObject object, String key) {
        Object value = object.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof String) return "true".equalsIgnoreCase((String) value);
        return false;
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "FluidDsl{title=%s, body=%s, progress=%d, up=%b, endIn=%d}",
                title, body, progress, countingUp, endAt == 0 ? 0 : endAt - System.currentTimeMillis());
    }
}
