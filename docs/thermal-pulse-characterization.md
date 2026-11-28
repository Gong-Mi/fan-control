# 实机热脉冲测量与传感器热学特性分析（`prague` / `mt6993`）

> 测试设备：`2604FRK1EC`（代号 `prague`，SoC `mt6993`）  
> 测试时间：2026-11-28  
> 目的：标定各温区传感器的硬件归属、热扩散方向、相对位置、热容（时间常数 $\tau$）及散热速率，为 `fanctld` 控温源选择与动态控制策略提供实测依据。

---

## 一、传感器硬件归属与 `fanctld` 覆盖现状

通过 Root 枚举 `/sys/class/thermal/thermal_zone*`（共 75 个节点，活跃 54 个）与设备树 `/sys/firmware/devicetree/base/soc/`（`thermal-zones` 及 `thermal-ntc1..10`）对照，硬件归属如下：

| 类别 | `thermal_zone` 节点 | 设备树 / 硬件通道 | 物理位置说明 | `fanctld` (`slot_for`) |
|---|---|---|---|---|
| **SoC 硅片内** | `cpu-*` (10–25), `soc_max` (9), `soc-top0..3` (31–34), `soc-bot0..3` (35–38), `soc-smap0..1` (39–40), `gpu0` (30), `apu-a0..a3` (26–29) | `lvts` 等片内热敏 | SoC 裸晶内部；`gpu0`/`apu` 空闲断电时为空 | 槽位 0 / 1 / 2 |
| **PMIC 芯片内** | `pmic6661-5-ts1..4` (41–44), `pmic6661-6-ts1..4` (45–48) | `mt6661-5/6-temp` | 两颗主电源管理 IC 内部结温 | 槽位 5 |
| **WiFi 芯片内** | `wifi-adie-0` (70), `wifi-ddie-0..3` (71–74) | `wifi` 片内传感器 | 射频模拟/数字裸晶内部 | 未采集 |
| **AP 主板 NTC** | `mtktsAP` (52) | `thermal-ntc1` (`0x03030000`) | AP 主板核心参考点 | 槽位 1 (`mtktsap`) |
| **Modem PA NTC** | `mtktsbtsmdpa` (53) | `thermal-ntc2` (`0x04030000`) | 4G/主射频功放区 | 未采集 |
| **NR PA NTC** | `mtktsbtsnrpa` (54) | `thermal-ntc3` (`0x05030000`) | 5G NR 射频功放区 | 未采集 |
| **风扇风道 NTC** | `FAN_therm` (55) | `thermal-ntc4` (`0x2d060000`) | 风扇/风道散热区 | 槽位 6 (`fan`) |
| **WiFi NTC** | `wifi_therm` (56) | `thermal-ntc5` (`0x2e060000`) | WiFi 射频板区 | 未采集 |
| **核心区 NTC** | `X7_therm` (57) | `thermal-ntc6` (`0x2f060000`) | 紧贴 SoC 主板核心区（脉冲实测响应最快） | 未采集 |
| **闪光灯 NTC** | `flash_therm` (58) | `thermal-ntc7` (`0x30060000`) | 相机/闪光灯模组附近 | 未采集 |
| **机身背面 NTC** | `quiet_therm` (49) | `thermal-ntc8` (`0x31060000`) | 机身背面/主板基准点 | 槽位 7 (`quiet`) |
| **充电 IC NTC** | `charger1_therm` (50), `mtk-master-charger` (1) | `thermal-ntc9` (`0x32060000`) | 充电 IC 区 | 槽位 4 (`charger`) |
| **屏幕侧 NTC** | `display_therm` (51) | `thermal-ntc10` (`0x33060000`) | 屏幕侧均热面 | 未采集 |
| **电池与电量计** | `battery` (8), `bms` (0), `mt6379-gauge1` (7) | 电池包/电量计 | 电芯表面 NTC 与包内 BMS | 槽位 3 (`battery`/`bms`) |

---

## 二、测试方法

为消除日常使用中负载随机波动的干扰，采用 **“可控热脉冲激励 + 被动余波扩散 + 强风冷”** 的主动系统辨识实验，同时结合 `history.csv` 长周期运行数据交叉验证：

