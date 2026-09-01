#!/usr/bin/env bash
#
# 一次性把 Android 签名配置写进 GitHub 仓库 secret。
#
#   tools/setup-signing-secrets.sh /path/to/qiwo.jks
#
# 在**你保管 keystore 的那台机器**上跑。脚本只跟 keytool 和 gh 打交道，
# 私钥与密码不落任何持久文件、不进 shell 历史。
#
# 要设的三个 secret 名字是上游 fcitx5-android 写死的
# （build-logic/convention/src/main/kotlin/ProjectExtensions.kt 的
# epn("SIGN_KEY_BASE64", …) / epn("SIGN_KEY_PWD", …) / epn("SIGN_KEY_ALIAS", …)），
# 不能改：
#
#   SIGN_KEY_BASE64   keystore 文件的 base64
#   SIGN_KEY_PWD      keystore 密码（同时用作 key 密码）
#   SIGN_KEY_ALIAS    key 别名
#
# 配好之后 .github/workflows/qiwo-release.yml 就能用：
#   git tag android-v0.2.2 && git push origin android-v0.2.2

set -euo pipefail

KEYSTORE="${1:-}"
REPO="${QIWO_ANDROID_REPO:-LeaWron/qiwo-android}"

if [ -z "$KEYSTORE" ]; then
  echo "用法: $0 <keystore.jks> [--dry-run]" >&2
  exit 2
fi
if [ ! -f "$KEYSTORE" ]; then
  echo "找不到 keystore: $KEYSTORE" >&2
  exit 1
fi

DRY_RUN=0
[ "${2:-}" = "--dry-run" ] && DRY_RUN=1

command -v gh >/dev/null || { echo "需要 gh CLI" >&2; exit 1; }
# keytool 常常不在 PATH 上（Windows 装 JDK 不改 PATH、Gradle 自动下载的 JDK
# 更不会）。自己找一个，省得使用者先去配环境变量。
KEYTOOL="$(command -v keytool 2>/dev/null || true)"
if [ -z "$KEYTOOL" ]; then
  for d in "${JAVA_HOME:-}/bin" "$HOME/.gradle/jdks"/*/bin \
           "/c/Users/${USER:-}/.gradle/jdks"/*/bin \
           "/c/Program Files/Java"/*/bin /usr/lib/jvm/*/bin; do
    if [ -x "$d/keytool" ]; then KEYTOOL="$d/keytool"; break; fi
    if [ -x "$d/keytool.exe" ]; then KEYTOOL="$d/keytool.exe"; break; fi
  done
fi
if [ -z "$KEYTOOL" ]; then
  echo "找不到 keytool（JDK 自带）。设置 JAVA_HOME 或把 JDK 的 bin 加进 PATH。" >&2
  exit 1
fi
echo "keytool: $KEYTOOL"
command -v base64 >/dev/null || { echo "需要 base64" >&2; exit 1; }

# -s 不回显；同一个 shell 里也不会进 history，因为值没出现在命令行上
read -r -p "key 别名 (alias): " ALIAS
read -r -s -p "keystore 密码: " PASSWORD
echo

# 先验证再写。密码或别名打错的话，构建阶段才会失败——那时已经烧掉 40 分钟，
# 而且 fromProjectEnv 出错只是静默不签名，报错信息不会指向这里。
if ! "$KEYTOOL" -list -keystore "$KEYSTORE" -alias "$ALIAS" \
      -storepass "$PASSWORD" >/dev/null 2>&1; then
  echo "验证失败：密码或别名不对，或该 keystore 里没有这个别名。" >&2
  echo "可以先看看里面有哪些别名（会要你输密码）：" >&2
  echo "  keytool -list -keystore \"$KEYSTORE\"" >&2
  exit 1
fi

echo "验证通过。该别名的证书："
"$KEYTOOL" -list -v -keystore "$KEYSTORE" -alias "$ALIAS" -storepass "$PASSWORD" 2>/dev/null \
  | grep -iE "所有者|Owner|有效期|Valid|SHA256|SHA-256" | head -4 | sed 's/^/  /'
echo
echo "记下上面的 SHA-256 指纹。换 keystore 会让所有已安装用户升级失败、只能"
echo "卸载重装，发布后可以拿它跟 CI 日志里 apksigner 打印的指纹对一下。"
echo

if [ "$DRY_RUN" = "1" ]; then
  echo "--dry-run：到此为止，没有写入任何 secret。"
  exit 0
fi

echo "写入 ${REPO} 的 secret ..."
# 都走 stdin，值不出现在命令行里（命令行对同机其他进程可见）
{ base64 -w0 "$KEYSTORE" 2>/dev/null || base64 "$KEYSTORE" | tr -d '\n'; } \
  | gh secret set SIGN_KEY_BASE64 --repo "$REPO"
printf '%s' "$PASSWORD" | gh secret set SIGN_KEY_PWD --repo "$REPO"
printf '%s' "$ALIAS"    | gh secret set SIGN_KEY_ALIAS --repo "$REPO"

unset PASSWORD

echo
echo "已配置的 secret："
gh secret list --repo "$REPO"

# 发布到分发仓还要这个。缺了不会失败，只是 Publish 步骤自己跳过，
# 产物只留在 artifact 里——很容易以为"发了"其实没发。
if ! gh secret list --repo "$REPO" 2>/dev/null | grep -q QIWO_RELEASES_TOKEN; then
  echo
  echo "注意：还缺 QIWO_RELEASES_TOKEN，发布步骤会跳过（产物只进 artifact）。"
  echo "它是一个对 LeaWron/qiwo-releases 有写权限的 PAT，qiwo-win 那边已经有一个，"
  echo "可以复用同一个值："
  echo "  gh secret set QIWO_RELEASES_TOKEN --repo $REPO"
fi

echo
echo "下一步："
echo "  git tag android-v0.2.2 && git push origin android-v0.2.2"
