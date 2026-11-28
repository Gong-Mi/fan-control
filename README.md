# Fan Control（风扇控制）

REDMI K90 Max / Ultra 内置风扇的第三方控制应用，完全重写版。

最近发布：0.3.3（固定 debug 签名）。以下描述当前源码的行为；控制循环在 Rust root 守护进程 fanctld。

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
┌─────────────┐  intent   ┌──────────────────────┐   abstract socket   ┌──────────────────────────┐
│ MainActivity │──────────▶│ FanService           │◀───────────────────▶│ fanctld (root, Rust)      │
│ CurveActivity│           │ · FGS / 通知 / 小组件 │   STATUS / MODE /   │ · 1s 轮询 thermal_zone*   │
│ Settings     │◀──────────│ · 只做 supervisor     │   PWM / CURVE / ... │ · 曲线插值 + 步进 + 回读   │
│ Widget       │ Telemetry │ · 订阅转速传感器       │                     │ · 直接 read/write sysfs   │
└─────────────┘           └──────────────────────┘                     └──────────────────────────┘
```

- **轮询在原生进程**：`fanctld`（Rust，约 358 KB）由 `su -c "exec ..."` 启动一次，
  之后每秒自己 `open/read` 温度节点、计算曲线、`write` `pwm_duty` 并回读；
  Java 不再为每次采样 fork `su`，也不再有常驻 shell 管道。
- **温度**：`fanctld` 启动时枚举 `/sys/class/thermal/thermal_zone*/type`，归入
  CPU / SoC / GPU / 电池 / 充电 IC / PMIC / 风扇 / 机身八个槽位；控制输入优先选中槽，
  选中槽读失败时回退到全槽最大温度（`note=fallback`），全部失效超过 10s 才回退
  `SAFE_PWM = 80`（偏热方向安全，绝不因 0°C 停转）。
- **转速**：Java 直接订阅 `xiaomi.sensor.fan_speed`（type `33171234`），无需 root；
  daemon 不参与转速显示。
- **IPC**：本地抽象 Unix socket（`fanctl_v2_<uid>`），`VERSION` 校验协议 v4、对端进程和
  APK 内 daemon 的 SHA-256。`STATUS` 区分已确认的控制权、交接中和 PWM 无有效回读；
  `MODE manual <pwm>` 一次设置手动模式和保存的档位，`RENEW` 续控制租约，只读查询不会续约。
- **授权只发生一次**：CI 用仓库内固定的 `keystore/debug.p12` 签名，APK 可
  `adb install -r` 覆盖升级，应用 UID 不变；Magisk 的 su 授权按 uid 持久化，
  所以升级不会重新弹授权。`fanctld` 空闲 5 分钟只把控制交还系统、保持监听，
  下次打开应用直接连 socket，不再拉 su。重连失败时后台只探测 socket；仅显式启动、
  手动重试，或用户已启用的开机启动，可发起一次 su。超时后不会杀还活着的守护进程重试。
- **曲线**：Rust 与 Java 双重校验：温度严格递增、PWM 不随温度下降、2–12 点；
  Rust 侧 13 个单测（含 fallback 与 socket 凭证），Java 侧保留曲线插值单测。
- **交接**：接管、交还、`STOP` 和 PWM 写入串行，设置开关读回符合请求后才确认交接。
  交还未确认时停止写 PWM、保留进程并重试。App 停止控制发 `MODE system`，不杀 daemon；
  只有 `STOP` 在确认交还后才退出。默认启动不接管风扇。
- **失效恢复**：App 以 `--supervise` 启动独立守护进程，守护进程独占系统设置写入；
  worker 异常退出时，守护进程等待未完成的写入结算，再尝试恢复系统开关。
  如果 worker 与守护进程同时被杀，或系统设置服务长时间失效，不能保证交还。
  本地 socket 校验对端 UID；daemon 接受本应用、root、shell，App 要求 root 对端。
- **MIUI 后台管控**：省电策略/无自启动权限会杀掉前台服务，旧版曾实测
  出现 30–50 分钟无客户端的空窗（`events.csv` 里 `idle_release` 与
  `mode` 事件的大间隔）。需要用户在系统设置里给本应用：
  自启动=允许、省电策略=无限制，并可执行
  `adb shell cmd deviceidle whitelist +com.gongmi.fancontrol`。
  空窗期间 daemon 现在会保持曲线控制 **5 分钟** 再交还系统（原 30s，
  交还太急导致系统热控（高负载下风扇响应差）接管时温度飙升）。
- **状态机**：温度策略保持 `suspended > boost > fallback > safe > ok`；
  daemon 自治 `idle_release`（5 分钟未续控制租约 → 尝试交还系统，保持监听），
  app 重连后按 `screenOff` / 充电状态 / 配置重新声明全部锁存意图。
- **UI**：单页仪表盘（RPM 圆弧 + 温度 + PWM + 模式段控件 + 预设）、曲线编辑页、设置页。
  UI 只读 `Telemetry` 快照，不直接碰 root。
- **没有**：无障碍保活、`fix_speed`、`real_speed` 伪造写入、更新检查、启动页/用户协议。

## 构建

GitHub Actions：`.github/workflows/android.yml`，push 到 `main` 会依次：
1. `cargo test`（host）+ 交叉编译 `aarch64-linux-android` 的 `fanctld`
2. `python3 native/smoke_test.py`：非 root 编译和运行隔离副本，真实 socket 驱动假设置、
   假温度与假 PWM，测试交接失败/乱序、worker 被杀、空闲重连、PWM 读回等；不接触系统风扇。
3. 把二进制放进 `app/src/main/assets/fanctld`
4. `./gradlew :app:testDebugUnitTest :app:assembleDebug`

运行历史（2h 温度/pwm/事件 ring）每分钟增量落盘到 app 私有目录
`files/history.csv`、`files/events.csv`，列首为 `wall_ms,gen,daemon_t,...`，
`gen` 为 daemon 进程世代号，重启归 0 后游标自动重置，不重复、不丢事件。

本地构建需要 JDK 17、Android SDK（compileSdk 36）、NDK 与 Rust：

```bash
cd native
cargo test
cargo build --release --target aarch64-linux-android   # 需要 NDK linker
cp target/aarch64-linux-android/release/fanctld ../app/src/main/assets/
cd ..
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 安装

