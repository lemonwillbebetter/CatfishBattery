# Decisions

## 2026-12-03 · 混动热管理负载拆分（`AcEgyDistbn` / `ThmEgyDistbn`）

- 实车排查 `P145-A1-E04`（26 款银河星舰 7 EM-i，开风暖 PTC 时「负载」仅显示电机 `0 W` 与其他 `1.5 kW`）发现：原厂 `libvhal-property.so` 将 `TRIP_ED_CLIMATE_ENERGY_FLOW` / `TRIP_ED_BATTERY_ENERGY_FLOW` 分别绑定到 APVP 的 **`AcEgyDistbn`** 与 **`ThmEgyDistbn`**，而非固定为 `0 W` 的 `HvCabinThermPwrCns` / `HvBattThermPwrCns`；实车 15 s 只读 `canspi` 采样中 `AcEgyDistbn` 与 `FrntAirPtcHVPwrActl` 逐秒相等，且每秒满足 `HvAuxActPwr == HvConvPwrAct + AcEgyDistbn`。
- 跨车型复核已有实车诊断与原厂 DBC：25 款银河星舰 7（裸 `P145`）实车开空调快照中 `AcEgyDistbn = 400 W`、`HvConvPwrAct = 440 W`、`HvAuxActPwr = 840 W`（APVP 仅含 `AcEgyDistbn / ThmEgyDistbn`）；银河 L6 EM-i（`FS12-A1`）实车制冷快照中 `AcEgyDistbn = 180 → 300 W`（`FrntAirPtcHVPwrActl = 0 W`，证实同时覆盖压缩机制冷），且其选中目录 `e02606` 与 APVP 表均不含 `HvCabinThermPwrCns` / `HvBattThermPwrCns`。全量核对的所有原厂 DBC 中两信号位布局一致（`bus1 0x171`：`AcEgyDistbn` start 7 len 10 ×20 W、`ThmEgyDistbn` start 217 len 10 ×20 W，`0..20440 W`，`1023 = 20460 W` 为无效哨兵；EVCC CAN 引用 `can:bus1:0x2558f67b/0`、`can:bus1:0x2d5f4d6f/0`）。
- 在 `VehicleProfile` 增加语义能力 `usesEnergyDistributionThermalLoads()`，对已实测/有实车诊断证据的 `STARSHIP_7`、`STARSHIP_7_2025`、`GALAXY_L6_EMI` 启用独立内部键 `CABIN_EGY_DISTBN_W` / `BATT_THM_EGY_DISTBN_W`（覆盖 EVCC 开放 API 优先、内置 APVP 按名解析与 `L6CanSignals` / `P145CanSignals` 原生 CAN 回退，并同步解除 `STARSHIP_7` 的 `thermalPowerNotReported()` 隐藏）。`GALAXY_E5` / `EX5` / `EX5_EMI` / `EX2` 与 23 款领克 08 维持原有 `HvCabinThermPwrCns` / `HvBattThermPwrCns` 不受影响；`ClimaPwrCns` / `HvBattClimaPwr` 仍作为独立诊断信号保留。
- 26 款领克 08 EM-P（`DX11-A1`）的 `26R1*` DBC 虽然同样包含一致的 `bus1 0x171 AcEgyDistbn / ThmEgyDistbn` 定义，但当前目标车机离线且尚无带空调开启的实车 APVP/VHAL 样本，保守维持 `thermalPowerNotReported() = true`，待实车验证后再放开。
- 实车验证（`P145-A1-E04`，`user 11`，`adb install -r` 保留历史/设置/EVCC 授权，数据目录 inode 未变）：示意图负载卡片恢复 4 行，驻车开暖风时实时显示电机 `0 W`、座舱空调 `440 W`、电池热管理 `0 W`、其他 `80 W`（总输出 `760 W`、DC-DC `240 W`），设置 › 数据连接显示 `EVCC · APVP AcEgyDistbn` / `ThmEgyDistbn`，数据页与 `battery-log.csv` 连续记录实时功率，无崩溃；25 款 `P145` 与 `FS12-A1` 为离线实车诊断与 DBC 核验，尚未单独装车复测。

## 2026-12-03 · 启动窗口校准循环重建修复（本地，未发布）

- 用户视频显示进入单体页后反复闪黑、返回桌面后恢复；用户补充 E02 / Android 9，疑似安装或更新后的第二次打开。视频没有 Activity 日志，不能据此认定现场已确认根因。
- 源码和失败回归确认两条不收敛路径：Android 9 实测内容占满窗口时，缓存的零边距被当成“尚未测得”，再次套用较小的 DisplayMetrics 回退；API 30+ 报告非零但不完整的边距时，实测校准缓存直接被忽略。每次新 Activity 因而都能再次要求 `recreate()`。
- `DisplayScale` 直接缓存实际内容尺寸，并绑定其原始系统测量与 DPI；重建和再次打开复用有效校准，真实可用区域、窗口大小或系统 DPI 改变时失效。配置事件仅在主题变化或目标密度明显变化时重建，自动重建请求统一去重并记录 `UI recreate:` 原因。应用未增加隐藏系统栏的操作，车辆读取、授权、历史和 3D 几何不变。
- 新增 5 项 JVM 回归，覆盖连续打开、零边距、非零边距、缓存失效、配置抖动和无效布局；旧实现的两条收敛回归失败，修复后当前工作区 470 项单元测试、release 构建、lintRelease 通过（0 错误、12 项既有警告）。本地证据保存在忽略目录 `out/second-open-investigation/`；不将模拟尺寸或虚拟机数据作为 E02 实车证据。
- P145 Android 9 本地固件 VM 覆盖安装后连续打开 5 次（包含回桌面与返回关闭），首次从 115 dpi 校准至 107 dpi，仅 1 次自动重建，随后稳定；日/夜各 19 张页面与弹窗巡检通过并逐张检查。该 VM 无输入法，键盘遮挡未获验证；尚未在 E02 实车复现或验收。VM 原有包为 1.9.12 / 39，验证采用同包号 `1.9.12-reopen-check` 临时构建，结束后以 `install -r` 恢复原应用和测试 APK、逐包 SHA-256 回读一致，并恢复日间/示意图；没有关闭原先已运行的 VM。工作区另有并行修改，验证绑定本次 APK 和启动修复源码哈希，不代表其他后续修改通过本次 UI 检查。

## 2026-12-03 · 1.9.11 / 38：修复 3D 示意图 SOC 趋势标题重叠

- 实车反馈 3D 电池包卡片右上角 SOC 趋势图在充电状态下左侧 `SOC · 本次充电` 与右侧 `+XX.X % · X 小时 X 分钟` 重叠。原区域宽度仅 `189` 设计单位（`SPARK_L = 185`..`SPARK_R = 374`），且中文标题沿用 `MONO` 字体进一步拉宽了 `·` 间距。
- `SocTrend` 拆出独立 `change` 与 `duration` 字段并保留 `delta` 兼容，新增纯 Java 排版器 `SocTrend.HeaderLayout`：驻车 `24 小时` / `1 小时` 维持单行对齐；充电 / 行驶自动将时长折到右侧第二行并同步微调 `plotTop` 与目标 SOC 标签避让；极端超长文案自动堆叠并按可用宽度缩放字号。`PackSchematicView` 同步将 `HERO_R` 由 `390` 微调至 `414`（零边距下仍距 3D 包体 `> 44` 单位），中文标题改为 `NORMAL` 字体。3D 包体几何、温感锚点、能量流路径及只读边界均不变。
- 本地验证执行 `:battery:testDebugUnitTest :battery:assembleRelease :battery:lintRelease :battery:assembleReleaseAndroidTest`（461 项 JVM 测试全部通过，`lintRelease` 0 错误），并在 P145（1920×1080，Android 9）固件虚拟机完成 5 组充电/行程实字体离屏渲染及日/夜间 38 张页面巡检，恢复原日间模式后关闭 P145 虚拟机；未实车验证。
- 用户授权递增版本至 `1.9.11`（`versionCode 38`，包名 `com.catfish.battery`，`minSdk 28`，正式签名 `9ba0cfc4…e7d2`），提交推送 `main` 与 `v1.9.11` 标签，由 GitHub Actions 自动编译签名发布至 GitHub Releases 与 EVCC 商店，实际结果以 CI 流水线为准。

## 2026-12-03 · 1.9.10 / 37：统一界面与原生 CAN 回退

- 用户授权在 main 汇总全部工作区修改、从正式 1.9.9 递增 0.0.1 并上线 EVCC 应用商店。数据层先独立提交 `bc2e72c`；本发布整合导航、布局、日夜顶栏、设置图标、P145 原生 CAN 与通用失效保护。发布前将 E245 共享接收范围限定为原先已读的能量、SOH、SOC 窗口、历史包温及里程 9 项，避免对仅识别车型扩大未验证标量覆盖。
- 最终工作区执行 `:battery:testDebugUnitTest :battery:assembleRelease :battery:lintRelease`：459 项 JVM 测试全部通过，release 构建成功，lint 0 错误（12 项提示）。构建输入哈希与待提交代码核对一致；原生 CAN 源码修改未触及车端写入、UDS 白名单或应用历史。
- P145（Android 9）、E245 N5（Android 11）和 E371-A2（Android 12）分别完成日夜界面巡检，恢复临时主题并按顺序关闭任务虚拟机。P145/E245 的界面证据来自同一套 UI 源码的较早包，E371 来自合并包；最终 CAN 范围收窄后执行全量代码验证，未冒充最终 CI APK 的实车验收。界面报告留在忽略目录 `out/ui-layout/`。
- 应用版本 1.9.10、versionCode 37、包名 `com.catfish.battery`、minSdk 28，正式签名保持 `9ba0cfc4…e7d2`。源码和发布标签推送后由既有 GitHub Actions 编译、签名、生成校验文件并上传 EVCC 商店，实际发布成功以 CI 与商店回读为准。

## 2026-12-03 · 独立原生 CAN 回退与 P145 同车型负载复核（纳入 1.9.10）

- 两份同固件 P145 诊断的 CAN 均为 9,238 项，全部身份一致；应用使用的 59 项原有引用均存在，同样两项驱动电机字段 NO_DATA。热管理的有效零值与另一组空调功率信号分开处理，未将 ElecMot2 或低口径功率自动冒充缺失的完整负载。完整比较与自动适配边界见[专项记录](docs/findings/2026-12-03-native-can-and-p145-loads.md)。
- P145 增加固件限定的 61 项独立原生定义，逐项对该固件两套原厂目录核验一致；两个独立空调功率信号同时补入其 EVCC 映射。新固件未经核实不启动原生解码，现有 E245 常量与 L6 独立表保持各自范围。
- E245 系列、L6、P145 统一实时 CAN 接收，EVCC 未安装/未授权/未开启开放 API 时也能独立尝试连接；仅 CAN 可用也计入在线。生产者时间戳、3.5 秒过期、重复/过旧报文拒绝、缺项/断线清值、同路由车型切换与关闭后的晚到结果一并处理。能量与 SOH 历史复用该连接，历史文件与持久规格观察保留。
- 本次单独源码副本的 456 项 JVM 测试、release 构建及 lint 全部通过；两套 P145 DBC 各 61 项原生定义零差异。没有装实车、修改 EVCC 授权或进行新的 VM/UI 验收，不声称所有车型原生连接已获实车验证。按用户既有授权在 main 独立提交推送，界面任务继续保留在工作区。

## 2026-12-02 · L6 CAN 目录差异、原生回退与全表审查（纳入 1.9.10）

