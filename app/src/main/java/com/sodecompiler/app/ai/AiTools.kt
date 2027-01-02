package com.sodecompiler.app.ai

import android.content.Context
import com.sodecompiler.app.nbt.NbtTag
import org.json.JSONObject

/**
 * Tools the on-device assistant can call. Every tool works on the file that is
 * currently open in this app (ELF / NBT / strings / hex), and the write tools
 * mutate that in-memory document so the user can then press Save.
 */
interface AiToolEnv {
    fun describe(): String
    fun nbtTree(): String?
    fun nbtGet(path: String): String?
    fun nbtSet(path: String, value: String): String
    fun hexRead(offset: Int, len: Int): String?
    fun hexWrite(offset: Int, hex: String): String
    fun searchStrings(query: String): String?
    fun disasm(name: String): String?
    suspend fun runShell(cmd: String, timeoutSec: Int = 180, lane: Int = 0): String

    /** 把长命令丢到后台跑，立刻返回任务号：终端空出来继续干别的 */
    suspend fun runShellBg(cmd: String, name: String, lane: Int = 1): String =
        "当前环境不支持后台任务（需要 Termux/ZeroTermux）"

    /** 查后台任务进度，jobId=0 列出全部 */
    suspend fun bgStatus(jobId: Int = 0): String =
        "当前环境不支持后台任务（需要 Termux/ZeroTermux）"
    fun shellStatus(): String

    /** 最近执行过的终端命令与退出码，让模型自己判断「上一条到底成没成功」。 */
    fun shellLog(n: Int = 8): String = TermuxBridge.recent(n)

    /** 模型上一条回复的正文：写代码时可以直接从这里把 ``` 代码块原样搬到文件里 */
    fun lastReplyText(): String = ""
    fun appCtx(): Context

    // —— 结构文件（.structure / .mcstructure / .schematic）——
    fun structureInfo(): String? = null
    fun structureTypes(limit: Int): String? = null
    fun structureEntities(filter: String, limit: Int): String? = null
    fun structureEntityAt(x: Int, y: Int, z: Int): String? = null
    fun structureFind(name: String, limit: Int): String? = null
    fun structureColumn(x: Int, z: Int): String? = null
    fun structureSetCommand(x: Int, y: Int, z: Int, command: String): String = "当前环境不支持修改结构"
}

object AiTools {

