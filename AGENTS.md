# AmapNavi-Reborn 开发规范

> 车机端（HSAE 仪表投影 + 车机↔C3 协同）。北京现代库斯途，Android 4.4.3 / API 19 / armeabi-v7a。

## 1. TDD 强制（最高优先级）

**任何修改和新增功能，都必须先写测试，再写实现。**

- 流程：写测试 → 跑测试确认失败（红）→ 写实现 → 跑测试确认通过（绿）→ 重构。
- 测试位置：`app/src/test/java/tech/touka/amapnavi/`，纯 JVM 单测，不依赖 Android。
- 运行：`JAVA_HOME="D:/jdk-17" ./gradlew.bat testDebugUnitTest --offline`
- 核心逻辑（`ClusterMapper`、`OvertakeStateMachine`、`AmapBroadcastCodec`、`CarrotTelemetryParser` 等）必须有对应单测覆盖。
- 禁止：跳过测试、`test.skip`、只写实现不写测试。

## 2. 结合 C3 项目代码（强制，任何开发/修复）

**无论开发新功能还是修复问题，都必须结合 C3 端代码（`E:\code\cp-custo-amap`）一起分析。**

- C3 端仓库：`E:\code\cp-custo-amap`（分支 `cp-custo-amap`）。
- 关键文件：`selfdrive/carrot/amap_navi.py`（协同协议、遥测字段）、`selfdrive/carrot/carrot_man.py`。
- 协议字段语义、字段名、端口、状态码（如 `atc_state`、`desire_speed`、盲区标志）以 **C3 端实际实现为准**，不得凭猜。
- 改车机端前，先查 C3 端对应实现；两端改动要同步，并在两端各跑测试。
- 反面案例：车机曾解析 `v_cruise_kph`/`v_ego_kph`，而 C3 实际发 `desire_speed`/`vego`，导致车速与巡航速度长期显示 0 —— 就是没结合 C3 代码的代价。

## 3. 编译环境

- **JDK 17**（`D:/jdk-17`）：R8 混淆需要，Gradle 7.5 不支持 JDK 21。
- 构建：`JAVA_HOME="D:/jdk-17" ./gradlew.bat assembleRelease --offline`
- release 已启用 R8 + shrinkResources；`proguard-rules.pro` 的 keep 规则保护反射/入口类，改动反射相关代码时同步检查 keep 规则。

## 4. 屏幕适配（分屏 dimens）

- 车机：960×1280 @ 160dpi（大屏，`values-w600dp/dimens.xml`）。
- 手机/验证机：小屏，`values/dimens.xml`（默认）。
- 字号/间距**必须用 `@dimen/...` 引用**，禁止硬编码 `textSize`；新加屏幕尺寸档位时同步补对应 `values-*dp/dimens.xml`。

## 5. 关键约束

- **Android 4.4 兼容**：minSdk 19，禁用高于 API 19 的 API。
- **反射**：HSAE Binder 通过 `ServiceManager.getService` 反射调用（`HsaeClusterTransport`），不用编译期依赖 hidden API。
- **R8 混淆**：反射类、广播接收器、Service、入口 Activity 需 keep（见 `proguard-rules.pro`）；改动这些类时确认 keep 规则覆盖。
- **文档**：重要结论（协议契约、实车标定、反编译发现）写入 `docs/custin-cooperative/` 并更新 README 索引。
