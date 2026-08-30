# Qiwo Android

本仓库是齐我输入法（Qiwo Input Method）Android 端的工作副本，基于
[fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)。
取代已归档的 qiwo-yuyan（语燕 fork）与 qiwo-android-rime-core，
决策依据见 QiWoIM manage 仓库 `docs/`（决策 D2/D3，02-Android端诊断）。

## 分支策略

- `master`：上游镜像，只做 fast-forward 同步，不含任何 Qiwo 改动
- `dev/qiwo`：Qiwo 开发主线（默认分支），保持「上游 + 薄补丁」形态，
  定期 rebase 到新的 master

基线：upstream master `69985025`（2026-08-21）。

同步上游：

```sh
git fetch upstream
git checkout master && git merge --ff-only upstream/master && git push origin master
git checkout dev/qiwo && git rebase master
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

## 许可证注意

fcitx5-android 为 LGPL-2.1；本仓库当前为私有。**对外分发 APK 时须满足
源码可得性要求**（届时将仓库转公开，或随发布提供对应源码）。上游
LICENSE 与版权声明一律保留（品牌规范法律红线）。