- 实车原厂进程与 EVCC 都选用 AC 目录，5538 个唯一引用与新导出全部对应；旧导出 12448 项与 E2 对应。共有 5441 项中 11 项解码定义不同，不能因数量少而直接换成较大的目录。原 55 项应用引用中 5 项缺失，当前 APVP 也没有；完整核对见[专项记录](docs/findings/2026-12-02-l6-native-can.md)。
- 原生 CAN 原先在 L6 能力判断阶段被禁用，未进入连接。新增独立的 52 项 L6 定义，仅在已核实的产品和固件启动；EVCC 优先、逐属性回退，缺帧/断线/超时清值，车型切换和关闭后的迟到结果隔离。E245 解码常量、裸 P145 能力和只读 UDS 策略保持原边界。
- `ClimaPwrCns`、`HvBattClimaPwr` 作为独立原厂功率读数进入数据页和连接诊断。驻车手动空调操作有只读采样，但完整高压功率口径未证实，不映射为原来的热管理拆分、不补零、不推算电机功率。
- 新增跨车型离线目录审查工具，检查完整目录与导出的身份、解码差异、缺项、重复冲突及代码内定义。AC 中未使用的重复认证字段明确报告冲突；原生 52 项逐项一致。适配指南要求按实际目录和全部已用属性验收，不仅检查截图。
- JVM、构建、lint 与实车采样分别记录，见专项记录。新 APK 尚未装车；不将 ADB 订阅可达等同于应用 UID 的原生回退、行驶/充电或休眠重连已验证。本次按用户要求仅单独提交推送源码，不发布 APK。

## 2026-12-02 · 全车型共用布局调整（纳入 1.9.10）

- 原「状态」拆成顶部「示意图」「单体」两个入口，保留原始包体、传感器锚点和能量流几何。兼容旧 `page=status` / `view=cells` 启动参数，并保留原视图偏好；页面仍按车辆能力显示，不添加车型专属布局判断。
- 移除独立「电池包」标题栏和内容区切换条。数据状态提示紧跟应用标题、左对齐并放大；所有页面使用同一新鲜度状态，后台读取快照，停滞读数继续变淡。
- 按最终确认移除单体与温感采集数量徽标。色标与下方单体、温度、容量卡片使用相同列宽；容量未知时保留图例列的占位，避免温度色标向右错位。
- 依据实际可用宽高扩展示意图面板：宽窗口展开左右信息，较高窗口将顶部信息贴近上沿、底部卡片贴近下沿，温感组和负载行利用剩余高度。中心 3D 包体和传感器物理锚点保持等比；绘制连线、流动粒子和点击区域使用同一布局坐标，不按车型硬编码。
- E371 A2 的 Flyme 状态栏会透出窗口背景，单独设置 `statusBarColor` 仍会留下黑条，白天深色图标随之不可见。Activity 同步设置整窗背景为当前日夜的页面底色，使状态栏与页面连续；保留系统图标、原有边距和底部车控栏，不启用隐藏系统栏的全屏模式。
- 设置左侧七个入口统一使用 Lucide 圆角线性矢量图标，替代字体和系统表情；图形尺寸、线宽、底板一致，选中项使用主题强调色，日夜模式分别适配。图标固定上游提交，完整许可证随 APK 分发。
- 本地固件 VM 按用户要求逐台启动可见窗口，当前一台完成检查、恢复设置并关闭后才启动下一台。测试使用覆盖安装，保留应用历史、设置和 EVCC 授权，不停止其他任务的虚拟机。
- UI 巡检增加顶栏状态、两个入口和色标列对齐检查；截图前检查窗口焦点，并从当前显示读取截图，避免仅凭控件树通过就判定画面有效。

## Standalone repository

Extract only the `:battery` module from the finalized working tree of
`GeelyCustomProfiles-catfish-battery` (branch `catfish/battery`, based on
`2c5af5f` plus the 1.2 presentation changes). CF's source and its history stay
in the original repository. This repository has its own small Gradle root
and no dependency on `:app` or `:split`.

## Preserve behavior and the original 3D pack

Keep the original 3D Schematic, sensor placement, energy-flow paths, Cells
view and telemetry. Presentation is isolated in `BatteryWindowStyle`.
Size the original SVG by both available axes without distortion; keep top
tabs and the vehicle's system bars/climate dock visible. Recreate native
chrome on day/night changes while preserving the selected page.

## Native pages instead of the WebView (2026-11-18)

