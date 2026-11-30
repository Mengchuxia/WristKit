# WristKit（腕刻）版权与致谢

腕刻源码和自有模块构建部分采用 GNU GPL-3.0-only。完整许可证见 [LICENSE](LICENSE)。

腕刻在 [huyj26/WristTrim](https://github.com/huyj26/WristTrim)（腕简）公开源码的基础上重建并扩展，新增 ColorOS 流体云适配、实况窗进度条映射、事件语义裁决、媒体播放选择等能力。按 GPL-3.0-only 要求保留原许可与本致谢。

底栏玻璃渲染和交互移植自 HyperClipFix 的 `LiquidGlassBarView.kt` 、`GlassShaders.kt` 与 `Spring.kt`。原作者为江上晚（jiangshangwan），Copyright © 2026。文件保留原版权和 GPL-3.0-only 声明。腕刻修改了包名、Compose 背景与分页桥接、主题适配和传感器生命周期。 [上游源码与许可证](https://github.com/jiangshangwan/ClipboardFix/tree/5502812d443b3af7b64f6677444aeed0603dc09d)

HyperClipFix 的实现注明参考 [WeChat-LiquidGlass](https://github.com/liuran001/WeChat-LiquidGlass) 与 [HyperIsland](https://github.com/1812z/HyperIsland)。腕刻使用独立应用名称与原创矢量图标。第三方软件和依赖适用各自的授权条款。

腕刻将既有本地 WatchLink 时钟桥接引擎整理为可构建源码，位于 `unified-app/app/src/main/java/bridge/watchlink/hyperos/`。
