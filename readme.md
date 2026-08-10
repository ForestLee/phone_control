# remote_control / remote_client — 手机远程监控控制系统

## 一、这是什么

本系统由**两个 Android 应用**组成，用于对一部手机进行远程实时监控与反向控制：

- **remote_client**（安装在被监控的手机上）：采集手机麦克风声音、GPS 坐标并实时上传；
  同时能接收控制端下发的音频并在手机上播放（双向对讲），还支持远程屏蔽微信、调整录音音量、退出应用等。
- **remote_control**（安装在监控设备上）：通过 WebSocket 与手机保持连接，提供
  **控制页**（查看连接状态、切换手机、启停各项功能、查看日志）和**地图页**（实时查看手机位置与历史轨迹）。

系统还附带一套可选的 **Python 服务端**（`control.py` / `location.py` / `map.py` 等），
可以让普通电脑充当控制端，效果与 remote_control 一致。

> 目录中的 `1.jpg`、`2.jpg` 是 remote_control 的界面截图，分别为控制页与地图页。

---

## 二、通信方式

手机与控制端通过**一条 WebSocket 连接**通信（默认端口 **9994**），同一连接上承载四类数据，
通过帧前缀区分：

| 类型 | 帧格式 | 方向 | 用途 |
|------|--------|------|------|
| 控制消息 | 文本 `msg_type_control:<payload>` | 双向 | 握手、命令下发、命令响应、日志转发 |
| 上行音频 | 二进制 `msg_type_upstream:<数据>` | 手机 → 控制端 | 实时上传手机麦克风声音 |
| 下行音频 | 二进制 `msg_type_downstream:<数据>` | 控制端 → 手机 | 把控制端麦克风声音发给手机播放 |
| 定位上报 | 文本 `msg_type_location_report:<json>` | 手机 → 控制端 | 周期上报 GPS 坐标 |

### 连接握手

手机侧始终由 **remote_client 主动连接**控制端（地址、端口由用户在首次启动时填写）。

```
remote_client  --(TCP)-->  remote_control  :9994
     |  发送: msg_type_control:msg_init_request:<user>:<phone_name>
     |<-- 回复: msg_type_control:msg_init_config:<json>
     |  此后正常收发命令与数据
```

`user` 是用户身份标识（连接过滤、在控制端列表中选择手机的依据），
`phone_name` 是手机名称（默认取系统设备名）。

### 控制命令（msg_type_control 文本载荷）

| 命令 | 作用 |
|------|------|
| `upstream start` / `stop` / `status` | 开始 / 停止 / 查询 手机录音上传 |
| `downstream start` / `stop` / `status` | 开始 / 停止 / 查询 向手机播放声音（双向对讲） |
| `location_report start` / `stop` / `status` | 开始 / 停止 / 查询 手机定位上报 |
| `wechat block` / `unblock` / `status` | 屏蔽 / 解除屏蔽 / 查询 微信前台 |
| `volume up` / `down` | 增大 / 减小 手机录音音量 |
| `app exit` | 退出 remote_client |

音频编码支持 **PCM（16kHz / 16bit / 单声道）** 与 **Opus**，由 `codec` 配置项决定。

---

## 三、手机端 remote_client

- 包名：`com.websocketpcm.recorder`
- 界面：**无可见界面**（透明 Activity，不出现在最近任务），运行状态通过前台通知展示。
- 安装后后台常驻，等待控制端连接与命令。

### 首次启动

应用首次启动（或未保存配置时）会弹出**服务器连接对话框**，需要填写三项：

1. **服务器地址** —— 支持 IP 地址或域名/DNS 名称，默认 `remotecontrol.de5.net`
2. **端口号** —— 控制端实际监听的端口（remote_control 默认 `9994`），默认 `80`
3. **用户名（必填）** —— 用户身份标识，不能留空

> 连接地址只以这里填写的值为准，之后服务器下发的配置中即使包含 `server_ip` 也会被忽略。

填写并确认后，应用依次请求以下权限（一次性授权，后续启动不再弹出）：

1. 悬浮窗（用于微信屏蔽）
2. 使用情况访问（微信前台检测兜底）
3. 运行时权限：录音、定位、通知
4. 忽略电池优化（保证后台运行）
5. 开机自启动（各厂商设置页）

权限就绪后启动前台服务，开始尝试连接服务器。

### 手动启动 / 更新参数

后续启动时若已保存配置，会**直接使用上次保存的地址、端口和用户名**，不再弹窗。
如需通过命令行重新指定，可用 `adb` 启动并携带参数：

```bash
adb shell am start -n com.websocketpcm.recorder/.MainActivity \
    -e ip <服务器地址> -e port <端口> -e user <用户名> [--ez save true]
```

### 可选功能

- **微信屏蔽**：开启后通过悬浮窗覆盖微信界面，阻断前台交互；需额外在系统设置中
  打开 remote_client 的"无障碍服务"（`WechatAccessibilityService`），以及悬浮窗权限。
- **离线坐标采集**：断开连接期间按配置周期采集 GPS 坐标；重连后自动上传并合并到轨迹。

---

## 四、控制端 remote_control

- 包名：`com.websocketpcm.control`
- 界面：顶部两个标签页 **Control / Map**。

### Control 控制页

![控制页](1.jpg)

