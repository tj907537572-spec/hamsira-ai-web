export default async function handler(req, res) {
  if (req.method !== 'POST') {
    return res.status(405).json({ error: 'Method not allowed' });
  }

  try {
    const apiKey = process.env.GEMINI_API_KEY;
    if (!apiKey) {
      return res.status(500).json({ error: 'GEMINI_API_KEY is not configured on Vercel' });
    }

    const { prompt, contents, systemInstruction } = req.body || {};
    const body = contents
      ? { contents, ...(systemInstruction ? { systemInstruction } : {}) }
      : { contents: [{ role: 'user', parts: [{ text: String(prompt || '') }] }] };

    const models = [
      process.env.GEMINI_MODEL || 'gemini-flash-latest',
      'gemini-3.5-flash-lite',
    ];

    let status = 503;
    let data = { error: 'Model unavailable' };

    for (const model of models) {
      const response = await fetch(
        `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${apiKey}`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(body),
        }
      );
      status = response.status;
      data = await response.json();
      if (response.ok) break;
      console.error('Gemini error', model, status, JSON.stringify(data));
      if (status !== 503 && status !== 429) break;
    }

    return res.status(status).json(data);
  } catch (err) {
    console.error('Proxy error', err);
    return res.status(500).json({ error: err.message || 'Proxy error' });
  }
}
