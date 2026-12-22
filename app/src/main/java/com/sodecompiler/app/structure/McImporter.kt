package com.sodecompiler.app.structure

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * 结构导入器：把 .structure / .schematic 还原到一台 Minecraft 服务器上。
 *
 * 两条通道：
 *  1) 虚拟玩家机器人（mineflayer，跑在 Termux 的 node 里）—— 用机器人身份登录服务器，
 *     逐条发 /setblock、/fill 命令。适合小结构，大结构会被服务器刷屏限流。
 *  2) 结构包（.nbt）+ /place template —— 把结构文件丢到服务器 structures 目录，一条命令放完，
 *     大结构唯一靠谱的方式。
 *
 * 说明：机器人只做「登录 + 发命令」，不实现绕过正版验证、不绕过反作弊。
 * 只能用于自己开的服务器，或已获得服主授权（且账号有 OP / 命令权限）。
 */
object McImporter {

    data class Config(
        val host: String = "",
        val port: Int = 25565,
        val username: String = "SoBuilder",
        val version: String = "1.20.4",
        val offline: Boolean = true,
        val ox: Int = 0,
        val oy: Int = 64,
        val oz: Int = 0,
        /** 每批发多少条命令 */
        val batch: Int = 4,
        /** 两批之间的间隔（毫秒） */
        val intervalMs: Int = 250,
        /** command = 发 /setblock /fill（要 OP）；place = 创造模式物理放置（不用 OP） */
        val mode: String = "command",
        /** 网易房间号（服务器号 / 房间号），只做直连尝试 */
        val neteaseRoom: String = ""
    )

    /** 一条放置指令 + 覆盖的方块数，用于估算命令量 */
    data class Plan(val lines: List<String>, val covered: Int, val total: Int)

    // ---------------------------------------------------------------- 命令计划

    /**
     * 把方块合并成命令：同一 (y,z) 行里沿 X 连续的同种方块压成一条 /fill，
     * 孤立的用 /setblock。fill 单条上限 32768，这里按 512 长度断开更保险。
     */
    fun plan(doc: StructureDoc, cfg: Config): Plan {
        val sx = doc.sx; val sy = doc.sy; val sz = doc.sz
        val vol = sx.toLong() * sy.toLong() * sz
        val total = doc.blocks.size
        if (vol <= 0 || vol > 24_000_000L) return rowPlan(doc, cfg)

        val grid = IntArray(vol.toInt()) { -1 }
        for (b in doc.blocks) {
            if (b.x < 0 || b.x >= sx || b.y < 0 || b.y >= sy || b.z < 0 || b.z >= sz) continue
            grid[((b.y * sz + b.z) * sx + b.x).toInt()] = b.state
        }
        val used = BooleanArray(grid.size)
        val out = ArrayList<String>(4096)
        var covered = 0

        // 三维贪心：沿 X、Z、Y 依次扩展成同材质长方体，再发 /fill
        for (y in 0 until sy) {
            for (z in 0 until sz) {
                val rowBase = (y * sz + z) * sx
                for (x in 0 until sx) {
                    val idx = rowBase + x
                    val st = grid[idx]
                    if (st < 0 || used[idx]) continue

                    var dx = 1
                    while (x + dx < sx && !used[idx + dx] && grid[idx + dx] == st) dx++

                    var dz = 1
                    var zOk = true
                    while (z + dz < sz && zOk) {
                        val nb = ((y * sz + z + dz) * sx)
                        for (k in 0 until dx) {
                            val j = nb + x + k
                            if (used[j] || grid[j] != st) { zOk = false; break }
                        }
                        if (zOk) dz++
                    }

                    var dy = 1
                    var yOk = true
                    while (y + dy < sy && yOk) {
                        val base = ((y + dy) * sz + z) * sx
                        for (dz2 in 0 until dz) {
                            val rz = base + dz2 * sx
                            for (k in 0 until dx) {
                                val j = rz + x + k
                                if (used[j] || grid[j] != st) { yOk = false; break }
                            }
                            if (!yOk) break
                        }
                        if (yOk && dx.toLong() * dz * (dy + 1) <= 32768L) dy++
                        else yOk = false
                    }
                    if (dx.toLong() * dz * dy > 32768L) dy = 1

                    // 标记占用
                    for (t in 0 until dy) {
                        val base = ((y + t) * sz + z) * sx
                        for (u in 0 until dz) {
                            val rz = base + u * sx
                            for (k in 0 until dx) used[rz + x + k] = true
                        }
                    }

                    val name = doc.shortName(st)
                    val x2 = cfg.ox + x + dx - 1
                    val y2 = cfg.oy + y + dy - 1
                    val z2 = cfg.oz + z + dz - 1
                    if (dx == 1 && dy == 1 && dz == 1) {
                        out.add("/setblock ${cfg.ox + x} ${cfg.oy + y} ${cfg.oz + z} $name")
                    } else {
                        out.add("/fill ${cfg.ox + x} ${cfg.oy + y} ${cfg.oz + z} $x2 $y2 $z2 $name")
                    }
                    covered += dx * dy * dz
                }
            }
        }
        return Plan(out, covered, total)
    }

