# 头控云台 HeadTrack × DJI Osmo

用**耳机里的头部姿态**去驱动**大疆 Pocket 的云台**，做一个"你看哪、机器就看哪"的跟拍机位。
全程在手机本机完成，不经过电脑、不经过 DJI Mimo。

---

## 一、先说结论：这条链路有两处真实的未知数

这不是"写个 App 就行"的项目，卡点在硬件协议上，必须用真机验证。诚实地说：

| 环节 | 状态 | 说明 |
|---|---|---|
| 耳机 → 手机（头部姿态） | 🔴 **最大风险** | 小米从 Buds 4 Pro 起用的是"**耳机端独立计算空间音频**"，六轴传感器算出的姿态很可能**只在耳机内部闭环，根本不发给手机**。同类案例：Jabra Elite 10 Gen 2 被逆向证实——姿态数据从不出现在 GATT 上。 |
| 手机 → Pocket（云台控制） | 🟡 **协议已知，型号待验** | DUML-over-BLE 已被完整逆向并在 Pocket 3 上实测通过（service `FFF0` / 写 `FFF5` / 收 `FFF4`）。Pocket 4 Pro 大概率同族，但**没有在 4 Pro 上验证过**，且配对握手可能需要相机端确认。 |
| 手机内部（姿态→角度映射） | 🟢 已实现 | 死区、平滑、限幅、归零，都在本工程里。 |

所以本工程的第一功能不是"跟拍"，而是**探针**：把耳机的 GATT 结构、所有通知字节、系统传感器清单全部倒出来，用 10 分钟把上面两个未知数变成已知。

---

## 二、这个 App 装上去能干什么

1. **耳机探针**：扫描并连上 Redmi Clip Neo，打印全部 service / characteristic，订阅所有可通知特征，把原始字节以十六进制实时刷在日志里。转头 → 看哪条通道在动 → 就知道姿态有没有出来。
2. **系统传感器探针**：列出手机上所有传感器，并尝试 `TYPE_HEAD_TRACKER`（Android 13+ 的 AOSP "Head tracker HID protocol"）。注意这里有个坑：**该传感器类型默认不对第三方 App 开放**（官方原话 "typically not available for apps to use"），只有厂商通过 dynamic sensors API 暴露才读得到。所以 App 会同时检查 `android.hardware.sensor.dynamic.head_tracker` 特性、扫动态传感器列表，并把结果打进日志——一行日志就能告诉你这台机器到底支不支持。
3. **云台直控**：搜索 `Osmo` 广播 → 连接 → 订阅 → 发 DUML 绝对角度指令，让云台转起来。带配对按钮和完整收发日志。
4. **跟踪映射**：以归零时刻为原点，头部相对转角 → 云台目标角，25 Hz 下发，带增益/死区分级可调。

---

## 三、架构

```
┌────────────────────────┐
│ 头部姿态来源（三选一）  │
│ ① TYPE_HEAD_TRACKER    │  Android 13+ 标准 HID 协议
│ ② 耳机 BLE 通知（逆向） │  Redmi Clip Neo 私有通道
│ ③ 通用 BLE IMU（兜底）  │  任意 quaternion/euler 广播
└───────────┬────────────┘
            │ HeadPose(yaw, pitch)
            ▼
     ┌──────────────┐   死区 / 增益 / 平滑 / 限幅
     │   Tracker    │────────────────────────┐
     └──────────────┘                        │ 25Hz
                                             ▼
                                    ┌─────────────────┐
                                    │  DjiGimbal      │
                                    │  DUML over BLE  │
                                    └────────┬────────┘
                                             │ FFF5 writeWithoutResponse
                                             ▼
                                    ┌─────────────────┐
                                    │ Osmo Pocket 4P  │
                                    │  yaw / pitch    │
                                    └─────────────────┘
```

---

## 四、10 分钟真机验证（最重要的一段）

### 步骤 1：装 APK

见第六节。装好后打开，允许蓝牙权限。

### 步骤 2：看系统有没有把耳机当"头部追踪设备"

App 启动默认走「系统传感器」，日志里会出现：

```
I/Sensor: 共 N 个传感器：
I/Sensor:   type=37 Head Tracker | ...
```

- 出现 `type=37` → **中大奖**，AOSP 标准链路可用，直接跳到步骤 4。
- 只有 `type=11`（旋转矢量，手机自己的）→ 说明耳机没走标准链路，继续步骤 3。

### 步骤 3：扒耳机的 GATT

点「蓝牙耳机」→ 自动扫描并连接名字含 Redmi/Buds/Clip/Xiaomi 的设备。日志会出现：

```
I/BleHead: ===== GATT 结构（N 个服务）=====
I/BleHead: service 0x180A  ...
I/BleHead:    char 0x2A29 props=R  ...
...
I/BleHead: 0xXXXX <- 12 34 56 78 (4B)
```

**戴上耳机，左右转头、点头**，盯住日志：

- 某条字符的通知字节随头部动作规律变化 → 这就是姿态通道，记下 UUID 和包长（8B/16B 大概率是四元数，6B/12B 可能是欧拉角）。
- 所有通道纹丝不动 → **姿态确实没出耳机**，这条路走不通，见第五节。

### 步骤 4：连 Pocket

先把 DJI Mimo 从后台划掉（BLE 是独占的，Mimo 占着就连不上）。

