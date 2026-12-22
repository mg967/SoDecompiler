/**
 * Cloudflare Worker —— LLM 中转 / 动态 Token 签发
 *
 * 环境变量（在 Cloudflare 控制台 Settings → Variables 配置，用 Secret）：
 *   APP_SECRET   客户端与服务器共享的签名密钥（随机长串）
 *   LLM_API_KEY  真实的 LLM API Key（永远不下发到客户端）
 *   LLM_BASE_URL 上游地址，例如 https://api.openai.com/v1
 *   ALLOWED_MODELS 可选，逗号分隔的白名单
 *
 * 路由：
 *   POST /token  { deviceId, timestamp, sign } -> { token, expiresIn }
 *   POST /chat   Header: Authorization: Bearer <token>  body: OpenAI chat 请求体
 */

const TOKEN_TTL = 3600;            // 临时 Token 有效期（秒）
const MAX_PER_HOUR = 60;           // 单设备每小时请求上限
const tokens = new Map();          // token -> { deviceId, exp }
const hits = new Map();            // deviceId -> { windowStart, count }

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8' },
  });
}

async function hmacHex(secret, data) {
  const key = await crypto.subtle.importKey(
    'raw', new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']
  );
  const sig = await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(data));
  return [...new Uint8Array(sig)].map(b => b.toString(16).padStart(2, '0')).join('');
}

function randToken() {
  const bytes = new Uint8Array(24);
  crypto.getRandomValues(bytes);
  return [...bytes].map(b => b.toString(16).padStart(2, '0')).join('');
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === '/token') {
      if (request.method !== 'POST') return json({ error: 'method not allowed' }, 405);
      let body;
      try { body = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
      const { deviceId, timestamp, sign } = body || {};
      if (!deviceId || !timestamp || !sign) return json({ error: 'missing fields' }, 400);

      // 时间戳 5 分钟内有效，防重放
      const now = Date.now();
      if (Math.abs(now - Number(timestamp)) > 5 * 60 * 1000) {
        return json({ error: 'timestamp expired' }, 401);
      }
      const expect = await hmacHex(env.APP_SECRET, `${deviceId}:${timestamp}`);
      if (expect !== sign) return json({ error: 'bad signature' }, 401);

      const token = randToken();
      tokens.set(token, { deviceId, exp: now + TOKEN_TTL * 1000 });
      return json({ token, expiresIn: TOKEN_TTL });
    }

    if (url.pathname === '/chat') {
      if (request.method !== 'POST') return json({ error: 'method not allowed' }, 405);
      const auth = request.headers.get('Authorization') || '';
      const token = auth.replace(/^Bearer\s+/i, '');
      const rec = tokens.get(token);
      if (!rec || rec.exp < Date.now()) {
        tokens.delete(token);
        return json({ error: 'invalid or expired token' }, 401);
      }

      // 简单配额
      const now = Date.now();
      let h = hits.get(rec.deviceId);
      if (!h || now - h.windowStart > 3600_000) {
        h = { windowStart: now, count: 0 };
        hits.set(rec.deviceId, h);
      }
      if (++h.count > MAX_PER_HOUR) return json({ error: 'rate limit' }, 429);

      let payload;
      try { payload = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
      if (env.ALLOWED_MODELS) {
        const allow = env.ALLOWED_MODELS.split(',').map(s => s.trim());
        if (!allow.includes(payload.model)) return json({ error: 'model not allowed' }, 403);
      }

      const upstream = `${(env.LLM_BASE_URL || 'https://api.openai.com/v1').replace(/\/+$/, '')}/chat/completions`;
      const resp = await fetch(upstream, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Authorization': `Bearer ${env.LLM_API_KEY}`,   // 真实 Key 只在这里出现
        },
        body: JSON.stringify(payload),
      });
      const text = await resp.text();
      return new Response(text, {
        status: resp.status,
        headers: { 'Content-Type': 'application/json; charset=utf-8' },
      });
    }

    return json({ ok: true, ttl: TOKEN_TTL });
  },
};