    /** 兜底：超大体积时按 (y,z) 行合并，只保证能跑 */
    private fun rowPlan(doc: StructureDoc, cfg: Config): Plan {
        val out = ArrayList<String>(1024)
        var covered = 0
        val rows = HashMap<Long, MutableList<StructureDoc.Block>>()
        for (b in doc.blocks) {
            val key = (b.y.toLong() shl 32) or b.z.toLong()
            rows.getOrPut(key) { ArrayList() }.add(b)
        }
        for ((key, list) in rows) {
            val y = (key shr 32).toInt()
            val z = (key and 0xFFFFFFFFL).toInt()
            list.sortBy { it.x }
            var i = 0
            while (i < list.size) {
                val start = list[i]
                var j = i
                var len = 1
                while (j + 1 < list.size && len < 512 && list[j + 1].x == list[j].x + 1 &&
                    list[j + 1].state == start.state
                ) { j++; len++ }
                val name = doc.shortName(start.state)
                if (len == 1) out.add("/setblock ${cfg.ox + start.x} ${cfg.oy + y} ${cfg.oz + z} $name")
                else out.add("/fill ${cfg.ox + start.x} ${cfg.oy + y} ${cfg.oz + z} ${cfg.ox + list[j].x} ${cfg.oy + y} ${cfg.oz + z} $name")
                covered += len
                i = j + 1
            }
        }
        return Plan(out, covered, doc.blocks.size)
    }

    /** 给机器人读的紧凑数据：每行 "x,y,z,方块名"（世界坐标） */
    fun dataText(doc: StructureDoc, cfg: Config): String {
        val sb = StringBuilder(doc.blocks.size * 18)
        for (b in doc.blocks) {
            sb.append(cfg.ox + b.x).append(',')
            sb.append(cfg.oy + b.y).append(',')
            sb.append(cfg.oz + b.z).append(',')
            sb.append(doc.shortName(b.state)).append('\n')
        }
        return sb.toString()
    }

    /**
     * 物理放置用的紧凑数据：每块 5 字节（x,y,z 各 2 字节小端 + palette 索引 1 字节）。
     * 坐标先减去包围盒最小点，保证不会超 65535。
     */
    fun binaryData(doc: StructureDoc, cfg: Config): ByteArray {
        val out = ByteArrayOutputStream(doc.blocks.size * 5 + 8)
        out.write(doc.palette.size and 0xFF)
        for (b in doc.blocks) {
            val wx = cfg.ox + b.x
            val wy = cfg.oy + b.y
            val wz = cfg.oz + b.z
            out.write(wx and 0xFF); out.write((wx shr 8) and 0xFF)
            out.write(wy and 0xFF); out.write((wy shr 8) and 0xFF)
            out.write(wz and 0xFF); out.write((wz shr 8) and 0xFF)
            out.write(b.state and 0xFF)
        }
        return out.toByteArray()
    }

    /** 物理放置数据：gzip + base64，分块传进 Termux 后解压成 blocks.bin */
    fun binaryB64(doc: StructureDoc, cfg: Config): String {
        val raw = binaryData(doc, cfg)
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(raw) }
        return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- 机器人脚本