点「连接 Pocket」→ 日志出现 `服务就绪：FFF4=true FFF5=true` → 状态变绿。
若提示「没有找到 0xFFF5」，说明 4 Pro 换了特征值，把日志里 `dumpAllServices` 那几行发我，我来改。

### 步骤 5：试转

点「开始跟踪」，左右转头。云台应该跟着动。
不动的话按顺序排查：日志里有没有 `crc=BAD`（CRC 参数不对）→ 有没有响应帧（配对没过）→ 角度是否被限幅卡住。

---

## 五、如果耳机姿态出不来（大概率）

不要死磕。三个可行替代，按性价比排序：

1. **买一颗 BLE IMU，别在头带上**（约 ¥60–150）
   WitMotion BWT901 / 维特 HWT101、M5StickC + MPU6886 都行。
   本工程的「蓝牙耳机」数据源就是通用解析器（16B float 四元数 / 8B int16 四元数 / 12B 欧拉角），大概率直接认。
   **这条路 100% 能通**，代价是头上多一个模块。

2. **机械云台底座**（约 ¥80–200）
   ESP32 + 两个舵机做二维转头台，Pocket 整机放上去。
   完全绕开 DJI 私有协议和配对，只要 BLE UART 发角度，稳定性和手感都比直连云台好（Pocket 自带云台 yaw 行程有限，转头大了会顶限位）。

3. **等/找厂商通道**
   若小米后续把 Clip Neo 接入 Android 标准 spatial audio 的 head tracking，步骤 2 就会直接出现 `type=37`，届时本 App 无需改动。

---

## 六、编译出 APK

本工程**零第三方依赖**（纯 Android Framework + Java 17），不需要 AndroidX/Compose，构建面最小。

### 方式 A：GitHub Actions（没有 Android Studio 时最省事）

1. 把 `HeadTrackPocket` 整个目录推到一个 GitHub 仓库（`.github/workflows/build-apk.yml` 已在里面）。
2. 仓库 Actions 页 → `build-apk` → Run workflow。
3. 跑完在 Artifacts 里下载 `headtrack-apk`，里面是 debug 和 release 两个 APK。

### 方式 B：Android Studio

1. `File → Open` 选择 `HeadTrackPocket` 目录。
2. 工程里已放好 `gradle/wrapper/gradle-wrapper.properties`，Android Studio 会自己下载 Gradle 8.8，**不用手动装 Gradle**。等右下角 Gradle Sync 跑完（Build 窗口没有红字）。
3. 出 APK 的菜单（不同版本叫法不同）：
   - 新版（Iguana 及以后）：`Build → Generate App Bundles or APKs → Generate App Bundles or APKs…`
   - 旧版：`Build → Build Bundle(s) / APK(s) → Build APK(s)`
4. 产物在 `app/build/outputs/apk/debug/app-debug.apk`；右下角会弹“APK(s) generated successfully”，点 `locate` 直接定位文件。

> 菜单是灰的 / 找不到：说明 Gradle Sync 没成功，先看 Build 窗口第一条报错。`Build → Make Project`（Ctrl+F9）只编译不出 APK。

### 方式 C：命令行（本机已装 JDK 17 + Android SDK）

```bash
cd HeadTrackPocket
gradle wrapper --gradle-version 8.8   # 首次生成 gradlew
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 七、工程结构

```
app/src/main/java/com/headtrack/pocket/
├── MainActivity.java              界面与状态编排
├── core/
│   ├── AppLog.java                环形日志 + UI 接收端
│   └── Tracker.java               姿态→角度映射（死区/增益/平滑/限幅）
├── pose/
│   ├── HeadPose.java              四元数 → yaw/pitch
│   ├── HeadSource.java            数据源抽象
│   ├── SensorHeadSource.java      TYPE_HEAD_TRACKER / 旋转矢量
│   └── BleHeadSource.java         GATT 探针 + 通用姿态解码
└── dji/
    ├── Duml.java                  DUML 帧编解码 + CRC
    └── DjiGimbal.java             BLE 连接、配对、云台指令
```

协议细节见 [docs/DJI-DUML.md](docs/DJI-DUML.md)。

---

## 八、已知坑（都写在代码注释里了）

- DUML 必须写到 `FFF5` 且用 `writeWithoutResponse`；写到 `FFF3` 会被静默忽略。
- 上行数据（含遥测）只在 `FFF4` 的**通知**里，`FFF5` 收不到。
- DUML 的 `message id` 是大端，`target` 是小端。
- 写特征值前要拿到 MTU ≥ 25，否则配对帧（≈43B）会被截断。
- 云台 yaw 有机械行程限制，映射时必须限幅，否则会撞限位并丢步。
- BLE 独占：DJI Mimo 连着的时候，你的 App 连不上。

---

## 九、参考

- DJI Osmo BLE 协议逆向（Pocket 3 实测）：<https://github.com/yigitkonur/lib-osmo-ble>
- AOSP 头部追踪 HID 协议：<https://source.android.com/docs/core/interaction/sensors/head-tracker-hid-protocol>
- Jabra Elite 10 Gen 2 头部追踪逆向（"姿态不出 GATT"的关键反例）：<https://git.pg.edu.pl/p829296/jabra-elite10-re>
- 小米 Buds 4 Pro "独立空间音频"（耳机端计算）：公开评测与官方资料

> 协议来自第三方逆向，非 DJI 官方文档。仅用于个人设备上的实验，注意固件升级可能改变行为，也注意不要违反 DJI 的使用条款。