    /** OpenAI-compatible "tools" JSON array. */
    val definitions: String = """[
  {
    "type": "function",
    "function": {
      "name": "app_context",
      "description": "查看当前打开的文件、格式、以及这个 App 能做什么。回答用户问题前先调用它了解上下文。",
      "parameters": {
        "type": "object",
        "properties": {},
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "nbt_tree",
      "description": "输出当前 NBT 文档的结构树（限定深度），用于了解有哪些标签和路径。",
      "parameters": {
        "type": "object",
        "properties": {
          "depth": {
            "type": "integer",
            "description": "展开深度，默认 3，最大 6"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "nbt_get",
      "description": "读取 NBT 指定路径的值。路径用斜杠分隔，例如 LevelName 或 Inventory/0/Count 或 tag.display.Name。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "NBT 路径"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "nbt_set",
      "description": "修改 NBT 指定路径的值（会直接改动当前文档）。字符串直接写；数字写十进制或 0x 十六进制；布尔写 true/false。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "NBT 路径"
          },
          "value": {
            "type": "string",
            "description": "新值"
          }
        },
        "required": [
          "path",
          "value"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "hex_read",
      "description": "读取当前 ELF 文件的一段十六进制字节。",
      "parameters": {
        "type": "object",
        "properties": {
          "offset": {
            "type": "integer",
            "description": "文件偏移"
          },
          "length": {
            "type": "integer",
            "description": "字节数，最大 4096"
          }
        },
        "required": [
          "offset",
          "length"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "hex_write",
      "description": "修改当前 ELF 文件的一段字节（直接改动内存中的文件内容），hex 形如 00 01 FF 或 0001ff。",
      "parameters": {
        "type": "object",
        "properties": {
          "offset": {
            "type": "integer",
            "description": "文件偏移"
          },
          "hex": {
            "type": "string",
            "description": "十六进制字节串"
          }
        },
        "required": [
          "offset",
          "hex"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "strings_search",
      "description": "在当前 ELF 中搜索包含关键字的所有字符串。",
      "parameters": {
        "type": "object",
        "properties": {
          "query": {
            "type": "string",
            "description": "关键字"
          }
        },
        "required": [
          "query"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "disasm_function",
      "description": "反汇编当前 ELF 中指定名称的导出函数，返回 ARM64/ARM32 汇编清单。",
      "parameters": {
        "type": "object",
        "properties": {
          "name": {
            "type": "string",
            "description": "函数名，例如 JNI_OnLoad"
          }
        },
        "required": [
          "name"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "termux_status",
      "description": "检查手机上的 Termux/ZeroTermux 是否连通、有没有执行权限。执行 shell 命令前可先调用。",
      "parameters": {
        "type": "object",
        "properties": {},
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_list",
      "description": "列出目录内容（默认 AI 工作区 ~）。返回文件名、大小、子目录。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "目录路径，默认工作区；支持 ~ 和相对路径"
          },
          "depth": {
            "type": "integer",
            "description": "递归深度，默认 2，最大 4"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_read",
      "description": "读取文本文件内容（二进制会自动提示改用 strings/hex）。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "文件路径"
          },
          "maxBytes": {
            "type": "integer",
            "description": "最多返回多少字符，默认 6000"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_write",
      "description": "写文本文件（可追加），内容长度不限。★写多行代码（Python/YAML 等缩进敏感格式）必须用 lines 数组 + 「层级|内容」写法，例如 [\"0|import json\",\"0|def main():\",\"1|print(1)\"]，不要用 content 里的空格缩进——空格在传输中可能被压平，层级数字不会。写完看回执里的「缩进回执」：显示 [4空格]/[8空格] 才算对，显示 [1空格] 就是被压平了，必须改用 lines 重写。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "目标路径，如 note.txt 或 ~/a/b.py"
          },
          "content": {
            "type": "string",
            "description": "文件内容（原文，保留缩进）"
          },
          "content_b64": {
            "type": "string",
            "description": "文件内容的 base64（缩进绝对保真，推荐用于代码/大文件）"
          },
          "lines": {
            "type": "array",
            "items": {
              "type": "string"
            },
            "description": "按行给内容（推荐）：每行写成「层级|内容」，层级是缩进级数（0=顶格，1=一级缩进…），例：[\"0|def main():\",\"1|try:\",\"2|print(1)\",\"1|except Exception:\",\"2|pass\"]。层级用数字表达，缩进绝对不会被压平。不给层级时按原样写入"
          },
          "indent": {
            "type": "integer",
            "description": "每个缩进层级用几个空格，默认 4"
          },
          "b64": {
            "type": "boolean",
            "description": "置 true 表示 content 是 base64"
          },
          "append": {
            "type": "boolean",
            "description": "true 则追加，默认覆盖"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_write_reply",
      "description": "把「你上一条回复里的代码块」原样搬进文件——不重新打字、不改一个字节，缩进天然保真。写 Python 等缩进敏感的代码时这是首选：先把完整代码用 ``` 包成代码块正常回复出来，然后调用本工具，App 直接从回复里截取代码块落盘。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "目标文件路径"
          },
          "index": {
            "type": "integer",
            "description": "取第几个代码块，从 0 开始；默认取最后一个"
          },
          "append": {
            "type": "boolean",
            "description": "true 则追加，默认覆盖"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_copy",
      "description": "把已有文件原样复制到另一个路径（搬文件，不做任何文本处理，缩进/编码完全不变）。用于把 Termux 里生成好的脚本搬到工作区，或反方向搬。",
      "parameters": {
        "type": "object",
        "properties": {
          "from": {
            "type": "string",
            "description": "源文件路径"
          },
          "to": {
            "type": "string",
            "description": "目标路径"
          },
          "move": {
            "type": "boolean",
            "description": "true 则移动（删除源），默认复制"
          }
        },
        "required": [
          "from",
          "to"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "asset_run",
      "description": "直接执行 App 内置的现成脚本（脚本随 APK 打包，缩进是编译期写好的，绝不会有缩进问题）。写长脚本、翻译 JSON、批处理这类活儿优先用它，别自己手打。",
      "parameters": {
        "type": "object",
        "properties": {
          "name": {
            "type": "string",
            "description": "脚本名，例如 translate_json（tr 会被补成 .py）"
          },
          "args": {
            "type": "string",
            "description": "可选，传给脚本的命令行参数"
          }
        },
        "required": [
          "name"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "asset_list",
      "description": "列出 App 内置的现成脚本（asset_run 能跑哪些）。",
      "parameters": {
        "type": "object",
        "properties": {}
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_replace",
      "description": "在文件里做精确文本替换（比整文件重写省 token）。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "文件路径"
          },
          "old": {
            "type": "string",
            "description": "要替换的原文"
          },
          "new": {
            "type": "string",
            "description": "替换成"
          },
          "all": {
            "type": "boolean",
            "description": "是否全部替换，默认 true"
          }
        },
        "required": [
          "path",
          "old",
          "new"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_grep",
      "description": "在目录里搜索文本（支持正则），返回 文件名:行号:内容。",
      "parameters": {
        "type": "object",
        "properties": {
          "pattern": {
            "type": "string",
            "description": "关键词或正则"
          },
          "path": {
            "type": "string",
            "description": "搜索目录，默认工作区"
          },
          "glob": {
            "type": "string",
            "description": "只搜某类文件，如 .kt 或 .json"
          }
        },
        "required": [
          "pattern"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_delete",
      "description": "删除工作区内的文件或目录。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "路径"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "code_run",
      "description": "直接执行一段代码（python / node / sh），自动落地成脚本再跑。python 需要 ZeroTermux 里装过 python。代码长度不限；缩进敏感的代码可用 code_b64 传 base64 保证缩进不变。",
      "parameters": {
        "type": "object",
        "properties": {
          "language": {
            "type": "string",
            "description": "python / node / sh"
          },
          "code": {
            "type": "string",
            "description": "完整代码"
          },
          "code_b64": {
            "type": "string",
            "description": "完整代码的 base64（缩进保真）"
          },
          "b64": {
            "type": "boolean",
            "description": "置 true 表示 code 是 base64"
          }
        },
        "required": [
          "language"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "http_get",
      "description": "抓取网页或接口，返回 HTTP 状态码和正文（用于查文档、拉数据）。",
      "parameters": {
        "type": "object",
        "properties": {
          "url": {
            "type": "string",
            "description": "完整 URL"
          },
          "maxBytes": {
            "type": "integer",
            "description": "最多返回多少字符，默认 6000"
          }
        },
        "required": [
          "url"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "apk_info",
      "description": "解析 APK/zip：包名、版本、SDK、权限、dex 与 so 构成。做逆向先调它摸底。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "APK 或 zip 路径"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "device_info",
      "description": "查看设备型号、系统版本、ABI、屏幕、内存和工作区路径。",
      "parameters": {
        "type": "object",
        "properties": {},
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_info",
      "description": "查看当前打开的结构文件（.structure / .mcstructure / .schematic）概览：版本、尺寸、方块总数、类型数、方块实体数量、命令方块示例。",
      "parameters": {
        "type": "object",
        "properties": {},
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_types",
      "description": "列出结构里出现最多的方块类型和数量，用来了解建筑用了什么材料。",
      "parameters": {
        "type": "object",
        "properties": {
          "limit": {
            "type": "integer",
            "description": "返回多少种，默认 15，最大 40"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_entities",
      "description": "列出结构里的方块实体（命令方块、箱子、告示牌、刷怪笼等），带命令内容与容器物品。",
      "parameters": {
        "type": "object",
        "properties": {
          "filter": {
            "type": "string",
            "description": "按类型过滤，如 command_block / chest / sign，留空为全部"
          },
          "limit": {
            "type": "integer",
            "description": "返回多少个，默认 30，最大 80"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_entity_at",
      "description": "查看指定坐标处的方块实体详情（命令、条件、物品等）。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {
            "type": "integer"
          },
          "y": {
            "type": "integer"
          },
          "z": {
            "type": "integer"
          }
        },
        "required": [
          "x",
          "y",
          "z"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_find",
      "description": "按方块名关键字（如 stone / glass / command_block）搜索坐标。schematic 只保留每列最高的方块，深层方块查不到。",
      "parameters": {
        "type": "object",
        "properties": {
          "name": {
            "type": "string",
            "description": "方块名关键字"
          },
          "limit": {
            "type": "integer",
            "description": "最多返回多少坐标，默认 40"
          }
        },
        "required": [
          "name"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_column",
      "description": "查看某一列 (x,z) 从下到上都有什么方块。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {
            "type": "integer"
          },
          "z": {
            "type": "integer"
          }
        },
        "required": [
          "x",
          "z"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "structure_set_command",
      "description": "修改某个命令方块的命令文本（按坐标定位方块实体）。改动只在内存，用户需到 NBT 页保存才会写进文件。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {
            "type": "integer"
          },
          "y": {
            "type": "integer"
          },
          "z": {
            "type": "integer"
          },
          "command": {
            "type": "string",
            "description": "新命令，例如 tp @a 0 100 0"
          }
        },
        "required": [
          "x",
          "y",
          "z",
          "command"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "file_crack",
      "description": "对一个文件做无密钥破译：自动尝试 Base64（含多层/URL 安全变体）、Hex、URL 百分号编码、ROT13、Atbash、字节反转、单字节 XOR 暴力、GZip/Zlib 压缩流，以及组合套法（如先 Base64 再 XOR），按可读性打分返回候选明文。用户丢给你一个乱码/加密文件让你解出里面写了什么时，先用它，不要靠猜。解不了的（AES/RSA/带密码压缩包）会返回低分结果，如实告知没有密钥解不出。",
      "parameters": {
        "type": "object",
        "properties": {
          "path": {
            "type": "string",
            "description": "文件路径，支持工作区相对路径、~/ 或绝对路径"
          },
          "limit": {
            "type": "integer",
            "description": "返回前几条候选，默认 4，最大 8"
          },
          "preview": {
            "type": "integer",
            "description": "每条候选预览多少字符，默认 600，最大 3000"
          }
        },
        "required": [
          "path"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "termux_run",
      "description": "在手机的 Termux/ZeroTermux 里执行 Linux 命令（完整 Linux 环境：python、curl、git、pip、jq、file、strings 等），返回 stdout/stderr/exitCode。用于需要真正工具链的任务，例如批量分析文件、跑脚本、装工具。破坏性命令会被拦截。命令长度不限（长命令会先落盘成脚本再执行），整份代码可以直接用 heredoc 一次写完。注意：长任务（下载、安装、编译）请改用 termux_bg，否则会把终端堵住。",
      "parameters": {
        "type": "object",
        "properties": {
          "command": {
            "type": "string",
            "description": "要执行的 bash 命令，例如 ls -l ~ 或 python3 -c 'print(1)'"
          },
          "timeout": {
            "type": "integer",
            "description": "超时秒数，默认 180，范围 5-1800"
          },
          "lane": {
            "type": "string",
            "description": "用哪个终端：A=主终端（默认），B=第二终端（自己独立的工作目录）。两个终端可以各跑各的。"
          }
        },
        "required": [
          "command"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "termux_bg",
      "description": "把一个长命令丢到后台终端（终端 B）运行，立刻返回任务号，不阻塞。下载大文件、pkg/npm/pip 安装、编译、解压、跑几分钟的脚本都应该用它。启动之后可以马上用 termux_run 在主终端做别的事。",
      "parameters": {
        "type": "object",
        "properties": {
          "command": {
            "type": "string",
            "description": "要后台执行的 bash 命令"
          },
          "name": {
            "type": "string",
            "description": "给这个任务起个短名字，例如「下载 frpc 包」"
          }
        },
        "required": [
          "command"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "termux_bg_status",
      "description": "查看后台任务的进度和最近输出。job 填 0（或省略）列出全部后台任务，填任务号只看那一个。",
      "parameters": {
        "type": "object",
        "properties": {
          "job": {
            "type": "integer",
            "description": "后台任务号，0=全部"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "dsh_status",
      "description": "检查本机的 DeepSeek Harness（DSH）是否可用：node / dsh 有没有装、DSH_HOME 里配了哪些模型渠道。用户提到 DSH、DeepSeek Harness、或者任务需要更强的 Agent 运行时，先查它，再决定用软件内置引擎还是让他去 DSH 面板。",
      "parameters": {
        "type": "object",
        "properties": {},
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "term_log",
      "description": "查看最近执行过的终端命令、退出码和输出摘要。命令失败、怀疑上一条没跑成、或者想接着上一步继续时先看这个，不要靠记忆猜，也不要重复执行来验证。",
      "parameters": {
        "type": "object",
        "properties": {
          "n": {
            "type": "integer",
            "description": "看最近几条，默认 8，最大 30"
          }
        },
        "required": []
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "phone_tap",
      "description": "仅在本机手机上点一下坐标（需要用户授权「模拟点击」）。坐标是屏幕像素；对小小电脑远程桌面无效，那边用 vnc_click。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {
            "type": "number"
          },
          "y": {
            "type": "number"
          }
        },
        "required": [
          "x",
          "y"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "phone_swipe",
      "description": "仅在本机手机上滑动（需要授权「操作手机」）；对小小电脑远程桌面无效，那边用 vnc_drag。",
      "parameters": {
        "type": "object",
        "properties": {
          "x1": {
            "type": "number"
          },
          "y1": {
            "type": "number"
          },
          "x2": {
            "type": "number"
          },
          "y2": {
            "type": "number"
          },
          "ms": {
            "type": "integer",
            "description": "时长，默认 260"
          }
        },
        "required": [
          "x1",
          "y1",
          "x2",
          "y2"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "phone_key",
      "description": "仅在本机手机上按键/输入：action=back/home/recents/text/ui（ui 用来 dump 本机界面节点）。不能用来定位小小电脑远程桌面，那边用 vnc_shot + vnc_click。",
      "parameters": {
        "type": "object",
        "properties": {
          "action": {
            "type": "string"
          },
          "text": {
            "type": "string"
          },
          "limit": {
            "type": "integer"
          }
        },
        "required": [
          "action"
        ]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "phone_app",
      "description": "仅在本机手机上打开一个 APP（需要授权「允许打开 APP」）。pkg 精确或 name 模糊；不能用来启动小小电脑里的程序。",
      "parameters": {
        "type": "object",
        "properties": {
          "pkg": {
            "type": "string"
          },
          "name": {
            "type": "string"
          }
        }
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_shot",
      "description": "截屏：看那台 VNC 桌面（小小电脑等）当前画面。返回真实分辨率与图片尺寸；设置里开了「截图发给 AI」时，这张图会自动附到下一轮请求里。看完再决定点哪里。",
      "parameters": {
        "type": "object",
        "properties": {
          "width": {"type": "integer", "description": "送给模型的图片最大宽度，默认 1100；看不清小字就调大"}
        }
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_click",
      "description": "在 VNC 桌面点一下。坐标可以按你看到的那张截图给（自动换算成真实像素），也可以直接给真实像素。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {"type": "integer"},
          "y": {"type": "integer"},
          "button": {"type": "integer", "description": "1 左键（默认）2 中键 3 右键"}
        },
        "required": ["x", "y"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_double",
      "description": "双击（打开文件/程序常用）。",
      "parameters": {
        "type": "object",
        "properties": {"x": {"type": "integer"}, "y": {"type": "integer"}},
        "required": ["x", "y"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_move",
      "description": "把鼠标移动到固定坐标，只移动不点击。先定位/悬停，再决定点不点；坐标按截图读数，自动换算真实像素。",
      "parameters": {
        "type": "object",
        "properties": {"x": {"type": "integer"}, "y": {"type": "integer"}},
        "required": ["x", "y"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_type",
      "description": "向 VNC 桌面当前焦点输入框打字，支持换行。中文可能不被服务端接受，优先英文命令。焦点在终端时，敲入的命令会在桌面系统执行；输出不会自动回传，要靠 vnc_shot 看终端画面核对，没回传不等于命令失败。",
      "parameters": {
        "type": "object",
        "properties": {"text": {"type": "string"}},
        "required": ["text"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_key",
      "description": "发组合键：ctrl+c、alt+tab、win+r、ctrl+shift+esc、enter、f5 等。在终端里发回车/快捷键触发的操作会在桌面系统执行，结果靠 vnc_shot 核对。",
      "parameters": {
        "type": "object",
        "properties": {"combo": {"type": "string"}},
        "required": ["combo"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_drag",
      "description": "从 (x1,y1) 拖到 (x2,y2)：拖文件、拉滚动条、框选。坐标规则同 vnc_click。",
      "parameters": {
        "type": "object",
        "properties": {
          "x1": {"type": "integer"}, "y1": {"type": "integer"},
          "x2": {"type": "integer"}, "y2": {"type": "integer"}
        },
        "required": ["x1", "y1", "x2", "y2"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_scroll",
      "description": "在坐标处滚动滚轮，dy 正数向上、负数向下。",
      "parameters": {
        "type": "object",
        "properties": {
          "x": {"type": "integer"}, "y": {"type": "integer"}, "dy": {"type": "integer"}
        },
        "required": ["x", "y", "dy"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "vnc_status",
      "description": "查 VNC 桌面连接状态与配置（地址/端口/是否连上/分辨率）。",
      "parameters": {"type": "object", "properties": {}}
    }
  },
  {
    "type": "function",
    "function": {
      "name": "remote_status",
      "description": "查命令层（shellsrv HTTP 服务）是否在线、平台/工作目录。连不上只代表 shellsrv 没在跑，不等于这台电脑不能敲命令；此时退回 VNC 终端敲命令，输出用 vnc_shot 看终端画面核对。",
      "parameters": {"type": "object", "properties": {}}
    }
  },
  {
    "type": "function",
    "function": {
      "name": "remote_exec",
      "description": "在「小小电脑」目标机内部直接执行一条 shell 命令，拿回退出码/stdout/stderr。能用命令完成的事绝不用 vnc_click 点界面；多步操作可以串 && 或分批执行。命令必须自己处理好转义和引号；不要用 heredoc 传多行代码（缩进和换行不可靠），写多行代码请用 file_write 先落成文件再执行。",
      "parameters": {"type": "object", "properties": {
        "cmd": {"type": "string", "description": "要执行的命令行。"},
        "cwd": {"type": "string", "description": "可选：工作目录，留空用服务器默认目录。"},
        "timeout": {"type": "integer", "description": "可选：超时秒数，默认 30，最大 1800。"}
      }, "required": ["cmd"]}
    }
  }
]""".trimIndent()

