# DJI Osmo DUML over BLE —— 协议速查

> 来源：对 DJI Mimo 的 BLE 抓包逆向，已在 **Osmo Pocket 3** 上实测通过。
> 参考实现 <https://github.com/yigitkonur/lib-osmo-ble>（含 `PROTOCOL.md`）。
> 本文是给 Java 端移植时的备忘，**不是** DJI 官方文档；Pocket 4 Pro 未实测。

## 1. GATT 结构

| UUID | 名称 | 属性 | 用途 |
|---|---|---|---|
| `0000fff0-0000-1000-8000-00805f9b34fb` | 主服务 | — | — |
| `...fff3` | — | R/W/Notify/Indicate | 不要往这里写 DUML |
| `...fff4` | PairingRequestor | R/W/Notify/Indicate | 写 `[0x01, 0x00]` 触发配对；**所有上行 DUML 都从这里通知** |
| `...fff5` | Sender | R/W(writeWithoutResponse)/Notify | **DUML 命令写到这里** |

两个最容易踩的坑：

1. 命令必须写 `FFF5` 且用 **writeWithoutResponse**，写 `FFF3` 会被设备静默忽略（不报错、也不回包）。
2. 遥测和响应只在 `FFF4` 的通知里，`FFF5` 订了也收不到东西。

## 2. 帧格式

```
偏移  长度  含义
0     1     0x55
1     1     length 低 8 位
2     1     (length 高 2 位) | (version << 2)     version = 1 → 0x04
3     1     CRC8，覆盖 [0..2]
4     2     target，小端：sender(低) | receiver(高)
6     2     message id，**大端**，自增（从 0x0100 起）
8     1     flags：0x40 请求 / 0xC0 响应 / 0x00 主动上报
9     1     cmdSet
10    1     cmdId
11    N     payload
末2   2     CRC16，小端，覆盖除自身外全部
```

`length = 13 + payload.length`（11 头 + payload + 2 CRC）。

### CRC 参数

| | poly | init | xorout | refin/refout |
|---|---|---|---|---|
| CRC8 | `0x31` | `0xEE` | `0x00` | true |
| CRC16 | `0x1021` | `0x496C` | `0x0000` | true |

反射实现：CRC8 用反射多项式 `0x8C`，CRC16 用 `0x8408`。

## 3. 设备地址

| ID | 设备 |
|---|---|
| `0x00` | 广播 |
| `0x01` | Camera (Ambarella SoC) |
| `0x02` | App |
| `0x03` | 飞控 |
| `0x04` | **Gimbal** |
| `0x05` | 中板 |
| `0x06` | 遥控器 |
| `0x07` | Wi-Fi 子系统 |
| `0x08` | DM36x 转码 |

`target = sender | (receiver << 8)`，所以 App→云台 = `0x02 | (0x04 << 8) = 0x0402`，线上字节 `02 04`。

## 4. 云台指令（cmdSet = 0x04，target = 0x0402）

| cmdId | 名称 | payload |
|---|---|---|
| `0x01` | PWM 控制 | 3 × uint16 LE，363..1685，中心 1024 |
| `0x02` | 查询位置 | 空 |
| `0x05` | 位置上报（Gimbal→App） | ≥12B，见下，约 20Hz |
| `0x0A` | 角度设置 | pitch/roll/yaw (int16 LE, ×10) + speed(int16) + flags + speed/2000 |
| `0x0C` | **角速度控制** | pitch/roll/yaw speed (int16 LE, 度/秒 ×10) + flags(bit0=enable) |
| `0x14` | **绝对角度** | pitch/roll/yaw (int16 LE, ×10) + flags + duration |
| `0x15` | 增量移动 | 20B，int8 步进 |
| `0x4C` | 重置并设模式 | 2B：0=lock 1=follow 2=FPV |

`0x14` 的 flags：bit0=pitch、bit1=roll、bit2=yaw。本工程发 `0x05`（pitch + yaw），duration 暂填 `1`（语义未确认）。

`duration` 这一字节在原文档里没有给出单位，实测时若云台动作"太慢/太快"，优先调它。

### 位置上报（0x05）payload

| 偏移 | 类型 | 字段 | 单位 |
|---|---|---|---|
| 0 | int16 LE | pitch | ×0.1 度 |
| 2 | int16 LE | roll | ×0.1 度 |
| 4 | int16 LE | yaw | ×0.1 度 |
| 6 | uint8 | mode/flags | — |
| 8 | uint16 | yaw joystick | — |
| 10 | uint8 | limit flags | — |

## 5. 配对握手

```
1. 往 FFF4 写 [0x01, 0x00]
2. 等 ~200ms
3. 往 FFF5 发 SetPairingPIN：
     target = 0x0702, flags = 0x40, cmdSet = 0x07, cmdId = 0x45
     payload = PackString(identifier) + PackString(PIN)
4. 收 C00745 响应：
     payload[1] == 0x01 已配对
     payload[1] == 0x02 需要配对（相机屏幕会弹确认）
5. 收 400746（PairingPINApproved，payload=0x01）表示用户在相机上确认了
```

`PackString` = `[1 字节长度][UTF-8 字节]`。

原始逆向里用的默认值：identifier `001749319286102`、PIN `love`。
**这两个值很可能是绑定具体设备/账号的**，换机大概率失效——这也是"直连云台"方案最大的不确定性。如果配对反复失败，基本可以判定这条路在 4 Pro 上走不通，需要改用机械云台。

## 6. 不需要的东西

如果只做头部跟踪，**完全不用走直播流那套流程**（PrepareToLiveStream → Wi-Fi → RTMP），只需要：
连接 → 订阅 → 配对 → 发云台角度。省掉 90% 的复杂度。
