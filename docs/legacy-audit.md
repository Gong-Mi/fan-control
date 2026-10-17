# 旧实现审计（HOSHINO-LUYI/mi-fan-control）

基于 2026-09-24 的 `main`（5d2f681）与 V2.2 发布 APK（versionCode 202601014）。

## 1. 转速链路是伪造的

- `app/src/main/assets/fix_speed`：295,812 B，stripped aarch64 ELF，Rust + `libandroid.so`，
  字符串含 `target_level` / `real_speed` / `path` / `ASensorManager_*`。
- `FanApp.java:61-86` 把 binary 复制到 `filesDir` 并 `chmod +x`；
  `FanApp.java:26-33` 冷启动 1s 后启动；
  `FanSpeedSimulator.java:72-85` 每次启动先 `pkill -f fix_speed`；
  `FanSpeedSimulator.java:107-126` 用 `su -c nohup ... &` 启动。
- `FanSpeedSimulator.java:32-45` 的 `getRealSpeed()` 读的是 `real_speed` 节点，
  不是传感器；`FanUtil.java:486-495` 把值 `2` 当作无效哨兵。

实测（prague）：

- 守护进程运行时：`real_speed = 14363`（PWM 60），传感器事件 14384 / 1390。
- 杀掉守护进程：`real_speed = 2`，传感器仍可用；
  `dumpsys sensorservice` 显示 `sip_fan_speed` 对普通应用
  `has sensor access: true`，我们的 `SpeedSensor`（uid 10351）订阅成功。
- 结论：旧实现完全可以在 Java 里 `SensorManager` 直读，却选择了
  “Rust root daemon 写 sysfs → su cat 读回” 的绕路。

## 2. su 调用方式

`FanUtil.java:528-563`：

```java
process = new ProcessBuilder("su", "-c", cmd).start();
while ((line = reader.readLine()) != null) sb.append(line).append("\n");
boolean finished = process.waitFor(200, TimeUnit.MILLISECONDS);
```

- 先读到 EOF 再 `waitFor`，超时永远只在命令已经结束后才检查，不能限制卡死的 `su`。
- 每条命令一个进程；`readPwmDuty`、`getCurrentTemp`、`getRealSpeed`、
  `checkAndRegainControl` 各走一次，UI 刷新 1s 时每秒多次 fork。
- `synchronized static` 把全部 root I/O 串行化；任何一次卡住会阻塞所有调用。

## 3. 状态不是单一来源

- `FanUtil.java:24-33`：`cacheRpm/cacheTemp/currentControlMode/targetPwmDuty/...`
  全是 `public static volatile`；UI（`HomeFragment.java:155-156`）、服务、小组件都直接改。
- `FanUtil.java:708-713`：`setFanPwmDuty()` 无论 `echo` 是否成功都更新
  `targetPwmDuty`；`applySmoothPwm()` 因此会认为已经写入。
- `FanUtil.java:801-859`：模式切换在写硬件之前先改全局 `currentControlMode` 并落盘，
  写失败后 UI 仍然显示新模式。
- `FanUtil.java:884-898`：`calcPwmByTemp` 假定点按 x 升序；编辑器允许把点拖过邻居
  （`SmartCurveEditView.java:187-198` 只 clamp 到 20-100，不检查相邻点），
  曲线的插值段会错乱。

## 4. 硬编码

- `FanUtil.java:60-77`：8 个温度槽位直接绑定 `thermal_zone23/68/71/62/46/13/20`。
  实测 zone68/62 为 ENODATA，zone71 是 wifi-ddie-0，zone46 是 PMIC，zone13 是中核。
- `FanUtil.java:114-119`：风扇节点按 `ro.product.marketname` 是否包含 `k90 max` 二选一；
  未知机型默认走 Ultra 路径，直接写错节点。
- `FanUtil.java:59-69`：槽位名称写死中文，和实际 type 无关。

## 5. 前台服务 / 保活

- `FanRefreshService.java:210-223`：每轮 `acquire(1000)` + `release()` wake lock，
  循环本身最短 500ms（`FanRefreshService.java:232-240`），等于持续唤醒。
- `FanRefreshService.java:290-307`：底层模式下每轮都重写一次 `target_level`，
  值没变也写。
- `FanRefreshService.java:310-323`：`temp > 40 && rpm == 0` 连续 15 轮才自愈；
  但 `rpm == 2` 被 `FanUtil` 改成 0，风扇实际在转时也会触发。
- `FanAccessibilityService.java:8-30`：`eventTypes = 0`，纯保活。

## 6. 曲线编辑

- `SmartCurveEditActivity.java:36`：固定 8 个点，不能增删。
- `SmartCurveEditView.java:187-198`：拖动只 clamp 到 0-99 / 20-100，
  允许 x 越过相邻点、允许高温段 PWM 低于低温段。
- `SmartCurveEditActivity.java:343-355`：导入 JSON 直接 `setCurvePoints`，
  不排序、不校验；`saveCurve()` 只检查“至少两个节点”。
- `FanUtil.java:884-898`：因此运行时可能拿到 `pwmAt()` 的错误区间，甚至返回 0。

## 7. 仓库/发布

- 公开仓库文件列表只有 `app/`、`docs/`、`README.md`、`LICENSE`、`.gitignore`；
  没有 `settings.gradle.kts`、根 `build.gradle.kts`、`gradle/wrapper/`，
  无法从源码构建。
- `app/build.gradle.kts` 写 `versionCode = 20260906`、`versionName = "V2.1"`；
  V2.2 APK 的实际 `versionCode = 202601014`、`versionName = "V2.2"`，
  发布包不是这个源码状态构建的。
- V2.2 APK 的 `classes.dex` 仍含 `thermal_zone23`、`核心温度(` 字符串，
  没有 PR #4 的 `全核峰值` 槽位名，说明发布包也没合入那批修复。

## 8. 破坏性副作用

- `FanSpeedSimulator.java:75`：`pkill -f fix_speed` 的 pattern 会匹配到执行它的
  shell 自己的命令行（包含 `fix_speed` 字样）。实测这次操作直接把命令链杀掉。
- `FanUtil.java:721-727`：直接 `settings put system cooling_fan_enable 0/1`，
  进程异常退出时可能把系统控制留在关闭状态；没有恢复路径。