    suspend fun execute(name: String, argsJson: String, env: AiToolEnv): String {
        val a = try { JSONObject(argsJson) } catch (t: Throwable) { JSONObject() }
        return try {
            when (name) {
                "app_context" -> env.describe()
                "nbt_tree" -> env.nbtTree() ?: "当前没有打开 NBT 文件"
                "nbt_get" -> {
                    val p = a.optString("path")
                    if (p.isEmpty()) "缺少 path 参数" else (env.nbtGet(p) ?: "路径不存在：$p")
                }
                "nbt_set" -> {
                    val p = a.optString("path")
                    val v = a.optString("value")
                    if (p.isEmpty()) "缺少 path 参数" else env.nbtSet(p, v)
                }
                "hex_read" -> {
                    val off = a.optInt("offset", -1)
                    val len = a.optInt("length", 64).coerceIn(1, 4096)
                    if (off < 0) "缺少 offset 参数" else (env.hexRead(off, len) ?: "读取失败（可能没有打开 ELF 文件）")
                }
                "hex_write" -> {
                    val off = a.optInt("offset", -1)
                    val hex = a.optString("hex")
                    if (off < 0 || hex.isEmpty()) "缺少 offset/hex 参数" else env.hexWrite(off, hex)
                }
                "strings_search" -> {
                    val q = a.optString("query")
                    if (q.isEmpty()) "缺少 query 参数" else (env.searchStrings(q) ?: "没有找到匹配字符串")
                }
                "disasm_function" -> {
                    val n = a.optString("name")
                    if (n.isEmpty()) "缺少 name 参数" else (env.disasm(n) ?: "没有找到该函数：$n")
                }
                "termux_run" -> {
                    val cmd = a.optString("command")
                    if (cmd.isEmpty()) "缺少 command 参数"
                    else {
                        val denied = CommandGuard.check(cmd)
                        if (denied != null) denied
                        else {
                            val lane = if (a.optString("lane").equals("B", true)) 1 else 0
                            val out = env.runShell(cmd, a.optInt("timeout", 180).coerceIn(5, 1800), lane)
                            CommandGuard.remember(cmd, out)
                            CommandGuard.diagnose(cmd, out)
                        }
                    }
                }
                "termux_bg" -> {
                    val cmd = a.optString("command")
                    if (cmd.isEmpty()) "缺少 command 参数"
                    else env.runShellBg(cmd, a.optString("name"), 1)
                }
                "termux_bg_status" -> env.bgStatus(a.optInt("job", 0))
                "dsh_status" -> env.runShell(Dsh.PROBE_SCRIPT, 25)
                "term_log" -> {
                    val n = a.optInt("n", 8).coerceIn(1, 30)
                    env.shellLog(n).ifBlank { "还没有执行过命令。" }
                }
                "termux_status" -> env.shellStatus()
                "structure_info" -> env.structureInfo() ?: "当前没有打开结构文件"
                "structure_types" -> {
                    val l = a.optInt("limit", 15)
                    env.structureTypes(l) ?: "当前没有打开结构文件"
                }
                "structure_entities" -> {
                    val f = a.optString("filter")
                    val l = a.optInt("limit", 30)
                    env.structureEntities(f, l) ?: "当前没有打开结构文件"
                }
                "structure_entity_at" -> {
                    val x = a.optInt("x", Int.MIN_VALUE)
                    val y = a.optInt("y", Int.MIN_VALUE)
                    val z = a.optInt("z", Int.MIN_VALUE)
                    if (x == Int.MIN_VALUE || y == Int.MIN_VALUE || z == Int.MIN_VALUE) "缺少 x/y/z 参数"
                    else env.structureEntityAt(x, y, z) ?: "当前没有打开结构文件"
                }
                "structure_find" -> {
                    val n = a.optString("name")
                    val l = a.optInt("limit", 40)
                    if (n.isEmpty()) "缺少 name 参数" else env.structureFind(n, l) ?: "当前没有打开结构文件"
                }
                "structure_column" -> {
                    val x = a.optInt("x", Int.MIN_VALUE)
                    val z = a.optInt("z", Int.MIN_VALUE)
                    if (x == Int.MIN_VALUE || z == Int.MIN_VALUE) "缺少 x/z 参数"
                    else env.structureColumn(x, z) ?: "当前没有打开结构文件"
                }
                "structure_set_command" -> {
                    val x = a.optInt("x", Int.MIN_VALUE)
                    val y = a.optInt("y", Int.MIN_VALUE)
                    val z = a.optInt("z", Int.MIN_VALUE)
                    val c = a.optString("command")
                    if (x == Int.MIN_VALUE || y == Int.MIN_VALUE || z == Int.MIN_VALUE || c.isEmpty()) "缺少 x/y/z/command 参数"
                    else env.structureSetCommand(x, y, z, c)
                }
                else -> AiToolsExt.run(name, a, env.appCtx(), env.lastReplyText()) { c -> env.runShell(c) } ?: "未知工具：$name"
            }
        } catch (t: Throwable) {
            "工具执行失败：${t.message}"
        }
    }