The owner asked for every page as native Android views (backlog: "Make every
page native"). `BatteryActivity` keeps the native top tab bar and now hosts
`StatusPage`, `ChargingPage`, `HistoryPage` and `SettingsPage` directly; there
is no WebView, no in-app HTTP interception and no `CFBattery` JS bridge (pages
call `BatteryDataHub` themselves). The look follows the approved WebView
window sizes (`BatteryWindowStyle.css()`, 1 CSS px = 1 dp at the car's
density 160) and Midnight Champagne at night.

- Status: `PackSchematicView` draws the same 1180x470 3D pack, anchors and
  flow paths on a Canvas, scaled by both axes without distortion;
  `FlowOverlayView` sits exactly over it in the same FrameLayout. The
  Schematic/Cells switch stays (choice kept in preferences); the Cells view
  (`CellsView`/`CellsModel`) keeps the 118 cell + 12 sensor tiles, bands and
  ▼/▲ markers. The SOH badge left the Pack header; SOH is shown in the HV PACK
  block.
- Polling: Status reads `BatteryDataHub.dataJson()` once a second on a
  background thread while shown and resumed; Charging/History refresh every
  30 s and Settings on show, the WebView rates. Day/night still recreates the
  activity and the selected page survives it.
- `BatteryWebPages`/`BatteryWindowStyle` stay only as the porting reference
  until integration removes them; HTML-based tests and tools are replaced then.

## Data and privileges

Catfish Battery owns its history independently of CF; no old CF history is
migrated. Vehicle telemetry is read-only over localhost VHAL/APVP gRPC.
There is no CF root bridge, so the car_service range probe is not available.
Firmware 1.3 APVP reply IDs may shift; match by signal name and normalize
to the requested ID.

## Release identity and signing

Publish the exact 1.2 APK installed and verified on the car as the v1.2
release asset, with its SHA-256 checksum. A fresh rebuild is not assumed
byte-identical until checked. Signing keys and APK files are not tracked.
The shipped signer is the developer's existing Android Debug certificate;
a different machine's default debug key cannot update that installation.
Do not resolve signer mismatches by uninstalling or clearing data.

- Totals reset: manual "Reset now" and an optional monthly / every-N-months
  schedule clear only Used/Charged/Regen totals, never charge history or
  settings. A schedule change records `resetAnchor`, so totals counted before
  it are not wiped by an overdue date. A missed reset (head unit asleep) runs
  once on wake, dated the last due day. Day 31 means the month's last day.

- BECM SOH read (2026-11-18, approved by the user): when the app opens, at
  most once per local calendar day and only in Park, the app reads the BECM's
  own SOH (UDS 22 49 6D) through Dxapp's VehicleDiagIF middleware. This lifts
  the earlier "no automatic diagnostic requests" rule for this one read only.
  Guard: GEAR_SELECTION and CURRENT_GEAR re-read every 100 ms, abort when a
  fresh read is not Park; skip when the channel is busy; one request; always
  release the channel. The page shows a spinner during the read. BECM rows
  (0.01 % steps) are shown with two decimals; canspi HvBattEgyCdn (0.5 %
  steps) with one, and only fills in when no BECM read is under a day old.

- Public charger prices (2026-11-18): Settings lists public network prices for
  the chosen currency (THB, USD, EUR, CNY so far) from
  `battery/src/main/assets/charger-prices.json`. The app fetches the same file
  from GitHub `main` once per run and keeps it; the bundled copy is the offline
  fallback. Every price carries its source, URL and date. "+ Add" only fills a
  new charger row; nothing is saved until the driver taps Save. The cost to
  80 % uses the car's live SOC and remaining pack energy and is hidden when
  either is missing; no figures are made up.

- Settings layout (2026-11-18): one summary card per section on the left
  (Region, Preferences, Chargers & prices, Totals & reset, Update, About), each
  showing its current values; the open section is on the right. Region picks
  the currency (no separate Currency row) and with it the peak hours and the
  public charger price list from `charger-prices.json`. Update reads the last 5
  releases from the GitHub API (read-only, once per run or on Check now) and
  shows the changelog; it never downloads or installs anything. About shows the
  build time and commit from BuildConfig and a Ko-fi QR code.

- Cell lift motion (2026-11-18, owner picked an HTML
  mockup, kept out of git): on the schematic, green cells stay flat,
  a cell above the pack median springs up with a small overshoot (warn: by its
  deviation, danger: full height and a gentle bob), a cell below it sinks a
  little, and band colours blend instead of switching. `CellMotion` owns the
  physics; geometry, sensor anchors and flow paths are unchanged. The view only
  redraws per frame while cells move or a danger cell bobs, and snaps when the
  system turns animations off.
  The Cells grid uses the same CellMotion (owner's pick: mix of mockups 1, 3
  and 4): a high cell lifts as a raised key with a 3D edge and shadow, red adds
  a glow, a low cell sinks, value colours blend, and a reading that changes any
  cell sends one small wave across the grid from the most deviating cell (no
  wave when nothing changed, so a 1 Hz refresh does not keep the grid moving).

## Schematic layout 2026-11-19 (owner's mockup 7 + swipe card)
- HV pack card with the SOC graph moves to the top-left (-92..390 × 6..127); the sensor legend sits under it in four
  groups (BMS SYSTEM, HV BUS, COOLANT, DC CHARGE), each with a bar beside its rows. Port order on the BMS face, top
  first: coolant out, coolant in, DC+, DC−. Pack tags hang straight 38 units above (P1, P4) or below (P2, P3, air).
- Right column shares x 884: a swipe card (Range & energy / Pack power / Extremes, dots underneath), Loads
  (120..340), and the 12 V battery; DC-DC sits under the pack. Wires were shortened to the new card edges.
- Pack painted as "glass": translucent cells with a rim, tray and BMS edged like the cards, soft floor reflection.
  The pack geometry, 12 sensor anchors and the four energy-flow paths' meaning are unchanged; no FRONT label.
- Design-review fixes: one card title style (bold 18 + state pill), Loads card always titled "Loads", Regen is green
  only when real regen was recorded, header counters read "n/118 cells" and "n/12 sensors".
- Swipe card values: RANGE_REMAINING (rangeKm), HvBattEgyAvlDcha1 (energyWh), V × I pack power, highest cell with its
  number, hottest/coolest sensor. Missing readings show "--". No trip Wh/km yet: the app does not compute it.

## Range, highest cell and Health trend source (2026-11-19)
- Range: RANGE_REMAINING through CarPropertyManager (reflection, read only) every 20 s; adds the runtime permission
  android.car.permission.CAR_ENERGY, asked once from BatteryActivity. The gRPC stream never pushes it.
- Highest cell: the BMS's own HvBattVoltMaxSerlNr + CellUMax (APVP), not the first of several equal samples.
  CellUMax/CellUMin also fill cellMaxV/cellMinV, which the VHAL cache never carried on this car.
- Health: the trend, the day counter and the rates use BECM readings only when there are any (canspi stays in the
  table). Mixing 0.5 % canspi steps with 0.01 % BECM reads produced a fake -16 %/year. The counter now counts
  calendar days with a reading instead of elapsed whole days.

## License (2026-11-19)
- Apache License 2.0 for the code Antony-12s wrote (owner's choice: free use, required credit through NOTICE).
- VehiclePropertyObserver.java, VehiclePropertyManager.java and vhal.proto derive from Geely Custom Profiles, which
  has no license; they are listed in NOTICE as not covered. Rewriting them from scratch would let the whole repository
  carry the license.

## In-app install (2026-11-19)
- Settings > Update gets an Install button (owner request). It downloads the release APK from this repository's
  release downloads only, checks it against the release's .sha256 and against this app's own signer, package name and
  a newer versionCode, then installs it as the shell user over the head unit's loopback adbd (LoopbackAdb,
  written from the public ADB protocol docs; HUD Cluster's AdbShell derives from Custom Profiles' unlicensed
  LoopbackAdbClient, so it is not reused). Firmware 1.3's package verifier rejects shell installs, so the install script turns
  verifier_verify_adb_installs off for its own install and an EXIT trap restores it (HUD Cluster's VERIFIER_OFF).
  `pm install -r` keeps settings and history; the script runs detached and reopens the app.

## Clean VHAL stream (2026-11-19)
- VehiclePropertyObserver, VehiclePropertyManager and vhal.proto (from Geely Custom Profiles, unlicensed) are
  replaced by VhalStream: raw gRPC byte calls decoded with ApvpBatteryStream's own field reader, no generated
  protobuf code. Only StartPropertyValuesStream and SendAllPropertyValuesToStream exist; the set-property call is not
  referenced at all. The protobuf plugin and the protobuf-lite / grpc-protobuf-lite / annotations dependencies are
  gone (APK 7.0 -> 6.3 MB). The whole repository is now Apache 2.0.

## Platform check, read-only policy and event-driven Park guard (2026-11-19)
- The vehicle is identified by the platform code in Build.PRODUCT / ro.build.product (e245 EX5, p145 EX5 EM-i,
  e22 or p22 EX2), not by the model name or the APVP folder name (this e245 ships its APVP table as p145_j1).
- UdsPolicy is the single gate for UDS: only 22 49 6D to the BECM (0x1635); originally e245 only, now any platform (below). ReadOnlyPolicyTest fails the
  build if any other source sends UDS or names a vehicle-property write.
- The BECM read's Park guard listens to GEAR_SELECTION and CURRENT_GEAR events instead of polling. Leaving Park, an
  unknown value or an error event voids the read for good (generation token); the whole read has a 15 s budget.
- One shared CarPropertyManager per process (CarProps); the old per-supplier code created a new Car after every
  failed read.
- In-app updates keep the loopback-adb path. The head unit's package verifier (com.ecarx.xsfinstallverifier) only
  allows Geely-signed packages or the installers com.appmarket.automotive and com.faa.galaxy.appstore in its
  production environment, so a PackageInstaller session from this app would be rejected. Verified on the car:
  reinstalling the same 1.6.1 APK with the verifier on failed with INSTALL_FAILED_VERIFICATION_FAILURE
  (reason installer_not_whitelist) and the car showed "installation blocked, App Store only".

## CLI Park guard over the VHAL gRPC stream; live-only VHAL cache (2026-11-19)
- The VHAL gRPC stream (localhost:40004) does carry GEAR_SELECTION and CURRENT_GEAR (verified on the car), so the
  command-line ReadBecmDid / ScanDids guard now subscribes to it instead of running `cmd car_service` in a loop.
  It is a minimal hand-written HTTP/2 + protobuf client (stream and send-all calls only, same session id on both),
  so the tool stays one dex file. android.car is not usable there: the shell user lacks CAR_POWERTRAIN.
- VhalStream's int / float caches drop a value the car marks unavailable and clear on disconnect, so the app never
  shows a stale reading as live. APVP values were already cleared on disconnect.

## Navy Cyan night theme (2026-11-19)
- Replaces Midnight Champagne at night (owner's pick of 5, after feedback that yellow on black was too much and white
  text blended into the gold). Navy background #071019, cards #0D1A26, text #E3EEF7, muted #86A0B5, accent cyan
  #4CC9F0 with dark #04202B text on it; status good #85DAA4, warn #F2B86D, danger berry #FFA5C8 (no red).
- The accent is only for taps (tabs, selected buttons) and energy that flows (V x A line, load bars, charts).
  Headings, kickers, the sensor legend and its leader lines use the muted colour.
- Cells on the schematic at night: jade #42CB80, amber #EB9A04, berry #FA7FB3. The B+ bus stays red: it marks
  polarity, not a warning. The day theme is unchanged.

## BECM SOH read on any platform (2026-11-21)
- UdsPolicy no longer checks the platform: the BECM SOH read (22 49 6D to 0x1635) may run on the EX5 EM-i, EX2 or an
  unrecognised build. It is still the only UDS request, still Park-guarded and once a day. Verified on the EX5 only;
  elsewhere a BECM that does not know the DID answers 7F 22 31 (or times out) and SOH stays on canspi. A missing
  Dxapp.apk fails at class loading before anything is sent.
- EX5 EM-i (p145): the 2.2 OTA (ro.build.product antora1000_p145_eu, 24.07.01.263020.263924) lists all 45 of the app's
  APVP names, including the PA_HvBattCellTinfo_Res struct, so name resolution covers it; most built-in ids are 1-2 off
  there. Trimmed table: battery/src/test/resources/apvp/signal_config_263924_p145_trimmed.json. Its pack layout (cell
  and sensor counts) is not in the firmware and stays unknown until a live car is read. No EX2 firmware has been seen.

## Galaxy E5, Chinese UI and pack polish (2026-12-01, 1.7.0)
- Galaxy E5 (银河 E5) is model `E245` (VHAL INFO_MODEL 999722); the overseas EX5 shares Build.PRODUCT antora1000_e245 and
  reports Build.MODEL "Geely EX5". `E245-A1` and `E06_E245-A2-LITE` are other cars and stay generic (owner). The header
  shows the car's name and pack ("银河 E5 · 530 km"), never only the code. `VehicleProfile` holds models and packs; add a
  row there for another car. Settings > Vehicle & language can pin the model or pack; automatic is the default.
- Packs from the EVCC server logs (read-only, 130 Galaxy E5 logs from 30 cars, 2026-09..11; no VIN kept): 116 cells /
  133.5 Ah (440 km, 49.52 kWh), 118 / 162.5 Ah (530 km, 60.22 kWh), 134 / 162.5 Ah (610 km; 68.39 kWh is scaled from
  the 118-cell pack, not a published figure); 12 temperature sensors each. Detected from the cell struct's frame count.
- Cell struct fix (also EX5): PA_HvBattCellUIInfo_Res records are {valid, frame, frames = cells + 3, number, mV}. Frame 0
  carries the cell count, 1 the highest cell, 2 the lowest, 3.. the cells (number = frame - 2). Until 1.6.6 the frame was
  taken as the cell number, so cells 1-2 showed the max/min records, every cell was shifted by two and the last two were
  never shown. Checked on 468 records from both cars' logs.
- The Galaxy E5 ships its APVP table as libapvp/apvp_signal_config.json (root), not signal_config.json; without it the
  app fell back to EX5 ids, which are all different on this firmware (HvBattUDc 308282763 vs 308282803).
- Galaxy E5 keeps EV_BATTERY_LEVEL at 0.0: a zero pack energy with SOC above 1 % is "not reported". Energy left is then
  SOC x the detected pack's usable energy, shown with "≈" and the note "按 SOC 与电池包估算"; charges logged without the
  car's energy use the pack's Wh per SOC % (550 Wh measured on the 60.22 kWh pack, the same 91.3 % share for others).
- Chinese UI: `I18n.t("English")` looks the text up in `I18nStrings`; the language is saved in app prefs (Chinese when
  never set) and Android resources follow it through attachBaseContext. Pure-Java models stay testable in English.
  I18nStringsTest fails the build for a translated literal without Chinese. Night kickers keep normal spacing in Chinese.
  Unsaved settings default to CNY on the Galaxy E5 (THB elsewhere); saved settings are not changed.
- Pack polish (owner pointed at EnergyFlow 1.3.61's look, no layout change): a chamfered lit rim on the tray (cyan at
  night, steel by day), a neon outline and a glass sheen on each module top, a soft day backdrop. Geometry, the 12 sensor
  anchors, the flow paths and the Cells switch are unchanged; modules split the cells 30/30/29/29 (118), 29 x 4 (116),
  34/34/33/33 (134). Positions stay illustrative.
- `am start ... -e page <status|charging|history|health|settings> -e view <schematic|cells|simple|expert>` opens a tab; the emulator
  sweep uses it where shell taps do not reach the VM.

## No in-app update (2026-12-01, 1.7.1)
- Owner request: Settings > Update is gone, with UpdateCheck, UpdateInstaller and LoopbackAdb. The app no longer reads
  the original author's GitHub releases and has no install path of its own; updates go through `adb install -r` as in
  the README. The charger price list (`charger-prices.json`) is still fetched read-only when online.

## Pack drawing redesign (2026-12-01, 1.7.2)
- Owner found the slab-and-stripe pack plain and asked for EnergyFlow's battery look. Same iso projection, tray plan,
  module footprints, sensor anchors, bus bars and wires; new artwork: a chamfered tray with a recessed well and latches,
  a chamfered casing per module with a lit rim, and each cell a flat chamfered tile in a grid
  (SchematicGeometry.tiles: 4 rows per module for 28-34 cells, rows back to front, cells left to right).
- Night: dark tiles lit by their band colour with a neon edge and halo. Day: frosted mint tiles on a teal well.
  Warn and danger tiles fill brighter; lift, colours and touch targets work as before (tile tops stay at z 44).

## Pack read live, not chosen (2026-12-01, 1.7.3)
- Owner: within one model code the version should not matter; adapt to what the car reports. The pack is now taken
  from the BMS alone: cell count (cell struct frame 0), capacity (HvBattCap), sensors (highest multiplex number) and
  energy = cells x Ah x 3.2 V (LFP nominal), or the published kWh for a pack already in the table. Settings shows the
  pack read-only; the manual pack choice is gone (a pin could only contradict the BMS). A new pack on any model needs
  no code.
- EVCC fleet logs (read only, 2026-12-01): on every Galaxy E5 session (116 / 118 / 134 cells) HvBattEgyAvlDcha1 and
  EV_BATTERY_LEVEL are 0, so the energy left stays an SOC estimate there; on the EX5 both carry the real Wh and are
  used as before. INFO_EV_BATTERY_CAPACITY is HvBattCap x the live pack voltage (moves with SOC), not a rating. No
  property carries the rated range; "440 / 530 / 610 km" is only a name from the table (CarConfig 566 reads 39 / 40 /
  45 on the three packs but is undocumented, so it is not used).

## Everything about the pack from the car (2026-12-01, 1.7.4)
- Owner: read the pack values from the car instead of keeping them in the code. The known-pack table is gone:
  cells (cell struct), Ah (HvBattCap), temperature sensors (HvBattCellTNr, else the highest multiplex number) and
  the rated range (DstEstimdToEmptyForTarSoc1 while ShowTypOfDTESet = 1, kept in app prefs) all come from the car.
  Energy = cells x Ah x 3.2 V (LFP nominal): 49.55 kWh for 116 x 133.5 Ah against the 49.52 published for the 440 km
  Galaxy E5. Only Ah is reported, so a kWh figure needs some voltage; the BMS publishes no nominal voltage.
- Energy left: the Galaxy E5 reports none (HvBattEgyAvlDcha1 and EV_BATTERY_LEVEL read 0 on the car, 2026-12-01, and
  in every fleet log). Estimated as nominal energy x BMS SOC x 0.905: on the EX5, which reports it, the ratio read
  0.86-0.94 (median 0.905) over 28 fleet readings of the 118-cell pack, so the estimate is good to about 5 %.
- Range card: RANGE_REMAINING under the car's own display mode, tagged with that mode (ShowTypOfDTESet: rated /
  dynamic) and the full-charge range under it (DstEstimdToEmptyForTarSoc1). Verified on the car: dynamic 390 km,
  rated 440 km at 60 %; DstEstimdToEmptyForDrvgElecPred (269 km) is the rated-condition remaining range in both modes.
  The energy centre keeps its own display setting; RANGE_REMAINING follows it.
- ShowTypOfDTESet is a control signal the APVP stream never pushes (subscribed, no value in 60 s on the car), so it
  is read with the read-only TransferServer/readSignal (id and name; by id alone the car answers NOT_FOUND) on connect
  and every 30 s. Checked on the car: the card read "动态 · 满电 390 km", then "标称 · 满电 440 km" and the header
  "银河 E5 · 440 km" once the mode was set to rated for 40 s (a test write, set back to dynamic afterwards).
- Thresholds stay in the code (cell spread 2 / 8 mV, sensors 35 / 42 C, power bar 140 / 180 kW): the car only sends
  flags (HvBattLowSOCIndcn, BattFltStsPrim, DischrgPwrExceedWarn, HvBattLimnIndcn), no numeric limits.
- Removed: the pack table, the manual pack choice, BatteryLogger.WH_PER_SOC and EXPECTED_CELL_COUNT /
  EXPECTED_CELL_TEMP_COUNT (sensor numbers up to 24 are accepted now).

## Energy from the BMS over CAN (2026-12-01, 1.7.5)
- The Galaxy E5's BECM does send its energy on PropulsionCAN; the head unit just does not map it to APVP / VHAL
  (both read 0). From the canspi snapshot (subscribe-only MQTT, as SohRecorder already did for SOH), decoded with the
  car's own DBC (gee.json, E245 v1.0.3), on the car: 0x286 HvBattEgyAvlDcha1 26,220 Wh, 0x298 HvBattEgyAvlChrg1
  16,980 Wh, 0x293 HvBattEgyCdn 95.5 % (SOH), HvBattSocLimMax/Min 100 / 3 %, Hi/Lo 95 / 10 %, at BMS SOC 60.85 %.
  26,220 / (26,220 + 16,980) = 60.7 % matches the SOC: the sum is the BMS's present usable window.
- PackEnergy polls it every 30 s (own MQTT client id "catfish-battery-egy", so the SOH read's session is never taken
  over). Energy left = HvBattEgyAvlDcha1 ("BMS 实时值"); else the car's EV_BATTERY_LEVEL (EX5); else the last window
  seen x SOC ("≈"). Wh per SOC % for charge logs = window / 100. The 0.905 factor is gone.
- 3.2 V stays, for the "nominal" figure only: the BMS publishes Ah but no nominal voltage, and the window cannot give
  one (43,200 / (116 x 133.5 x 0.955) = 2.92 V per cell, below any LFP voltage: the window is conservative, with the
  reserve and the 14 C temperature taken off). 116 x 133.5 x 3.2 = 49.55 kWh against the 49.52 published.
- Ageing: shown as the BMS reports it, SOH (0x293) and the window, which already includes it. The window is logged
  once per park (usable.csv) and charted on the Health page: a finer capacity trend than SOH's 0.5 % steps.
- BECM DID 496D cannot be read on the Galaxy E5 (no com.geely.udsmiddleware.VehicleDiagIF on this firmware); the SOH
  there is the canspi HvBattEgyCdn, which matched the DID on the EX5 (96.5 % against 96.44 %).
- usable.csv takes one row per park and at most one per 6 h (an app restart in the same park adds none); the Health
  chart draws a trend only once the rows span 30 days, like the SOH charts. Checked on the car 2026-12-01: range card
  "26.1 kWh · BMS 实时值", Settings "可用电量 43.2 kWh · SOH 95.5 %", Health "可用 43.2 kWh（BMS）".

## Health page wording per car (2026-12-01, 1.7.6)
- VehicleProfile.becmSohReadable(): false on the Galaxy E5 (no VehicleDiagIF on its firmware). There the page says
  the SOH comes from the BMS over CAN in Park, the header has no "tap to read now", and the app no longer tries the
  BECM read (it failed with ClassNotFoundException on every open). Sources read "BECM 诊断" / "CAN 总线" instead of
  "BECM" / "canspi", and table dates follow the language ("12月1日 00:42").

## Cluster SOC, honest DC-DC power, Data page, pack polish (2026-12-01, 1.8.2)
- The big SOC is the cluster's: the BMS SOC (HvBattSoc) inside the BMS's window, (SOC - HvBattSocLimMin) /
  (HvBattSocLimMax - HvBattSocLimMin) from CAN 0x293 (3 / 100 % on the Galaxy E5). It matched the cluster on 110 of 111
  EVCC fleet logs (one off by 1 %, read mid-change) and on the car (BMS 97.9 % = cluster 98 %). The window is kept in
  prefs, as the frame is not forwarded in every state; without it the car's whole-number TYPE_EV_BATTERY_PERCENTAGE
  is shown. The BMS SOC is still what the logger, ledger and charts use, and it is shown next to the title.
- DC-DC card: each side as volts x amps (HV: pack voltage x IDcDcActHiSide; 12 V: VehBattUSysU x IDcDcActLoSide).
  Before, the 12 V line showed the ZCU's HvConvPwrAct, which sits at the HV side (fleet: 29.8 A x 13.6 V = 405 W out,
  1.3 A x 376 V = 489 W in, HvConvPwrAct 460 W). 100-600 W is the normal 12 V load (ECUs, pumps, fans, blower, lights).
