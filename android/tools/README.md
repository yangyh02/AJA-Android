# AJA Android 构建与签名

请先完成下方「构建环境」步骤。不需要作者的签名即可生成个人调试包。

## GitHub 发布约定

公开仓库为 [yangyh02/AJA-Android](https://github.com/yangyh02/AJA-Android)。只发布用户所需附件。正式版示例为 `v1.0.7` 与 `AJA-1.0.7.apk`。APK 标签为 v 加文件中的版本号。提升应用版本时一起更新 AndroidManifest 的 versionCode 和 versionName。内置任务版本由 pack.py 的 --task-version 写入，资源版本由 --resource-version 写入。

后续第一次发布独立组件时创建专用预发布标签 `packs-v1`，以后维护同一条 Release。只上传有变化的已签名附件。每次提高对应组件的数字版本，文件名的版本必须和包内 version.txt 一致，不覆盖同名旧版。更新器扫描最近 100 条 Release，读取此标签，不读取 main 分支。及时清理不再需要的历史附件，避免索引超过 2 MiB。

| 产物 | 签名工具 -Kind | 上传名示例 |
| --- | --- | --- |
| 任务逻辑 | tasks | AJA-tasks-20270102.3.ajatask |
| 场景和模板 | scenes | AJA-scenes-20270101.7.ajares |
| 模型及场景 | full | AJA-full-20270101.7.ajares |

正式版组件必须用正式版 APK 的同一签名。妥善备份密钥，禁止上传密钥、构建目录、配置或原始截图。应用通过 GitHub 的 SHA-256 和逐项签名检查后自检并切换。完整包已包含场景，无需另发同版场景包。任务与资源独立安装，若新版任务强依赖新版引擎或新接口，改发完整 APK。安卓仓库独立于 Windows 旧版更新。

## 应用更新与 Mirror 酱

客户端只识别标签和文件名一致、已经公开的正式版 APK。草稿、预发布和带 `-test` 后缀的安装包不会触发更新提示。`packs-v1` 使用独立规则，允许预发布。

1.0.4 起，用户点击「检查更新」后直接从 GitHub 下载新版 APK。需提供有效的 GitHub 文件摘要、同包名及同签名，versionCode 必须递增，versionName 必须与发布标签对应。手动下载仍可打开发布页。完成平台接入并核对镜像版本、文件摘要后，在该正式版的 GitHub Release 正文中单独写一行下方格式的 Markdown，将示例中的 `YOUR_RID` 替换成平台分配的安卓项目标识。平台尚未同步或已停用时省略这一行。

~~~markdown
[Mirror 酱高速下载](https://mirrorchyan.com/zh/projects?rid=YOUR_RID&source=aja_android_release)
~~~

低版本客户端检查到这次更新时，可在两个下载渠道中选择。客户端只提取项目标识，在浏览器打开 Mirror 酱的固定项目页。它不会读取订阅码，也不执行发布说明中提供的任意链接。GitHub 检查失败时仍可手动打开最新正式版页面。此功能无需 APK 内置上传密钥。详见[平台接入说明](https://github.com/MirrorChyan/docs)。

## 正式版签名

首次生成签名后，在同一 Windows 用户下用 `-Release` 构建。请保管好原签名。正式版与测试版签名不同，不能直接覆盖安装。正式版后续更新必须沿用原签名。

~~~powershell
python -B android/tools/pack.py --resource-version 20270101.6 --task-version 20270102.3
powershell.exe -NoProfile -File .\android\build.ps1 -AssetsDir android/reference -Release
~~~

正式版输出 `build/android-out/AJA-release.apk`。发布前按清单版本重命名，校验签名与 SHA-256。构建时不加 `-Release` 则生成调试版。独立项目首次创建自己的签名时才使用 `-Release -InitializeReleaseKey`。不要替换已有正式签名。

本机构建脚本将密钥库和 Windows DPAPI 保护的口令存入 `%LOCALAPPDATA%\AJA\signing`。不要将此目录上传、分享或加入仓库。更换电脑或 Windows 账户前，在受保护的离线环境中做好密钥和可恢复口令的独立备份并验证恢复。只复制 DPAPI 文件到另一台机器无法确保解密。

## 构建环境

Windows x64 构建使用含 Tk 的 Python 3.12、JDK 17 以上（本机验证使用 20）、Android SDK Platform 36 和 Build Tools 36.0.0。从包含 resources 的 AJA 源码根目录执行。先安装 tools/runtime.lock 中的桌面依赖，第一次构建时联网下载 Android 依赖。应用本身无需联网下载运行环境。

中间文件放在 build 下。请将 JAVA_HOME 指向 JDK，并按需设置 ANDROID_HOME。SDK 也可放在 build/android-sdk 中。

~~~powershell
python -m pip install -r tools/runtime.lock
python -B android/tools/shizuku_deps.py --output build/shizuku --cache build/shizuku-cache
python -B android/tools/pack.py
powershell.exe -NoProfile -File .\android\build.ps1 -AssetsDir android/reference
~~~

如果模型在已解压的桌面版中，可以给打包命令增加参数。

~~~powershell
python -B android/tools/pack.py --ocr-model ..\Windows\runtime\Lib\site-packages\rapidocr_onnxruntime\models\ch_PP-OCRv3_rec_infer.onnx
~~~

如需编译独立游戏屏的可选像素读取模块，设置 ANDROID_NDK_HOME 或在调用 android/build.ps1 时传入 -NdkRoot，指向安装好的 Android NDK。它只处理系统已经交付、允许 CPU 读取并且没有内容保护标记的截图缓冲区。手机主屏的系统投屏无需此模块。本次本地试用构建使用 Zig 0.13 的 Clang 交叉编译器链接 Android 平台库，NDK 编译路径未单独实测。缺少本地库时，独立游戏屏会使用 Android Bitmap。

构建脚本读取 android/tools/deps.json 所列软件包并核对 SHA-256。Shizuku API 13.1.5 依赖由 android/tools/shizuku_deps.py 校验下载，已准备好时可用 --offline 复核。首次准备完成后可离线构建。更换依赖版本时请在新的构建目录重新生成运行环境。不要将 build/wheels、build/android-out 和本地调试密钥加入 Git。

- android/reference 内含构建所需的兼容资源，无需原始截图。
- android/tools/pack.py 打包手机运行环境、公用任务代码和允许分发的模板。桌面代码变动后重新打包。角色仓库、完整标注和个人配置不参与打包。
- android/build.ps1 使用 AAPT2、javac、D8、zipalign 和 apksigner 输出 build/android-out/AJA-debug.apk 和对应摘要。可选 -SdkRoot、-JdkHome 和 -AssetsDir。脚本不安装应用、不连接手机。
- 调试包支持 arm64-v8a、x86_64，最低 Android 8。正式发布前需检查各 ABI、16 KB 内存页兼容性、依赖许可和签名证书。请单独保存本机调试密钥，方便后续覆盖安装测试包。
- 应用内自检检查模板和导航、文字识别、角色和练度模型，不请求屏幕或无障碍权限。还需在目标设备上验证授权、恢复、切换前后台和实际游戏操作。

参考 [Chaquopy Android](https://chaquo.com/chaquopy/doc/current/android.html)、[Android 屏幕共享](https://developer.android.com/media/grow/media-projection) 和 [ONNX Runtime](https://onnxruntime.ai/docs/get-started/with-java.html)。


## 单独更新任务识别资源

首次构建 APK 后保留对应的正式签名。在源码根目录生成资源时指定新版本号。下方版本号仅作示例，发布更新时按顺序递增。已安装 Python 版 RapidOCR 时可省略模型路径。

~~~powershell
python -B android/tools/pack.py --resources-only --resource-version 20270101.7 --ocr-model ..\Windows\runtime\Lib\site-packages\rapidocr_onnxruntime\models\ch_PP-OCRv3_rec_infer.onnx
powershell.exe -NoProfile -File .\android\tools\sign-resources.ps1 -Release -Kind scenes
~~~

分发 `build/android-out/release-scenes.ajares` 即可。它包含模板和场景数据，沿用已安装的模型。若模型也更新，改用 `-Kind full` 生成 `release-full.ajares`。两种包都不含任务代码。请使用与正式 APK 相同的签名，勿上传密钥。首次 APK 仍携带基线资源，可离线使用和恢复。下次构建 APK 时也要传入正确的 `--resource-version`。

## 单独更新任务

从 0.2.17 测试版开始，已有任务的流程和导航可独立发布。首次构建后，在源码根目录使用同一套构建环境，递增 `--task-version`。下面的版本号仅为示例。

~~~powershell
python -B android/tools/pack.py --resource-version 20270101.6 --task-version 20270102.3
powershell.exe -NoProfile -File .\android\tools\sign-resources.ps1 -Release -Kind tasks
~~~

只分发 `build/android-out/release-tasks.ajatask`。包内使用经过手机适配的六个任务模块、导航程序及两份导航配置。只允许调用对应 APK 已具备的接口。新任务入口、引擎或界面有变化时要重新构建 APK。构建新版 APK 时同步更新打包参数，任务基线从 `task-version.txt` 读取。若接口不再兼容，应同时更新 `AJA-TASK-1` 标记和读取逻辑。

签名任务包有应用执行权限。只发布已经审查的任务代码，必须由正式版签名，禁止分发密钥。旧版视觉包仍只支持数据内容。