    // ------------------------------------------------------------------ NBT path

    fun resolve(root: NbtTag, path: String): NbtTag? {
        var cur: NbtTag = root
        for (seg in path.split('/').filter { it.isNotEmpty() }) {
            cur = when (cur) {
                is NbtTag.CompoundTag -> cur.entries[seg] ?: return null
                is NbtTag.ListTag -> cur.items.getOrNull(seg.toIntOrNull() ?: return null) ?: return null
                else -> return null
            }
        }
        return cur
    }

    /** Set a value at path; creates a string tag when the parent key is missing. */
    fun set(root: NbtTag, path: String, value: String): String {
        val segs = path.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return "路径为空"
        var cur: NbtTag = root
        for (i in 0 until segs.size - 1) {
            cur = when (cur) {
                is NbtTag.CompoundTag -> cur.entries[segs[i]] ?: return "路径不存在：$path"
                is NbtTag.ListTag -> cur.items.getOrNull(segs[i].toIntOrNull() ?: return "路径非法：$path")
                    ?: return "路径不存在：$path"
                else -> return "路径不存在：$path"
            }
        }
        val key = segs.last()
        val target = when (cur) {
            is NbtTag.CompoundTag -> cur.entries[key]
            is NbtTag.ListTag -> key.toIntOrNull()?.let { cur.items.getOrNull(it) }
            else -> null
        }
        if (target == null) {
            if (cur is NbtTag.CompoundTag) {
                val t = inferTag(value)
                cur.entries[key] = t
                return "已新增 ${typeLabel(t)} 标签 $key = $value"
            }
            return "路径不存在：$path"
        }
        return assign(target, value)
    }

