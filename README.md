# EXIF 批量复制

适用于 Android 11 及以上系统的离线工具，将相机原照的 EXIF 复制到 AI 加工后的图片。

## 使用

安装 releases/EXIF-Copy-Android-v1.4.apk。

支持一张原照写入多张成品，以及左右两列人工配对。配对界面支持移除本次选择、拖动排序、互换、撤销和放大对照。数量一致后按行批量执行。成品另存到 Pictures/EXIF Copy，保存后回读验证 EXIF。

来源支持 JPG、PNG、WebP、HEIC。目标支持 JPG、PNG、WebP。默认相册兼容 JPG 模式会对 PNG 和 WebP 重新编码，可选择保持原格式。拍摄地点需授权读取照片中的位置。

## 构建

需要 JDK 17、Android SDK Platform 35、Build Tools 35.0.0，以及 zip。

设置 ANDROID_SDK_ROOT、EXIF_SIGNING_STORE、EXIF_SIGNING_ALIAS，运行 bash build.sh。签名密码由工具交互读取。维护者需妥善保存自己的签名密钥以支持后续覆盖更新。

## 验证情况

已验证手动配对逻辑、EXIF 回读、导出尺寸和方向以及 APK 签名。拖动交互尚未在小米 14 实机验证。
