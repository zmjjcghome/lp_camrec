# 车机监控（CamRec）

车机监控（原名 CamRec，曾用显示名「录制管家」「自家录制」）是面向 Leapmotor C11 车机（SA8155P，Android 9 / API 28）的 360° 环视录像工具。
应用在自身沙箱内运行车机预编译的 QCARCAM 客户端（`xp_capture`），读取 `cam1` 画面并编码保存。

## 无人值守（1.5.9）

- 打开界面后 **5 秒**没有任何操作 → 自动开始录制（前提是已经授权过 U 盘目录）。
- **10 秒**仍然没有任何操作 → 自动返回桌面；录制跑在前台服务 `RecService` 里，
  回到桌面不会中断，最新片段照常写入 U 盘。
- 任何一次触摸 / 按键都会把这两个计时器清零重数，正常在界面上操作不会被踢走；
  正在看日志、调灵敏度（有对话框）时也不会退桌面。
- 没授权 U 盘目录或取流启动失败时不会退桌面，否则用户只会看到「什么都没发生」的
  桌面、连日志里的原因都看不到。

## CPU / 内存显示（1.6.0，1.6.1 兼容 Android 8+）

- 标题栏右侧实时显示 **CPU%** 和 **内存%**（`SystemStats`）。
- CPU 优先取 `/proc/stat` 第一行的全部核心汇总，两次采样（2 秒）求差值；内存取
  `ActivityManager.MemoryInfo` 的系统总内存 / 可用内存，不需要额外权限。
- Android 8.0 起，SELinux 的 `untrusted_app` 域禁止普通应用读取 `/proc/stat`
  （`/proc/loadavg`、`/proc/vmstat`、`/proc/uptime` 同样被禁），只有 `shell`、
  `system_server`、`dumpstate` 等系统域能读；把 `targetSdkVersion` 降到 27 也不会
  恢复（`untrusted_app_25/27` 同样没有权限）。读取失败时自动降级：用
  `android.os.Process.getElapsedCpuTime()`（本应用进程，不含 `xp_capture` 子进程）
  的 CPU 时间增量，按「墙钟时间 × 核心数」换算成占整机的百分比，标题栏显示
  `应用 12% · 内存 62%`，降级原因在 `rec.log` 里记录一次。
- CPU 达到 **90%** 时写入 `rec.log`，持续高负载最多每 30 秒记录一条，避免刷爆日志：
  整机读数可用时是 `[SYS] 系统 CPU 93%（≥90%）· 内存 71%（11.1 / 15.6 GB）`，
  降级时是 `[SYS] 本应用 CPU 93%（≥90%，占整机 8 核）· ...`。
- 采样线程由 `MainActivity` / `RecService` 共用（进程级单例），录制在后台继续跑时
  同样会采样和记日志。

> 普通 APK 在 Android 8+ 上拿不到真正的整机 CPU；只有系统签名 / shell 域运行的程序
> 才能读 `/proc/stat`。本 App 保持普通安装方式，因此使用上面的降级读数。

> APK 里的包名仍是 `com.shf.camrec`，片段文件名前缀仍是 `CamRec_`（见 `RecService.CLIP_PREFIX`），
> 改的只是显示名称「车机监控」—— 这样既不会和旧版本并存成两个 App，也不会让 U 盘上的旧片段变成孤儿。

## 构建要求

| 组件 | 版本 |
| --- | --- |
| JDK | 17（Gradle 7.6.4 支持的最高版本线为 Java 19） |
| Gradle | 7.6.4（由项目自带的 Gradle Wrapper 提供） |
| Android Gradle Plugin | 7.4.2 |
| compileSdk / targetSdk | 28 |
| minSdk | 26 |
| Build Tools | 30.0.3 |
| NDK | 26.1.10909125（r26b，与预编译的 `xp_capture` 保持一致） |
| CMake | 3.22.1 |

Android SDK 组件可以通过 `sdkmanager` 安装：

```sh
sdkmanager --install \
  "platforms;android-28" \
  "build-tools;30.0.3" \
  "cmake;3.22.1" \
  "ndk;26.1.10909125"
```

`JAVA_HOME` 和 `ANDROID_HOME`（或 `ANDROID_SDK_ROOT`）需要指向上面的 JDK 17 与 Android SDK。
也可以把 SDK 路径写进本地的 `local.properties`（该文件已被 `.gitignore` 忽略）。

## 本地构建

Linux / macOS：

```sh
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
./build.sh
```

Windows：

```bat
build.bat
build.bat clean
```

或者直接调用 Gradle Wrapper：

```sh
./gradlew assembleDebug
```

构建产物默认位于：

