# 构建说明

## 环境

| 项 | 版本 | 说明 |
|---|---|---|
| JDK | **17 或 21** | 本项目在 JDK 21.0.12 上实际构建通过；AGP 8.2.2 官方要求 17+ |
| Android SDK | **compileSdk 34**，build-tools **34.0.0+** | 需要 `platforms/android-34` |
| Gradle | **8.5**（仓库自带 wrapper） | 不需要单独安装，`./gradlew` 会自己下载 |
| AGP / Kotlin / KSP | 8.2.2 / 1.9.22 / 1.9.22-1.0.17 | 见 `build.gradle.kts` |
| Compose BOM | 2024.02.00 | Material3 + 动画 |
| minSdk / targetSdk | 26 / 34 | |

用到的系统工具：`openssl`（**仅在 `scripts/fetch_cdn.py` 里解密配置文本时用**，构建不需要）。
服务端另需 Python 3.8+，见 [DEPLOY.md](DEPLOY.md)。

## 配置 SDK 路径

在项目根目录新建 `local.properties`（已在 `.gitignore` 中）：

```properties
sdk.dir=/path/to/Android/Sdk
```

或者直接导出环境变量 `ANDROID_HOME`，`scripts/build_apk.sh` 会自动写 `local.properties`。

## 构建

```bash
# 一行：跑单元测试 + 打 release 包 + 拷到 dist/
./scripts/build_apk.sh

# 不要签名（产物为 app-release-unsigned.apk）
SIGN=0 ./scripts/build_apk.sh

# 手动等价命令
./gradlew testReleaseUnitTest
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`（`scripts/build_apk.sh` 会另存为 `dist/JMComicByBaQian-v<version>.apk`）。

## 签名

> ⚠️ **发版前第一件事：确认项目根有 `release.jks`。**
> 缺失时 AGP 不会报错，只会静默产出未签名包；而如果为了「让产物能装」临时生成一把新钥匙，
> 装到旧版本上必然报「软件包与现有软件包存在冲突 / 开发者签名异常」——证书指纹变了，
> `adb install -r` 也绕不过去，只能卸载重装（数据全丢）。
> 当前发布证书 SHA-256：`ba738e68…249176f2`（别名 `jmcomic`）。
> `release.jks` 被 `.gitignore` 排除，务必离线单独备份（丢了就再也无法对已装用户覆盖升级）。

签名信息不进仓库。在项目根目录建 `keystore.properties`：

```properties
storeFile=release.jks
storePassword=******
keyAlias=******
keyPassword=******
```

没有该文件时，`assembleRelease` 仍会成功，只是 APK 未签名（`app-release-unsigned.apk`），需要自己用 `apksigner` 签：

```bash
apksigner sign --ks release.jks --out app-release.apk app-release-unsigned.apk
```

## 常见问题

**1. `aapt2 Daemon startup failed`（常见于 arm64 开发机）**

AGP 从 Maven 拉下来的 `aapt2` 是 x86-64 二进制，在 arm64 上跑不起来。两种解法：

- 用 x86-64 机器 / CI 构建；
- 本地用 qemu 包一层，然后告诉 Gradle 用这个包装脚本（本项目作者的构建方式）：

```bash
# 取出 AGP 实际使用的 aapt2（路径随版本变化，下面以 8.2.2 为例）
cp ~/.gradle/caches/transforms-3/*/transformed/aapt2-8.2.2-*/aapt2 /opt/aapt2-8.2.2/aapt2.real
chmod +x /opt/aapt2-8.2.2/aapt2.real
printf '#!/bin/sh\nexec /usr/bin/qemu-x86_64-static /opt/aapt2-8.2.2/aapt2.real "$@"\n' > /opt/aapt2-8.2.2/aapt2
chmod +x /opt/aapt2-8.2.2/aapt2
/opt/aapt2-8.2.2/aapt2 version      # 应输出 2.19-... 
```

然后在 `gradle.properties` 里加一行（**只在本机加，不要提交**）：

```properties
android.aapt2FromMavenOverride=/opt/aapt2-8.2.2/aapt2
```

**2. `lintVital` 卡住 / 报 TLS 错误**

`app/build.gradle.kts` 里已关闭 `checkReleaseBuilds`（打包不跑 lint）。要静态检查时单独执行 `./gradlew lint`。

**3. KSP 缓存损坏（`PersistentEnumeratorBase$CorruptedException`）**

并发构建常见，删掉缓存重来：

```bash
rm -rf app/build/kspCaches app/build/generated/ksp
```

**4. 想改默认服务端地址**

`app/src/main/java/com/baqian/jmcomic/api/PreferenceManager` 常量 `DEFAULT_SERVER_URL`；
用户也可以在首次启动页 / 设置页里改，不需要重新打包。
