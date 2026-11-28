# 25_百度原生对接仪表_Binder契约反编译

> 基线：2026-11-23
> 来源：反编译车机端百度地图 APK `com.baidu.mapauto`（`D:/custin_logs/apk/com.baidu.mapauto-2.apk`，42MB，3567 类）
> 工具：jadx headless MCP
> 目的：用**百度 APK 内部代码**确证「百度 → HSAE 仪表」的传递方式与字段布局，作为黑盒抓包（21/22 号文档）的权威补证
> 关联：`13_原厂三包与仪表投影分析.md`、`14_原厂三包功能全景与架构拆解.md`、`21_车机监控与日志采集.md`、Reborn 侧 `HsaeFrameCodec.kt` / `HsaeClusterTransport.kt`

---

## 0. 一句话结论

百度地图**内置了整套华阳 autosdk**（`com.hsae.autosdk.*`），通过 Binder 服务
`com.hsae.auto.IBINDER_NAVIGATION` 直接调用 `INavigation` 接口（14 个方法）。
实车抓到的 **`size=104` 数据帧 = `cluTbtControl`（转向箭头+距离）**，`size=0` 探活 = `getNavigationStatus`。
**这套契约与 Reborn 的 `HsaeFrameCodec.writeTbt` 逐字节一致**，证明项目此前逆向的 HSAE 仪表契约 100% 正确。

---

## 1. 传递方式

### 1.1 服务连接

```java
// com.hsae.autosdk.navigation.Navigation.getNewStub()
this.navigation = INavigation.Stub.asInterface(
    ServiceManager.getService("com.hsae.auto.IBINDER_NAVIGATION"));
```

- 服务名：**`com.hsae.auto.IBINDER_NAVIGATION`**（`com.hsae.core` 提供的系统服务）
- 单例 `Navigation.getInstance()`，`getStub()` 每次调用都 `pingBinder()` 探活，死了自动重连

### 1.2 与实车抓包对照

| 实车 binder_chain 观察 | 对应接口调用 |
|---|---|
| `com.baidu.mapauto → com.hsae.core  call  size=0` | `getNavigationStatus()`（transact 7，空参数） |
| `com.hsae.core → com.baidu.mapauto  reply  size=4` | 返回 `boolean`（Parcel 里写 int 0/1） |
| `com.baidu.mapauto → com.hsae.core  call  size=104` | **`cluTbtControl()`（transact 1）** |
| `com.hsae.core → com.baidu.mapauto  async  size=96/100` | HSAE 异步回推（ADAS/车辆状态回调，另走回调 binder） |

---

## 2. INavigation 接口全量（14 方法）

| transact 码 | 方法签名 | 用途 |
|---|---|---|
| 1 | `cluTbtControl(byte,int,byte,int,byte,byte,byte)` | **转向箭头 + 距离（104 字节帧）** |
| 2 | `setHuLanguageInfo(byte×5)` | 语言 |
| 3 | `setDisplayTG(boolean,byte)` | 显示开关 |
| 4 | `setNaviWarnDist(int,byte,byte)` | 警告距离 |
| 5 | `setNaviSpd(byte×10)` | **限速** |
| 6 | `setNaviEstDist(byte×5,int,byte×3)` | **ETA/剩余里程** |
| 7 | `getNavigationStatus()` | **探活 + 导航态查询** |
| 8 | `updateAdasMapPosition(int,byte,int)` | ADAS 位置 |
| 9 | `updateAdasMapProfileLong(int,int,byte×3)` | ADAS 纵剖面(长) |
| 10 | `updateAdasMapProfileShort(int,byte,int×3,byte)` | ADAS 纵剖面(短) |
| 11 | `updateAdasMapSegment(int,byte×8)` | ADAS 分段 |
| 12 | `setNaviCameraAlertSettingStatus(byte)` | 摄像头提醒开关 |
| 13 | `setNaviV2MetaE(byte,byte)` | V2 元数据 |
| 14 | `sendClusterADASParser(byte[],int)` | ADAS 数据包 |

---

## 3. 那 104 字节 = `cluTbtControl`（transact 1）

### 3.1 Parcel 写入顺序（`INavigation.Stub.Proxy.cluTbtControl`）

```java
parcel.writeInterfaceToken("com.hsae.autosdk.navigation.INavigation"); // ~84 字节
parcel.writeByte(b2);     // type           ← 转向图标码 displayType
parcel.writeInt(i);       // sideStreet     ← 15（固定）
parcel.writeByte(b3);     // direction      ← 航向/方向角
parcel.writeInt(i2);      // distanceTurnPoint ← 剩余距离（米）
parcel.writeByte(b4);     // combinedSideStreet ← 15（固定）
parcel.writeByte(b5);     // scale          ← 单位（0=米 / 1=公里）
parcel.writeByte(b6);     // distancetoTurnPoint ← 百米位小数
```

13 字节数据 + 接口描述符 ≈ 104 字节，与实车 `size=104` 吻合。

### 3.2 字段语义（百度自己 debug 日志的命名）

