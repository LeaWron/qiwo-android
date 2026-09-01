# Qiwo Android

本仓库是齐我输入法（Qiwo Input Method）Android 端的工作副本，基于
[fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)。
取代已归档的 qiwo-yuyan（语燕 fork）与 qiwo-android-rime-core，
决策依据见 QiWoIM manage 仓库 `docs/`（决策 D2/D3，02-Android端诊断）。

## 分支策略

- `master`：上游镜像，只做 fast-forward 同步，不含任何 Qiwo 改动
- `main`：Qiwo 开发主线（默认分支），保持「上游 + 薄补丁」形态，
  定期 rebase 到新的 master

  原名 `dev/qiwo`，改为 `main` 与其余六仓（qiwo-win / qiwo-lin / qiwo-mac /
  qiwo-sync-core / qiwo-input-format-core / qiwo-rime-data）一致：
  `main` 是我们的主线，`master` 是上游的主线。

基线：upstream master `69985025`（2026-08-21）。

同步上游：

```sh
git fetch upstream
git checkout master && git merge --ff-only upstream/master && git push origin master
git checkout main && git rebase master
```

## P1 计划（见 manage docs/04-路线图）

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
（本地开关 `qiwo_auto_spacing`，默认开，不入同步——决策 D7）。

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