- 12 V SOC is BattSocRaw from the ZCU's battery sensor: it varies across the fleet (70-99.6 %), so it is a real
  reading; with the DC-DC holding 13.7 V it sits near 100 %.
- PropulsionCAN frames (0x286 / 0x298 / 0x14b ...) are not in the canspi snapshot in every car state (missing at
  14:05 on 2026-12-01 at 97.9 %); the app keeps the last window and SOC window and marks estimates.
- Data page (tab between Health and Settings): every value with its source signal and how it is worked out (DataSheet,
  the same JSON the other pages use); "Export table" writes it plus all cell voltages and sensor temperatures as CSV
  (UTF-8 with BOM) to Download/CatfishBattery through MediaStore, no storage permission.
- Pack polish: the BMS block is a chamfered housing with a brushed lid, a finned inset, a connector plate behind the
  ports and a status light (anchors unchanged); the flow dots are comets with fading tails at one speed on every wire,
  over a faint wire glow; the HV pack card lost its box, which ran 8 units inside the panel border and never lined up.
- Sensor legend moved down (headers 178 / 232 / 312 / 392, rows 26 apart, 32 between groups): with the HV pack card box
  gone it sat tight under the figures (owner).
- Any pack: the drawing tiles every cell count from 8 to MAX_CELLS (200) without overlap (PackAdaptsTest sweeps all of
  them), the Cells view splits them the same way, and its sensor row follows HvBattCellTNr. The twelve anchors carry
  the places of the 12-sensor packs (EX5, Galaxy E5); with another count they read S1..S12 and the place groups hide,
  rather than name a sensor wrongly.
- Gear, speed and odometer on the Galaxy E5: its VHAL stream never sends GEAR_SELECTION, PERF_VEHICLE_SPEED or
  PERF_ODOMETER (car_service has them: 4, 0.0, 49316), so the Energy page's ledger saw no gear and logged no trip on
  the car. CarSignals now falls back to CarPropertyManager GEAR_SELECTION (CAR_POWERTRAIN, granted), APVP VehSpdLgtA
  (m/s; equal to PERF_VEHICLE_SPEED in the fleet logs) and CAN 0x160 BkpOfDstTrvld on ZCU_CANFD1 (canspi bus 0,
  49316 km = PERF_ODOMETER). The canspi poll runs every 15 s while moving, every 60 s parked.

## Capacity strip, compact DC-DC / 12 V, range card without the energy left (2026-12-01, 1.8.3)
- Owner: show nominal, usable and remaining capacity together, compress DC-DC and 12 V, no repeated figures.
- The facts strip's third group is now Capacity (it was used / charged / regen / cost since reset, which the Charging
  page's range tiles, the Data page and Settings > Totals & reset keep; the Status header's Reset totals button went
  with it): nominal (cells x Ah x 3.2 V), usable (BMS window: energy left + room to full), remaining (BMS energy left,
  else window x SOC "≈"), over one bar on the nominal: left / used / ageing + reserve + cold.
- The range card's right half no longer repeats the energy left: it shows the selected view's full-charge range and
  how far the range now goes into it (rated: the fitted rated range; dynamic: the car's range at its charge target;
  real: usable energy / measured use).
- DC-DC and 12 V cards: 68 units tall (358..426, centred on the wires at 392, flow paths unchanged). DC-DC reads
  "HV 489 W -> 12 V 405 W, 83 % efficient" (currents are on the Data page); 12 V reads voltage, SOC and a small
  battery filled to the SOC.

## EVCC Open API dual channel with per-property fallback & release signing (2026-12-01, 1.9.0)
- Added a strictly read-only EVCC Open API Binder channel (`EvccApiProtocol`, `EvccApiChannel`, `com.kooo.evcc.evccapi.BIND`)
  as the default data channel (`Mode.EVCC`) alongside the built-in native channels (`Mode.NATIVE`, VHAL/APVP/CarPropertyManager/CAN).
- Resolution is per-property with automatic fallback: when EVCC is absent, unauthorized, disconnected, an EVCC source is disabled,
  or an individual property is missing/invalid (e.g. E245 APVP dead-zero `HvBattEgyAvlDcha1 = 0`), only that property falls back to
  the built-in channel while other properties continue using EVCC.
- Added **Settings > Data connection** (`SettingsPage`) showing live EVCC handshake state, active sources, fallback link states
  (VHAL / APVP / CAN), one-tap jump to EVCC authorization, instant mode toggle, and per-property link visibility across all 28 core
  properties; added the "Data channel" row to `DataSheet` / `DataPage`.
- Moved official fork releases onto a dedicated 4096-bit signing key stored strictly outside git (GitHub Repository Secrets via
  `.github/workflows/release.yml`, SHA-256 `9ba0cfc4…e7d2`, verified by `apksigner` before publishing to GitHub Releases and the
  EVCC Store).



## Gear from CURRENT_GEAR, drives no longer cut at red lights (2026-12-01, 1.9.1)
- Owner: the Energy page listed only "too short" trips. On the car, 18:20-18:46 (one drive, 10 s samples without a
  gap) had been written as 9 trips with a 20-80 s park at every stop where the motor current was 0. 1.8.x had kept
  the midday drives whole across 30-70 s stops; 1.9.0 (installed 17:52) read the gear from EVCC.
- Cause: the Galaxy E5 never writes GEAR_SELECTION (0x11400400). car_service reports timestamp 0 and value 4 (Park);
  all 129 E245 EVCC fleet snapshots hold 4, including the 19 taken at up to 113 km/h, while CURRENT_GEAR (0x11400401)
  reads 8 (D) when moving and 4 when parked, and its timestamp follows each shift. EVCC forwards the VHAL value as is
  (it only labels 0x11400400 HVAC_FAN_SPEED); 1.9.0 asked for GEAR_SELECTION first, got the dead Park and never looked
  at CURRENT_GEAR, so the ledger ended the trip whenever the speed dropped to 2 km/h.
- `CarSignals` now takes CURRENT_GEAR first everywhere (EVCC, CarPropertyManager, VHAL stream), GEAR_SELECTION only
  after it, and skips any source that says Park while the car moves (`plausibleGear`). The SOH and usable-energy
  "once per park" records and the trip clock use the same gear, so they re-arm on each park again. The BECM guard
  already needs both gears in Park (CURRENT_GEAR keeps it honest).