debug APK 用仓库内固定的 `keystore/debug.p12` 签名（口令 `android`，alias
`androiddebugkey`）。同一个 key 的后续构建可以直接覆盖安装，UID 不变，Magisk 授权保留：

```bash
adb install -r app-debug.apk
```

从别的 key 构建的包（例如 0.2.0）升级时仍需最后一次卸载；之后都用 `-r`。

首次启动授予通知权限；控制服务需要 Root（Magisk 提示允许一次，选“永久允许”）。

## 已验证（K90 Max / prague）

- 卸载旧应用、杀掉 `fix_speed` 后 `real_speed = 2`；新应用仍显示 `12802 rpm`
  （PWM 51），证明转速来自传感器而不是伪造节点。
- `dumpsys sensorservice`：`SpeedSensor | uid 10351 | has sensor access: true`，
  采样 200 ms。
- 独立运行 `fanctld`（不经 Java）实测：
  `STATUS → OK pwm=51 temp=94 tv=1 slot=0 mode=manual target=51 note=ok`，
  `PWM 40` 后回读 40，`BOOST on` → 100，`SUSPEND` → 0，`RESUME` → 40，
  `STOP` 后进程退出且 `cooling_fan_enable` 恢复 1。
- 前台服务 `isForeground=true`，type `0x40000000`（specialUse）。

## 待做

- [x] Java 端接新 daemon 后的整机 APK 验收（0.2.1 起整机上装，daemon 随 APK 走 assets）
- [ ] 小组件真机布局验收（当前只有 2×2 文本 + 点击打开）
- [ ] 曲线编辑器手势验收（拖动/双击新增/长按删除）
- [ ] 息屏停转与充电狂暴的状态恢复测试
- [ ] 空闲交还控制（`idle_system`）后重新接管测试
- [ ] 应用级配置（可选，需要 UsageStats）
- [ ] 悬浮窗（旧版功能，暂未移植）
