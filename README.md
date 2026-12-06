# Quest 3D 浏览器 (Quest 3D Browser)

专为 **Meta Quest 2 / Quest Pro / Quest 3** 打造的「通用网页浏览 + 嗅探 + 内置 OpenXR 原生真 3D 影院」独立 Android 应用。  
**无需跳转 Quest 官方浏览器**——直接在 App 内打开任意网站、嗅探 MP4 / HLS (`.m3u8`) 视频流后，点击 **App内3D** 即可在本 App 内直接进入 OpenXR 双眼独立立体渲染的曲面巨幕影院（并附带端侧 ONNX Runtime AI 深度学习视差 + 60fps 光学景深 + 裸手手势控制）。同时也保留了 Quest 浏览器联动模式作为备选。

## 核心亮点

- **真正单 App 闭环（内置 OpenXR 原生 3D 影院）**：
  - 2D 浏览器面板（`MainActivity`）浏览网页，VR 影院页面（`OpenXrCinemaActivity`，带 `com.oculus.intent.category.VR`）接管 OpenXR 双眼 Swapchain。
  - **Media3 ExoPlayer** 直接硬解视频流到 OpenGL ES 3.0 纹理，直接送入 Quest 左右眼，不经过任何 `captureStream` 压缩，画质与帧率拉满，彻底告别浏览器黑屏与卡顿。
  - **端侧 ONNX Runtime AI 深度估计**（Depth Anything V2 Small INT8）运行在独立 CPU 后台线程，自动从 `huggingface.co` / `hf-mirror.com` 缓存下载；AI 未就绪时自动使用 **60fps 多线索光学景深 + Joint Bilateral 边缘对齐**，无缝衔接。
  - 检测到运行在非 VR 普通手机等无 OpenXR 运行时环境时，会自动回退调用浏览器 3D 页面。
- **通用网页视频嗅探 + 认证代理**：
  - 网络层请求拦截 + 页面 DOM `<video>` / `<source>` + `fetch` / `XHR` Hook，自动捕获 `.m3u8`、`.mp4`、`.webm` 等视频流，自动携带网页 `Cookie`、`Referer`、`Origin` 与 `User-Agent`。
  - 首页支持直链一键转 3D 播放、书签、历史记录、桌面版 (`PC`) / 移动版 (`Mobile`) 切换。
- **备选：Quest 官方浏览器单标签页联动**：
  - 在嗅探面板也可点 **浏览器 / 推到网页**，利用本地 `127.0.0.1:8888` 代理与 WASM Worker AI 在 Quest 浏览器全屏观看，并可通过 `/api/remote_state` 在 App 内原地切换下一集。

## Quest 2 裸手手势说明（内置 OpenXR 影院内）

进入 **App内3D** 影院后，支持直接使用 Quest 2 裸手手势控制（蓝色/绿色指尖光标提示）：
- **食指 + 拇指 轻捏松开**：暂停 / 继续播放
- **食指 + 拇指 捏住上划 / 下划**：切换 下一集 / 上一集
- **食指 + 拇指 捏住右划 / 左划**：快进 +10s / 快退 -10s
- **食指 + 拇指 长捏不放 (>1.2s)**：巨幕重新居中对齐当前视角
- **无名指 + 拇指 轻捏**：循环切换 3D 立体强度（10 / 16 / 22 / 28，自动保存）
- **中指 + 拇指 长捏 (>0.85s)**：退出 3D 影院返回浏览器界面

## GitHub Actions 云端打包 APK

本项目已配置 `.github/workflows/build-apk.yml`（含 NDK / CMake / Khronos OpenXR Loader Prefab 自动编译）：

```bash
cd d:\devlop\quest-3d-browser
git add .
git commit -m "feat: Quest 3D Browser with native OpenXR 3D cinema"
git remote add origin <你的 GitHub 仓库地址>
git push -u origin main
```

推送后在 GitHub 仓库的 **Actions** 页面等待构建完成，即可下载产物 `quest-3d-browser-debug-apk` 并通过 SideQuest 安装到 Quest 设备。