- `EnergyLedger`: a stop inside a drive stays in the trip (its energy too) until it lasts `STOP_MS` (3 min); then the
  trip ends at the last moving sample and the stop becomes the park. `EnergyModel.mergeShortStops` joins history
  already cut this way when the ledger loads (gap at most 3 min, odometer running on); trips.csv / parks.csv are not
  rewritten.
- Checked the other VHAL properties the app reads on the car: only EV_BATTERY_LEVEL is also dead (0.0 since boot),
  and both channels already ignore that zero.
- Verified: unit tests, release build, lint; installed on the car (user 11, data kept), where the Energy page now
  shows 18:20-18:46 as one 11 km trip (12.1 kWh/100km) and the Data page reads the gear from EVCC CURRENT_GEAR. Not
  yet seen: a new drive recorded by 1.9.1. No emulator was running for a separate VM pass.

## One release key, local and on GitHub (2026-12-01, 1.9.1)
- The official signer is the dedicated key `catfish_release` (RSA 4096, CN=Catfish Battery, O=suyunkai), certificate
  SHA-256 `9ba0cfc4cc9c1dba3fb9a7d42b02513ebddba6757daeae7667fa70e64ddae7d2`: the signer of the GitHub v1.9.0 asset. It
  lives outside git in `~/.config/catfish-battery/` (keystore + `keystore.env`, mode 0600, with an iCloud copy).
- The four GitHub secrets (`SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`,
  `SIGNING_KEY_PASSWORD`) were rewritten from that local copy, and the repository variable `EXPECTED_SIGNER_SHA256`
  pins the digest the release workflow checks, so CI and local builds sign with the same key.
- `battery/build.gradle` takes the signing values from the environment (CI) and otherwise from
  `~/.config/catfish-battery/keystore.env` (or the file `CATFISH_SIGNING_ENV` names); with neither it falls back to
  the debug keystore for other contributors.
- The owner's car ran a debug-signed build. It moved to the official key in place, data kept, through one APK signed
  with a v3 rotation (debug -> release, `--rotation-min-sdk-version 28`; the car is SDK 30); a plain release build
  then installed over it and the car now trusts only the official signer. Official APKs carry no lineage.

## Precise distance, energy and prices (2026-12-01, 1.9.2)
Owner: replace every worked-out figure that the car gives more precisely, keep the unconfirmed ones as they were.
- Odometer in 0.1 km: CAN `TotDstTrvld` (0x103) / `BkpOfDstTrvldHiResl` (0x3C0), 49316.9 km against 49316 from
  `PERF_ODOMETER` / 0x160 on the owner's car; EVCC's CAN source carries the second. Forwarded only in some car states,
  so the 1 km values stay as fallback. trips.csv keeps the tenth.
- Range achievement: rated km used = SOC drop (0.05 % steps) x the car's own rated km per SOC point (the fitted
  slope of its rated remaining range); the whole-km remaining-range drop only before the fit exists ("≈").
- Pack energy from the power read every second (cached voltage x current, no I/O), not from 10 s samples: on the
  owner's drives 10 s samples put a trip 13-45 % off the BMS. Measured cost on the car: the whole process ~1 % CPU.
- Energy per SOC point measured on drives (Σ net Wh / Σ SOC drop, 40 points) for SOC-based figures: parking drain
  while the head unit sleeps, a charge it sleeps through, data lost mid-drive. The window / 100 (433 Wh) over-stated
  it by ~15 %: the BMS's available energy also climbs as the pack warms. A head-unit-off gap is a charge when the SOC
  rose 1 point; a gap with the odometer moving on (≤ 30 min) keeps the trip going. Totals include the drain and
  charges of the sleeping hours.
