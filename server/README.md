# SoDecompiler AI 中转服务

目的：**真实 LLM Key 永远只存在服务端环境变量**，客户端只拿 1 小时临时 Token。

```
Android App ──① deviceId+timestamp+HMAC 签名──▶ 中转服务
中转服务 ──② 校验签名，下发 1 小时 Token──▶ App
App ──③ 带 Token 请求 /chat──▶ 中转服务 ──④ 用真实 Key 转发──▶ LLM API
```

## 方案 A：Cloudflare Workers（免费额度够用，最快）

1. 安装：`npm i -g wrangler && wrangler login`
2. 新建 `wrangler.toml`：

```toml
name = "sodecompiler-ai"
main = "cloudflare-worker.js"
compatibility_date = "2024-09-01"
```

3. 配置密钥（每项都会问值，不要写进代码）：

```bash
wrangler secret put APP_SECRET      # 随便生成 32 位以上随机串，客户端也要填同一个
wrangler secret put LLM_API_KEY     # 真实 Key，例如 sk-...
wrangler secret put LLM_BASE_URL    # https://api.openai.com/v1 或你的兼容接口
wrangler secret put ALLOWED_MODELS  # 可选：gpt-4o-mini,deepseek-chat
```

4. 部署：`wrangler deploy`，拿到 `https://sodecompiler-ai.xxx.workers.dev`

## 方案 B：Vercel（Node Serverless）

1. 把 `api/token.js`、`api/chat.js` 放到项目 `api/` 下
2. 环境变量（Vercel 项目 Settings → Environment Variables）：
   `APP_SECRET`、`LLM_API_KEY`、`LLM_BASE_URL`
3. `vercel deploy --prod`

> 注意：Serverless 是无状态的，Token 存在实例内存里，冷启动会丢；多实例时可能互不认识。
> 生产环境建议把 Token 写进 Redis / Upstash / KV（改 `tokens.set` 为 KV 写入即可）。

## 客户端（App 内设置页）

- 直连模式：填自己的 API Key + Base URL + 模型名
- 代理模式：填 Worker 地址 + 共享密钥（与服务端 APP_SECRET 一致）
  点「获取临时 Token」→ App 自动算 `HMAC_SHA256(secret, "deviceId:timestamp")` 并请求 `/token`
  之后请求走 `POST {代理地址}/chat`

## curl 自测

```bash
TS=$(date +%s000)
SIGN=$(printf "%s" "mydevice:$TS" | openssl dgst -sha256 -hmac "你的APP_SECRET" -hex | awk '{print $2}')
curl -s -X POST https://你的地址/token \
  -H 'Content-Type: application/json' \
  -d "{\"deviceId\":\"mydevice\",\"timestamp\":$TS,\"sign\":\"$SIGN\"}"
# => {"token":"...","expiresIn":3600}

curl -s -X POST https://你的地址/chat \
  -H "Authorization: Bearer 上一步的token" \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"hi"}]}'
```

## 安全边界

- HMAC 是对称的：共享密钥必须写进客户端，**理论上可被逆向提取**。要彻底解决，改用
  Android Keystore 生成 ECDSA 密钥对，把公钥上传服务端，服务端只验签、永不持有私钥。
- 代理只能保护“真实 LLM Key”不外泄；防白嫖还要靠设备黑名单、频率限制、日配额，
  以及可选接入 Play Integrity / 应用签名校验。
- 不要把 Token 写日志、导出文件或放进 URL query。
