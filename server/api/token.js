// Vercel Serverless：POST /api/token  { deviceId, timestamp, sign } -> { token, expiresIn }
const crypto = require('node:crypto');

const TTL = 3600;
const tokens = globalThis.__aiTokens || (globalThis.__aiTokens = new Map());

module.exports = function handler(req, res) {
  if (req.method !== 'POST') return res.status(405).json({ error: 'method not allowed' });
  const { deviceId, timestamp, sign } = req.body || {};
  if (!deviceId || !timestamp || !sign) return res.status(400).json({ error: 'missing fields' });
  if (Math.abs(Date.now() - Number(timestamp)) > 5 * 60 * 1000) {
    return res.status(401).json({ error: 'timestamp expired' });
  }
  const expect = crypto
    .createHmac('sha256', process.env.APP_SECRET)
    .update(`${deviceId}:${timestamp}`)
    .digest('hex');
  if (expect !== sign) return res.status(401).json({ error: 'bad signature' });

  const token = crypto.randomBytes(24).toString('hex');
  tokens.set(token, { deviceId, exp: Date.now() + TTL * 1000 });
  return res.status(200).json({ token, expiresIn: TTL });
};