- A watched charge counts the energy added up into the pack (17.81 kWh on the owner's DC charge) before the BMS's
  available-energy change (16.98, moved by the warm pack); the loss from typed charger kWh follows.
- Real range: the last 100 km within 30 days, needs 30 km (was 200 km, any age, 50 km).
- TOU: each charger has its off-peak hours (CNY default 23:00-07:00, others the original Thai rule); a charge is
  priced by its time share in each, not by its middle.
- Health: usable-energy rows keep the pack temperature; the trend uses 15-35 °C readings. Nominal energy uses 3.65 V
  per cell once a cell is seen above 3.75 V (NMC), else 3.2 V (LFP).
- Kept as they were (not confirmed): `TotSingleChrgEgy` (display only), `BattChrgnBalDurgDrvgRaw` (0 while parked),
  the cluster's average consumptions (reference only).
- Packs: E245 fleet logs show 116 x 133.5 Ah, 118 x 162.5 Ah and 134 x 162.5 Ah, all with 12 sensors; cells, Ah,
  sensors, window and slope are read live, the drawing adapts (PackAdaptsTest 8-200 cells).
- Verified: unit tests (335), release build, lint; installed on the car (data kept), pages checked. Not yet seen: a
  drive recorded by 1.9.2. The new release key needs EVCC re-authorised once (Settings > Data connection).


## 2026-12-02 · 领克 08 EM-P（DX11）个人测试包

本地适配基线为 `suyunkai/main` 的 `6950c22`（1.9.1 / 28）。后续修改鲶鱼电池时，先比较作者分支自该基线起的相关提交，核对哪些优化适用于领克 08。

- 在车主指定的连接上，ADB 握手返回 `se1000_dx11_slave_car` / `se1000_dx11_slave`。本轮远程 shell 读取超时。信号映射取自已有的 23/25 款 2.5 资料和 2023 款车主车辆留存的充电序列。
- 两份固件表中的同名 APVP 电压、电流及 Ah 属性发生过编号偏移。08 通过 EVCC 按 APVP 名称读取，内置 APVP 按设备自己的 DX11 信号表解析；缺失时保留空值。VHAL 和 CarPropertyManager 的反馈限定全车区域和可用状态。
- 同期 VHAL 数据出现了 137 km 纯电续航、389 km 燃油续航、526 km 合计。另一份导出也复现同一加法关系。剩余电量字段报 150000 Wh，已超过车机报告的约 44 kWh，无法作为可用电量或剩余电量。数值仅用于验证字段，不设为车型常量。
- 本车留存的充电状态从 15 回到 0，充电枪状态从 21 回到 10，期间表显 SOC 从 87.2% 升至 97.9%。用这些状态验证直充记录，按 DX11 的配置判断 APVP 车载充电机或直流充电状态。缺报不会被记作一次正常结束。
- 车主要求整车总里程来自 CAN，显示和保存到 0.1 km。E5 的 `0x160` 是整公里的备份计数，DX11 的两份 VHAL 快照也仅见整公里。08 从 EVCC 的 CAN 来源取已解码物理量，按其单位换算为公里；缺失或歧义时显示缺值。记录的十分位变化及其与本车仪表的一致性待装车试用。
- 未取得本车逐串电压、温感阵列、SOH 或电流方向的充放电对照。08 的示意图以中性轮廓呈现，历史保留原始观测。电耗、回收、健康度推算和 E5 的 CAN / BECM 路径按能力隔离。
- 独立包 `com.catfish.battery.lynk08`（1.9.1-lynk08 / 28）通过 APK v2 签名校验。Debug 与交付变体各通过同一组 348 项单元测试，包括 12345.9 → 12346.1 km 重启后仍记录为 0.2 km、缺少行程端点时保留空值。两个变体的发布级静态检查均为 0 错误、11 条警告。
- Android 11 模拟器已验证独立包与原版共存、七页日夜主题、CAN 属性设置与 CSV 导出。交付包覆盖安装后可从桌面冷启动并保留车型设置，缺少 CAN 来源的实时 CSV 总里程为 `--`。
- 车主随后授权直接安装到领克 08 DX11 实车。首轮远程流式安装曾超时，后改用分步推送与 `pm install -r --user 11` 完成无损覆盖安装。

## 2026-12-02 · 领克 08 EM-P（DX11）实车验证、全量混动/行程遥测与 3D 动画升级

本地 `main` 已对齐 `5ceceb8`（1.9.2 / 29），普通包与独立测试包共用车型识别、只读信号与 UI 实现。

- **车型识别**：在 Android 构建信息之外，通过 `CarPropertyManager` 只读查询或已授权的 EVCC VHAL 读取静态字符串 `INFO_MODEL`（`0x11100102`，全车区域）。旧款领克 08 EM-P 按 `se1000_dx11_slave` 或独立的 `DX11` 平台标记识别；`SiEngine` / `999722` 为多车共享字符串不单独作为旧款 DX11 判据；2026 款 `DX11-A1` 暂不套用旧款协议。
- **实车验证修复（2023 款 DX11，Android 11 / SDK 30，2560×1600，EVCC 3.5.23）**：
  - 实车验证高压电流方向（正值为放电，空载实测 `383.5 V × 0.8 A = 307 W` 输出），恢复 DX11 的 `1180×470` 3D 电池包示意图与能量流覆盖层（保留诚实缺值，不伪造单体/温感/SOH）。
  - 修复 EVCC APVP 枚举字符串（如 `"1 (ConversionToLVSide)"`、`"1 (Clsd)"`）与重名/半名信号（`HvSysRlyStsHvSysRlySts` 等）解析；总里程支持优先 EVCC CAN 0.1 km，无 CAN 时回退 VHAL `PERF_ODOMETER`（1 km）；DC-DC 高压输入在 `IDcDcActHiSide` 为无效 `-410 A` 时自动回退到 ZCU `HvConvPwrAct`（`300 W · ZCU 上报`）。
  - 扩展多区域 VHAL（`CarProps.readArea`、`Lynk08Vhal` 按 `(id, area)` 严格校验）与 VDDM APVP 只读订阅（总订阅 86 项，EVCC 31 项在线 / 0 回退）：新增油电综合续航（与纯电续航严格隔离）、燃油续航/液位、驾驶模式、电池能量管理、保电目标 SOC、动能回收、发动机转速、纯电/发动机累计里程与节油估算、车机小计行程（`area=1` 平均电耗/油耗/里程/车速/时长）、能耗分布（驱动/空调/温控/其他占比）、P1+P3 电机拆分、V2L 放电量、座舱/车外温度、电池安全与热失控状态、保养里程/天数与四轮胎压/胎温（`area=1/2/4/8`）。
  - 升级 `PackSchematicView` 与 `FlowOverlayView` 动画效果（悬浮能量底光、模组呼吸光边、示意模式纵向能量波纹、高压母排流动脉冲、BMS 呼吸绿灯、功率响应渐变流光能量束与端口波纹环、平滑条形插值），零逐帧分配且遵守 `ANIMATOR_DURATION_SCALE`；保留原有 Ko-fi 与支付宝赞赏码并在「设置 › 关于」并列新增「波波」微信赞赏码。
- **验证分层记录**：
  - **构建 / 单元测试 / Lint**：`:battery:testDebugUnitTest :battery:testLynk08TestUnitTest :battery:assembleRelease :battery:assembleLynk08Test :battery:lintRelease :battery:lintLynk08Test` 全部通过（含 `ReadOnlyPolicyTest`、`I18nStringsTest`、多区域 VHAL、混动数据表与状态摘要测试），0 错误。
  - **实车验证（驻车态）**：覆盖安装 `lynk08Test` 至 `--user 11` 成功（保留历史与 EVCC 授权），实车验证状态页 3D 光波/母排脉冲/流光束、滑动卡片第 3 页「行程与环境」、数据页全段、设置 › 数据连接（86 项订阅全成功）。
  - **尚未实车验证**：行车中动态高功率/动能回收、实车插枪交/直流充电与 V2L 对外放电、日间浅色主题，以及新增第三个赞赏码后「关于」页的实车安装与截屏（待车机重新上线后补充）。

## 2026-12-02 · 1.9.3 合入领克 08（PR #1）时的维护者修正

- **E245 驻车耗电回归**：PR 新增的驻车判断要求休眠前后里程完全相等。E245 / DX11 的里程会在 CAN 0.1 km 与 VHAL 取整的 1 km 之间切换（休眠前 12345.6、唤醒时 12345），整晚驻车耗电与熄火充电会被丢弃。改为相差不到 1 km 即视为原地，并加回归测试。驻车跨休眠的剩余电量与 SOC 仍沿用最后一次有效值（与 1.9.2 一致），里程计数器按样本更新。
- **关于页**：恢复"只读：从不向车辆写入任何数据"的声明，并列出领克 08 EM-P。
- **领克 08 独立测试包**（`lynk08Test`，`com.catfish.battery.lynk08`）只用于实车调试：不上传 GitHub Release，也不上线 EVCC 商店。`release.yml` 在发布前校验包名必须为 `com.catfish.battery`。
- 维护者决定：保留第三个赞赏码（波波 · 微信）；3D 示意图的环境动画对 E245 同样生效。

## 2026-12-02 · 1.9.4 领克 08：车上没有的数据，能算的算出来

在 2023 款领克 08 EM-P（DX11，`se1000_dx11_slave`）实车上只读核对了数据来源：APVP 表 3,644 个信号（电池相关仅 VDDM 的 `HvBattUDc` / `HvBattIDc1` / `HvBattCap` 等），VHAL 970 个属性；车机没有 `canspi`（127.0.0.1:1883 无监听），EVCC 的 CAN 源在这台车上不可用。逐串电压、包内温度、SOH、BMS SOC 与窗口、BMS 剩余电量、12 V 蓄电池 SOC 均无来源。

- **混动车的电耗与真实续航只算纯电里程**：每秒积分时同时记录发动机工作（`EngNSafeEngN` > 0 rpm，或读不到时按发动机算）期间的电池净电量与车速积分里程，行程新增 `engine_km` / `engine_net_wh` 两列（旧行按纯电读取）。实测电耗、真实续航与电耗页总计按纯电 km 与其电量计算；发动机参与超过 0.2 km 的行程不计入续航达成率。每 1 % SOC 电量仍按电池净电量 ÷ SOC 下降计算（发动机充电也体现在 SOC 上）。
- **剩余电量 / 可用总电量 / 每 1 % SOC 电量**：无 BMS 数据时用行驶实测的每 1 % 电量（≥ 5 % SOC）推算，均标"≈ / 行驶实测"；"可用 / 车机报告容量"是估算，不当作 SOH。
- **行程里程到 0.1 km**：没有 CAN 0.1 km 时，在 VHAL 整公里读数之间用车速积分补十分位（`OdometerRefiner`），在计数器进位处对齐、进位前不超过 .9；在看到第一次进位之前（新安装或熄火期间车被移动）只显示整公里，不猜十分位。状态写入 `odometer-tenth.csv`，重启后计数器未变则沿用。
- **本车不上报**：上述无来源的项在数据页显示"本车不上报"，单体页显示"本车不上报逐串电压"并隐藏温感行，状态页 SOH 显示"不上报"，不再显示像在等待数据的 `--`。
- 以上均需领克 08 实际行驶数次后验证（每 1 % 电量至少累计 5 % SOC 下降，实测电耗至少 30 km 纯电）。

## 2026-12-02 · 1.9.5 领克 08：拿不到的信息直接不显示

车主看了 1.9.4 的领克 08 界面后要求：确实拿不到的信息直接不显示，不要出现"不上报"字样，也不要显示占位的 0。1.9.4 的"本车不上报"标签全部撤掉，改为按 `VehicleProfile` 能力隐藏（只作用于领克 08，银河 E5 / EX5 界面不变）：

- **数据页**：没有数值的行不列出；以后才有的值（充电中的项、实测电量、标称续航拟合）到时自动出现。
- **状态页**：不画 SOH；12 V 蓄电池只显示电压（不画 SOC 和电量图标）；容量栏在行驶实测出电量之前只显示车机报告容量（可用、剩余、电池图标和图例隐藏）；续航卡里车机给不出的视图（标称显示模式下的"动态"）不显示，"真实"保留（统计中，攒够里程后出数）。
- **单体视图与健康页**：这台车没有逐串电压、温感和 SOH，"示意图 / 单体"切换和顶部的"健康"页签在领克 08 上隐藏。
- **占位 0**：车机的累计节油估算恒为 0.0 L，不再显示；发动机转速只在发动机运转（> 0 rpm）时显示。
- **充电页**：没有单体电压，"单体压差"块不显示。
- **设置 › 车辆**：可用电量在行驶实测之前不显示，之后显示"≈ x kWh"。

## 2026-12-02 · 1.9.6 银河星舰 7 EM-i（26 款，P145-A1-E04）适配与 EVCC 授权提醒

依据：实车 127.0.0.1:5561 只读核对（App 日志 933 行、APVP 表、canspi 快照按车机 DBC `24R3U1_DHU1_P181` v1.0.6 全量解码、VHAL 当前值），以及 EVCC 服务端日志中 12 台 `P145-A1-E04`（26 份）的只读统计。

- **车型**：只精确匹配 `Build.MODEL` = `P145-A1-E04`（车主要求，不用前缀；服务端另有 46 台 `Build.MODEL` 为 `P145` 的车仍按通用车型处理，待核对）。`Build.PRODUCT` 为 DHU650G，`INFO_MODEL` 512068。沿用 E245 数据通道：App 用到的 CAN 信号与车机 DBC 逐位一致，APVP 只缺单体温度结构体（已有逐个温感回退）。BECM 诊断读取改为显式白名单（EX5 / EX5 EM-i / EX2，与原范围一致），新车型默认不发诊断请求，星舰 7 的 SOH 走 CAN。
- **续航**：`RANGE_REMAINING` 是油电综合（319 = 纯电 198 + 燃油 121），纯电续航改读 `SENSOR_TYPE_ENDURANCE_MILEAGE_EV`，综合与燃油续航、油量单独显示。`DstEstimdToEmptyForDrvgElecPred` 与 `ForTarSoc1` 在 26 份日志中恒为 0，按未提供处理。
- **混动**：启用 1.9.4 的发动机拆分（`EngNSafeEngN`），电机功率 = 发电机（Isg）+ 驱动电机（`WhlMotSys`）。服务端日志都是驻车时抓取，转速与驱动电机电流尚未见非零值，需上路验证。
- **死值不显示**：12 V `BattSocRaw` 在 12 台车上恒为 0（`BattURaw` 5 V）；`HvCabinThermPwrCns` / `HvBattThermPwrCns` 在空调开启（`HVAC_AC_ON` = true，6 份）时仍为 0。负载卡片只画电机与其他，行程表去掉空调列。车机刚启动时燃油续航与油量同时为 0，按未就绪处理。
- **CAN 里程**：车机 DBC 中 `TotDstTrvld` 在 ZCU_CANFD2 0x3F（bit 135），而 0x103 在这台车上是车机下发的设置帧（canspi 中确实存在）；E245 位置在这台车上不再读取。
- **EVCC 优先**：星舰 7 新增的属性（纯电/燃油续航、油量、发动机转速、驱动电机）加入 EVCC 开放 API 订阅（仅在该车型上订阅，E5 订阅列表不变），读不到再回退内置通道。
- **EVCC 授权提醒**：数据通道为 EVCC 开放 API（默认或用户选择）而 EVCC 未授权（未授权、开放 API 未开启、缺少绑定权限）时，打开 App 后弹窗提醒并可一键跳转 EVCC 授权；每次打开最多一次，页面重建不重复提醒。未安装或连接中不弹。

## 2026-12-02 · 1.9.6 领克 08 EM-P（26 款，DX11-A1）

依据：实车 127.0.0.1:5564 只读核对（Android 12 user 版本，无 root；`Build.MODEL` DX11-A1，`Build.PRODUCT` DHU065L，`INFO_MODEL` 999722），车机 APVP 表 `geea3_0_26r1/signal_config.json`（4482 个信号）与 CAN DBC `26R1U10` v1.0.9（`/mnt/vendor/persist_ext/bigdata/...`），以及 EVCC 服务端 16 台 DX11-A1（108 份）日志的只读统计。

- **不是 2023 款 DX11 的协议**：GEEA 3.0，APVP 名称覆盖 App 在 E245 上用的 64 个信号中的 61 个（含逐串电压结构体、温感、DC-DC、发电机、驱动电机、发动机转速、充电），CAN DBC 与 E245 逐位一致（仅 `TotDstTrvld` 在 ZCU2 0x3F，同星舰 7）。新增车型"领克 08（26 款）"，精确匹配 DX11-A1，走 E245 路线（历史目录仍为 `battery-history`）；即使手动选成 2023 款"领克 08"也不会走旧款厂商 ID。VHAL 厂商 ID 与 E245、DX11 都不同，E245 绑定里用到的厂商 ID 在这台车上均不存在，属性按名称经 EVCC 解析。
- **读取通道**：车机没有 VHAL gRPC（40004）和 APVP gRPC（40005），App 的属性读取依赖 EVCC 开放 API（未授权时由新的授权弹窗引导）；canspi（1883）可用，BMS 剩余/可用电量、SOH、SOC 窗口、0.1 km 里程照常读取。
- **与星舰 7 共用的混动处理**：纯电续航取 `SENSOR_TYPE_ENDURANCE_MILEAGE_EV`（`RANGE_REMAINING` 为综合），发动机拆分、发电机 + 驱动电机，0x3F 里程帧，热管理功率不显示（空调开启的 67 份日志中仍为 0），表显 SOC 直接取 BMS SOC（25 组配对值均为四舍五入关系，CAN SOC 窗口 1–100 % 不用于换算）。
- 12 V `BattSocRaw` 在 DX11-A1 上是真实值，照常显示。两种电池包：104 Ah 与 70.6 Ah（`INFO_EV_BATTERY_CAPACITY` 约 40 / 29 kWh），18 个温感。

## 2026-12-02 · 1.9.7 GEEA 3.0 混动的 EVCC 属性与 0.1 km 里程

在 26 款领克 08（DX11-A1，127.0.0.1:5565）上装好 1.9.6 并以"只读"授权 EVCC 后核对数据页：

- **混动属性全丢**：1.9.6 为星舰 7 / 26 款领克 08 新增的 EVCC 订阅（纯电/燃油续航、油量、发动机转速、驱动电机）订阅成功，但 EVCC 返回的值按"选择器 / 名称 / ID → 内部字段"对照表找不到归属而被丢弃——对照表只由原 E245 绑定建立。现把这组绑定一并登记，并修正找不到选择器时的兜底（原先会对这组字段空指针）。
- **里程只有 1 km 精度**：EVCC 模式下，EVCC 自己的 CAN 源未开启时，EVCC 的 VHAL 整公里值排在了 App 自己 canspi 解出的 0.1 km 之前（与 1.9.2 的本意相反，银河 E5 在 EVCC 模式下同样受影响）。顺序改为：EVCC CAN 0.1 km → App canspi 0.1 km → EVCC 整公里。
- **不依赖 EVCC 的 CAN**：这台车的 EVCC CAN 源当前未开启。App 自己按车机 DBC 解 canspi，实测与 DBC 一致：412 V、BMS SOC 63.7 %、单体 3.317–3.321 V、剩余 16.78 / 可充入 9.50 kWh、SOH 96.5 %、SOC 窗口 3–100 %、容量 70.6 Ah、里程 0x3F 与 0x3C0 均为 12883.7 km。
- 重启后这台车的 VHAL / APVP gRPC（40004 / 40005）在监听，内置通道可用；E245 的厂商 VHAL ID 在 DX11-A1 上均不存在，内置回退不会读错属性。
- 这台车不允许从 ADB 安装（`verifier_verify_adb_installs` 被系统锁定为 1，`verifier_default_response` = -1），只能经 EVCC 商店安装。

### 1.9.7 数据诊断补充

- 数据连接诊断此前只为旧款 DX11 展示混动属性，星舰 7 / 26 款领克 08 没有对应行。按 `readsE245HybridTelemetry()` 能力补入综合/燃油续航、油量、发动机转速和驱动电机电压/电流，并保留 EVCC、内置回退与不可用状态；不改动布局或 DPI。
- 混动车诊断中的续航与电池快照统一读取 `SENSOR_TYPE_ENDURANCE_MILEAGE_EV`，综合续航 `RANGE_REMAINING` 单独列出，避免切换数据通道后同一行改变含义。
- 增加两种车型的描述符名称解析、诊断快照、缺值及 E5 隔离回归测试；这些是 JVM 测试数据，不是实车读数。
- 续接检查确认目标车仍运行 1.9.6（33），1.9.7 尚未安装验证。README 更正先前“DX11-A1 没有 gRPC”的笼统结论，仅记载已观察到的会话状态，不推断所有同型号车均有内置通道。
- 本地验证：`testDebugUnitTest` 398 项通过，`assembleRelease` 与 `lintRelease` 通过（0 错误、12 警告）。本轮未做模拟器与 1.9.7 实车检查；本机缺少 UI 检查脚本要求的 emulator 工具与 `geely_a11` AVD。

### 1.9.7 正式发布与驻车复测

- 用户确认后，将 `a4d02da` 推送到 main 并发布 `v1.9.7`。GitHub CI、正式签名 Release 与 EVCC 商店发布均成功，商店条目为 1.9.7、ready / published。
- 在用户确认挂 P 挡后，经 EVCC 商店向目标 DX11-A1 的当前 Android 用户覆盖更新为 1.9.7（34）；安装 APK 的 SHA-256 与 GitHub Release 相同，数据目录标识、累计用电记录、车型/语言设置及 EVCC `READ_ONLY` 授权均保留。
- 实车驻车数据：EVCC APVP / VHAL 可用、64 项订阅；124 个单体与 18 个温感齐全。纯电/燃油/综合续航、油量、发动机转速及驱动电机电压/电流均进入数据页与诊断清单，诊断来源明确；里程使用 App 自有 canspi 的 0.1 km 值。近期崩溃缓冲中未发现本应用记录。
- 发动机与驱动电机此时为零值，只证明该驻车会话收到属性，不代表非零转速/负载已验证。行驶、发动机介入与插枪充电未测，车型成熟度仍为 L2。原始导出与私有核对记录仅保存于被 Git 忽略的 `out/`。


## 2026-12-02 · 1.9.8 自适应布局、Android 9 与启动授权检查

- 用户确认将最低系统版本降到 Android 9（SDK 28）。窗口测量在 API 30+ 使用 WindowMetrics，旧系统使用像素尺寸并以首次内容布局校正实际系统栏占用；应用内密度按 2560×1344 可用设计窗口统一缩放。日夜主题分别采用 Android 9 已有的 DeviceDefault 父主题；Android 9 导出至应用外部 Download/CatfishBattery，Android 10+ 继续使用公共 MediaStore 下载目录。
- P145 等宽比例窗口将电池状态、左侧传感器标签、右侧信息卡和连线向两侧展开；原 1180×470 设计坐标中的 3D 包体与锚点保持等比。同步移动卡片滑动和传感器点击区域，能量粒子沿延长后的连线移动。顶部导航、示意图/单体切换及车辆系统栏保留。
- EVCC 授权和 CAN 总里程弹窗统一日夜配色、字体与控件密度。输入弹窗使用可缩短的滚动正文和独立操作栏，软键盘出现时取消/保存保持可见；无效 CAN 标识保留表单并提示错误。
- EVCC 自动授权检查限定为每次打开后的 30 秒：第一次明确拒绝后等待 2 秒重连，再次明确拒绝才提示，最多一次。任一次成功连接即结束本次检查；状态随 Activity 重建保存，日夜切换和回到前台不重复提示。绑定失败、服务暂不可用、超时与后续断连不代表权限被撤销，数据通道仍独立后台重连；手动授权入口继续保留。
- 未识别的车型显示设备实际代号，依次采用 Build.MODEL、Build.PRODUCT，均缺失时显示 `--`；不再展示泛称「吉利车型」。显示名称不改变车型判断或数据协议，JSON 对设备名称正确转义。
- 本地发布构建、411 项单元测试与 lintRelease 通过（0 错误、12 警告）。新增纯 JVM 回归覆盖密度、宽屏几何、启动授权策略、车型名称回退；只读策略检查保持原样。
- 固件 VM 验证记录见本节后续矩阵；原始截图、界面尺寸与导出仅在忽略目录 `out/ui-qa/2026-12-02/` 保存，不作为真实车辆信号证据。本版未安装到实车。


### 固件 VM 界面复核

| VM | 系统 / 分辨率 / 系统 DPI | 实际应用区域 / 应用 DPI | 导航字高 / 按钮高度 | 日夜巡检 |
| --- | --- | --- | --- | --- |
| P145 | Android 9 / 1920×1080 / 160 | 1920×896 / 107 | 19 px / 59 px | 各 19 项通过 |
| E245 N5 | Android 11 / 2560×1600 / 160 | 2560×1344 / 160 | 28 px / 88 px | 各 19 项通过 |
| E371 A2 | Android 12 / 2560×1600 / 256 | 2560×1344 / 160 | 28 px / 88 px | 各 19 项通过 |

- 三台均逐页检查日夜截图、示意图/单体切换、全部设置分区、授权/里程弹窗、取消和无效输入；P145 补查展开后的卡片滑动及左侧传感器点击，Android 9 的 CSV 与完整历史 JSON 导出实际读取成功。三台原始日夜设置均恢复。
- E371 A2 实际软键盘下，取消/保存按钮完整位于键盘上方。P145 与 E245 N5 的固件 VM 未安装输入法，只覆盖表单聚焦，不能称其软键盘场景已验收。
- E245 N5 保留既有开发签名，使用本次正式包的本地重签副本覆盖安装并读回 SHA-256；该副本不发布。GitHub/商店始终使用原正式签名。
- 自动化退出后的短时黑窗另做普通启动回查，不以脚本返回 PASS 代替真实画面。E245 N5 渲染日志出现单帧约 26 秒延迟，未发现本应用崩溃；普通前后台切换与实际触摸已恢复正常。此为固件 VM 的运行限制，不据此声称实车启动性能或行驶/充电已验证。

## 2026-12-02 · 银河 L6 EM-i / FS12-A1（main 开发适配，未发布）

- 按车主要求先切回 main，快进合并并删除本地 `fix/1.9.7-geea3-evcc`；在既有 1.9.8 / Android 9 基础上适配。精确匹配 `Build.MODEL = FS12-A1`，不把参考包的 EX5 EM-i 重命名方式扩展到 P145 或其他 FS12 型号。
- 依据车主提供的 APK、EVCC 四来源属性表和实拍，对应用使用的全部属性组作交叉核对。完整来源、单位、异常值、枚举和未验证边界见[属性审查](docs/findings/2026-12-02-galaxy-l6-emi.md)。不把某张截图看起来合理等同于属性含义正确。
- L6 单独采用 CAPI / AdaptAPI / APVP / EVCC 解码 CAN 的分源映射；油量 area 1，其余采用的属性 area 0。CAN 同名属性跨总线有歧义，55 项完整属性引用与诊断表逐项唯一匹配，回调再校验友好名称和来源代际；未初始化、无效值和属性消失会清除对应旧值。内置 APVP 按本机表解析，原生 E245 CAN 位布局、厂商 VHAL ID 和 BECM UDS 不用于 L6。
- 剩余能量采用 BMS 8300 Wh，可充入 9220 Wh，形成实时可用窗口；舍弃 CAPI 的两个 150000 Wh 占位值。表显 47% 与 BMS 47.4% 分开；58 km 纯电、743 km 燃油和 801 km 综合续航各归其位。100 串、14 温感、61 Ah 均由数据观察，不硬编码车型规格。
- 30% 是混动保电目标，不能作为外接充电目标；2047 分钟是无效 ETA；AdaptAPI 的旧充电电压、电流、功率不覆盖实时 OBC 数据。低压容量估计不参与 HV SOH。缺少驱动电机数据时，不用 ISG 单独代表总电机负载，也不把差额算成“其他”；发动机运行时的未插枪充入不标为动能回收。L6 有效的 12 V SOC 保留，热管理仅见驻车零值，不继承其他车型的死值判断。
- 保留 1180×470 原 3D 包体、顶部导航和示意图/单体切换。页面仍仅按统一快照与语义能力渲染。数据连接表补全保电目标和真实来源，混动 ISG 电流标为发电机电流；原有归属与打赏码不变。
- 本地全量 426 项 JVM 测试通过（其中 L6 15 项），release 构建与 lint 通过（0 错误、12 项既有警告），只读策略检查未改动。P145 / Android 9 固件 VM 日夜各 19 项巡检通过，38 张截图已核看；应用区域 1920×896、应用 DPI 107，原主题恢复。此为相近固件布局验证，不能冒充 FS12 固件或 L6 实车数据验证；P145 无输入法，软键盘未测。
- 本轮未推送、未发布、未安装 L6 实车。正式发布版本号仍为 1.9.8；新适配保持 L2。实时 Binder 订阅、行驶倍率与正负电流、发动机介入、AC/DC/V2L 非零工况、温控负载、连续全包数据和休眠重连待实车验收。

## 2026-12-02 · 1.9.9 / 36：25 款星舰 7 P145 与 L6 EM-i

- 用户确认裸 `Build.MODEL = P145` 为 25 款星舰 7，并授权完成适配后递增 0.0.1、提交推送及发布 EVCC 商店。本次同时纳入此前已在 main 本地完成的 L6 适配；版本 1.9.9、versionCode 36、minSdk 28，沿用正式签名。P145-A1-E04 的 26 款配置与海外 EX5 EM-i 独立保留。
- [P145 全属性审查](docs/findings/2026-12-02-starship7-2025-p145.md)覆盖来源、area、单位、状态、全部订阅/计算组及未验证边界。该车 AdaptAPI 未连接，使用独立 CAPI / APVP / EVCC 解码 CAN 映射；59 项 CAN 引用全部唯一匹配，57 项有值、驱动电机两项 NO_DATA。内置 APVP 只按本机表读名称与 ID，不套 E245 原始 CAN、厂商 VHAL ID 或 UDS。
- 剔除 CAPI 的 150000 Wh 占位值，使用 BMS 16040 Wh 剩余、1420 Wh 可充入及 96.5% SOH。表显 92% 与 BMS 91.85% 分开；纯电 92 km、燃油 462 km、综合 554 km 各归其位。另一项 109 km 预测值不混入表显续航，原生回退亦校验实际订阅名称。100 串、14 温感、61 Ah 动态观察，不按车型固化。
- 油量 35% 与 19.6 L 分别读取，CAPI FUEL_LEVEL 仅在该来源将 mL 转 L；不使用不合理的 15000 mL 油箱容量。有效零油量不继承 GEEA 3 车型的启动空值规则。保电 30% 不作插枪目标，2047 分钟 ETA 无效；保留有效 12 V SOC，不凭驻车热管理零值判定永久不可用，缺失电机不算成零或“其他”。
- DC-DC 约 133 W 输入、145 W 输出不满足效率计算，保留两端读数、效率留空。示意图与数据页共用有效性规则，不再将超过输入的输出截为 100%；正常工况效率仍计算。原 1180×470 几何、锚点、能量路径、顶部导航和日夜自适应布局保持。
- 1.9.9 全量 **439 项 JVM 测试通过**（P145 新增 11 项，另加内置续航名称与效率边界回归；原 L6 15 项及只读策略检查继续通过）；Release / releaseAndroidTest 构建成功，lint **0 错误、12 项既有警告**。
- 正式签名的 1.9.9 已覆盖安装到本地 P145 固件 VM 活跃 user 0，保留数据。Android 9 / 1920×1080 / 系统 DPI 160，应用区域 `[0,72]–[1920,968]`、应用 DPI 107；日夜各 19 项通过、38 张截图已核看。新车型名完整显示，状态栏/空调栏未被覆盖。原日间模式已恢复，测试退出后的普通启动和前台记录服务正常；崩溃缓冲仅有本轮之前的旧记录。VM 无输入法，不宣称软键盘已验证。
- 本轮未安装实车；VM 数据不作为车辆信号证据。新车型适配仍为 L2，实时完整采样、行驶/发动机介入、充电/V2L、温控及休眠重连待实车验收。发布走既有 CI 签名、GitHub Release 资产和商店上传流程；不提交私钥、APK、私有诊断或截图。


## 2026-12-03 · G733 / G636 EVCC 只读接入与竖屏

- 在独立工作树开发，共享 `BOSCH_EVCC` 能力路由；只精确识别 G733/G636 的 Build.MODEL，不能用通用 PRODUCT=ecarx 识别车型。历史与标定按车型隔离，其他车型路由保持。
- 先复用 EVCC AdaptAPI 的 8 个原厂已确认字段，按来源+信号名+area 0 解析，校验初始化、状态、数值类型、范围和来源代际。订阅断连、错误值与旧回调不得复活缓存。无确认原生链路时不连接 E245 APVP/VHAL/MQTT，不发送任何车辆写入或诊断请求。
- 充电状态与插枪类型共同确定 AC/DC；连接不等于正在充电。充电 PA 的倍率不能推导出 CAPI CLUSTER 全时包电流，未确认的电流方向不参与能量积分；不把保电目标当实际 SOC，不把未映射字段当可用。
- 窗口高于宽才使用竖屏排版，保留系统 DPI、顶部导航、原 1180×470 电池几何和单体入口；横屏算法和组件尺寸保持原参数。设置、弹窗、充电和历史页面纵向重排，不覆盖系统状态栏和空调栏。
- 正式签名版本 1.9.12 / 39；首轮独立分支488项 JVM 测试通过，Release 与 releaseAndroidTest 构建成功，lint 0 错误、12 项既有警告；只读策略测试未放宽。Bosch 的8项属性以订阅加3秒串行实际读取维持状态，心跳不刷新数值时间；来源代际不可倒退，断连、无效读取和模式切换清值。
- P145 / Android 9 固件 VM 验证原横屏1920×1080与临时竖屏1440×1920，日夜各20项、总80张截图已逐页核看。原横屏包体、单体2×2与各页布局保留；竖屏放大包体、两列单体和纵向页面，设置草稿/分区/滚动在重建后保持。虚拟机无输入法，聚焦检查不作为真实软键盘验收。
- G733 在用户确认驻车后覆盖安装，应用进程验证 EVCC API1.7只读授权、8项订阅、7项有效读数；充电状态 DEFAULT 保持未知。反复读取静止值不再误报停滞，切换本应用通道使旧值失效，恢复EVCC后重新获取。没有动原厂服务、车辆控制或EVCC来源开关，Tailcat保持原进程。
- 缺少可信内部数据时保留明显标注的电池外壳示意，不伪造单体、温度、功率或SOH。行驶、充电、休眠唤醒尚未验收；G636暂无ADB，只有历史诊断目录、同架构固件与单测核对。实车logd原本关闭，本轮没有启用它，不能声称完成崩溃日志检查。
- 先在独立分支实现；后按用户授权整理提交 E22H，并合并两套适配及已提交热管理修复。保留不同来源、区域、单位、原生能力与电流方向；新增跨车型隔离测试。本轮不推送或对外发布。

## 2026-12-03 · 银河星愿（E22H）EVCC CAPI 适配与实车驻车交流充电验证

- 依据实车（Android 9 ECARX E02，`ro.product.name = IHU801G`、`ro.product.model = E22H`、ECARX 框架暴露给应用进程的 `Build.MODEL = E22H___7`）严格只读审查，以及 `CarService`（`VehiclePropModule`）、`AutoEnergy`（`CarEnergyManager`）和 EVCC 3.5.40 开放 API 实时抓包，新增纯电车型 **`Model.XINGYUAN`（银河星愿 / Geome Xingyuan，代号 `E22H`）** 与独立协议路线 **`Route.E22H`**（历史目录 `battery-history-e22h`，偏好前缀 `e22h.`）。详见 [docs/findings/2026-12-03-geome-xingyuan-e22h.md](docs/findings/2026-12-03-geome-xingyuan-e22h.md)。
- **识别与隔离**：匹配 `Build.MODEL` 为 `e22h` 或下划线后缀 `e22h_*`（覆盖 ECARX 配置后缀如 `E22H___7`、`E22H___5`、`E22H___4`）或名称含 `星愿` / `xingyuan`；明确排除 `E22H-B1` 等连字符变体（对标 EX2 / E245），不按 `IHU801G` 泛匹配，与海外 `EX2`（`E22`）及其他车型完全隔离。`Route.E22H` 关闭原生 VHAL `:40004` / APVP `:40005` / `canspi` 线程，零无效重连日志。
- **ECARX Android 9 CAPI `areaId` 与字节解码**：实车确认 `CarService` 转换后的标量与标准 VHAL 属性在 `areaId = 0` 推送，而原始 `byte[]` 厂商属性的实时推送位于 `areaId = 0x08000000`（`134217728`），`areaId = 0` 对高频动态属性仅保留旧缓存。因此高频动态 `byte[]`（电流 `0x287002A1`/`0x287001B0`、交流功率 `0x2870035B`、能耗显示 `0x2870035C` 等）严格只采信 `areaId = 0x08000000`，低频状态 `byte[]`（DC-DC `0x28700365`、DC/V2L 枪口等）支持 `0x08000000` 主通道 + `0` 回退；同时修复单元素十进制字节数组（如 `[33]` → `3.3 kW`）不误按十六进制解析。
- **能力与界面适配**：保留原 `1180×470` 3D 电池包示意图、能量流与顶部导航。E22H 不上报逐串单体、多点温感、BMS SOH 与 BMS 能量窗口，因此自动隐藏「单体」「健康」页签与示意图底部无数据的空白卡片，数据页展示真实 `EVCC · CAPI` 来源的电池包均温（`0x287003A6`）、0.1 km 原生总里程（`0x11600204`）、`km/h` 车速、OBC 电压/电流/功率、充满剩余时间与车机平均电耗；设置页隐藏无关的原生通道状态卡与无数据 BMS 包行。
- **验证分级**：
  - 本地验证：`./gradlew :battery:testDebugUnitTest :battery:assembleRelease :battery:lintRelease` 全通过（465 项单测，含新增 `E22hCapiSignalsTest` 与 `VehicleProfileTest` 用例，`ReadOnlyPolicyTest` 与 `I18nStringsTest` 通过）。
  - 实车验证：正式签名 `1.9.11` 已通过 `adb install -r` 覆盖安装至实车（保留全部历史、设置与 EVCC 授权），驻车交流充电状态下验证实时 SOC（`90.5%`）、电压（`303.2 V`）、负值充入电流（`-9.9 ~ -10.5 A`）、功率（`-3.00 ~ -3.2 kW` 与车机 EVCC 一致）、AC 充电机（`3.4 kW`）、充满剩余时间（`55 min`）、续航（`260 km` 标称）、总里程（保留 0.1 km 精度，原始数值不提交）、均温（`24.0 °C`）、DC-DC 开启与 12 V 电压（`14.1–14.2 V`）。
  - 待后续实车验收：行驶态（非零车速、放电/回收电流、0.1 km 里程推进与电耗/每 1% SOC 电量实测学习）、直流快充、V2L 对外放电、动态续航模式切换及休眠唤醒重连。


- 后续按用户要求将示意图和单体改为一屏布局：取消这两页竖向滚动，按实际可用宽高分配大包体、全部卡片、单体/温感网格与底部摘要。首次测量直接确定容器高度，避免主题重建后保留旧高度而裁切；横屏原布局保留。最终合并构建与实车结果记录在本轮验收文档。


## 2026-12-03 · 1.9.13 / 40：G733 包级电气读数补充与缺项复核

- 首轮1.9.12的8项基础信号和竖屏验证保留为历史记录；用户指出其没有实际电池包读数后，本轮补充包电压、电流及充电侧工作电压/电流，总计12项窄订阅，不订阅全目录。只使用 EVCC 的来源+原名+area0 绑定与原有连接代际、状态、类型校验，无新增 QNX、DoIP、诊断或原始 CAN 生产通道。
- CAPI `CLUSTER_CHARGE_HVBATTUDC` 按 `raw×0.25` 换算 V，`CLUSTER_CHARGE_HVBATTIDC1` 按 `(raw−16380)/10` 换算 A。活动 QNX 对应11/15位无符号原码、未做物理缩放；本车原厂SDK及36份DBC中136条同名定义支持该编码。整数原码、位宽、0–511 V和±1000 A消费范围均校验，保留原码及转换出处。范围防护不宣称是原厂保留码表。
- 电流极性未完成本车型工况验证：仅显示绝对包功率，不驱动方向动画，不提供能量积分/容量反推。AdaptAPI 充电工作值严格通过有效状态、插枪和正在充电状态联合门控；充电口数据与动力包净电流分开，不互相反填。断开/状态变化清旧充电值，默认值和 `Float.MIN_VALUE` 不作真实读数。
- 进一步只读原厂 Binder 和 QNX 缓存，确认容量、可用能量、真实BMS SOC、SOC下限、单体电压极值及编号8项上下层均未有可用数据：QNX `lost=0/valid=0` 对应从未收到GW信号；包U/I正对照 `valid=1`。两包电气PA为 `[1,0,0,0]` 默认包，不能回退。SOH、温度、完整单体阵列仍无覆盖；不以SDK常量、缓存初值或非空目录宣称完整BMS适配。
- 新增独立 `BatteryApiAuditInstrumentation`，显式 `readOnlyAudit=true`，复用已有 EVCC 只读授权，只检查三来源四关键词的目录和限定批读；本次命中125项，代码上限400，另查7个缺项ID。结果留应用私有外部目录并仅归档到本机忽略的 `out/`。测试APK必须与同一版生产APK配套，说明见 [工具用法](battery/tools/README.md)。
- 配套 EVCC AIDL 刷新修复不再把原厂 `ECarXCarPropertyValue` 强转为 Android `CarPropertyValue`；EVCC一侧8项相关测试及3.5.43正式Release构建已完成，尚待安装后读取复测。Catfish本轮版本为1.9.13（40）；本条不预写其测试、构建、安装或实车验收通过，不覆盖1.9.12的既有验收结果。
- G636沿用明确的信号绑定与缩放，但没有本轮在线设备；历史诊断不能代替新APK的源状态、实时读数及充电/行驶验证。详细证据与缺口见 [本轮发现](docs/findings/2026-12-03-g733-g636.md)。
