package com.sodecompiler.app.ai

/**
 * 预设命令：AI 面板上点一下就送进终端执行。
 *
 * 这类「导入器」大多是玩家自己发的小工具（HW / AetherEdge / FIClash / NexusEgo 之类），
 * 没有统一官网、名字也不统一。所以这里不写死路径，而是按关键字扫手机存储，
 * 找到 ELF 可执行文件就 chmod + 在它所在目录启动（.so 通常就在同目录）。
 */
object Presets {

    data class Cmd(val name: String, val hint: String, val script: String)

    private const val D = "${'$'}"

    /** 按关键字找工具并启动 */
    private fun runner(key: String, label: String): String = """
set +e
KEY="$key"
BASE=/storage/emulated/0
ls "$D{BASE}" >/dev/null 2>&1 || { echo "[$label] 没有存储权限：先在 Termux 跑一次 termux-setup-storage"; exit 1; }
echo "[$label] 在 $D{BASE} 下找 *$D{KEY}* …"
HITS=$D(find "$D{BASE}" -maxdepth 5 -iname "*$D{KEY}*" 2>/dev/null | head -40)
if [ -z "$D{HITS}" ]; then
  echo "[$label] 没找到。把压缩包解压后的整个目录放到 /storage/emulated/0/ 下面就行，不用改名。"
  exit 1
fi
echo "$D{HITS}"
EXE=""
while IFS= read -r f; do
  [ -f "$D{f}" ] || continue
  if command -v file >/dev/null 2>&1; then
    file "$D{f}" 2>/dev/null | grep -q ELF && EXE="$D{f}" && break
  else
    [ "$D(head -c 4 "$D{f}" 2>/dev/null | od -An -tx1 | tr -d " 
")" = "7f454c46" ] && EXE="$D{f}" && break
  fi
done <<EOF
$D{HITS}
EOF
if [ -z "$D{EXE}" ]; then
  echo "[$label] 找到目录了，但里面没有可执行文件（不是给 Android 编译的，或者是 Windows 的 .exe）"
  exit 1
fi
DIR=$D(dirname "$D{EXE}")
cd "$D{DIR}" || exit 1
chmod +x "$D{EXE}" 2>/dev/null
echo "[$label] 启动 $D{EXE}"
echo "[$label] 架构 $D(uname -m) / $D(getprop ro.product.cpu.abi 2>/dev/null)"
command -v file >/dev/null 2>&1 && file "$D{EXE}"
export LD_LIBRARY_PATH="$D{DIR}:$D{LD_LIBRARY_PATH}"
"$D{EXE}"
code=$D?
echo "[$label] 退出码 $D{code}"
if [ "$D{code}" -ne 0 ]; then
  echo "[$label] 常见原因："
  echo "  1) Exec format error → 这不是 ARM/Android 的可执行文件（PC 版跑不了）"
  echo "  2) 找不到 .so → 检查和可执行文件同目录的库文件是否齐全"
  echo "  3) Permission denied → chmod +x 或 Termux 存储权限"
  echo "  4) 闪退无输出 → 先 ./xxx --help 看它要什么参数"
fi
""".trimIndent()

    /** 不带关键字：把所有 ELF 扫出来，方便看这台手机上到底放了几套工具 */
    private val SCAN = """
set +e
BASE=/storage/emulated/0
ls "$D{BASE}" >/dev/null 2>&1 || { echo "[扫] 没有存储权限：先跑 termux-setup-storage"; exit 1; }
echo "[扫] 架构 $D(uname -m) · Android SDK $D(getprop ro.build.version.sdk 2>/dev/null)"
echo "[扫] 在 $D{BASE} 下找 ELF 可执行文件（最多 40 个）…"
if command -v file >/dev/null 2>&1; then
  find "$D{BASE}" -maxdepth 5 -type f -size +1k 2>/dev/null | while read -r f; do
    file "$D{f}" 2>/dev/null | grep -q ELF && echo "  $D{f}"
  done | head -40
else
  echo "  没装 file 命令（pkg install file），改用头部字节判断："
  find "$D{BASE}" -maxdepth 5 -type f -size +1k 2>/dev/null | while read -r f; do
    [ "$D(head -c 4 "$D{f}" 2>/dev/null | od -An -tx1 | tr -d " 
")" = "7f454c46" ] && echo "  $D{f}"
  done | head -40
fi
""".trimIndent()

    val all: List<Cmd> = listOf(
        Cmd("扫一遍手机上的导入器", "列出存储里所有 ELF 可执行文件，先看清有哪些工具、是不是 ARM 版",
            SCAN),
        Cmd("跑 HW（hw-server）", "你图里那个，按 hw-server 找并启动", runner("hw-server", "HW")),
        Cmd("跑 AetherEdge", "同款玩家导入器，有 Windows / Linux / Android 版，按名字扫", runner("aetheredge", "AetherEdge")),
        Cmd("跑 FIClash", "和 AetherEdge 一起被推荐的另一款，按名字扫", runner("ficlash", "FIClash")),
        Cmd("跑 NexusEgo", "带验证服务器（studio.aurelruhe.com）的那款，按名字扫", runner("nexusego", "NexusEgo")),
        Cmd("检查终端环境", "看架构、Android 版本、存储挂载、node/python 在不在", """
set +e
echo "[环境] 架构 $D(uname -m) · 内核 $D(uname -r)"
echo "[环境] Android SDK $D(getprop ro.build.version.sdk 2>/dev/null) · 型号 $D(getprop ro.product.model 2>/dev/null)"
echo "[环境] HOME=$D{HOME}"
ls -ld "$D{HOME}/storage" 2>/dev/null || echo "[环境] 没有 ~/storage，先跑 termux-setup-storage"
command -v node python3 git unzip curl file 2>/dev/null
""".trimIndent())
    )
}
