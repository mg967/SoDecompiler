// Vercel Serverless：POST /api/chat   Header Bearer <token>
const TTL_HOURS = 3600;
const tokens = globalThis.__aiTokens || (globalThis.__aiTokens = new Map());
const hits = globalThis.__aiHits || (globalThis.__aiHits = new Map());

module.exports = async function handler(req, res) {
  if (req.method !== 'POST') return res.status(405).json({ error: 'method not allowed' });
  const token = (req.headers.authorization || '').replace(/^Bearer\s+/i, '');
  const rec = tokens.get(token);
  if (!rec || rec.exp < Date.now()) return res.status(401).json({ error: 'invalid or expired token' });

  const now = Date.now();
  let h = hits.get(rec.deviceId);
  if (!h || now - h.windowStart > 3600_000) { h = { windowStart: now, count: 0 }; hits.set(rec.deviceId, h); }
  if (++h.count > 60) return res.status(429).json({ error: 'rate limit' });

  const base = (process.env.LLM_BASE_URL || 'https://api.openai.com/v1').replace(/\/+$/, '');
  const r = await fetch(`${base}/chat/completions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${process.env.LLM_API_KEY}`,
    },
    body: JSON.stringify(req.body),
  });
  const text = await r.text();
  res.status(r.status).setHeader('Content-Type', 'application/json; charset=utf-8').send(text);
};
