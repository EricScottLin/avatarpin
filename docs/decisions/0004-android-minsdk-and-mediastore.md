# ADR-0004：`minSdk = 29` + MediaStore 只 INSERT 新行

* 状态：已采纳
* 相关：`android/app/build.gradle.kts`、`media/MediaStoreWriter.kt`

## 背景

导出需要写进系统相册，同时**绝对不能碰用户原图**。Android 的存储权限模型在 API 29（Android 10）发生了根本变化（scoped storage + `MediaStore.IS_PENDING`）。

## 决定

1. `minSdk = 29`。支持更早系统需要再写一套 `WRITE_EXTERNAL_STORAGE` + `MediaStore` 直写文件的分支，且老设备上动态照片在相册中的表现差异极大，收益低于维护成本。
2. 导出流程固定为：`resolver.insert(collection, values{IS_PENDING=1})` → 写入字节 → `update(IS_PENDING=0)` → 返回新 Uri。**只 INSERT，从不 UPDATE/DELETE 已有媒体**。
3. 写入失败时删掉**自己刚插入的那一行**（避免相册里出现 0 字节坏文件），不触碰任何其他行。
4. 子目录固定 `DCIM/AvatarPin`，文件名加时间戳，`DESCRIPTION` 标明由 AvatarPin 生成，方便用户在相册里辨认和筛选。
5. 不申请相册读取权限：导入走系统照片选择器（`PickVisualMedia`），用户选哪张我们才拿得到哪张。

## 代价

- 放弃 Android 10 以下的设备（发布会减少一部分覆盖）。
- 用户想覆盖原图（本项目明确不做）会不方便——这是产品红线。

## 如何验证

代码走查 + 真机检查"导出后相册出现新图、原图 mtime/内容不变、飞行模式下可用"。自动化层面 `ExportCapabilitiesTest` 断言能力矩阵里没有任何项被标成 `verified`，逼着真机验收补齐证据。
