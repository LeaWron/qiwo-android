# Qiwo Android

本仓库是齐我输入法（Qiwo Input Method）Android 端的工作副本，基于
[fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)。
取代已归档的 qiwo-yuyan（语燕 fork）与 qiwo-android-rime-core，
决策依据见 QiWoIM manage 仓库 `docs/`（决策 D2/D3，02-Android端诊断）。

## 分支策略

- `master`：上游镜像，只做 fast-forward 同步，不含任何 Qiwo 改动
- `main`：Qiwo 开发主线（默认分支），保持「上游 + 薄补丁」形态，
  定期 rebase 到新的 master

  原名 `dev/qiwo`，改为 `main` 与其余六仓（qiwo-win / qiwo-ibus / qiwo-mac /
  qiwo-sync-core / qiwo-input-format-core / qiwo-rime-data）一致：
  `main` 是我们的主线，`master` 是上游的主线。

基线：upstream master `69985025`（2026-08-21）。

同步上游：

```sh
git fetch upstream
git checkout master && git merge --ff-only upstream/master && git push origin master
git checkout main && git rebase master
```

## P1 计划（见 manage docs/04-路线图；五项均已落地，留作记录）

1. 跑通「原版 + 白霜（rime-frost）数据」，验证输入体验与性能（Rime 插件
   静态内置 librime-lua + librime-octagram，白霜可全功能运行）
2. 品牌 L1+L2（按 manage docs/03-品牌与命名规范；applicationId 目标
   `com.qiwo.inputmethod`）
3. 移植 WebDAV 同步（自 legacy-yuyan 的 sync 模块，约 1200 行 Kotlin，
   与桌面端同 manifest 格式、同冲突备份策略）
4. 白霜数据内置（P2 后改为消费 qiwo-rime-data）
5. 自动空格：本地开关 + commit 钩子接 qiwo-input-format-core JNI
   （不入同步，决策 D7）

## Windows 构建备忘（2026-08-30 实测）

上游 README 的依赖版本有滞后，实际要求以 `build-logic/convention/src/main/kotlin/Versions.kt` 为准：

- NDK **28.0.13004108**（非 README 写的 25）、CMake **3.31.6**（非 3.22.1，`sdkmanager "cmake;3.31.6"` 安装）
- JDK 17–21（Gradle 9.6.1；系统默认 Java 26 过新，构建时 `JAVA_HOME` 指向 JDK 21）
- `git config --global core.symlinks true`（需开发者模式；本仓库含符号链接，若已在关闭状态下克隆，
  删除受影响文件后 `git checkout -- .` 重新检出）
- host 依赖 ECM：`FindECM.cmake` 优先读环境变量 `ECM_DIR`，Windows 默认找
  `C:/msys64/ucrt64/share/ECM/cmake`。本机做法：KDE/extra-cmake-modules 源码
  `cmake --install` 到该前缀（纯脚本包，无需编译器，不经 pacman）
- host 依赖 msgfmt：用 msys2 `/usr/bin/msgfmt`（构建时把 `/c/msys64/usr/bin` 加入 PATH）。
  注意 msys2 gettext **不带 AppStream ITS 规则**，需将 appstream 仓库 `data/its/` 的
  `metainfo.its`/`metainfo.loc` 放入 `C:/msys64/usr/share/gettext/its/`
  （及 `gettext-0.22/its/`），否则 `generate-desktop-file` 目标报
  "cannot locate ITS rules"
- `local.properties` 写 `sdk.dir=D:/Programs/Android/Sdk`（正斜杠；反斜杠会被
  properties 转义吃掉）
- 若遇 `AccessDeniedException: C:\Windows\kotlin-compiler-*.alive`：fork 出的
  single-use daemon 的 java.io.tmpdir 回退到了 C:\Windows，在
  `org.gradle.jvmargs` 里显式加 `-Djava.io.tmpdir=<用户临时目录>`

