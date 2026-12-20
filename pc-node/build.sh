#!/usr/bin/env bash
# 构建 pc-node.jar（桥 / PC 客户端共用）
#
# 关键：words.txt 必须打进 jar 根目录。少了它，Crypto.initWords() 会退回 22 词兜底，
# 结果就是 newPhrase() 生成的账号熵极低、而用户输入真实短语又被判「不在词表」——
# v0.76 就是这个状态，登录页一直提示短语不对。构建末尾会断言词数，缺了直接失败。
set -e
HERE="$(cd "$(dirname "$0")" && (pwd -W 2>/dev/null || pwd))"
ROOT="$(cd "$HERE/.." && (pwd -W 2>/dev/null || pwd))"
JAVA="${JAVA:-${JAVA_HOME:-$ROOT/tools/jdk}}"
ZX="$ROOT/lib/zxing-core-3.5.3.jar"
[ -f "$JAVA/bin/javac.exe" ] || { echo "找不到 JDK 17：请设置 JAVA_HOME（或把 JDK 放到 tools/jdk）" >&2; exit 1; }
cd "$HERE"

rm -rf out
mkdir -p out

# 1) 解出 zxing（二维码要用），打成一个可直接 java -cp 跑的 fat jar
( cd out && "$JAVA/bin/jar.exe" xf "$ZX" && rm -rf META-INF )

# 2) 词表放进 jar 根目录
cp words.txt out/words.txt

# 2b) 网页也打进 jar（/web/index.html）。以前它是个单独文件，部署时只换 jar 忘了换 html
#     就会出现前后端版本错配。打进 jar 后服务器上只需要一个 pc-node.jar。
mkdir -p out/web
cp -r web/. out/web/

# 2c) 构建戳：启动日志打印、`VER` 帧回给探针，用来判断「服务器上跑的是哪一版」。
#     没有它，线上桥的版本只能靠「发个新帧看有没有回」去猜（HI 各版完全一样）。
STAMP="$(date '+%Y-%m-%d %H:%M') src-$(cat src/pcnode/*.java web/index.html 2>/dev/null | sha256sum | cut -c1-8)"
printf '%s' "$STAMP" > out/build-stamp.txt

# 3) 编译
"$JAVA/bin/javac.exe" -nowarn -encoding UTF-8 -cp "out;$ZX" -d out src/pcnode/*.java

# 4) 打包
"$JAVA/bin/jar.exe" cfe pc-node.jar pcnode.Node -C out .

# 5) 断言：词表在包里，且能被读成 2048 词
if ! "$JAVA/bin/jar.exe" tf pc-node.jar | grep -qx "words.txt"; then
    echo "构建失败：jar 里没有 words.txt" >&2
    exit 1
fi
if ! "$JAVA/bin/jar.exe" tf pc-node.jar | grep -qx "web/index.html"; then
    echo "构建失败：jar 里没有 web/index.html（网页会打不开）" >&2
    exit 1
fi
# jsQR 是桌面 Chrome/Edge 扫码的唯一解码路（它们没有 BarcodeDetector）。
# 少了它，点「扫一扫」只会报「浏览器不支持」，不会崩，所以必须在这里拦住。
if ! "$JAVA/bin/jar.exe" tf pc-node.jar | grep -qx "web/jsQR.js"; then
    echo "构建失败：jar 里没有 web/jsQR.js（扫码功能会不可用）" >&2
    exit 1
fi
if ! "$JAVA/bin/jar.exe" tf pc-node.jar | grep -qx "build-stamp.txt"; then
    echo "构建失败：jar 里没有 build-stamp.txt（线上版本将无法核对）" >&2
    exit 1
fi
cat > out/_WordCheck.java <<'EOF'
import pcnode.Crypto;
public class _WordCheck {
    public static void main(String[] a) {
        Crypto.initWords();
        int n = Crypto.wordCount();
        System.out.println("wordCount=" + n);
        if (n != 2048) System.exit(2);
    }
}
EOF
"$JAVA/bin/javac.exe" -nowarn -encoding UTF-8 -cp out -d out out/_WordCheck.java
if ! "$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "out" _WordCheck; then
    echo "构建失败：词表没有 2048 词" >&2
    exit 1
fi
rm -f out/_WordCheck.java out/_WordCheck.class

echo "---"
sha256sum pc-node.jar
ls -la pc-node.jar
