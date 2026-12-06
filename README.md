<p align="center">
  <img src="docs/cover.png" alt="CatgirlDesk Cover Banner" width="100%" />
</p>

# 小鱼桌面 · CatgirlDesk（通用 Android 独立 AI 桌面伴侣）

将任意闲置 **ARM64 Android 10+ 手机或平板** 一键变身为独立离线 AI 桌面伴侣终端（**零 Termux、零运行期 Root 依赖**，单 APK 自包含 HTTP/WS 服务、离线语音唤醒/声纹/人脸识别、本地笔记 RAG 与硬件解码立绘）。

## 真机实拍预览

### 1. 星海浮窗主界面（破界彩绘徽章 · 实时硬件遥测 · 3D 视差）
![星海浮窗主界面](docs/screenshots/hud_main.jpg)

### 2. 深夜关灯 OLED 极简线稿时钟（纯黑防烧屏 · 自动像素漂移）
![深夜 OLED 线稿时钟](docs/screenshots/night_oled_clock.jpg)

### 3. 季节主题与 WebGL 飘雪粒子（24 节气联动）
![冬日雪夜主题](docs/screenshots/winter_snow_theme.jpg)

### 4. 双栏分屏控制台模式（左半互动立绘 · 右半全能仪表盘）
![双栏分屏控制台](docs/screenshots/split_dashboard.jpg)

---

## 跨设备兼容性

| 维度 | 支持情况 |
| :--- | :--- |
| **系统与架构** | 任意 **Android 10 (API 29) 及以上** · **ARM64 (`arm64-v8a`)** 手机或平板 |
| **Root / Termux** | **运行期完全无需 Root，完全无需 Termux**（单 APK 直接安装运行） |
| **屏幕比例适配** | 自动适配 `19:9`–`21:9` 全面屏、`16:9` 经典手机、`16:10` / `4:3` 安卓平板横屏 |
| **硬件传感器降级** | 自动探测环境光、距离、加速度计、气压计、陀螺仪与 GPS；缺失某颗传感器自动优雅跳过，GPS 无信号自动降级 IP 定位；电池状态自动兼容 AOSP `µA`/`mA` 单位与旁路直供电检测 |
| **前摄方向适配** | 人脸检测自动尝试 `{0°, 270°, 90°, 180°}` 四方向，兼容不同品牌手机前摄模组安装角度 |

---

## 核心特性
- **全离线语音与声纹识别**：自研 ARM64 `libvoice_daemon.so`（Sherpa-ONNX 关键词唤醒 + SenseVoice ASR + 1.5s 环形缓冲零截断 + 3D-Speaker 192 维本地声纹识别）。
- **本地人脸感知与离座归来问候**：自研 ARM64 `libface_embed.so`（YuNet + SFace 128 维），自动在座亮屏/离座息屏，离座 ≥ 30 分钟归来触发专属问候。
- **硬件解码透明立绘 + 季节粒子 + 3D 视差**：H.264 堆叠 Alpha WebGL 硬解渲染、24 节气 WebGL 粒子引擎、陀螺仪 `TYPE_GAME_ROTATION_VECTOR` 三层裸眼 3D 视差。
- **深夜 OLED 线稿时钟**：纯黑 `#000000` 背景 + 白色透明线稿 + 每分钟防烧屏像素漂移，支持深夜关灯自动切换或顶栏一键手动进入。
- **本地个人笔记 RAG**：离线 `.md`/`.txt` 中文 2-gram + 关键词检索与 DeepSeek 工具调用。
- **局域网管理后台 (`/admin`)**：设备状态监控、密钥配置、声纹/人脸录入、笔记 RAG 管理、传感器灵敏度调节、实时事件日志与个人数据一键备份/恢复。

---

## 项目目录结构
```text
├── android_apk/       # 独立 Android APK 源码、资源与跨平台 build_apk.sh
├── admin_web/         # React + Ant Design 局域网管理后台源码
├── static/            # 主界面 WebGL 前端、H.264 透明立绘视频与视觉素材
├── native/            # ARM64 C++ 原生推理源码 (voice_daemon.cpp / face_embed.cpp)
├── scripts/           # 一键模型下载脚本 (download_models.sh) 与可选 Root 自启脚本
└── docs/screenshots/  # 真机实拍图
```

---

## 三步一键复现构建（macOS / Linux 通用）

### 方式 A：直接下载成品 APK
前往本仓库 **Releases (`v2.0`)** 直接下载 `CatgirlDesk-standalone.apk` 安装到任意 ARM64 安卓设备，启动后访问设备局域网管理后台 `http://<设备IP>:8080/admin` 填写你的 API Key 即可使用。

### 方式 B：从源码一键编译
前置依赖：JDK 11+、Node.js 18+、Android SDK（设置 `ANDROID_HOME` 或使用默认路径，脚本自动探测最新 `build-tools` 与 `android.jar`）。

```bash
# 1. 一键拉取离线 ONNX 模型与 ARM64 原生库（从 GitHub Release v2.0）
bash scripts/download_models.sh

# 2. 构建局域网管理后台前端
cd admin_web && npm install && npm run build && cd ..

# 3. 编译并签名独立 APK（自动同步 static/ 静态资源）
cd android_apk && bash build_apk.sh
```
编译产物位于 `android_apk/CatgirlDesk-standalone.apk`。

## 安全说明
- `config.json`、签名私钥 `*.keystore`、个人记忆 `memory/`、个人笔记 `notes/` 及运行期数据均已列入 `.gitignore`，仓库仅保留源码与通用模板 `config.example.json`。

## 开源协议（禁止商用）
- 本项目采用 **[CC BY-NC-SA 4.0](LICENSE)**（署名-非商业性使用-相同方式共享 4.0 国际许可协议）开源。
- **仅限个人学习、交流与非商业用途**；禁止任何形式的商业售卖、倒卖打包、有偿代装或未授权商业集成。如需商业授权，请联系作者。
