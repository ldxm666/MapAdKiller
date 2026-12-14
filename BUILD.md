# MapAdKiller 2.4.0 构建说明

当前功能版本为 **2.4.0 / 24000**，模块包名 **`org.navkit.geoassist`**。

主源码位于 `app/src`，使用 Kotlin 1.9.23；API 桩、回归测试和部分构建工具使用 Java / Python。完整 LSPosed 模块与三家免 root 内置包使用同一套源码。版本事实源为 `app/src/org/navkit/core/Version.kt`（`NAME/LABEL/CODE = 2.4.0/2.4.0/24000`），并与 `app/AndroidManifest.xml`、`app/META-INF/xposed/module.prop` 保持同步。

## 环境与路径

当前构建脚本以 Windows PowerShell / Python 3.10+ 为基线。

| 依赖 | 要求 |
| --- | --- |
| JDK | Temurin 21.0.11（`D:\JDK`）；Java/Kotlin JVM target 8，LSPatch v1.2 需 Java 21+ |
| Android SDK | platform `android-34`、`build-tools 35.0.0`（支持 16 KiB `zipalign -P 16`） |
| Kotlin | 1.9.23；使用 Gradle 8.9 分发包 `lib` 中的 embeddable compiler 及依赖 |
| Kotlin 运行库 | `app/libs/kotlin-stdlib-1.9.23.jar`，必须进入 DEX |
| libxposed | `app/libs/dependencies.json` 固定的 API 102、service、interface JAR |
| LSPatch | v1.2 build 487（SHA-256 `d238fdc414d121b7fa454d8b4ccf420df3a8c97d563761861ff92bd9c5da2165`），仅免 root 内置版需要 |
| Android NDK | r26d / r27d（自动探测 `ANDROID_NDK_HOME` / `D:\android-ndk-r27d`），仅修改 native 源码后重编需要 |

`app/build.ps1` 与 `tools/build_variant.py` 会按 `ANDROID_SDK_ROOT` → `ANDROID_HOME` → `%LOCALAPPDATA%\Android\Sdk` → `C:\AndroidSDK` 自动探测 SDK，并优先选用 `build-tools/35.0.0`。临时编译目录使用纯 ASCII 路径以避免 `aapt2`/`d8` 在中文路径上报错。

## 原生库（C / C++）

两套原生库产物随仓库保存在 `app/libs/<abi>/`：

- `libnavkit_style.so`（4 ABI：`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`）：`python app/native/build.py`
- `libnavkit_geom.so`（仅 `arm64-v8a`，高德 3D 建筑物虚表补丁）：`python app/native/build_buildings.py`

修改原生代码后必须重新编译并跑完宿主单元测试（`tests/NativeLabelTest.cpp`、`tests/NativeHookDispatchTest.cpp`）。详见 [app/native/README.md](app/native/README.md)。

## 完整 LSPosed 模块

在项目根目录执行：

```powershell
python tools/module_prune.py --src app/src --out output/module-src-240
powershell -NoProfile -File app/build.ps1 -SrcOverride output/module-src-240
python tools/verify_module.py --ModuleApk output/Mapadkiller-lsp-v2.4.0.apk --ExpectedVersion 2.4.0 --ExpectedVersionCode 24000 --Java D:/JDK/bin/java.exe --OutputReport output/module-verification.json
```

产物：`output/Mapadkiller-lsp-v2.4.0.apk`（同时写入 `app/dist/Mapadkiller.apk`）。

生产签名使用本地 `.keys/module-release.jks`（SHA-256 `d22c658646a73aa151b19577b2e6e7ae8b981bb0ddca77ddc719648fe50dd51f`），口令从环境变量 `NAVKIT_MOD_KS_PASS` 或本地 `.keys/local.env` 读取，严禁提交到仓库。

## 免 root 内置包（国内版 + 高德 Play 分包）

准备合法获取的原始官方安装包（不包含在源码仓库中）：

- 高德地图国内版：`17.06.0.2020`（`170600`）
- 高德地图 Google Play 版：`17.06.0.2022`（`170301`，含 `base.apk` + `split_config.*.apk`）
- 百度地图：`22.3.0`（`1680`）
- 腾讯地图：`11.8.1`

```powershell
$env:JAVA_HOME = 'D:\JDK'
$jar = 'output\.build-tools\lspatch-v1.2-487-release.jar'
python tools/build_variant.py --Target amap --OriginalApk output/official-2.4.0/amap-17.06.0.2020-official.apk --OutputDirectory output/release-2.4.0/work-amap --ArtifactName Amap-2.4.0-nonroot-embedded.apk --LspatchJar $jar --SignatureBypass 2 --Java D:/JDK/bin/java.exe --Javac D:/JDK/bin/javac.exe --Jar D:/JDK/bin/jar.exe
python tools/build_variant.py --Target amap --OriginalApk output/official-2.4.0/amap-play-17.06.0.2022 --OutputDirectory output/release-2.4.0/work-amap-play --ArtifactName Amap-Play-2.4.0-nonroot-embedded --LspatchJar $jar --SignatureBypass 2 --Java D:/JDK/bin/java.exe --Javac D:/JDK/bin/javac.exe --Jar D:/JDK/bin/jar.exe
python tools/build_variant.py --Target baidu --OriginalApk output/official-2.4.0/baidu-22.3.0-official.apk --OutputDirectory output/release-2.4.0/work-baidu --ArtifactName Baidu-2.4.0-nonroot-embedded.apk --LspatchJar $jar --SignatureBypass 2 --Java D:/JDK/bin/java.exe --Javac D:/JDK/bin/javac.exe --Jar D:/JDK/bin/jar.exe
python tools/build_variant.py --Target tmap --OriginalApk output/release-2.3.8/tencent-11.8.1-official.apk --OutputDirectory output/release-2.4.0/work-tmap --ArtifactName Tencent-2.4.0-nonroot-embedded.apk --LspatchJar $jar --SignatureBypass 2 --Java D:/JDK/bin/java.exe --Javac D:/JDK/bin/javac.exe --Jar D:/JDK/bin/jar.exe
```

`tools/build_variant.py` 默认使用 `.keys/host-embed.jks`（`NAVKIT_HOST_KS_PASS`）调用 `tools/repack_install_compat.py` 执行标准无重叠 ZIP 规范化：

1. 校验外层宿主 `assets/*`（不含 `assets/lspatch/*`）确已完整包含于 `assets/lspatch/origin.apk` 后裁剪外层重复副本；
2. 将 `assets/lspatch/origin.apk` 以 DEFLATE 写入（`LSPApplication` 与 `LspatchOriginGuard` 均按流读取，校验逐字节 SHA-256 与原包一致）；
3. 保留全部 `lib/*`、`assets/lspatch/so/*`、`assets/lspatch/modules/*`、`resources.arsc`、`res/*` 与 `AndroidManifest.xml`，执行 `zipalign -P 16 -f 4` 与 `apksigner` v1+v2+v3 签名及全量校验。

## 自动化测试

```powershell
# Python 打包与锚点单测
python -m unittest discover -s tests -p "test_*.py" -v

# C++ 原生标注 & Hook 分发单测（宿主机 g++）
g++ -std=c++17 -O2 -I app/native tests/NativeLabelTest.cpp -o native_label_test.exe
./native_label_test.exe
g++ -std=c++17 -O2 -I app/native tests/NativeHookDispatchTest.cpp -o native_hook_test.exe
./native_hook_test.exe

# Android 设备回归测试
powershell -NoProfile -File tests/run-android.ps1 -BuildDirectory '<BUILD_OK_SRC_DIR>' -Serial '<DEVICE_SERIAL>'
```
