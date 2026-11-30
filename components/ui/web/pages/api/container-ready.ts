import type { NextApiRequest, NextApiResponse } from 'next';

/**
 * Readiness probe for a freshly created compute container.
 *
 * An iframe does not expose the HTTP status of its document, so the page cannot tell that
 * the notebooks proxy is returning 502 while the container is still starting. A direct
 * browser fetch would also hit CORS in local dev. This route performs the request
 * server-side and reports whether the container is past the 502/503/504 startup phase.
 */
export default async function handler(req: NextApiRequest, res: NextApiResponse) {
  if (req.method !== 'POST') {
    res.setHeader('Allow', 'POST');
    return res.status(405).json({ ready: false });
  }

  const { id, token } = req.body ?? {};
  const base = process.env.NEXT_PUBLIC_NOTEBOOKS_URL;
  if (!base || typeof id !== 'string' || typeof token !== 'string') {
    return res.status(400).json({ ready: false });
  }

  try {
    const url = new URL(`${base}/go`);
    url.searchParams.append('id', id);
    url.searchParams.append('token', token);

    const response = await fetch(url.toString(), {
      redirect: 'manual',
      signal: AbortSignal.timeout(10_000)
    });
    // 502/503/504 mean the proxy cannot reach the container yet. Any other status
    // (including a real 500) is final, so let the iframe show it.
    return res.status(200).json({ ready: ![502, 503, 504].includes(response.status) });
  }
  catch {
    return res.status(200).json({ ready: false });
  }
}
