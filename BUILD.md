# MapAdKiller 2.4.4.1 构建说明

正式版本为 `2.4.4.1 / 24410`，包名为 `org.navkit.geoassist`。版本以 `app/src/org/navkit/core/Version.kt` 为准，同时核对 `app/AndroidManifest.xml` 和 `app/META-INF/xposed/module.prop`。各发布包的验证范围见[验证记录](docs/VALIDATION-2.4.4.md)。

## 环境

下列命令从项目根目录运行。脚本以 Windows、PowerShell 7、Python 3.10+ 为基线。

| 组件 | 本次构建使用的配置 |
| --- | --- |
| Java | JDK 21，`app/build.ps1` 使用 `D:\JDK`，JVM 目标为 8 |
| Android SDK | `platforms/android-34` 和 `build-tools/35.0.0`，通过 `ANDROID_SDK_ROOT` 指定 |
| Kotlin | 1.9.23，脚本从本机 Gradle 8.9 分发目录取编译器及依赖。运行库在 `app/libs` |
| libxposed | API 102，依赖版本和摘要见 `app/libs/dependencies.json` |
| 归档 | 7-Zip，构建临时目录使用纯 ASCII 路径 |
| 免 Root 完整包 | 另需原版地图、LSPatch v1.2 build 487 及本地宿主签名配置 |

`app/libs` 包含四种 ABI 的 `libnavkit_style.so` 和 arm64 的 `libnavkit_geom.so`。修改原生代码时按 [原生构建说明](app/native/README.md) 使用 NDK r26d 或 r27d，再运行 `python app/native/build.py` 或 `python app/native/build_buildings.py`。

## 编译与测试

编译和测试不需要发布私钥。`-CompileOnly` 最后一行输出独立的构建目录。以下命令只在本地准备测试 DEX，未连接设备时也能执行。

```powershell
$env:JAVA_HOME = 'D:\JDK'
$env:ANDROID_SDK_ROOT = 'C:\AndroidSDK'
$env:PYTHONUTF8 = '1'
python -m unittest discover -s tests -p "test_*.py" -v
$build = (pwsh -NoProfile -File app/build.ps1 -CompileOnly | Select-Object -Last 1).Trim()
pwsh -NoProfile -File tests/run-android.ps1 -BuildDirectory $build -CompileOnly
```

原生测试使用支持 C++17 的编译器。连接测试设备后，使用 `tests/run-android.ps1` 的 `-Serial` 参数指定设备并去掉 `-CompileOnly`。`tests/run-production.py --help` 列出如何针对实际 APK 运行回归，`--PrepareOnly` 只导出测试输入。

```powershell
g++ -std=c++17 -O2 -I app/native tests/NativeLabelTest.cpp -o native_label_test.exe
./native_label_test.exe
g++ -std=c++17 -O2 -I app/native tests/NativeHookDispatchTest.cpp -o native_hook_test.exe
./native_hook_test.exe
```

## 维护者发布流程

正式签名脚本核对发布证书。`.keys/module-release.jks`、`.keys/host-embed.jks` 和本地环境配置只在维护者机器上保存，源码包不含密钥或密码。模块和热更新文件共用模块证书，宿主使用另一张证书。打包前应确认 `NAVKIT_MOD_KS_PASS` 与 `NAVKIT_HOST_KS_PASS` 已通过本地配置提供。

### 独立模块与热更新

模块裁剪掉地图内的悬浮设置入口。热更新单独构建，只用于有兼容引导壳的内置版，不含系统界面入口和原生库。

```powershell
$out = 'output/release-2.4.4.1'
python tools/module_prune.py --src app/src --out "$out/module-src"
powershell -NoProfile -ExecutionPolicy Bypass -File app/build.ps1 -SrcOverride "$out/module-src" -OutputDirectory "$out/module"
python tools/verify_module.py --ModuleApk "$out/module/Mapadkiller-lsp-v2.4.4.1.apk" --ExpectedVersion 2.4.4.1 --ExpectedVersionCode 24410 --Java D:/JDK/bin/java.exe --OutputReport "$out/module-verification.json"
python tools/build_payload.py --Version 2.4.4.1 --VersionCode 24410 --MinShellCode 24400 --OutputDirectory "$out/payload" --OutputReport "$out/payload-verification.json"
```

### 免 Root 完整包

将有权使用的原版 APK 和解开的 Play 四个分包分别放到下方输入路径。`tools/build_variant.py` 默认使用 `--SignatureBypass 2`，并自动对 `base.apk` 与 Play 三个配置分包执行标准 ZIP 规范化、16 KiB 页对齐与 v1+v2+v3 签名校验。

```powershell
$jar = 'output/.build-tools/lspatch-v1.2-487-release.jar'
$jdk = @('--Java','D:/JDK/bin/java.exe','--Javac','D:/JDK/bin/javac.exe','--Jar','D:/JDK/bin/jar.exe','--SignatureBypass','2')
python tools/build_variant.py --Target amap --OriginalApk output/official-2.4.2/amap-17.06.0.2020-official.apk --OutputDirectory "$out/amap" --ArtifactName Amap-2.4.4.1-nonroot-embedded.apk --LspatchJar $jar @jdk
python tools/build_variant.py --Target amap --OriginalApk output/official-2.4.2/amap-play-17.06.0.2022-splits --OutputDirectory "$out/play" --ArtifactName Amap-Play-2.4.4.1-nonroot-embedded --LspatchJar $jar @jdk
python tools/build_variant.py --Target baidu --OriginalApk output/official-2.4.4/baidu/base.apk --OutputDirectory "$out/baidu" --ArtifactName Baidu-2.4.4.1-nonroot-embedded.apk --LspatchJar $jar @jdk
python tools/build_variant.py --Target tmap --OriginalApk output/official-2.4.2/tencent-11.9.0-official.apk --OutputDirectory "$out/tmap" --ArtifactName Tencent-2.4.4.1-nonroot-embedded.apk --LspatchJar $jar @jdk
```

高德 Play 的 `base.apk`、`split_config.arm64_v8a.apk`、`split_config.xxxhdpi.apk`、`split_config.zh.apk` 必须使用同一签名。核对每个分包后，以不压缩的 ZIP 平铺四个文件，扩展名为 `.apks`。保留 LSPatch 许可证和来源说明。

### 源码归档

```powershell
python tools/build_source_zip.py --OutputZip "$out/MapAdKiller-2.4.4.1-source.zip"
```

归档包含 `SOURCE_MANIFEST.json`。核对源码与标签一致后，把下载文件的 SHA-256 写入 `SHA256SUMS.txt`，主仓库和模块仓库各用一份清单。