构建命令（仅 arm64）：

```sh
JAVA_HOME="C:\Program Files\Java\jdk-21.0.11" PATH="/c/msys64/usr/bin:$PATH" \
  ./gradlew -PbuildABI=arm64-v8a :app:assembleDebug :plugin:rime:assembleDebug
```

产物：`app/build/outputs/apk/debug/`（约 59MB）与
`plugin/rime/build/outputs/apk/debug/`（约 8.7MB）。debug 构建包名带 `.debug`
后缀（`org.fcitx.fcitx5.android.debug`），主程序与插件需同变体配对安装。

## 预编译原生库（自动空格）

`app/src/main/jniLibs/arm64-v8a/libqiwo_input_format.so` 来自
[qiwo-input-format-core](https://github.com/LeaWron/qiwo-input-format-core)
（commit `8867b3d`），Kotlin 侧包装为 `com.qiwo.inputformat.QiwoInputFormat`，
在 `FcitxInputMethodService` 的 CommitStringEvent 路径上做中英数字自动空格
（本地开关 `qiwo_auto_spacing`，默认关、与桌面端一致，不入同步——决策 D7）。

重新构建（Windows，需 rustup target `aarch64-linux-android`）：

```sh
cd qiwo-input-format-core
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="D:/Programs/Android/Sdk/ndk/28.0.13004108/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android23-clang.cmd" \
  cargo build --release --target aarch64-linux-android -p qiwo-input-format
cp target/aarch64-linux-android/release/libqiwo_input_format.so \
  ../qiwo-android/app/src/main/jniLibs/arm64-v8a/
```

（若不设 LINKER 环境变量，cargo 会误用宿主 mingw gcc 链接并报
`unrecognized option '--eh-frame-hdr'`。）

## 许可证注意

fcitx5-android 为 LGPL-2.1；本仓库当前为私有。**对外分发 APK 时须满足
源码可得性要求**（届时将仓库转公开，或随发布提供对应源码）。上游
LICENSE 与版权声明一律保留（品牌规范法律红线）。

## 安装

从 [qiwo-releases](https://github.com/LeaWron/qiwo-releases/releases) 下载
`android-v*` 的 APK。四个 ABI 各一个包，按机器架构选，不确定就选 `arm64-v8a`：

| ABI | 适用 |
|-----|------|
| `arm64-v8a` | 绝大多数现代手机 |
| `armeabi-v7a` | 老的 32 位 ARM 机 |
| `x86_64` / `x86` | 模拟器、少数 x86 设备 |

Android 6.0+（minSdk 23，targetSdk 36）。单 APK 装完即用，内置白霜拼音，
不需要另外导入方案。

所有 APK 由同一个证书签名（SHA-256
`1c1b542012c0a362445ec828e7acb76bcbe238cc39bc5b30bf920f98c0ab0780`），
换版本可以直接覆盖安装。发布流程会逐个校验这个指纹。

## 与上游 fcitx5-android 的差别

- **rime 引擎内置进主程序**：上游把 RIME 做成可选插件，Qiwo 直接编进单个 APK，
  装完即用。
- **内置白霜数据**：随包分发（经 qiwo-rime-data 整理），不需要 plum 或手动导入。
- **WebDAV 同步**：与 Windows / macOS / Linux 共用同一套同步协议（shared 层），
  可自托管，词库与配置跨设备同步。
- **齐我助手**：设置 → Qiwo → 齐我助手，内置桌面端共享的界面与 Rust 管理核心，
  无需另装插件；同步内容查看、清理、待合并和待部署状态使用共享实现。
- **中英数字自动空格**：经 JNI 接入 `qiwo-input-format-core`，与桌面端同一份实现。
- **应用内更新**：见下。
- **品牌化**：包名、应用名、默认输入法组均为 Qiwo；系统输入法列表只保留单一条目。
- **预编辑与退格交互**：预编辑编辑模式重构、退格上滑清空显式化（气泡武装 + 可反悔）。

## 更新

设置 → Qiwo → 检查更新。实现在
[`UpdateChecker.kt`](app/src/main/java/org/fcitx/fcitx5/android/qiwo/update/UpdateChecker.kt)：
优先读取公开发布索引，必要时回退 GitHub Releases API；下载对应 ABI 的 APK
后调起系统安装器——不跳浏览器。助手的更新入口也使用这一安装流程；
Android 内置助手随输入法 APK 一起更新。

打开设置界面时也会自动检查，24 小时节流；同一个版本提示过一次就不再重复提示。

设置 → 高级 → 接收测试版更新，默认关闭。启用后，输入法和齐我助手的检查更新
都会包含公开 RC 版本。版本顺序为 `0.2.10 < 0.2.11-rc1 < 0.2.11-rc2 < 0.2.11`；
正式版优先于相同基版本的 RC，不会自动降级。

## 发布

打 `android-v<版本>` tag 触发 `qiwo-release.yml`：校验签名 secret → 构建四个 ABI
的签名 APK → 逐个用 `apksigner` 核对证书指纹 → 生成发布说明 → 发布到 qiwo-releases。

**打 tag 前必须先升 `Versions.kt` 里的 `baseVersionCode`。**
RC 和正式版每次公开发布都须递增，与显示版本独立。
`versionCode = baseVersionCode * 10 + abiId`，不递增的话 Android 会拒绝覆盖安装，
用户只能卸载重装。`versionName` 由 tag 注入（`BUILD_VERSION_NAME`），
但 `versionCode` 不会，所以这一步没有自动兜底。

## CI

- `qiwo-dev-branch.yml`：main 与 `dev/**`、`feat/**`、`fix/**` 分支，只跑 ubuntu。
  上游的 `pull_request.yml` 是 ubuntu + macOS + Windows 四 OS 矩阵，在私有仓里
  跑一次就是几百计费分钟，所以另起了这一份，并补上上游矩阵里缺的单元测试。
- `qiwo-release.yml`：`android-v*` tag 发布正式版；手动运行生成签名候选包，
  在普通分支上不会发布正式版。

共享助手源码固定在 `qiwo-companion` 子模块提交。Android CI 使用
`QIWO_COMPANION_SSH_KEY` 读取私有助手仓库；这是该仓库专用的只读部署密钥，
与用于发布 APK 的 `QIWO_RELEASES_TOKEN` 分工不同。开发机需有助手仓库的读取权限。

构建还需要 Python 3.11+ 与 Rust stable。Gradle 自动调用
`tools/build-assistant.py`，按所选 ABI 编译 JNI 核心并打包共享界面；
`tools/check-assistant-apks.py` 检查 APK 中的界面字节、核心 SHA-256、版本及源码提交。
开发 CI 在 Android 15 模拟器上验证共享界面、JNI 版本与同步失败后的状态保留。

上游的 `nix.yml` / `publish.yml` 监听的是 `master`（纯上游镜像分支），
收不到 Qiwo 的改动。


### Android 独立齐我助手插件（0.2.11 起）

输入法继续保留助手入口和内置后备组件。首次打开助手，检查更新并选择“更新助手”安装独立插件；也可直接安装 `companion-android-v*` 通道的对应 ABI APK。以后“更新助手”只更新插件，“更新输入法”只更新主 APK。系统安装器确认后重新进入助手即可加载新组件，不删除词库、设备 ID、凭据、定时同步计划或待处理记录。插件也显示在设置的插件列表中，并提供桌面图标。

插件只允许使用与输入法相同的签名及兼容的接口；原生导出、合并、清理、部署仍由输入法控制空闲判断和互斥。卸载插件回到内置助手，后台同步继续有效。RC 版本需要高级设置 → 接收测试版更新。构建与独立版本规则见 [插件说明](plugin/assistant/README.md)。
