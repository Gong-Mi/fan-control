# Fan Control（风扇控制）

REDMI K90 Max / Ultra 内置风扇的第三方控制应用，完全重写版。

当前版本：0.1.0（首版，已在 K90 Max / prague 真机验证核心链路）

## 为什么重写

原项目（HOSHINO-LUYI/mi-fan-control）的公开源码不能构建，发布包与源码版本号不一致；
更关键的是控制链路本身是反的：

- 它自带一个 295 KB 的 Rust root 守护进程 `fix_speed`，订阅 `xiaomi.sensor.fan_speed`，
  把转速写进 `/sys/.../real_speed`，应用再通过 `su cat` 把这个值读回来显示。
  实测 `real_speed` 在守护进程不运行时恒为 `2`，而传感器本身对普通应用可读
  （`dumpsys sensorservice`：`has sensor access: true`）。
- 每次采样 fork 一个 `su -c`；`waitFor(200ms)` 写在读完 stdout 之后，超时形同虚设。
- 温度节点、风扇节点、机型判断全是硬编码 zone 编号 / `getprop ro.product.marketname`
  字符串匹配。
- 所有状态是 `public static volatile` 字段，服务、Activity、小组件同时改。
- 无障碍服务只用来保活，不监听任何事件。
- 写失败也把 `targetPwmDuty` 改成成功值，UI 与硬件状态可以长期不一致。
- `pkill -f fix_speed` 会匹配到执行它的 shell 自身（实测把命令链一起杀了）。

逐条 file:line 记录见 [docs/legacy-audit.md](docs/legacy-audit.md)。

## 新架构

```
┌────────────┐   intent    ┌───────────────────────────────┐
│ MainActivity│───────────▶│ FanService (唯一硬件写入者)     │
│ CurveActivity│           │  · 1s tick / 单一 HandlerThread│
│ Settings    │◀───────────│  · 状态机 AUTO / MANUAL / SYSTEM│
│ Widget      │  Telemetry │  · 曲线 + 步进 + 安全回退       │
└────────────┘             └──────────────┬────────────────┘
                                          │
                     ┌────────────────────┼────────────────────┐
                     ▼                    ▼                    ▼
              SpeedSensor            RootShell              Thermal
        xiaomi.sensor.fan_speed   一条常驻 su 进程      按 type 归类槽位
        （无需 root，200ms）      命令带序号与超时      一次读一组 zone
```

- **转速**：直接订阅 `xiaomi.sensor.fan_speed`（type `33171234`）。无 root、无 daemon、
  不写 sysfs。传感器无事件时才回退读 `real_speed`。
- **写入**：`RootShell` 只启动一次 `su`，命令用 `__FC_END_<n>__` 标记分隔，
  `exec()` 带真实超时；每条写命令后面立刻 `cat` 回读，返回 -1 表示未生效。
- **节点发现**：扫描 `/sys/devices/platform/**/*:xiaomi_fan`，按 `pwm_duty` 是否存在选择，
  不再匹配机型名。
- **温度**：一次枚举 `thermal_zone*/type`，归入 CPU / SoC / GPU / 电池 / 充电 IC / PMIC /
  风扇 / 机身八个槽位；读失败保留上次有效值，超过 10s 无效则自动回退 `SAFE_PWM = 80`
  （偏热方向安全，绝不因 0°C 停转）。
- **曲线**：强制温度严格递增、PWM 不随温度下降，最多 12 点；纯 Java，
  `CurveTest` / `PwmPlannerTest` 在 CI 跑 JVM 单测。
- **UI**：单页仪表盘（RPM 圆弧 + 温度 + PWM + 模式段控件 + 预设），
  曲线编辑页，设置页。UI 只读 `Telemetry` 快照，不直接碰 root。
- **没有**：无障碍保活、`fix_speed`、`real_speed` 伪造写入、更新检查、启动页/用户协议。

## 构建

GitHub Actions：`.github/workflows/android.yml`，push 到 `main` 自动跑单测 + `assembleDebug`，
产物 `fan-control-debug`。

本地构建需要 JDK 17 + Android SDK（compileSdk 36）：

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 安装

debug APK 每次 CI 用新 debug keystore 签名，覆盖安装前需要先卸载旧版本：

```bash
adb install -r app-debug.apk   # 签名一致时
adb uninstall com.gongmi.fancontrol && adb install app-debug.apk  # 换签名时
```

首次启动授予通知权限；控制服务需要 Root（Magisk 提示允许）。

## 已验证（K90 Max / prague）

- 卸载旧应用、杀掉 `fix_speed` 后 `real_speed = 2`；新应用仍显示 `12802 rpm`
  （PWM 51），证明转速来自传感器而不是伪造节点。
- `dumpsys sensorservice`：`SpeedSensor | uid 10351 | has sensor access: true`，
  采样 200 ms。
- PWM 51 写入后回读 51，通知标题为 `12802 rpm · 51% · 89°C`。
- 前台服务 `isForeground=true`，type `0x40000000`（specialUse）。

## 待做

- [ ] 小组件真机布局验收（当前只有 2×2 文本 + 点击打开）
- [ ] 曲线编辑器手势验收（拖动/双击新增/长按删除）
- [ ] 息屏停转与充电狂暴的状态恢复测试
- [ ] 应用级配置（可选，需要 UsageStats）
- [ ] 悬浮窗（旧版功能，暂未移植）
- [ ] 固定 debug keystore，支持覆盖升级
