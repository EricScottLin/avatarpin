# 测试样本（fixtures）

> 原则：**仓库里不提交任何含真实人脸、GPS 或他人隐私的媒体文件。**
> 仓库只提交：①生成脚本；②匿名 manifest（结构与预期结果的描述）；③体积很小的合成样本。

## 目录

```text
fixtures/
  media/          # 合成样本（体积小，随仓库提交，可随时重建）
  generated/      # 本地临时产物（git 忽略）
  manifest.json   # 样本索引（含真机样本的匿名声明）
  tools/
    motioneer.py         # 动态照片封装构造器（JPEG + 尾部 MP4 + XMP）
    make_fixtures.py     # 重建全部合成样本并生成 manifest
    verify_manifest.mjs  # 校验 manifest：文件存在、sha256、必备字段、隐私禁用字段
```

## 合成样本（可自由分发）

| 文件 | 说明 | 预期探测结果 |
| --- | --- | --- |
| `standard-3s-audio.jpg` | 标准 Motion Photo 1.0，3s MP4（含音轨），呈现时间戳 500ms | standardMotionPhoto，3000ms，hasAudio=true，cover 500ms |
| `standard-3s-silent.jpg` | 同上但无音频轨 | standardMotionPhoto，hasAudio=false |
| `standard-no-timestamp.jpg` | 无呈现时间戳 | cover 回退到视频中点（1000ms） |
| `legacy-microvideo.jpg` | 传统 `MicroVideo` 封装（15s 前的旧格式） | legacyMotionPhoto，1500ms |
| `plain-photo.jpg` | 普通 JPEG | 必须识别为**非**动态照片 |
| `corrupt-length.jpg` | XMP 声明长度与真实布局不一致 | 必须报错，绝不当成动态照片 |

样本由 `tools/motioneer.py` 手工拼装最小合法结构（不是相机实拍），用于验证**封装解析与写入**逻辑；
“相册能否认出”只能真机验证，见 `docs/DEVICE_TEST_CHECKLIST.md`。

## 真机样本（不进仓库）

在 `manifest.json` 的 `deviceSamples` 中只登记**匿名描述**：设备型号、系统版本、编码参数、时长、
预期结果、人脸数量与尺寸范围。媒体文件本身存在拍摄者本地或私有对象存储。

**禁止出现在 manifest 中的字段**（脚本会检查）：`path`、`uri`、`assetIdentifier`、`localIdentifier`、
`gps`、`latitude`、`longitude`、`name`、`faceVector`、`embedding` 等，完整名单见
`contracts/avatarpin-project.schema.json` 的 `x-forbiddenKeys`。

## 重建与校验

```bash
python3 fixtures/tools/make_fixtures.py        # 重建合成样本 + manifest
node fixtures/tools/verify_manifest.mjs        # 校验（CI 门禁之一，见 docs/ACCEPTANCE.md A8）
node fixtures/tools/verify_manifest.mjs --no-check-files   # 只校验 manifest 本身
```

## 交叉实现对照

同一批样本分别用 Kotlin（`android` 单元测试）与 Rust（`core-rust`）探测，结论必须完全一致：
`cd android && ./gradlew :app:testDebugUnitTest --tests '*CrossCheck*'`。
