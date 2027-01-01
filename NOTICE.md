# AJA 启程助手 · 许可与第三方声明

Copyright © 2027 yangyh02 and AJA contributors

本仓库中 AJA 作者编写的代码采用 [GNU Affero General Public License v3.0](LICENSE)（SPDX 标识 `AGPL-3.0-only`）。允许在协议条件下使用、修改及再分发。本软件按现状提供，不附带适销性或特定用途适用性担保。许可范围和条件以许可证全文为准。

发布包的对应源码见[同名版本标签](https://github.com/yangyh02/AJA-Android/tags)。例如 1.0.0 对应 [v1.0.0](https://github.com/yangyh02/AJA-Android/tree/v1.0.0)。[构建说明](android/tools/README.md)介绍如何用自己的签名生成可安装包。

## 资源

- AJA 是非官方玩家工具，与《剑与远征：启程》的开发、运营方无隶属关系。游戏名称、标志、头像及用于界面识别的游戏画面片段等素材归各自权利人所有。代码许可证不授予这些素材的额外权利。
- `templates/`、`resources/`、`android/reference/` 和 `merlin/models/` 包含识别数据、模板或模型。使用或再分发时请单独核对相关素材及模型的授权范围。OCR 模型来自下列第三方项目。
- `android/app/src/main/assets/sponsor_qrcode.png` 为作者赞助图，不在代码许可范围内。制作自己的发行版时请移除或替换该图，避免让使用者误认发行方或收款方。

## 运行时依赖

第三方代码、模型和库保留各自的许可证与版权声明。构建时下载的文件及校验摘要详见[依赖清单](android/tools/deps.json)和 [Shizuku 依赖脚本](android/tools/shizuku_deps.py)。APK 的 `assets/licenses/` 目录包含下列许可文本。

| 组件 | 上游及声明 |
| --- | --- |
| Shizuku API 13.1.5 | [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API) · [MIT](android/app/src/main/assets/licenses/Shizuku-API.txt) |
| AndroidX Annotation 1.3.0 | [AndroidX](https://developer.android.com/jetpack/androidx/releases/annotation) · [Apache-2.0](android/app/src/main/assets/licenses/AndroidX-annotation.txt) |
| Chaquopy 16.1.0 | [Chaquo](https://github.com/chaquo/chaquopy/tree/16.1.0) · [MIT](android/app/src/main/assets/licenses/Chaquopy.txt) |
| CPython 3.10.15 | [Python](https://github.com/python/cpython/tree/v3.10.15) · [许可证](android/app/src/main/assets/licenses/Python.txt) |
| ONNX Runtime Android 1.22.0 | [Microsoft](https://github.com/microsoft/onnxruntime/tree/v1.22.0) · [MIT](android/app/src/main/assets/licenses/ONNXRuntime.txt) · [第三方声明](android/app/src/main/assets/licenses/ONNXRuntime-ThirdParty.txt) |
| 文字识别 | [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) · [许可证](android/app/src/main/assets/licenses/PaddleOCR.txt) · [RapidOCR](https://github.com/RapidAI/RapidOCR) · [许可证](android/app/src/main/assets/licenses/RapidOCR.txt) |

NumPy、OpenCV、OpenBLAS、libjpeg、libpng、libc++ 和 libgfortran 等依赖的许可文件随 Android 对应架构的 Python 包提供。可按 ZIP 格式打开 APK 内的 `assets/chaquopy/requirements-*.imy` 和 `bootstrap.imy` 查看各包保留的 LICENSE 和第三方声明。
