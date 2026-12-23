# 本轮开发进度

基线：`main`，开始时只有用户提供的 `docs/` 未跟踪。保留 SDK 34、JDK 17、应用 ID、版本和签名。
首批创建了 3 个 `gpt-5.6-sol` 子智能体。交互子智能体未能读取调度消息；主智能体接手其范围。子智能体不运行共享 Gradle 任务。

## 共享接口与独占写入范围

| 范围 | 负责人 | 依赖与写入范围 | 验收 |
| --- | --- | --- | --- |
| F01、F06、F03、F10 | engine + 主智能体 | engine 子智能体写新增引擎核心和测试，不写现有文件；主智能体接入。`Condition.sustainSeconds: Long = 0`，`Condition.supportsSustain()`；`Action.wait: WaitSpec?`，`WaitSpec(condition, timeoutSeconds, whenSatisfied, onTimeout, whenTimeout)`；`Rule.settingArbitration` 与 `RecoveryPolicy`，旧音量开关独立。 | 待集成 |
| F02、F04、F05、F07 | system + 主智能体 | system 子智能体写新增系统能力、App 通知与媒体服务及测试；不写现有文件（`HotspotActions.kt` 除外）。`NOTIFICATION` 参数为过滤器 JSON；`MEDIA_STATE` 参数为可选包名，`param2` 为 playing/paused/stopped；`HOTSPOT_CLIENTS` 参数为设备 ID 或数量，`param2` 为 any/empty/at_least/connected/disconnected；`MEDIA_CONTROL` 参数为包名和命令；屏幕动作见 `ActionType`。App 到系统走现有 UID 校验桥，通知只传版本及匹配键。 | 待集成 |
| F08 | http + 主智能体 | http 子智能体独占新增文件：App 内 HTTPS OkHttp 执行器、Android Keystore 凭据存储、专用参数编辑器及 MockWebServer 测试。任务参数 `ActionType.HTTP_REQUEST`, `param` 只允许随机凭据引用，`param2` 不载入秘密。请提供可调用的异步取消接口和编辑器入口。复用现有依赖，禁止真实外部请求、嵌套委派、共同改配置、并发 Gradle。 | 待集成 |
| F09 | task + 主智能体 | 任务子智能体只写新增任务模型、独立 App UI 与测试，主智能体接入现有 AppPrefs、RuleStore、RuleEngine、备份和导航，待分配。 | 待集成 |
| 公共模型、JSON、桥、主界面、构建 | 主智能体 | 所有现有文件（`HotspotActions.kt` 依上表），各模块的装配、验证和发布前文档。 | 基线受本机 SDK 安装阻塞，修复中 |

后续接线（供子智能体直接读工作区；调度消息有时无法解码）：

- system：继续用新增文件 `AutomationNotificationListener.kt` 实现通知服务及媒体监听、控制，不写 Manifest，根智能体负责注册。读取 `AppPrefs.loadRules(context)`，`NOTIFICATION` 的 `param` 格式请与 `NotificationMatcher` 一起在单独解析函数中定义，UI 可引用。通过 `RuleConfigContract.APP_SIGNAL`，通知 arg = 规则 ID，Bundle `event` = `Event(EventTypes.NOTIFICATION_MATCH, value = SignalKey.filter(filterJson), value2 = rule.updatedAt.toString()).toJson()`；媒体无需 arg，发送 `Event(EventTypes.MEDIA_STATE, value = JSONObject(包名到逗号分隔状态).toString())`。媒体动作提供 `AutomationNotificationListener.control(context, packageName, command): Pair<Boolean, String>`，控制调用由 App 本地后台线程发起。不要自行执行 Gradle，环境已由主智能体修好并在跑测试。
- engine：主智能体已在现有 RuleEngine/ActionExecutor 接入 F01 和 F06 基础逻辑。请优先交付独立全局设置仲裁和判断轨迹，保留接口简单，补充测试。JDK/SDK 已找到，不运行共享 Gradle。

## 集成与交付核对