```
app/build/outputs/apk/debug/app-debug.apk
```

安装到车机：

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 签名 release APK

release 构建会读取以下环境变量，全部就绪时自动使用指定 keystore 签名
（逻辑在 `app/build.gradle` 顶部）；未配置时 release 变体保持未签名，
`assembleDebug` 和日常开发流程不受影响：

| 环境变量 | 必填 | 说明 |
| --- | --- | --- |
| `KEYSTORE_FILE` | 否 | keystore 路径，默认 `app/release.jks` |
| `KEYSTORE_PASSWORD` | 是 | keystore 库密码 |
| `KEY_ALIAS` | 是 | 签名别名 |
| `KEY_PASSWORD` | 否 | 密钥密码，未配置时与 `KEYSTORE_PASSWORD` 相同 |

```sh
export KEYSTORE_PASSWORD='...'
export KEY_ALIAS='...'
# export KEYSTORE_FILE=$PWD/app/release.jks   # 默认就是它
./gradlew assembleRelease
```

产物位于 `app/build/outputs/apk/release/app-release.apk`，签名同时启用 V1 + V2 方案。

> 旧版本是用自动生成的 debug keystore 签名的，签名不同无法覆盖安装；
> 换用自家 keystore 后第一次安装要先卸载旧版：`adb uninstall com.shf.camrec`。

### 可选：源码树外输出

原来的 Windows 构建把输出放在 `D:\AndroidDev\_build`。现在通过环境变量
`CAMREC_OUTPUT_ROOT` 保留了这个能力，未设置时使用标准的 `app/build/`：

```bat
set CAMREC_OUTPUT_ROOT=D:\AndroidDev\_build
build.bat
```

`build.bat` 在检测到 `D:\AndroidDev\_build` 存在时会自动设置该变量；
Linux / macOS 也可以在 `build.sh` 前 `export CAMREC_OUTPUT_ROOT=...`。
此时 APK 位于 `%CAMREC_OUTPUT_ROOT%\CamRec\app\outputs\apk\debug\app-debug.apk`。

## GitHub Actions

工作流文件是 `.github/workflows/android-build.yml`，在以下场景触发：

- 向任意分支推送
- Pull Request
- 在 Actions 页面手动 `workflow_dispatch`

CI 会依次：

1. 使用 JDK 17（Temurin）
2. 安装 Android SDK Platform 28、Build Tools 30.0.3、CMake 3.22.1、NDK 26.1.10909125
3. 通过 `gradle/actions/setup-gradle` 恢复 Gradle 缓存
4. 解码并校验 keystore（`app/release.jks`）
5. 执行 `./gradlew assembleRelease`，用仓库 secrets 中的 keystore 签名
6. 用 `apksigner verify` 校验签名
7. 将 `CamRec-release.apk` 上传为 `CamRec-apk` artifact

工作流**不再创建或更新 GitHub Release**，APK 只保存在 Actions 的 artifact 里。
下载方式：打开对应 run 页面（例如仓库 **Actions → Android Build**），
在页面底部的 **Artifacts** 区域点击 `CamRec-apk` 即可下载 zip，解压后得到
`CamRec-release.apk`。

需要配置的仓库 Secrets（Settings → Secrets and variables → Actions）：

| Secret | 必填 | 说明 |
| --- | --- | --- |
| `KEYSTORE_BASE64` | 是 | keystore 的 Base64，例如 Linux 下 `base64 -w 0 release.jks` |
| `KEYSTORE_PASSWORD` | 是 | keystore 库密码 |
| `KEY_ALIAS` | 是 | 签名别名 |
| `KEY_PASSWORD` | 否 | 密钥密码，未配置时使用 `KEYSTORE_PASSWORD` |

Pull Request 构建拿不到 secrets，会自动退回 `./gradlew assembleDebug`，只上传 artifact。
首次换签名安装前请先 `adb uninstall com.shf.camrec`。

## 目录结构

```
.
├── .github/workflows/android-build.yml  # GitHub Actions 构建
├── app/
│   ├── build.gradle                     # 模块配置（SDK / NDK / CMake 版本）
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/bin/                   # 车机预编译的 xp_capture 及厂商库
│       ├── cpp/                          # ION mmap 原生辅助库
│       ├── java/com/shf/camrec/          # Java 源码
│       └── res/
├── gradle/wrapper/                       # Gradle Wrapper 配置及 jar
├── legacy_adb/                           # 历史参考代码，不参与构建
├── build.gradle                          # 根构建脚本
├── settings.gradle
├── gradle.properties
├── gradlew / gradlew.bat                 # Gradle Wrapper 启动脚本
├── build.sh / build.bat                  # 本地构建脚本
└── README.md
```
