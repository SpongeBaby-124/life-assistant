# Life Assistant · Android 采集端

极简、隐私优先的自托管生活数据采集端 App，采用纯原生 AndroidX / Jetpack Compose 构建，**零第三方商业 SDK**。

- 包名：`com.lifeassistant.collector`
- 技术栈：Kotlin 2.0.21、Jetpack Compose Material 3、Room、DataStore、WorkManager、CameraX
- 兼容范围：Android 10+（`minSdk 29` / `targetSdk 35`），通用 Android 机型可用，并额外针对小米澎湃 OS（HyperOS）提供负一屏与超级岛增强适配

## 隐私与安全边界

- **端侧硬黑名单**：短信（仅可选极窄白名单取件码提取）、微信、QQ、钉钉、飞书、银行/支付与安全中心消息默认在端侧直接丢弃。
- **验证码与敏感数字脱敏**：中英文验证码整条丢弃；长数字、身份证、手机号上传前经 `Redactor` 打码。
- **拍照去 EXIF**：手写待办/车位/票据照片缩放并重编码为干净 JPEG，剥离原始 EXIF 与 GPS。
- **默认强制 HTTPS**：支持 `sslip.io` + Caddy、Tailscale Funnel、Cloudflare Tunnel；无域名时亦可在设置中显式开启受控 HTTP / IP 直连（公网明文连接强制弹窗提醒并常驻警示）。

## 从源码构建

> 如无需自定义源码，直接前往仓库 **GitHub Releases** 下载官方预编译通用 APK 即可，免装 Android Studio。

环境要求：JDK 17+（编译目标 Java 17）、Android SDK（API 35）。

```bash
cd android-collector

# 官方源构建与单测
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug

# 中国大陆网络环境可一键启用阿里云镜像加速
./gradlew -PuseChinaMirror=true :app:testDebugUnitTest :app:assembleRelease
```

### 固定签名 Release 打包（支持应用内一键更新）

1. 复制 `keystore.properties.example` 为 `keystore.properties`（已被 `.gitignore` 忽略），填入你的签名密钥路径与口令；
2. 执行 `./gradlew :app:assembleRelease`，或在项目根目录运行 `scripts/publish_apk.ps1` / `scripts/publish_apk.sh` 一键打包并发布至自建服务器。

## 首次配对

1. 安装 APK（小米/澎湃 OS 建议 `adb install` 以避免「受限设置」灰色开关）。
2. 在服务端运行 `python3 scripts/init_setup.py` 或 `la-cli pair --url <你的地址>` 获取单行配对 JSON 或一次性配对链接。
3. 打开 App → 右上角「设置」→ 点击 **「粘贴配置 JSON 或配对链接导入」** 即可自动连接并拉取远端配置。