- 首轮基线：402 项，0 失败，1 跳过。实际创建了 `engine`、`system`、`ui`、`http` 四个 `gpt-5.6-sol` 子智能体，分两批。引擎交付仲裁／轨迹和测试，系统交付屏幕／热点／通知与媒体模块和测试；交互与 HTTP 调度上下文未送达后由主智能体接手。任务、页面、桥接、测试与 APK 为主智能体集成。
- 集成后的可控时钟测试覆盖蓝牙 29/30 秒、等待的成功分支不会被迟到事件唤醒、禁用清理。仲裁测试覆盖优先级、同分顺序、手动更改、读回失败、重启日志和恢复重试。HTTP 测试用 MockWebServer 验证状态码、未跟随重定向、网络断开、超时、取消、JSON 转义和结果脱敏。HTTP 测试的本地隔离服务器不证明实机 TLS 兼容性。
- 任务包含独立动作快照、引用解析、循环限制、任务删除转换、备份 v2 与 v1 读取。测试覆盖嵌套重映射、延迟与任务往返；桌面和磁贴需要目标设备。规则首页、任务、日志、设置和编辑器存在测试渲染预览，位于 `app/build/reports/page-previews/`。
- 发现任务磁贴旧 API 被 Lint 拒绝，已将旧 API 单独限制在 Android 13 及以下。Android 14 及以上仅使用 `PendingIntent`。
- 截至最终门禁前，ADB 设备列表为空，本机无可用 AVD。真机复验见 `docs/acceptance-device.md`。首轮有四个子智能体实际创建，不应把任务库或 HTTP 实现归为子智能体交付。

| 范围 | 当前实现与仍需验证的边界 |
| --- | --- |
| F01 | 持续条件计时和分组路径已连通，蓝牙边界经模拟测试；围栏、Wi-Fi 断开和前台驻留须用实际系统事件复验。 |
| F02 | 本地过滤、发布/更新/移除、授权入口与结果信号已连通；通知服务重绑、工作资料和撤销授权行为需真机。 |
| F03 | 设置控制权、原值日志和重试已接入。异步 Wi-Fi、蓝牙、热点操作未建立完整的完成回调和迟到写入回滚；不得把读回失败当成功。 |
| F04 | 提亮、自动模式、息屏、限时常亮和恢复已接入；实际屏幕亮度与系统策略无法从设置数据库读回单独证明。 |
| F05 | 区分未开、空闲和未知；系统只返回客户端数量时不会将标识缺失误判为无人连接。私有回调与设备筛选可用性仍取决于 ROM。 |
| F06 | 等待、超时分支、剩余时间和取消已接入；包含设置操作的完整车机链路需真机。 |
| F07 | 媒体会话筛选、回调、控制已接入；播放器接受请求记为已提交。多会话和用户撤权需实机观察。 |
| F08 | App 内 HTTPS、凭据引用、预览测试和成功/失败分支已接入；不支持明文 HTTP。MockWebServer 测试不连接真实用户服务。 |
| F09 | 任务页、规则引用、动作提取、转换删除、备份、磁贴和桌面入口已接入；系统快捷入口及跨设备合并/撤销组合尚需实机验收。 |
| F10 | 有界判断轨迹、规则卡片入口、只读模拟与执行日志已接入。逐步耗时/结果仍主要位于执行记录，未形成统一动作与恢复时间线；通用单动作实测入口和条件级跳转未完成。 |
| 页面 | 四入口、模板、紧凑卡片、常驻检查/保存、规则任务和日志筛选、通知授权与备份预览已落地。最近使用、复杂配置专页、动作拖拽/撤销和完整宽度/字号/输入法矩阵未达到原验收。 |

最终命令成功：testDebugUnitTest、assembleDebug、lintDebug、git diff --check。测试 442 项，失败 0，错误 0，跳过 1。Lint：0 errors, 180 warnings。Debug APK 已通过签名验证，SHA-256 为 c645d0892dea74a53bd0bca08b4046ed1413c0ad8ee55bce8f8a15948b9e5f95。Robolectric 渲染覆盖 360dp 五页和 320/411/600dp 首页、编辑页的代表配置；仍需复验软键盘及真机手势遮挡。
