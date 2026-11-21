# 头像贴 / AvatarPin

> 给合照补上熟悉的头像。

**头像贴（AvatarPin）**是一款本地照片贴纸编辑器：用户可以把头像、图片贴纸贴到任意照片上，自由拖动、缩放、旋转和分层。它的主打能力是“快速贴头像”：应用先识别合照、自拍或日常照片中的人脸，生成可编辑的人物列表；用户为每个人选一张头像，应用自动定位和覆盖。对 iPhone Live Photo 和部分 Android 动态照片，也能把手工贴纸或自动头像合成到静态封面和播放画面的每一帧中，尽可能保留原来的动态与声音。

`Live Photo` / `动态照片` 是一项导出能力，不是产品本身。产品的基础是：**把任意贴纸准确、自然、且不破坏原件地贴到照片上。** 产品的特色是：**识别照片中的每个人，让用户只需分配头像，就能自动贴到对应脸上。**

> 中文显示名定为“头像贴”，英文显示名定为“AvatarPin”；代码仓库可使用 `avatar-pin`。上线前仍需完成 App Store、各地区应用商店及商标的正式检索；避免使用已有明显冲突的 PhotoPin、PicPin、PhotoPatch、PastePic 等名称。

## 想解决的问题

拍完合照、自拍或聚会照片后，经常会遇到这些情况：

* 想发照片，但有些朋友不希望露出真实脸。
* 想用朋友的头像替代脸部或遮住脸，但逐个拖拽定位很麻烦，常见修图 App 导出后会变成静态图。
* 原本是动态照片时，封面能贴图、播放时贴图却消失，或者导出后不再是动态照片。
* 不想破坏原图，也不想把私人照片和头像上传到陌生服务器。

头像贴提供两个互通的工作方式：选照片后，用户既可手工添加任意贴纸，也可自动识别人物、逐个分配头像，再检查结果并另存。原件保持不变，处理默认在设备本地完成。

## 离线优先与隐私

AvatarPin 是**离线、本地、无账号**的软件：人脸检测、视频内跟踪、头像裁切、贴纸合成、动态照片封装与导出全部在设备上完成，不把照片或人脸数据发送到服务器。

* iOS 使用系统 Vision 与 PhotoKit 的端侧能力；不接入云端人脸服务。
* Android 使用**随 App 安装打包**的人脸检测模型，不使用首次运行才经 Google Play 服务下载的模型；推理使用设备本地 CPU/GPU/加速器，由系统和模型实现选择最佳路径。
* 不需要登录、网络账户、上传队列或云端项目同步；不接入广告 SDK、用户行为分析或远程图片处理。
* 例外：如果用户选择的 iCloud 照片原片尚未下载到设备，iOS 系统会先下载该原片；待素材落地后，识别、编辑与导出均可离线完成。

## MVP：做什么，不做什么

### 会做

* 导入普通照片、iPhone Live Photo 和 Android 标准 Motion Photo。
* 手工贴纸是基础能力：从相册添加任意图片，支持圆形头像裁切、自由拖动、缩放、旋转、删除和调整层级。
* 自动检测画面中的多张人脸，以列表展示；每个条目有编号、脸部缩略图和可选头像。
* 为每个条目选一张照片作为头像；自动圆形裁切、自动定位和覆盖，仍支持拖动、双指缩放、旋转、删除和调整层级。
* 静态照片以检测框自动定位；动态照片为每个已分配头像建立人脸轨迹，使头像随人物移动。跟踪不可靠时可手动修正。
* 动态照片中的普通手工贴纸默认固定在画面坐标；只有通过“人物”列表分配的头像才自动跟随对应脸部。
* 原照片不被修改；始终导出为新照片或新的动态照片。
* iOS 导出新的 Live Photo；Android 导出标准 Motion Photo。
* 尽可能保持方向、时长、音频、拍摄时间等基础信息；导出前明确提示不能保留的能力。

### 暂不做

* 批量处理、云端项目同步、社交网络内分享保证。
* 所有品牌和所有系统版本的“原生动态照片”回封装保证。
* HDR、10-bit、Dolby Vision 的无损色彩保证；未经验证时会拒绝或明确降级。

## 用户流程

```text
选择照片
  → 手工添加贴纸，或识别普通照片 / 动态照片与人脸数量
  → 人物列表：为每个人选择头像（可选）
  → 自动覆盖或手工调整 → 预览与必要的修正
  → 选择导出方式
  → 合成、验证并另存
```