`NaviClusterUpdater.updateTBTInfo` 打印：

```
[MapAutoToNaviService] sendCamDistance :
  type | sideStreet | direction | distanceTurnPoint | combinedSideStreet | scale | distancetoTurnPoint
```

### 3.3 与 Reborn `HsaeFrameCodec.writeTbt` 对照（逐字节一致）

```kotlin
sink.byte(frame.displayType)   // type
sink.int(15)                   // sideStreet
sink.byte(frame.direction)     // direction
sink.int(frame.distVal)        // distanceTurnPoint
sink.byte(15)                  // combinedSideStreet
sink.byte(frame.scale)         // scale
sink.byte(frame.frac)          // distancetoTurnPoint
```

✅ **完全一致**。Reborn 之前就是按这套契约在写仪表，方向没有错。

---

## 4. ETA / 剩余里程 = `setNaviEstDist`（transact 6）

`NaviClusterUpdater.updateTBTSubInfo` → `setNaviEstDist`，字段：

```
estDistF | estDistUnit | estHour | estMin | azimuth | estDistI | estimTimeFormat | estimTimeType | estPointType
```

对应 `HsaeFrameCodec.writeEst`（distF/unit/hour/minute/azimuth/distVal/estimTimeFormat/timeType/estPointType），同样一致。

---

## 5. 限速 = `setNaviSpd`（transact 5）

10 个 byte，对应 `HsaeFrameCodec.writeSpeed`（overSpdAlarm/nonSpdTrap/3×warningZone/curveWarning + spdLimitType + spdLimitUnit + spdInfoType + kph）。

---

## 6. displayType 转向码映射（`NaviClusterManager.convertMapAutoTypeToDisplayType`）

百度内部转向码（`com.baidu.mapauto` 的 TBT 类型）→ HSAE `displayType` 码，共 155 条。

### 6.1 基础八向（最常用）

| 百度码 | HSAE displayType | 含义 |
|---|---|---|
| 1 | **65** | 直行 |
| 2 | **66** | 右前 |
| 3 | **67** | 右转 |
| 4 | **68** | 右后 |
| 5 | **72** | 掉头 |
| 6 | **69** | 左后 |
| 7 | **70** | 左转 |
| 8 | **71** | 左前 |

> 这正是项目文档 22 号记录的「箭头码位 65 直行/66 右前/67 右转/68 右后/69 左后/70 左转/71 左前/72 掉头」。

### 6.2 其它关键码

| HSAE displayType | 含义 |
|---|---|
| 8 | **罗盘**（`displayType=8`，仅非导航时出现） |
| 2 | 目的地方向 |
| 96 / 97 / 99 / 100 / 102 / 104 / 105 / 107 | 环岛系列（进/出环岛多档） |
| 144 / 145 / 146 / 147 / 148 / 149 | 匝道/出入口系列 |
| 112 / 115 / 118 / 121 / 124 | 车道级指引 |
| 176 / 178 / 212 | 特殊场景 |
| 217 / 233 / 234 / 235 / 236 / 237 | 服务区/收费站等（百度码 150–155） |
| 255 | **未知/不显示** |

### 6.3 罗盘航向量化（`getClusterDirection`）

```java
byte b2 = (byte)(((byte)(((double)((360.0f - f) / 22.5f)) + 0.5d)) * 3);
if (b2 > 47) return 0;   // 越界归 0
return b2;
```

0–360° 航向 → 0–47 档（16 扇区 × 3 量化），作为 `direction` 字节填入 `cluTbtControl`。

---

## 7. 关键结论汇总

1. **百度原生直连 HSAE**：服务 `com.hsae.auto.IBINDER_NAVIGATION`，接口 `INavigation`。
2. **仪表四类数据都有明确方法**：TBT（cluTbtControl）、限速（setNaviSpd）、ETA（setNaviEstDist）、警告（setNaviWarnDist）、ADAS（updateAdasMap*/sendClusterADASParser）。
3. **104 字节 = 转向箭头+距离帧**，字段布局与 Reborn `HsaeFrameCodec` 完全一致。
4. **探活 = getNavigationStatus**（size=0 调用、size=4 回复）。
5. **displayType 全表**（155 条映射）为转向码语义的权威来源，可直接回填 `ClusterMapper.mapTurnType`。

---

## 8. 反编译产物位置

- APK：`D:/custin_logs/apk/com.baidu.mapauto-2.apk`（42MB）
- 关键类：
  - `com.hsae.autosdk.navigation.INavigation`（接口 + Stub.Proxy 的 Parcel 读写）
  - `com.hsae.autosdk.navigation.Navigation`（服务连接单例）
  - `com.hsae.autosdk.tbt.NaviClusterManager`（displayType 映射 + 罗盘计算）
  - `com.hsae.autosdk.tbt.NaviClusterUpdater`（updateTBTInfo/updateTBTSubInfo → transact）
  - `com.hsae.autosdk.tbt.MapAutoToNaviService`（被 `com.mnsoft.adas.MapAutoToNaviAdas` 引用）