- **状态栏**：显示"● connected / ● disconnected"，以及退出按钮。
- **手机选择区**：
  - 下拉框列出 phone.json 中已登记的用户（格式 `用户 (手机名称)`）；
  - **Select** —— 选择该用户作为当前监控对象。选定后只有该用户的手机会被接受连接，
    其他用户的连接会被拒绝（`error:user mismatch`）；
  - **User Add** —— 手动登记一个新用户（填用户名，手机名称可选）。
- **功能按钮**：Upstream / Downstream / Location / WeChat 四个开关组，以及 Volume 增/减。
  手机未连接时按钮置灰；连接后点击即可远程启停对应功能。
- **日志区**：底部滚动显示运行日志（含手机连接时的客户端 IP、收发消息、命令响应等），
  保留最近 500 条，连接建立前产生的日志也会补显示。

> **自动登记**：当"未选择任何手机"时，第一个连上来的手机会被**自动写入 phone.json 并选中**，
> 无需手动添加。

### Map 地图页

![地图页](2.jpg)

地图页是内嵌的网页地图（Leaflet，由控制端本地 HTTP 服务 `http://127.0.0.1:9996/map.html` 提供）：

- **实时定位**：显示手机当前所在位置的标记，并自动平滑移动；
- **历史轨迹**：绘制手机运动轨迹连线，点击点位可查看定位时间与精度；
- 支持地图缩放、拖拽、切换图层等。

定位数据由手机端 `location_report start` 开启后周期上报；断线期间采集的离线坐标，
重连后会自动合并进轨迹。

---

## 五、编译与安装

环境要求：Android SDK（本项目使用 `compileSdk 34`、`minSdk 26`）、JDK 11+。

### 编译

```bash
# remote_client（手机端）
cd android
./gradlew :app:assembleDebug
# APK 输出：app/build/outputs/apk/debug/app-debug.apk

# remote_control（控制端）
cd android_control
./gradlew :app:assembleDebug
# APK 输出：app/build/outputs/apk/debug/app-debug.apk
```

应用名称与版本号：`remote_client` / `remote_control` 的版本号为**编译时间**，
启动时会在日志中打印（`Version (build time): ...`）。

### 安装

```bash
# 手机端
adb uninstall com.websocketpcm.recorder
adb install android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.websocketpcm.recorder/.MainActivity

# 控制端
adb uninstall com.websocketpcm.control
adb install android_control/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.websocketpcm.control/.MainActivity
```

### 查看日志

```bash
# 手机端
adb logcat -s MsgHandleService WsControlClient PhoneControlServer AudioCapture ...

# 控制端
adb logcat -s ControlHub ConfigManager ControlServer ControlPhoneLink LocationTracker ...
```

---

## 六、配置说明（phone.json）

remote_control 使用 `phone.json` 管理已登记手机与运行参数。首次启动会从安装包 assets
目录拷贝一份到应用私有目录（`filesDir/phone.json`），之后即读写该文件。

```json
{
    "phones": [
        { "user": "meizu20",   "phone_name": "MEIZU20Inf" },
        { "user": "xiaomi12",  "phone_name": "Xiaomi12" }
    ],
    "map_history_data_file": "meizu20_map.json",
    "server_ip": "127.0.0.1",
    "server_control_port": 9994,
    "location_rest_port": 9996,
    "location_report_interval": 5000,
    "disconnect_location": true,
    "disconnect_location_interval": 5000,
    "codec": "opus"
}
```

| 字段 | 说明 |
|------|------|
| `phones[]` | 已登记手机列表，每项为 `user`（用户标识，用于连接过滤与选择）与 `phone_name`（手机名称） |
| `map_history_data_file` | 轨迹历史文件名，按当前选中用户的 `${user}_map.json` 生成 |
| `server_control_port` | 控制端 WebSocket 监听端口（默认 9994） |
| `location_rest_port` | 地图页 REST API 端口（默认 9996） |
| `location_report_interval` | 手机定位上报间隔（毫秒，默认 5000） |
| `disconnect_location` / `disconnect_location_interval` | 断连时是否开启离线坐标采集及其间隔 |
| `codec` | 音频编码：`pcm` 或 `opus` |

---

## 七、Python 服务端（可选）

如果控制端不是 Android 设备，可用 Python 程序替代 remote_control：

```bash
# 交互式控制台（连接手机后可输入 upstream/downstream/location_report/wechat 等命令）
python control.py config/phone.json

# 定位 / 轨迹服务（RestAPI + 地图页）
python location.py config/phone.json

# 网页地图（Leaflet）
cd location/web && python3 -m http.server 8000
# 浏览器打开 http://<ip>:8000，加载数据源 9996 端口
```

> 注：Python 侧 `config/phone.json` 目前仍是旧格式（`ip`/`name` 字段），
> 若与新的 Android 端混用，需要同步为 `user`/`phone_name` 结构。

---

## 八、典型使用流程

1. 安装并启动 remote_control（控制端），授权录音等权限，使其开始监听 `9994`。
2. 在手机安装并启动 remote_client，首次启动填写服务器地址、端口和用户名并授权。
3. 手机连上控制端后（控制页显示 ● connected）：
   - 点击 **Upstream start** —— 开始实时收听手机麦克风；
   - 点击 **Downstream start** —— 开始向手机对讲；
   - 点击 **Location start** —— 开始上报位置，切到 **Map** 页查看实时位置与轨迹；
   - 点击 **WeChat block** —— 远程屏蔽手机微信；
   - 点击 **Upstream stop / app exit** —— 停止采集或退出手机端。
4. 手机断开网络后会按配置自动采集离线坐标，重连后自动补传。