    private fun assign(t: NbtTag, value: String): String {
        return when (t) {
        is NbtTag.StringTag -> { t.v = value; "已设置字符串 = \"$value\"" }
        is NbtTag.ByteTag -> {
            val v = parseBool(value) ?: value.trim().toIntOrNull()?.coerceIn(-128, 127) ?: return "需要整数 -128~127"
            t.v = v; "已设置 Byte = $v"
        }
        is NbtTag.ShortTag -> {
            val v = value.trim().toIntOrNull()?.coerceIn(-32768, 32767) ?: return "需要整数 -32768~32767"
            t.v = v; "已设置 Short = $v"
        }
        is NbtTag.IntTag -> {
            val v = parseNumber(value)?.toInt() ?: return "需要 32 位整数"
            t.v = v; "已设置 Int = $v"
        }
        is NbtTag.LongTag -> {
            val v = parseNumber(value) ?: return "需要 64 位整数"
            t.v = v; "已设置 Long = $v"
        }
        is NbtTag.FloatTag -> {
            val v = value.trim().toFloatOrNull() ?: return "需要小数"
            t.v = v; "已设置 Float = $v"
        }
        is NbtTag.DoubleTag -> {
            val v = value.trim().toDoubleOrNull() ?: return "需要小数"
            t.v = v; "已设置 Double = $v"
        }
        is NbtTag.ListTag -> "这是列表（${t.items.size} 项，类型 ${NbtTag.typeName(t.itemType)}），请用路径指向具体元素，例如 该列表名/0"
        is NbtTag.CompoundTag -> "这是 Compound，请用路径指向其中的具体标签"
        else -> "该类型不支持直接改写"
        }
    }