1. **短脉冲实验（74s，2Hz / 0.5s 采样，54 活跃节点）**
   - `0–6s`：基线（`PWM = 0%`，待机）。
   - `6–24s`：6 核 CPU 满载热脉冲（`PWM = 0%`，88°C 安全保护阈值）。CPU 在 `0.5s` 内从 `46.6°C` 冲至 `94.2°C` 触发保护停载，客观上形成一个 **0.5s 宽的类狄拉克热冲激（Impulse）**。
   - `24–38s`：无风冷被动扩散（`PWM = 0%`），观测窄脉冲热波到达各 NTC 的峰值时间。
   - `38–74s`：满速风冷（`PWM = 100%`），结束后恢复 `PWM = 0%`。

2. **大脉冲 + 长余波实验（125s，2Hz / 0.5s 采样，54 活跃节点）**
   - 针对短脉冲总注热量小、远端传感器（如电池）温升仅 `+0.2°C` 的不足，改用 **SIGSTOP/SIGCONT 闭环温度钳位**：
   - `0–5s`：基线（`PWM = 0%`）。
   - `5–35s`（30s）：**闭环大脉冲**（`PWM = 0%`，当最高 CPU 温度 `>= 84°C` 暂停负载、`<= 75°C` 恢复负载），在安全前提下持续向主板注热 30 秒，使各 NTC 产生 `+3.1°C ~ +14.6°C` 显著温升。
   - `35–80s`（45s）：**长余波（Aftershock）被动扩散**（完全撤载，`PWM = 0%`），观测低频热波向远端扩散、撤载后过冲（Post-stop Overshoot）以及纯被动指数冷却曲线。
   - `80–125s`（45s）：**满速风冷**（`PWM = 100%`），观测外围大热容节点的强制降温速率，结束后自动恢复 `PWM = 0%`。

3. **长周期历史统计交叉验证**
   - 读取本机 `/data/user/0/com.gongmi.fancontrol/files/history.csv`（14,672 条采样，跨度 172 小时），计算 8 槽位互相关滞后（114 分钟最长连续段）及不同 PWM 档位下的 30s 滑窗降温速率与冷却时间常数 $\tau$。

---

## 三、测试结果汇总

### 1. 大脉冲 + 长余波实测数据（以 `t = 35.0s` 撤载为滞后零点）

| 传感器 | 基线 (°C) | 峰值 (°C) | 峰值温升 $\Delta T$ | 起跳时间 | 撤载后见顶滞后 | 余波过冲 | 被动降温速率 (`PWM=0%`) | 被动时间常数 $\tau_{\text{pass}}$ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `cpu-medium6-1-3` | 37.90 | 94.96 | `+57.06` | `0.0s` | `-21.5s` | — | `-11.81 °C/min` | — |
| `pmic6661-6-ts2` | 34.04 | 48.65 | `+14.61` | `0.0s` | `-3.0s` | `0.00` | `-11.18 °C/min` | **`18.2s`** |
| `pmic6661-6-ts1` | 34.41 | 48.65 | `+14.24` | `0.5s` | `-2.5s` | `0.00` | `-11.97 °C/min` | **`14.7s`** |
| `X7_therm` | 33.16 | 46.92 | **`+13.76`** | `0.5s` | `-0.5s` | `+0.42` | `-11.49 °C/min` | **`17.0s`** |
| `display_therm` | 32.36 | 44.06 | `+11.70` | `0.5s` | `-0.5s` | `0.00` | `-11.52 °C/min` | **`21.2s`** |
| `mtktsAP` | 32.83 | 43.47 | `+10.64` | `1.0s` | `0.0s` | `0.00` | `-9.73 °C/min` | **`23.4s`** |
| `FAN_therm` | 32.05 | 41.04 | `+9.00` | `1.0s` | `0.0s` | `0.00` | `-8.31 °C/min` | **`27.9s`** |
| `charger1_therm` | 31.52 | 39.44 | `+7.92` | `1.0s` | `0.0s` | `0.00` | `-8.11 °C/min` | **`30.6s`** |
| `quiet_therm` | 31.64 | 38.78 | `+7.13` | `2.5s` | `+1.5s` | `+0.17` | `-6.80 °C/min` | **`35.2s`** |
| `mtktsbtsmdpa` | 32.16 | 39.21 | `+7.05` | `3.0s` | `+2.0s` | `+0.21` | `-7.30 °C/min` | **`31.7s`** |
| `mtktsbtsnrpa` | 31.25 | 37.03 | `+5.78` | `2.5s` | `+1.5s` | `+0.09` | `-5.09 °C/min` | **`41.7s`** |
| `wifi_therm` | 30.73 | 34.98 | `+4.24` | `5.0s` | `+5.0s` | `+0.28` | `-2.96 °C/min` | **`64.2s`** |
| `flash_therm` | 30.69 | 35.98 | `+5.29` | `4.5s` | `+5.5s` | `+0.40` | `-3.77 °C/min` | **`62.6s`** |
| `battery` | 29.80 | 32.90 | `+3.10` | `8.5s` | **`+9.0s`** | **`+2.60`** | `-1.69 °C/min` | **`91.2s`** |
| `bms` | 30.00 | 31.80 | `+1.80` | `69.5s` | **`+39.5s`** | **`+2.00`** | — | — |