编辑器应保持简单：画布是中心，底部为“人物 / 添加贴纸 / 修正 / 撤销”，右上角为“导出”。“人物”页以检测顺序展示所有脸部缩略图，逐一选择头像；“添加贴纸”不依赖人脸检测。动态照片会提供播放控制条，用于检查贴纸和自动头像的结果；用户始终可以手动修正自动结果。

## 动态照片兼容性原则

“可以导入”不等于“可以向该厂商相册原生导出”。我们仅在以下全部通过后，才将某一格式标为已支持：

1. 目标系统相册识别为动态照片；
2. 静态封面有头像；
3. 播放期间每一帧都有同位置头像；
4. 原始声音仍存在且同步；
5. 输出可重新打开，原件未被改变。

MVP 将先验证 iPhone Live Photo 与 Android 标准 Motion Photo。小米、vivo 等设备先支持格式识别和安全导出；对应系统版本的原生导出会在真机回归通过后逐步开放。

## 技术方向

本项目不是“一个框架写完再迁移”的应用。相册、视频处理和动态照片封装高度依赖平台能力，因此采用原生双端实现，同时共享编辑工程协议：

| 层 | iOS | Android | 共享 |
| --- | --- | --- | --- |
| 界面 | SwiftUI | Kotlin + Jetpack Compose | 交互和文案规范 |
| 相册 | PhotosUI、PhotoKit | Photo Picker、MediaStore | 权限与非破坏性规则 |
| 人脸 | Vision 检测/跟踪 | ML Kit Face Detection（本地） | 人物列表、轨迹置信度和手动修正规则 |
| 媒体 | `PHLivePhotoEditingContext`、Core Image、AVFoundation | MediaCodec、MediaMuxer | 坐标、封面时间、验收规则 |
| 格式 | PhotoKit 优先 | XMP、JPEG、MP4 封装 | 后续 Rust 格式解析核心 |

工程数据保存检测到的人物、分配的头像、归一化坐标与用户修正；永远不保存人脸向量、姓名、用户相册路径、照片内容或 GPS：

```json
{
  "schemaVersion": 1,
  "people": [
    {
      "id": "uuid",
      "detectedFace": { "centerX": 0.50, "centerY": 0.42, "width": 0.18, "height": 0.23 },
      "avatarRef": "local-avatar-id-or-null",
      "placement": { "scale": 1.15, "offsetX": 0, "offsetY": 0 },
      "tracking": { "mode": "automatic", "confidence": "pending" }
    }
  ]
}
```

## 项目结构

```text
avatar-pin/
  README.md
  docs/                         # 需求、设计稿、格式研究、验收报告
  contracts/                    # 共享的工程数据协议
  ios/                          # SwiftUI + PhotoKit
  android/                      # Compose + MediaCodec/MediaMuxer
  core-rust/                    # 稳定后加入的格式解析与元数据核心
  fixtures/                     # 获授权的测试素材及其匿名 manifest
```

现有 iOS 原型中的 `LiveAvatar` 只是旧代码名。迁入完整工程时，界面名称、目标名称和 README 均改为“头像贴 / AvatarPin”；内部模块可使用 `AvatarPin` 或 `AvatarSticker`，以避免继续将动态照片误作产品本体。

## 第一阶段开发清单

1. 创建完整 Xcode 工程，将现有 Swift 原型迁入 `ios/`。
2. 修复照片资源真实扩展名、预览与导出素材不一致、失败清理及拖动跳动问题。
3. 在真实 iPhone 上验证：导出后依然是带声音、可播放的新 Live Photo。
4. 定义并落实共享的 `AvatarPinProject.json` 数据协议，包含检测到的人物、分配的头像、自动轨迹和用户修正。
5. 建立 Android Compose 空壳和标准 Motion Photo 格式探测测试，之后再接视频合成。

完整的双端架构、界面交互、MVP 文件整理、里程碑和验收标准见 [开发蓝图](./LiveAvatar-双端开发蓝图.md)。

## 隐私承诺

* 默认只在设备本地处理照片、视频和头像。
* 不上传原照片、头像、视频、位置、相册标识符、人脸向量或检测结果。
* 不需要账户；不使用广告 SDK、行为分析或云端人脸服务。
* 不覆盖原始照片；取消或导出失败时清理临时文件与半成品。

## 资料

* [Android Motion Photo 1.0](https://developer.android.com/media/platform/motion-photo-format)
* [Apple Live Photo 帧处理](https://developer.apple.com/documentation/photos/phlivephotoeditingcontext/frameprocessor)
* [Apple Live Photo 导出](https://developer.apple.com/documentation/photos/phlivephotoeditingcontext/savelivephoto(to:options:completionhandler:))