    /** 缺 key 时按字面量推断标签类型：1b/1s/1L/1.5f/1.5d/true/整数。 */
    private fun inferTag(value: String): NbtTag {
        val t = value.trim()
        return when {
            t.equals("true", true) -> NbtTag.ByteTag(1)
            t.equals("false", true) -> NbtTag.ByteTag(0)
            else -> {
                val low = t.lowercase()
                val body = t.dropLast(1)
                when {
                    low.endsWith("b") && body.toIntOrNull() != null -> NbtTag.ByteTag(body.toInt())
                    low.endsWith("s") && body.toIntOrNull() != null -> NbtTag.ShortTag(body.toInt())
                    low.endsWith("l") && parseNumber(body) != null -> NbtTag.LongTag(parseNumber(body)!!)
                    low.endsWith("f") && body.toFloatOrNull() != null -> NbtTag.FloatTag(body.toFloat())
                    low.endsWith("d") && body.toDoubleOrNull() != null -> NbtTag.DoubleTag(body.toDouble())
                    parseNumber(t) != null -> NbtTag.IntTag(parseNumber(t)!!.toInt())
                    else -> NbtTag.StringTag(t)
                }
            }
        }
    }

    private fun typeLabel(t: NbtTag): String = when (t) {
        is NbtTag.ByteTag -> "Byte"
        is NbtTag.ShortTag -> "Short"
        is NbtTag.IntTag -> "Int"
        is NbtTag.LongTag -> "Long"
        is NbtTag.FloatTag -> "Float"
        is NbtTag.DoubleTag -> "Double"
        is NbtTag.StringTag -> "字符串"
        else -> "标签"
    }