### 2. 长周期（172 小时）强风冷段统计（`PWM ≥ 70%`）

- **时间常数 $\tau = R_{th} C_{th}$**：CPU/SoC `98.9s` < GPU `229.7s` < PMIC `320.6s` < Charger `408.1s` < Fan `461.0s` < Shell(`quiet_therm`) `466.6s` < Battery `566.2s`。
- **长程互相关滞后（vs CPU）**：CPU/SoC (`+0s`) → GPU (`+1s`) → PMIC (`+2s`) → Fan (`+4s`) → Charger / Shell (`+9s`) → Battery (`+74s`)。

---

## 四、热学推理与工程结论

### 1. 热扩散方向与物理相对位置推理

综合“0.5s 短脉冲峰值顺序”与“30s 大脉冲起跳/余波顺序”，热量从 SoC 裸晶向整机的传播呈清晰的四级梯度：

1. **第一扩散圈（主板核心均热层，滞后 0.5–3s）**：
   `SoC → X7_therm (+1.0s) / PMIC (+1.5–2.0s) → mtktsAP (+2.5s) → display_therm (+3.0s) & FAN_therm (+3.0s)`。
   - **推理**：`X7_therm` 与 SoC 热阻最低、热容最小（$\tau_{\text{pass}} = 17.0\text{s}$）；`display_therm` 在短脉冲中温升高达 `+2.02°C`、大脉冲中与 `X7_therm` 同步起跳（`0.5s`），说明主热源向屏幕侧的导热路径极短且耦合极强；`FAN_therm` 紧随其后（与 `mtktsAP` 仅差 `0.5s`），说明风扇风道紧贴核心均热区域。
2. **第二扩散圈（主板背面与射频中游，滞后 5–7.5s）**：
   `quiet_therm (+5.0s) / charger1_therm (+5.5s) → mtktsbtsnrpa / mtktsbtsmdpa (+7.5s)`。
   - **推理**：`quiet_therm`（当前 `fanctld` 唯一归入“机身”槽的传感器）位于核心均热层的下游，滞后于 `X7_therm` / `display_therm`，被动时间常数（`35.2s`）约为 `X7_therm` 的 2 倍。
3. **第三扩散圈（边缘模组，滞后 8–12s）**：
   `wifi_therm (+8.0s) → flash_therm (+12.0s)`，热容明显增大（$\tau_{\text{pass}} \approx 62–64\text{s}$）。
4. **末端蓄热池（电池包，滞后 9–74s）**：
   - **推理**：大脉冲撤载后，`battery` 表面 NTC 才刚刚进入爬坡并在余波中续涨 `+2.60°C`（滞后 `+9.0s`），`bms` 甚至在撤载 **39.5 秒后** 才见顶；在 172 小时日常负载下，`Bat(3)` 相对 CPU 滞后高达 **74 秒**，强风冷时间常数达 **566 秒**。电池包是整机热容最大、与主板热隔离最明显的蓄热池。

### 2. 对 `fan-control` 控制策略的直接指导

