# Flipper Rokid

把 Flipper Zero 的屏幕投到 Rokid 眼镜上，并用眼镜镜腿触控板操作 Flipper。

---

## 这是什么

- **手机 App（`phone/`）**：通过 BLE 连接 Flipper Zero，接收 1024 字节的 1bpp 屏幕帧，
  再用 Rokid CXR-L 会话把画面推给眼镜；同时接收眼镜发回的按键，转成 Flipper 的按键事件。
- **眼镜 App（`glass/`）**：用 CXR-S 订阅画面帧并绘制到眼镜屏幕上，把触控板按键回传给手机。

两端的 App 都在这套硬件上实测跑通；除此之外没有做过兼容性验证。

## 架构

```
Flipper Zero  ──BLE──▶  手机 App  ──CXR-L──▶  Rokid AI App  ──CXR-S──▶  眼镜 App
             (128x64 1bpp)        (sendCustomCmd)             (rk_custom_client)
                              ◀── 触控板键 ──────────────────────  (rk_custom_key)
```

- 手机 App 连 Flipper 的 BLE 串口服务，自己实现 RPC（`varint32(长度) + protobuf(Main)`）。
- 画面帧通过 CXR-L 的 `sendCustomCmd("rk_custom_client", Caps, 1024 字节)` 发给眼镜；
  `Caps` 里带画面方向（0~3）。
- 眼镜端订阅 `rk_custom_client` 收帧，按 3 倍放大绘制（横屏 384×192 / 竖屏 192×384）。
- 眼镜触控板的按键通过 `sendMessage("rk_custom_key", ...)` 回传，手机端转成
  `PRESS → SHORT → RELEASE` 的 Flipper 按键序列。
- 另有 `rk_custom_cfg` 通道下发配置（反相显示、镜像开关、退出）和心跳。

## 已测试环境

| 项目 | 实测值 |
|---|---|
| 手机 | 荣耀 30 Pro，Android 12 |
| 眼镜 | Rokid Glasses 消费版，系统 `1.27.009-20261014-150203`，480×640 |
| Flipper | Flipper Zero，Momentum 固件 |
| 手机端构建 | JDK 17，AGP 8.11 / Gradle 8.14.2，compileSdk 34，minSdk 28 |
| 眼镜端构建 | JDK 17，AGP 8.5.2 / Gradle 8.9，compileSdk 34，minSdk 28 |

**只在这一套设备上验证过。** 其他机型、其他眼镜系统版本、其他固件都没有测试。

## 依赖要求

1. **JDK 17**（两个工程都用它编译）。
2. **Android SDK**：compileSdk 34、build-tools 34+，`local.properties` 里的 `sdk.dir` 指向本机 SDK。
3. 手机端需要能访问 Rokid Maven 仓库（`https://maven.rokid.com/repository/maven-public/`），
   依赖 `com.rokid.cxr:client-l:1.1.2`；眼镜端依赖 `com.rokid.cxr:cxr-service-bridge:1.7.3`。
4. 手机上安装 **Rokid AI App**（`com.rokid.sprite.aiapp`），并且**在 Rokid AI App 里连好眼镜**
   ——只用系统蓝牙配对是不够的。

## 构建与安装

两个工程是独立的 Gradle 工程，分别构建：

```powershell
cd phone
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk

cd ..\glass
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

在 Android Studio 里直接打开 `phone` 或 `glass` 目录也可以。

## 使用方法

1. 打开手机 App，它会自动连上一次用过的 Flipper；第一次用点状态条左侧文字进入设备页选设备。
2. 点状态条左侧文字 → 切到「显示」栏 → 点「连接」，按提示完成 Rokid 授权
   （授权页里需要先打开「信任未验证应用」再点「继续」）。
3. 连上后眼镜会自动被拉起并显示 Flipper 画面。
4. 眼镜触控板：前滑 = 下，后滑 = 上，单击 = 确定，双击 = 返回。
5. 「镜像」开关关掉后眼镜清屏；「反相」开关控制画面是"背景发光"还是"黑底亮点"。
6. 关闭手机 App 后眼镜会在几秒内自动退出并回到桌面。

## 已知限制

- **眼镜侧只有四个手势**：前滑、后滑、单击、双击。触控板只上报 KeyEvent，没有二维坐标，
  所以没有上滑/下滑，也没有左右键；按住不产生可区分的事件，因此没有长按。
- **只在手机 App 前台工作时转发**，没有做后台常驻服务。
- **眼镜 App 必须由手机端的 CXR 会话拉起**，用 `adb shell am start` 手动启动收不到画面。
- 眼镜到手机的按键通道实测偶发丢消息（同一时刻多条会被合并），按键有概率不生效。
- 眼镜端退出时会把进程一起结束（CXR-S SDK 没有取消订阅的接口，否则重新订阅会拿到 -2）。
- 画面在 Flipper 屏幕没有变化时不会刷新；重新打开「镜像」会强制补一帧。

## 常见问题

**授权页一直不弹？** 确认手机装了 Rokid AI App、并且眼镜已经在 Rokid AI App 里连上。
授权页里先打开「信任未验证应用」，否则「继续」是灰的。

**眼镜黑屏？** 先确认手机端「显示」栏的状态是「已连接」；再看「镜像」开关是否被关掉了。
眼镜 App 只能被会话拉起，手动 `am start` 不生效。

**画面卡住不动？** Flipper 静屏时不产生新帧，这是正常的；按一下 Flipper 任意键即可刷新。

**按键没反应？** 见「已知限制」里的通道丢消息问题，稍等重按通常能生效。

## 许可证

本项目以 **GPL-3.0** 发布，详见 [LICENSE](LICENSE)；参考项目、协议来源与商标声明见
[NOTICE](NOTICE)。