    private fun parseBool(s: String): Int? = when (s.trim().lowercase()) {
        "true" -> 1; "false" -> 0; else -> null
    }

    private fun parseNumber(s: String): Long? {
        val t = s.trim()
        return if (t.startsWith("0x", true)) t.drop(2).toLongOrNull(16) else t.toLongOrNull()
    }

    fun renderTree(root: NbtTag, depth: Int): String {
        val sb = StringBuilder()
        fun walk(name: String, tag: NbtTag, d: Int) {
            if (d > depth) return
            val pad = "  ".repeat(d)
            val key = name.ifEmpty { "(根)" }
            when (tag) {
                is NbtTag.CompoundTag -> {
                    sb.append(pad).append(key).append(": Compound{").append(tag.entries.size).append("}\n")
                    tag.entries.forEach { (k, v) -> walk(k, v, d + 1) }
                }
                is NbtTag.ListTag -> {
                    sb.append(pad).append(key).append(": List<").append(NbtTag.shortName(tag.itemType))
                        .append(">[").append(tag.items.size).append("]\n")
                    tag.items.take(20).forEachIndexed { i, v -> walk("#$i", v, d + 1) }
                }
                is NbtTag.StringTag -> sb.append(pad).append(key).append(" = \"").append(tag.v.take(400)).append("\"\n")
                is NbtTag.ByteTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("b\n")
                is NbtTag.ShortTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("s\n")
                is NbtTag.IntTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("\n")
                is NbtTag.LongTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("L\n")
                is NbtTag.FloatTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("f\n")
                is NbtTag.DoubleTag -> sb.append(pad).append(key).append(" = ").append(tag.v).append("d\n")
                is NbtTag.ByteArrayTag -> sb.append(pad).append(key).append(" = Byte[").append(tag.v.size).append("]\n")
                is NbtTag.IntArrayTag -> sb.append(pad).append(key).append(" = Int[").append(tag.v.size).append("]\n")
                is NbtTag.LongArrayTag -> sb.append(pad).append(key).append(" = Long[").append(tag.v.size).append("]\n")
            }
        }
        walk("", root, 0)
        return sb.toString()
    }
}

/**
 * 给用户看的中文呈现层：工具名 + 参数都翻译成中文，原始英文名只在内部调用时使用。
 * 例：terminal_run({"command":"ls"})  ->  🔧 终端执行命令 / 命令：ls
 */
object ToolLabels {

    fun display(raw: String): String = when (raw) {
        "app_context" -> "查看当前文件"
        "nbt_tree" -> "查看 NBT 结构"
        "structure_info" -> "查看结构概览"
        "structure_types" -> "统计结构方块类型"
        "structure_entities" -> "列出方块实体"
        "structure_entity_at" -> "查看指定坐标实体"
        "structure_find" -> "搜索方块坐标"
        "structure_column" -> "查看某一列方块"
        "structure_set_command" -> "修改命令方块命令"
        "nbt_get" -> "读取 NBT 节点"
        "nbt_set" -> "修改 NBT 节点"
        "hex_read" -> "读取字节"
        "hex_write" -> "修改字节"
        "strings_search" -> "搜索字符串"
        "disasm_function" -> "反汇编函数"
        "termux_status" -> "检查终端连接"
        "termux_run" -> "终端执行命令"
        "termux_bg" -> "后台任务"
        "termux_bg_status" -> "查后台任务"
        "term_log" -> "查看执行记录"
        "file_list" -> "列出目录"
        "file_read" -> "读取文件"
        "file_write" -> "写入文件"
        "file_replace" -> "替换文件内容"
        "file_grep" -> "搜索文件内容"
        "file_delete" -> "删除文件"
        "code_run" -> "运行代码"
        "http_get" -> "抓取网页"
        "apk_info" -> "分析 APK"
        "device_info" -> "查看设备信息"
        else -> raw
    }

    private fun param(k: String): String = when (k) {
        "path" -> "路径"
        "command" -> "命令"
        "content" -> "内容"
        "old" -> "原文"
        "new" -> "改成"
        "pattern" -> "关键词"
        "query" -> "关键词"
        "offset" -> "偏移"
        "length" -> "长度"
        "hex" -> "字节"
        "name" -> "函数名"
        "language" -> "语言"
        "code" -> "代码"
        "url" -> "链接"
        "depth" -> "深度"
        "append" -> "追加"
        "all" -> "全部替换"
        "maxBytes" -> "最多字符"
        "glob" -> "文件类型"
        "value" -> "新值"
        "timeout" -> "超时秒数"
        else -> k
    }

    /** 长内容截断，避免聊天区被一整段代码刷屏 */
    private fun clip(v: String, limit: Int = 1200): String =
        if (v.length <= limit) v else v.take(limit) + " …（共 ${v.length} 字符）"

    fun renderCall(name: String, argsJson: String): String {
        val title = display(name)
        val a = try { JSONObject(argsJson) } catch (t: Throwable) { null }
        val sb = StringBuilder("🔧 $title")
        if (a != null) {
            a.keys().forEach { k ->
                val v = a.opt(k)?.toString() ?: return@forEach
                if (v == "null") return@forEach
                val label = param(k)
                sb.append("\n$label：${clip(v)}")
            }
        }
        return sb.toString()
    }
}