1. **不宜用 `Bat(3)` 作为主控温输入**：电池存在严重的“余波过冲”与数十秒级热滞后，无法及时响应 SoC 瞬时高负载，且一旦电池升温极难靠短时风冷拉回。
2. **建议补全 `slot_for` 的关键漏采 NTC**：[`slot_for`](file:///data/data/com.termux/files/home/fix/fan-control-handover-nWk45j/repo/native/src/main.rs#L289-L316) 目前遗漏了响应最快的主板 NTC（`X7_therm`）、温升最大的屏幕侧 NTC（`display_therm`）以及射频/相机 NTC。
3. **推荐控温组合**：日常曲线控制优先使用 **`FAN_therm`（槽位 6）、`mtktsAP`（槽位 1）或 `PMIC`（槽位 5）** 作为低滞后中继输入（过滤 CPU 0.5s 毛刺，同时保留 2–4s 级快速响应），并以 **`display_therm` / `quiet_therm`** 约束机身/屏幕体感温度。

---

## 五、声学约束与风扇散热对象定位

### 1. 声学约束（实测）
- **电啸声禁区**：`PWM ≈ 20%` 附近存在明显电啸声，不推荐使用；其余区间主要表现为风噪。
- **现行控制与禁区的冲突**：
  - 默认曲线 [`Curve::default_curve`](file:///data/data/com.termux/files/home/fix/fan-control-handover-nWk45j/repo/native/src/main.rs#L160-L172) 第一段为 `(35°C, 0%) → (40°C, 30%)`，[`pwm_at`](file:///data/data/com.termux/files/home/fix/fan-control-handover-nWk45j/repo/native/src/main.rs#L209-L229) 的线性插值会在 `37.5–39.2°C`（日常轻载高频区间）输出 `15–25%`，正中电啸带。
  - [`slew()`](file:///data/data/com.termux/files/home/fix/fan-control-handover-nWk45j/repo/native/src/main.rs#L426-L434) 按 `MAX_STEP = 8` 步进时，从 `0%` 爬坡到 `30%` 也会经过 `16% / 24%`。

### 2. 风扇“谁散谁的热”
- **直接散热对象**：**SoC 主板核心均热区 + 风道鳍片**（`CPU/GPU` → `X7_therm` → `PMIC` → `mtktsAP` / `FAN_therm`）。`history.csv` 显示 `CPU/SoC` 峰值降温速率可从低风 `-18.6 °C/min` 翻倍到满风 `-39.8 °C/min`，`FAN_therm` 从 `-1.8` 提至 `-4.0 °C/min`。
- **间接降温对象**：`display_therm`、`quiet_therm`、`charger1_therm` 等下游节点，主要靠压低上游主板温度梯度减少热流灌入。
- **非直吹蓄热池**：`battery` / `bms` 滞后高达 74s、$\tau \approx 566\text{s}$，电芯几乎不受风道直接对流冷却，风扇对其作用主要是**上游截流**（趁热量尚未传入电芯前在主板/风道侧排出）。

---

## 六、官方温控机制实测对比（`prague`）

基于 `/odm/etc/thermal-*.conf`（近 30 套场景配置）、`/vendor/etc/thermald-devices.conf`、`vtskin1..10` 与 `dumpsys thermalservice` 现场快照：

1. **核心约束与阈值**：官方以 `vtskin`（虚拟壳温）和 `BATTERY` 为核心约束。`dumpsys thermalservice` 静态节流阈值：`SKIN` 为 `53 / 55 / 57°C`，`BATTERY` 为 `50 / 55 / 59°C`，`CPU / GPU / SOC` 为 `85 / 90 / 100°C`。
2. **执行手段**：以限制功耗为主（`cpu-isolate-0..7`、`gpu_thermal_limit`、`constant_charge_current`、`thermal_max_brightness`、`thermal_hbm_disabled`、`modem_level` / `wifi_limit`），风扇（`cooling_fan_enable` + `target_level`）介入极晚。
3. **现场实测**：在 `CPU/SOC = 73.0°C`、`SKIN / BATTERY = 41.6°C` 时，官方 `target_level` 与 `pwm_duty` 仍为 `0`。官方策略倾向“静音优先 + 先攒热后限频”。

---

## 七、后续设计待办（暂挂）

1. **软件定位拍板**：明确 `fanctld` 是保持“App 存活期内的伴生温控器”（5 分钟 `IDLE_RELEASE_MS` 交还系统），还是演进为“脱离 App 独立自治的持久 Root 温控服务”。
2. **补充标定实验**：
   - **A/B 对比脉冲**：相同大脉冲温升后分别在 `PWM = 0%` 与 `PWM = 100%` 下记录 `0–30s` 降温斜率比值 $k_{\text{fan}} / k_{\text{passive}}$，精确量化各 NTC 的直接吹风权重。
   - **PWM ↔ RPM ↔ 风噪甜点标定**：在典型档位测量 `SpeedSensor` 真实转速并标注风噪体感分界。
3. **控制算法升级方向**：
   - 引入**声学禁区跳过 + 温度滞回（Hysteresis）**（如直接跳过 `1–29%` 电啸带，`0% ⇄ ≥30%` 滞回切换）。
   - 结合 `X7_therm` / `mtktsAP` / `FAN_therm`（低滞后前馈）与 `display_therm` / `quiet_therm`（壳温约束）替代单一槽位静态查表。
