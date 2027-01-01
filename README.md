# 影跃 (YingYue)

<img src="icon.png" width="140" alt="影跃图标">

**影跃** — 一个本地视频动态壁纸 App，源自开源项目 [UndeadWallpaper](https://github.com/maocide/UndeadWallpaper)（GPL-3.0），由社区按 GPL-3.0 继续修改而成。

播放你自己手机里的视频作为桌面动态壁纸；随机/顺序播放、桌面手势切视频、缩略图网格播放列表、文件夹浏览加入、桌面进度条（可拖动）、进度记忆等。**不联网、无广告、无在线壁纸、无统计**。

> 本项目是 UndeadWallpaper 的修改版（fork），不是原作者官方版本。原作者：maocide。  
> This is a modified fork of UndeadWallpaper by maocide, distributed under GPL-3.0.

## 功能

- 本地视频动态壁纸，只引用路径，不复制视频文件
- 播放列表 4 列缩略图网格：时长/进度、已播/看完/正在播标记、按目录标签筛选
- 全部视图为 MiXplorer 式文件夹浏览：从内部存储逐层进入目录，支持「只看有视频的文件夹」（只检查当前层）、点视频文件直接将其所在目录设为壁纸并播放、长按文件夹直接设为壁纸（含子文件夹）；目录/视频显示缩略图预览
- 文件夹主页图标网格：主页不扫描，进入文件夹才统计数量；长按文件夹加入列表（可含子文件夹）
- 顶部标签长按：仅未播（记忆开关）、清空该目录 / 清空播放列表（只留当前）；全部看完的目录显示 ✓
- 桌面手势：单指上滑下一个 / 下滑上一个；双击打开播放列表；双指上滑删除当前视频
- 桌面底部进度条：
  - 方案一：悬浮条（可拖动，独立悬浮窗）
  - 方案二：画在壁纸画面内（随壁纸一起隐藏，无残影）
  - 两种模式可在 设置 → 画面与互动 中切换，位置可调
- 播放列表：按文件夹分块播放（同目录视频始终连在一起，新视频进入该目录块末尾）；搜索、排序方式（加入时间 / 文件名 / 修改时间 / 时长 / 文件大小，支持升降序）、刷新扫描、自动发现新视频（可选）
- 视频画面：智能/显示全部/铺满/拉伸、缩放、旋转、镜像、背景、视差、触摸互动（可关）
- 视频原声开关与音量、全局倍速、单个视频临时倍速、从指定位置播放（拖动进度条）
- 已播/看完进度长期保留（除非卸载/清除数据），已播判定 90% 或自然播完
- 息屏/切应用/多任务/切换动画时暂停播放并屏蔽手势，省电
- 仅未播模式持久记忆；可搜索；可清理缩略图缓存

## 构建

要求：JDK 17、Android SDK（compileSdk / targetSdk 36）、minSdk 31（Android 12+）。

```bash
./gradlew :app:assembleRelease
```

- 应用包名：`com.yingyue.wallpaper`
- 代码命名空间保留 `org.maocide.undeadwallpaper`（源自上游，保留版权与 GPL 声明）
- 当前 `app/build.gradle.kts` 的 release 使用 debug 签名（方便本地覆盖安装）；正式分发请替换为你自己的签名
- 构建产物：`app/build/outputs/apk/release/app-release.apk`

## 需要/使用的权限

- 所有文件访问（读取/删除视频）
- 显示在其他应用上层（桌面手势打开列表、悬浮进度条、提示浮层；方案二仅用于透明触摸区）
- 读取视频、播放音频、震动
- 不使用网络权限

## 许可证

本项目遵循 **GNU General Public License v3.0**，见 [LICENSE](LICENSE)。

- 原项目：UndeadWallpaper，Copyright (C) 2025-2026 maocide，GPL-3.0
- 本修改版：影跃 (YingYue)，按 GPL-3.0 发布；修改了 UI、播放列表、文件夹浏览、手势、进度条、进度记录等
- 按 GPL-3.0 要求，分发二进制时需提供对应版本的完整源码

## 致谢

感谢 maocide 开源的 UndeadWallpaper，以及 ExoPlayer/Media3、AndroidX、Material Components、Kotlin 等开源项目。
