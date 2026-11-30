package dev.wristkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class DetailSettings {
    private static final String PREFS_NAME = "codex_health_detail_trim";
    private static final String PREFS_FILE = PREFS_NAME + ".xml";

    enum Rule {
        HOME_RING_BUTTONS("三环右侧按钮"),
        RINGS_CHALLENGE("三环挑战"),
        RINGS_MOVE("动一动点亮三环"),
        SLEEP_TAB("顶部分析与音乐切换栏"),
        SLEEP_ACTIONS("记录与午休操作栏"),
        SLEEP_TYPE("睡眠类型卡片"),
        SLEEP_RECOMMENDED("今日推荐"),
        SLEEP_RESEARCH("健康研究"),
        SLEEP_AUDIO_ROW("声景与小憩入口"),
        SLEEP_NEW_RELEASES("最新上线"),
        SLEEP_PERSONAL_MUSIC("助眠音乐与白噪音"),
        HEART_GUIDE("心脏健康指南"),
        HEART_BREATH("调息舒压护心"),
        HEART_GUARD("远程守护家人"),
        HEART_RESEARCH("健康研究"),
        HEART_OTHER("其他推广卡片"),
        MOOD_TAIL("正念冥想及下方卡片"),
        MOOD_RESEARCH("创新研究"),
        OXYGEN_KNOWLEDGE("血氧小知识"),
        OXYGEN_RESEARCH("健康研究"),
        TEMP_RESEARCH("体温健康研究"),
        WEIGHT_TAIL("今日食谱及下方卡片");

        final String label;
        Rule(String label) { this.label = label; }
    }

    private final Context appContext;
    private final SharedPreferences preferences;
    private final File xmlFile;
    private final Map<String, Boolean> liveOverrides = new ConcurrentHashMap<>();
    private volatile long lastModified = -1L;
    private volatile long lastLength = -1L;
    private FileObserver observer;

    DetailSettings(Context context) {
        this.appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.preferences = this.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.xmlFile = new File(new File(this.appContext.getDataDir(), "shared_prefs"), PREFS_FILE);
    }

    @SuppressWarnings("deprecation")
    void start() {
        reloadXmlIfNeeded(true);
        File parent = xmlFile.getParentFile();
        if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
            observer = new FileObserver(parent.getAbsolutePath(),
                    FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.DELETE) {
                @Override
                public void onEvent(int event, String path) {
                    if (PREFS_FILE.equals(path) && reloadXmlIfNeeded(false)) {
                        new Handler(Looper.getMainLooper()).post(NativeDetailRules::settingsChanged);
                    }
                }
            };
            observer.startWatching();
        }
    }

    private synchronized boolean reloadXmlIfNeeded(boolean force) {
        if (!xmlFile.isFile()) {
            boolean had = !liveOverrides.isEmpty();
            liveOverrides.clear();
            lastModified = -1L;
            lastLength = -1L;
            return had || force;
        }
        long mod = xmlFile.lastModified();
        long len = xmlFile.length();
        if (!force && mod == lastModified && len == lastLength) {
            return false;
        }
        if (len > 65536) return false;
        try {
            String raw = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
            lastModified = mod;
            lastLength = len;
            Map<String, Boolean> parsed = new ConcurrentHashMap<>();
            XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
            parser.setInput(new StringReader(raw));
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "boolean".equals(parser.getName())) {
                    String name = parser.getAttributeValue(null, "name");
                    String value = parser.getAttributeValue(null, "value");
                    if (name != null && value != null) {
                        parsed.put(name, Boolean.parseBoolean(value));
                    }
                }
                event = parser.next();
            }
            liveOverrides.clear();
            liveOverrides.putAll(parsed);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean hides(Rule rule) {
        boolean enabledByDefault = rule != Rule.SLEEP_RESEARCH && rule != Rule.HEART_RESEARCH
                && rule != Rule.MOOD_RESEARCH && rule != Rule.OXYGEN_RESEARCH
                && rule != Rule.TEMP_RESEARCH;
        Boolean live = liveOverrides.get(rule.name());
        if (live != null) return live;
        return preferences.getBoolean(rule.name(), enabledByDefault);
    }

    void show(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(activity, 22), dp(activity, 8), dp(activity, 22), dp(activity, 12));
        scroll.addView(content);
        TextView hint = new TextView(activity);
        hint.setText("开启即隐藏对应模块");
        hint.setTextAppearance(android.R.style.TextAppearance_Material_Body1);
        content.addView(hint);
        addGroup(content, "首页三环", Rule.HOME_RING_BUTTONS);
        addGroup(content, "活力三环", Rule.RINGS_CHALLENGE, Rule.RINGS_MOVE);
        addGroup(content, "睡眠", Rule.SLEEP_TAB, Rule.SLEEP_ACTIONS, Rule.SLEEP_TYPE,
                Rule.SLEEP_RECOMMENDED, Rule.SLEEP_RESEARCH, Rule.SLEEP_AUDIO_ROW,
                Rule.SLEEP_NEW_RELEASES, Rule.SLEEP_PERSONAL_MUSIC);
        addGroup(content, "心脏健康", Rule.HEART_GUIDE, Rule.HEART_BREATH, Rule.HEART_GUARD,
                Rule.HEART_RESEARCH, Rule.HEART_OTHER);
        addGroup(content, "情绪健康", Rule.MOOD_TAIL, Rule.MOOD_RESEARCH);
        addGroup(content, "血氧", Rule.OXYGEN_KNOWLEDGE, Rule.OXYGEN_RESEARCH);
        addGroup(content, "体温", Rule.TEMP_RESEARCH);
        addGroup(content, "体重", Rule.WEIGHT_TAIL);
        new AlertDialog.Builder(activity)
                .setTitle("指标内页精简")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .show();
    }

    private void addGroup(LinearLayout content, String title, Rule... rules) {
        Context context = content.getContext();
        TextView heading = new TextView(context);
        heading.setText(title);
        heading.setTextAppearance(android.R.style.TextAppearance_Material_Body2);
        heading.setPadding(0, dp(context, 15), 0, dp(context, 4));
        content.addView(heading);

        for (Rule rule : rules) {
            Switch toggle = new Switch(context);
            toggle.setText(rule.label);
            toggle.setTextSize(15);
            toggle.setGravity(Gravity.CENTER_VERTICAL);
            toggle.setMinHeight(dp(context, 50));
            toggle.setSwitchPadding(dp(context, 12));
            toggle.setChecked(hides(rule));
            toggle.setOnCheckedChangeListener((view, checked) -> {
                liveOverrides.put(rule.name(), checked);
                preferences.edit().putBoolean(rule.name(), checked).apply();
                NativeDetailRules.settingsChanged();
            });
            content.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }
}
