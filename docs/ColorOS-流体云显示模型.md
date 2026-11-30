# ColorOS 流体云显示模型

本文记录 ColorOS 16 流体云（泛在服务 / Seedling / ULE）的卡片显示规范，以及腕刻把它映射到华为实况窗时的对应关系。

所有结论来自本机实测的 APK 与运行时数据，不是推测：

- `com.coloros.alarmclock`（时钟）APK 内的 `com.oplus.smartenginehelper`、`com.oplus.cardwidget`、`com.oplus.pantanal.seedling` 三个 SDK
- SystemUI 的 `com.oplus.systemui.seedlingservice`、`com.oplus.pantanal.seedling.*`
- `card_ui_data.proto`、`card_action.proto`（APK 内自带的协议定义）
- `dumpsys notification --noredact` 的运行时通知快照

---

## 一、四层架构

一张流体云卡片从应用到屏幕要穿过四层，**每一层的形态都不同**，这决定了我们能在哪里取到数据。

```
① 应用业务层
   计时器剩余 14:32、外卖"骑手距你 800 米"、航班"登机口 B12"
        │
        │  SeedlingClient.submit(SeedlingCard)
        ▼
② 卡片元数据层   SeedlingCard
   serviceId / cardId / cardIndex / widgetCode(模板引用)
   extraData(业务 JSON) / size / host / subscribeType / upkVersionCode
        │
        │  CardWidgetAction → BaseDataPack.onPack(DSLCoder)
        ▼
③ DSL 渲染树   com.oplus.smartenginehelper
   DSLBuilder.addView(TextEntity / ProgressEntity / ImageEntity ...)
   build() → jsonObject.toString().getBytes(UTF_8)   ← 明文 JSON
        │
        │  Seedling 传输层加密
        ▼
④ 传输与渲染   UIDataProto
   data(压缩/加密后的 DSL) / layoutName / themeId / version
   SystemUI 的 ULE 引擎按 layoutName 渲染成 View
```

### 每一层能拿到什么

| 层 | 数据形态 | 是否可读 | 我们是否使用 |
|---|---|---|---|
| ① 业务层 | 应用内部对象 | 需逐应用 hook | 否 |
| ② 元数据层 | `SeedlingCard`（Kotlin data class） | 可读，但 `widgetCode` 只是模板 ID，`extraData` 字段各应用自定义 | 兜底 |
| ③ **DSL 层** | **明文 JSON 元素树** | **可读，字段语义固定** | **主通路** |
| ④ 传输层 | `yyy##...` 加密串 | 需逆向解密 | 否 |

**关键点**：`DSLBuilder.build()` 的实现就是

```java
public final byte[] build() {
    return mJSONObject.toString().getBytes(Charsets.UTF_8);
}
```

不压缩、不加密。`yyy##` 是之后 Seedling 传输层加的。所以在应用进程里拦 `build()`，拿到的就是**驱动手机渲染的同一份字节**。

---

## 二、DSL 元素规范

ColorOS 的卡片不是图片，是一棵用 Android View 语义描述的树。节点类型直接写 Android 类名（`TextView`、`ProgressBar`、`ImageView`、`ConstraintLayout`、`LinearLayout`、`FrameLayout`、`LottieView`），每个节点有唯一 `id`，供后续增量更新定位。

### 公共属性（所有节点，来自 `ViewEntity`）

```
id                节点唯一标识，DSLCoder 更新时的目标
layout_width      layout_height      layout_margin*
padding*          minWidth / minHeight
alpha  rotation  rotationX  rotationY  scaleX  scaleY
background  elevation  enabled  clickable  contentDescription
layout_constraint*（约束布局全套：Top_toTopOf、Start_toEndOf、Vertical_bias …）
onClick  clickEntities
anim / sliverAnim
```

### TextEntity（文本）

```
text               文本内容
textSize           字号（dp）      ← 用来判断主次，见下文
textColor          颜色
textFontWeight     字重
textAlignment      对齐            gravity  对齐方式
maxLines  minLines  singleLine  ellipsize  maxLength
autoSizeMinTextSize  autoSizeMaxTextSize  autoSizeTextType
drawableStart/End/Top/Bottom  drawablePadding
lineSpacingExtra  lineSpacingMultiplier
```

### ProgressEntity（进度）

```
progress           当前值
max / min          上下限          ← 与 progress 一起换算百分比
progressType       进度条形态
indeterminate      不确定态（转圈），此时不显示具体数值
secondaryProgress  次级进度
progressTint  progressBackgroundTint  progressDrawable
```

### ImageEntity / LottieEntity / ListEntity