/**
 * 命令守卫：专治「明明失败了还在同一条命令上反复撞」的死循环。
 *
 * 1) 装不上的包直接拦：Termux 官方源里 dotnet 系列已经全部下架，
 *    dotnet-host / dotnet-runtime / dotnet-hostfxr / dotnet-sdk 只会一直回 404，
 *    再 apt install 一百次也变不出来，必须当场换成别的方案。
 * 2) 同一条命令（归一化后）连续失败 2 次，第 3 次直接拒绝，逼模型换做法。
 * 3) 每条失败结果后面补一段【诊断】，让模型自己知道错在哪、下一步该干什么，
 *    而不是靠它从一大坨 apt 输出里猜。
 */
object CommandGuard {

    private class St(val fails: Int, val lastExit: Int, val tail: String)

    private val state = HashMap<String, St>()

    /** Termux 源里确认不存在 / 已下架的包（装了必然 404 或 Unable to locate） */
    private val DEAD_PKGS = listOf(
        "dotnet-host", "dotnet-hostfxr", "dotnet-runtime", "dotnet-sdk",
        "dotnet-apphost-pack", "dotnet-targeting-pack", "dotnet-aspnetcore"
    )

    private fun norm(cmd: String): String =
        Regex("\\s+").replace(cmd.trim().lowercase(), " ").trim()

    private fun isInstall(cmd: String): Boolean {
        val c = cmd.lowercase()
        return c.contains("apt install") || c.contains("apt-get install") || c.contains("pkg install")
    }

    /** 返回非 null = 直接拒绝，把这个字符串当作工具结果交给模型 */
    fun check(cmd: String): String? {
        if (isInstall(cmd)) {
            val c = cmd.lowercase()
            val hit = DEAD_PKGS.firstOrNull { c.contains(it) }
            val bareDotnet = Regex("(^|\\s)dotnet(\\s|$)").containsMatchIn(c)
            if (hit != null || bareDotnet) return deadMsg(hit ?: "dotnet")
        }
        val st = synchronized(state) { state[norm(cmd)] }
        if (st != null && st.fails >= 2) {
            return "拒绝重复执行：这条命令已经连续失败 ${st.fails} 次（上次 exit ${st.lastExit}）。\n" +
                "再原样跑一次结果不会变，必须换方案或改命令。\n" +
                "上次输出摘要：${st.tail.ifBlank { "（无）" }}\n" +
                "可以先用 term_log 看完整记录，或先诊断环境（which / ls / cat / apt-cache search）再决定。"
        }
        return null
    }

    private fun deadMsg(pkg: String) = "拒绝执行：Termux 官方源里「$pkg」已经下架，装了必然 404（dotnet-host / dotnet-runtime / dotnet-hostfxr / dotnet-sdk 全都没有）。\n" +
        "继续 apt install 只会一直 404，不用再试。可选方案：\n" +
        "1) 真要跑 .NET 程序：proot-distro install ubuntu，进 Ubuntu 后再 apt install dotnet-sdk-8.0（Ubuntu 源里有）；\n" +
        "2) 只是想跑脚本 / 处理文件：Termux 里 python、nodejs、clang 都能直接装，改用它们；\n" +
        "3) 不想折腾就告诉用户目标，用现有工具做。"

    /** 记一次执行结果，用于重复失败拦截 */
    fun remember(cmd: String, out: String) {
        val exit = TermuxBridge.exitOf(out)
        if (exit == -1) return  // 没拿到退出码（超时 / 运行时走了别的通道），不计入失败
        val k = norm(cmd)
        val tail = out.lines()
            .filter { it.isNotBlank() && !it.startsWith("【") && !it.startsWith("（命令执行完成") }
            .takeLast(2).joinToString(" / ").take(180)
        synchronized(state) {
            if (state.size > 60) state.clear()
            state[k] = if (exit == 0) St(0, 0, "") else St((state[k]?.fails ?: 0) + 1, exit, tail)
        }
    }

    /** 失败就在结果尾巴上补一条明确诊断，成功就补一句下一步该怎么判 */
    fun diagnose(cmd: String, out: String): String {
        val exit = TermuxBridge.exitOf(out)
        val low = out.lowercase()
        val note = when {
            exit == -1 -> "【诊断】没拿到退出码：命令可能超时、Termux 被系统冻结，或回传通道断了。先 termux_status 确认连接，再决定要不要重跑；不要直接原地重复。"
            exit != 0 && (low.contains("404  not found") || low.contains("404 not found") || low.contains("unable to fetch") || low.contains("failed to fetch")) ->
                "【诊断】这一条是下载/安装源报 404：源里没有这个版本或这个包，重跑同一个目标不会有变化。换命令或换源，别重复。"
            exit != 0 && low.contains("unable to locate package") ->
                "【诊断】包名不对或索引没更新：先用 apt update，再 apt-cache search 确认真实包名。"
            exit != 0 && low.contains("command not found") ->
                "【诊断】缺这个命令：先 pkg install 对应工具，或用 which 确认路径。"
            exit != 0 && low.contains("permission denied") ->
                "【诊断】权限不足：换到工作目录（~/ai_workspace）或 ~ 下操作，别写 /storage/emulated/0 根目录。"
            exit != 0 && (low.contains("no such file") || low.contains("not found")) ->
                "【诊断】路径不存在：先 ls 确认真实文件名和目录。"
            exit != 0 -> "【诊断】命令失败（exit $exit），看上面的 stderr 定位原因；同一条命令不要再原样重跑。"
            else -> "【状态确认】这条成功了（exit 0）。要看历史用 term_log，不要为了确认再跑一遍。"
        }
        return out.trimEnd() + "\n" + note
    }
}
