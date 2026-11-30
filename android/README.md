# Android 端说明

Kotlin + Jetpack Compose，最小权限、完全离线。MVP 目标：**标准 Motion Photo 优先**——
识别动态照片、给指定的人贴头像、另存为新的动态照片（保留声音），原件永不修改。

## 构建与测试

需要 JDK 17、Android SDK（compileSdk 35、minSdk 29）。仓库自带 Gradle wrapper（8.14.3），
不需要预先安装 Gradle；`local.properties` 里的 `sdk.dir` 由本机/CI 各自设置（已被 gitignore）。

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk            # 或写入 android/local.properties 的 sdk.dir
./gradlew :app:testDebugUnitTest               # 156 项 JVM 单测（无需设备）
./gradlew :app:assembleDebug                   # 产出 app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug                       # abortOnError = true，必须零 error
```

> 首次运行会下载 Gradle 发行版与依赖（需要网络）；之后可加 `--offline` 离线跑。
> CI 上用完全相同的三条命令（见 `.github/workflows/ci.yml`）。

## 代码结构

```text
app/src/main/java/app/avatarpin/
  MainActivity.kt            # 入口：系统照片选择器（不申请相册权限）+ 相册 EDIT/SEND 入口
  model/AvatarPinProject.kt  # 手写 JSON 映射；未知字段/禁用键在读取时直接报错
  motionphoto/               # 动态照片：探测 / JPEG 段 / ISOBMFF / 重封装 / 导出
    MotionPhotoProbe.kt      #   XMP Container Directory + 旧式 MicroVideo
    MotionPhotoPackager.kt   #   重建主图 + 视频，重算长度与偏移，回读自检
    MotionPhotoExporter.kt   #   MediaExtractor -> MediaMuxer 透传（不重编码），失败即取消
  face/
    FaceDetectorService.kt   #   bundled ML Kit（离线）静态检测 + 视频帧采样
    FaceTrack.kt             #   关键帧轨迹：插值、不跨人、断档标注、重新捕获
  media/
    ImageCodec.kt            #   解码/编码/圆形裁切
    PhotoMetadata.kt         #   EXIF 方向（保证"检测坐标 == 画布坐标"）
    MotionFaceTracker.kt     #   MediaCodec 逐帧解码 -> 人脸 -> 轨迹
    MediaStoreWriter.kt      #   只 INSERT 新行，DCIM/AvatarPin，失败回滚
  render/
    AvatarGeometry.kt        #   直径 = 脸宽 × 1.15，clamp 0.06..0.45，EPSILON 取整
    InteractionGeometry.kt   #   命中检测、层级、避让、阅读顺序
    AvatarCompositor.kt      #   像素合成（圆形 + 描边，非破坏性）
  editor/
    EditorCore.kt            #   编辑状态机（分配/手动优先/合并重检测/按时间取位置）
    EditorSession.kt         #   打开（探测+检测+跟踪）与导出编排
    AvatarStore.kt           #   头像裁切、占位头像、内容寻址 ref
  ui/
    EditorViewModel.kt       #   不可变 UI 快照 + 撤销栈 + 异步任务
    EditorScreen.kt          #   舞台 / 手势 / 人物卡片 / 头像栏 / 动态预览 / 导出菜单
```

## 关键约束（代码里都有对应注释）

1. **原件只读**：相册只 INSERT 新行；写失败删自己刚插入的行；`MediaStoreWriter.sanitize` 会折叠 `..`。
2. **音轨不能丢**：如果源有音轨而导出结果没有，直接抛 `ExportError.AudioLost` 并取消导出，绝不静默输出无声版本。
3. **关键帧标记**：`MediaExtractor.SAMPLE_FLAG_*` 与 `MediaCodec.BUFFER_FLAG_*` 数值不同，必须显式翻译（lint `WrongConstant` 抓过一次真实 bug）。
4. **手动优先**：重新检测永远不会覆盖用户拖过的位置。
5. **不确定要说出来**：轨迹断档 → `uncertainRangesMs` → UI 提示"跟踪不稳"，不偷偷贴到错的脸上。
6. **未分配的脸绝不覆盖**：`EditorCore.stickersFromPeople` 只为已分配的人产生贴纸。

## 能力状态

见仓库根的 [README 能力表](../README.md) 与 [contracts/export-capabilities.json](../contracts/export-capabilities.json)。
**没有任何一项被标成 `verified`**：动态照片"相册能否识别、长按能否播放、声音是否同步"必须真机验证，
流程见 [真机验收清单](../docs/DEVICE_TEST_CHECKLIST.md)，结果写进
[Android 真机报告](../docs/reports/ANDROID_DEVICE_REPORT.md)。`ExportCapabilitiesTest` 会在没有真机证据时
阻止把能力标成 `verified`。

## 已知限制

- `minSdk = 29`（见 [ADR-0004](../docs/decisions/0004-android-minsdk-and-mediastore.md)）。
- 动态照片导出时贴纸位置取**封面帧**；逐帧跟随的视频合成尚未接入（`MotionFaceTracker` 已完成采样与建轨）。
- 厂商私有动态照片格式只探测 + 降级为静态照片。
- HDR / 10-bit 源导出为 8-bit SDR 并提示。
- debug APK 约 98 MB（bundled ML Kit 模型），发布需按 ABI 拆分。
- 「继续上次编辑」只保留最近一次会话，且需要把原文件复制到私有目录（≤64 MB），取舍见 ADR-0007。

## 权限（隐私闸门）

最终 APK 的 manifest 里只应有：

| 权限 | 为什么需要 |
| --- | --- |
| `android.permission.ACCESS_MEDIA_LOCATION` | 读取动态照片里内嵌视频的位置（Exif/XMP 里的 `Container:Directory`），纯本地 |
| `app.avatarpin.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | AndroidX 内部广播保护，由依赖自动声明 |

`com.google.mlkit:face-detection` 的 AAR 自己声明了 `INTERNET` 与 `ACCESS_NETWORK_STATE`，
合并后会出现在 APK 里——这与"完全离线"的承诺矛盾，所以 `AndroidManifest.xml` 用
`tools:node="remove"` 显式撤掉。三道防线：

```bash
gradle :app:testDebugUnitTest --offline      # ManifestPrivacyTest：读合并产物断言权限集合
aapt2 dump permissions app/build/outputs/apk/debug/app-debug.apk   # 真正打出来的 APK
adb shell dumpsys package app.avatarpin | grep -i permission       # 装到设备上再看一次
```