```
ImageEntity :  src  scaleType  adjustViewBounds  drawableAlpha  maxWidth/maxHeight
LottieEntity:  lottieResource  autoPlay  loop  lottieProgress  playSpeed  repeatMode
ListEntity  :  listData  listLayout  orientation  spanCount  reverseLayout
```

### 端侧步进器（倒计时的核心机制）

这是 ColorOS 倒计时「不耗数据」的真正实现。应用只下发一次参数，ULE 引擎自己在本地跳数字：

```
DSLCoder.setStepDuration(viewId, long duration)    // 步进总时长（毫秒）
DSLCoder.setStepFromNumber(viewId, int fromNumber) // 起始读数
DSLCoder.setStepNumber(viewId, int number)         // 步进目标
DSLCoder.setStepPercent(viewId, float percent)
DSLCoder.setStepStepInfo(viewId, String stepInfo)  // 步进描述
```

对应 DSL 里的键：`step: { fromNumber, duration, stepInfo }`。

**这一点决定了一致性策略**：ColorOS 的倒计时从下发那一刻起就不再产生 IPC 流量，只有「开始 / 暂停 / 继续 / 结束」这些语义事件才更新。手表没有步进引擎，拿到的是静态文本，如果我们完全照搬这个节奏，手表上的数字会停住不动。

### 增量更新

`DSLCoder` 提供的是**按 View id 的精确更新**，而不是整卡重发：

```
setProgress(id, value)  setProgressMax(id, max)  setIndeterminate(id, bool)
setTextColor(id, color) setAlpha(id, f)          setBackground(id, ...)
setLayoutWidth(id, w)   setOnClick(id, ...)
```

这正是「ColorOS 只在语义变化时下发」的物理基础——它能只改一个数字，没必要重发整棵树。

### 卡片的宿主与尺寸

```
SeedlingHostEnum : Notification / LockScreen / Launcher / AOD / Assistant
                   Calendar / CarLauncher / FullSearch / Secondary*
SeedlingCardSizeEnum : OneXTwo / TwoXTwo / TwoXFour / FourXFour / WidgetOneXOne
                       NXN / Unknown
SeedlingSubscribeTypeEnum : User / Recommend / Unknown
```

同一份卡片数据可以投到通知栏、锁屏、桌面、息屏等多个宿主，尺寸不同但数据同源。

---

## 三、映射到华为实况窗

### 能力对照

| 维度 | ColorOS 流体云 | 华为实况窗（FIT 5 Pro） |
|---|---|---|
| 数据模型 | DSL 元素树，任意布局 | 固定几种卡片模板 |
| 文本容量 | 任意多节点 | 标题 + 正文 + 胶囊两行 |
| 数值刷新 | 端侧步进器，本地插值 | 无插值，推什么显示什么 |
| 进度 | `progress` / `max`，可不确定态 | `type=3` 的 `progress` 0–100 整数 |
| 布局 | 完整约束布局 | 不可自定义 |
| 图标 | 任意 `src` / Lottie 动画 | 有限图标位 |
| 生命周期 | 应用控制 + 系统上限 | 单条最长 8 小时，2 小时不更新隐藏 |

### 字段映射表

| DSL 来源 | 判断方式 | 华为目标 |
|---|---|---|
| 字号最大的 `TextEntity.text` | `textSize` 最大；同字号取先出现 | 卡片标题 |
| 其余 `TextEntity.text` | 去重后按出现次序拼接 | 卡片正文 |
| `ProgressEntity.progress` / `max` | `progress >= 0 && max > 0` 时换算百分比 | `feature.progress`（0–100） |
| `ProgressEntity.indeterminate = true` | 转圈态 | 不传进度，只留文本 |
| `step.fromNumber` ≈ `step.duration` | 起点读数≈总时长（±10%） | 换算截止时间，宿主按秒重推 |
| `entityName`（`extraData` 内） | OPPO 垂域类型 | 华为事件类型（见下） |

### 事件类型映射

`entityName` 是 OPPO 官方定义的垂域类型，比按包名猜准得多：

| OPPO `entityName` | 场景 | 华为 event |
|---|---|---|
| `TAXI` | 打车 | `TAXI` |
| `DELIVERY` | 外卖配送 | `DELIVERY` |
| `PICKUP` | 到店取餐 | `PICK_UP` |
| `NAVIGATION` | 驾车导航 | `NAVIGATION` |
| `MATCH` | 赛事比分 | `SCORE` |
| `TASK` | 通用任务 | `DELIVERY` |

未识别时按内容与包名兜底，最终统一落到 `DELIVERY`——这是 FIT 5 Pro 实测能稳定渲染的文本卡。