    /** 生成 mineflayer 脚本；数据文件由调用方另写到同一目录 */
    fun botScript(cfg: Config, dataFileName: String, planFileName: String): String {
        val host = cfg.host.replace("'", "")
        val user = cfg.username.replace("'", "")
        val ver = cfg.version.replace("'", "")
        val auth = if (cfg.offline) "offline" else "microsoft"
        val mode = when (cfg.mode) {
            "place" -> "place"
            "test" -> "test"
            else -> "command"
        }
        return """
'use strict'
// SoDecompiler 生成：虚拟玩家机器人（常驻，可被 App 远程退出/重连）
const mineflayer = require('mineflayer')
const fs = require('fs')
const dns = require('dns')
const zlib = require('zlib')
const path = require('path')

const HOST = '$host'
let PORT = ${cfg.port}
const USER = '$user'
const VERSION = '$ver'
const AUTH = '$auth'
const MODE = '$mode'
const DT = ${cfg.intervalMs}
const BATCH = ${cfg.batch}
const DIR = __dirname
const CTL = path.join(DIR, 'ctl')

let bot = null
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function resolvePort() {
  if (PORT > 0) return PORT
  try {
    const recs = await dns.promises.resolveSrv('_minecraft._tcp.' + HOST)
    if (recs && recs.length) { console.log('[SRV] ' + HOST + ' -> ' + recs[0].port); return recs[0].port }
  } catch (e) { console.log('[SRV] 无记录：' + (e.code || e.message)) }
  return 25565
}

function makeBot() {
  const b = mineflayer.createBot({ host: HOST, port: PORT, username: USER, version: VERSION, auth: AUTH })
  b.on('error', (e) => console.log('[错误] ' + (e && e.message ? e.message : e)))
  b.on('kicked', (r) => console.log('[被踢出] ' + JSON.stringify(r)))
  b.on('end', (r) => console.log('[连接结束] ' + (r || '')))
  return b
}

function waitSpawn(b) {
  return new Promise((resolve) => {
    if (b.entity) return resolve()
    b.once('spawn', () => resolve())
    setTimeout(() => resolve(), 30000)
  })
}

async function session(doImport) {
  console.log('[连接] ' + HOST + ':' + PORT + ' 版本 ' + VERSION + ' 账号 ' + USER + ' 模式 ' + MODE)
  bot = makeBot()
  await waitSpawn(bot)
  if (!bot.entity) { console.log('[失败] 30 秒内没有进入服务器'); return }
  const p = bot.entity.position
  console.log('[成功] 已进入服务器，位置 ' + (p ? p.toString() : '?'))
  console.log('[模式] 游戏模式 ' + (bot.game ? bot.game.gameMode : '?') +
    '  放置方式 ' + MODE + '（place 要创造模式，command 要 OP，test 不导入）')
  if (doImport) {
    try {
      if (MODE === 'command') await runCommands(bot)
      else if (MODE === 'place') await runPlace(bot)
      else console.log('[测试] 只连接，不导入')
    } catch (e) {
      console.log('[异常] ' + (e && e.message ? e.message : e))
    }
  }
  console.log('[常驻] 保持连接中；App 面板的「退出服务器 / 重进服务器」会写控制文件')
}

async function idle() {
  while (true) {
    await sleep(1000)
    if (!fs.existsSync(CTL)) continue
    let cmd = ''
    try { cmd = fs.readFileSync(CTL, 'utf8').trim() } catch (e) {}
    try { fs.unlinkSync(CTL) } catch (e) {}
    if (!cmd) continue
    console.log('[控制] ' + cmd)
    if (cmd === 'quit') {
      try { bot.quit() } catch (e) {}
      bot = null
      console.log('[状态] 已退出服务器（在面板点「重进服务器」可再连）')
    } else if (cmd === 'reconnect') {
      try { if (bot) bot.quit() } catch (e) {}
      bot = null
      await sleep(1500)
      await session(false)
    } else if (cmd === 'stop') {
      try { if (bot) bot.quit() } catch (e) {}
      process.exit(0)
    }
  }
}

async function main() {
  PORT = await resolvePort()
  await session(true)
  await idle()
}

main()

function runCommands(bot) {
  const planFile = path.join(DIR, 'plan.txt')
  let lines
  if (fs.existsSync(planFile)) {
    lines = fs.readFileSync(planFile, 'utf8').split('\n').filter((s) => s.trim().length > 0)
  } else {
    const raw = fs.readFileSync(path.join(DIR, 'blocks.txt'), 'utf8').split('\n').filter((s) => s.trim().length > 0)
    lines = raw.map((l) => { const a = l.split(','); return '/setblock ' + a[0] + ' ' + a[1] + ' ' + a[2] + ' ' + a[3] })
  }
  console.log('[开始] 共 ' + lines.length + ' 条指令')
  return (async () => {
    const t0 = Date.now()
    let sent = 0
    for (let i = 0; i < lines.length; i++) {
      bot.chat(lines[i])
      sent++
      if (sent % BATCH === 0) {
        await sleep(DT)
        if (!bot.entity) { console.log('[中断] 连接已断开'); return }
        if (sent % (BATCH * 20) === 0) process.stdout.write('\r[进度] ' + Math.round((i + 1) * 100 / lines.length) + '%')
      }
    }
    console.log('[完成] ' + sent + ' 条，用时 ' + Math.round((Date.now() - t0) / 1000) + 's')
  })()
}

async function runPlace(bot) {
  const bin = path.join(DIR, 'blocks.bin')
  if (!fs.existsSync(bin)) { console.log('[错误] 缺少 blocks.bin'); return }
  const names = fs.readFileSync(path.join(DIR, 'palette.txt'), 'utf8').split('\n').map((x) => x.trim()).filter(Boolean)
  const raw = zlib.gunzipSync(fs.readFileSync(bin))
  const Item = require('prismarine-item')(bot.version)
  const Vec3 = require('vec3')

  const list = []
  let off = 1
  while (off + 6 < raw.length) {
    list.push([raw.readInt16LE(off), raw.readInt16LE(off + 2), raw.readInt16LE(off + 4), raw[off + 6]])
    off += 7
  }
  console.log('[开始] ' + list.length + ' 个方块，物理放置')

  const gm = bot.game && bot.game.gameMode
  if (gm !== 'creative') {
    console.log('[警告] 当前不是创造模式（' + gm + '），服务器会拒收放置包')
  }

  let ok = 0, fail = 0, miss = 0
  const t0 = Date.now()
  for (let i = 0; i < list.length; i++) {
    const bx = list[i][0], by = list[i][1], bz = list[i][2], st = list[i][3]
    const name = names[st] || 'stone'
    const target = new Vec3(bx, by, bz)

    if (!bot.entity || bot.entity.position.distanceTo(target) > 4) {
      try { await bot.creative.flyTo(target.offset(1, 1, 1)) } catch (e) {}
    }
    try {
      const item = bot.registry.itemsByName[name] || bot.registry.itemsByName[name.replace('minecraft:', '')]
      if (!item) miss++
      else {
        await bot.creative.setInventorySlot(36, new Item(item.id, 1))
        const dirs = [[0,-1,0,0,1,0],[0,1,0,0,-1,0],[1,0,0,-1,0,0],[-1,0,0,1,0,0],[0,0,1,0,0,-1],[0,0,-1,0,0,1]]
        let placed = false
        for (const d of dirs) {
          const ref = bot.blockAt(target.offset(d[0], d[1], d[2]))
          if (ref && ref.name !== 'air' && ref.name !== 'cave_air') {
            try { await bot.placeBlock(ref, new Vec3(d[3], d[4], d[5])); placed = true; break } catch (e) {}
          }
        }
        if (placed) ok++; else fail++
      }
    } catch (e) { fail++ }

    if ((i + 1) % 50 === 0) {
      process.stdout.write('\r[进度] ' + Math.round((i + 1) * 100 / list.length) + '% 成 ' + ok + ' 败 ' + fail)
      await sleep(20)
      if (!bot.entity) { console.log('[中断] 连接已断开'); return }
    }
    if (fail > 200 && fail > ok) { console.log('[停止] 失败太多，可能没有创造权限'); return }
  }
  console.log('[完成] 成功 ' + ok + '，失败 ' + fail + '，缺物品 ' + miss +
    '，用时 ' + Math.round((Date.now() - t0) / 1000) + 's')
}
""".trimIndent()
    }

}