---

## 四、一致性的边界

这里必须说清楚「一致」到底指什么，否则会做出错误承诺。

### 能做到

- **内容一致**：拿到的是同一份数据源（`build()` 输出的 DSL 字节），不是从渲染结果反推的文字
- **语义一致**：标题 / 正文 / 进度 / 事件的判断规则固定，不随应用变化
- **时序一致**：非计时类卡片跟随 ColorOS 的下发节奏，只在语义变化时更新

### 做不到

- **版式一致**：手表没有 ULE 引擎，无法复刻约束布局、圆角、渐变、Lottie 动画
- **全字段一致**：华为卡片只有标题、正文、胶囊两行、一个进度，ColorOS 能放十几个节点
- **零下发一致**：ColorOS 靠端侧步进器省流量，华为没有插值能力；我们改用一个固定时刻代替读数，把下发次数压到 1~3 次（见下节）

### 刷新策略

核心思路：**不转发会变的东西，只转发确定的事实**。

华为卡片是静态渲染，推一个 `14:32` 过去它不会往下走，几秒后就变成错的。所以倒计时
不显示读数，改显示「预计 14:32 结束」——这是确定的事实，渲染一次永久成立。秒表同理，
用起点锚定：「22:15 起」。

| 卡片类型 | 显示 | 推送时机 | 一次 15 分钟倒计时的推送数 |
|---|---|---|---|
| 倒计时 | 预计 HH:mm 结束 | 建卡、进入最后一分钟（「即将结束」）、归零 | 2~3 次 |
| 秒表 | HH:mm 起 | 建卡、暂停 / 恢复 | 1~2 次 |
| 外卖 / 打车 / 排队 / 航班 | 原文 | 仅语义变化 | 与 ColorOS 下发次数相同 |
| 进度类 | 原文 + 百分比 | 随 `progress` 变化 | 同左 |

判定实现是**签名比对**：把（标题, 正文, 胶囊标题, 胶囊正文, 进度）拼成字符串，与上一次
下发的内容逐字比较，相同就丢弃。这样「语义变了才推」由内容本身保证，不再依赖任何时间闸门。

> 演进历史：最早是每秒推（手表读数最顺，推送量最大）；接着改成 30 秒闸门；最后改成
> 固定时刻。固定时刻是唯一能同时满足「显示准确」和「几乎不推」的方案——因为倒计时的
> 终点本来就是确定的。

应用内「同步设置」页有对应说明，用户可据此判断耗电来源。

---

## 五、取数通路与降级

```
                    ┌─ 有 DSL（主通路）  → 结构化：标题/正文/进度/时间
通知到达 → 建卡 ────┤
                    ├─ 只有渲染文本      → 可见文字 + 读数变化判断方向
                    └─ 只有通知壳子      → 平台原文（如「"时钟"正在运行」）
```

三级降级，前面拿不到才退到后面：

1. **应用侧 DSL 探针**（`SeedlingSourceBridge` → `DSLBuilder.build()` / `DSLCoder.build()`）
   - 需要 LSPosed 给该应用勾作用域，灰度生效
   - 拿到明文渲染树，语义最完整

2. **SystemUI 渲染文本探针**（`SeedlingBridge` → `View#onAttachedToWindow`）
   - 勾 `com.android.systemui` 即全局生效，不需要逐应用配置
   - 只能拿到可见文字，靠读数增减判断倒计时方向

3. **通知原文**
   - 无需任何 hook，但 ColorOS 只留 `android.title` / `android.text` / `op_fluid_serviceId`

三条通路都按 `op_fluid_serviceId`（或包名）汇合到同一张活动卡片，先到先缓存，谁后到都能接上。

---

## 六、维护提示

会随 ColorOS 版本变化、需要重新确认的只有三处：

| 位置 | 当前值 | 变化频率 |
|---|---|---|
| ULE 卡片根视图类名 | `com.oplus.ule.lite.sc` | 跨大版本可能改 |
| DSL 引擎包名 | `com.oplus.smartenginehelper` | 稳定 |
| Seedling SDK 包名 | `com.oplus.pantanal.seedling` | 稳定 |

`View#onAttachedToWindow` 是 Android 框架方法，不会消失。`DSLBuilder.build()` / `DSLCoder.build()` 也是 SDK 公开方法，混淆只影响 `SeedlingClient` 的内部方法名（所以探针按参数类型找入口，不按方法名）。

字段键名（`text` / `textSize` / `progress` / `max` / `step` / `fromNumber` / `duration`）来自 SDK 的序列化常量，属于对外协议的一部分，比内部类名稳定。
