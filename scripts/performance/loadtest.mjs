import { performance } from 'node:perf_hooks'
import { randomUUID } from 'node:crypto'
import { setTimeout as sleep } from 'node:timers/promises'
import assert from 'node:assert/strict'

export const now = () => performance.now()
export const source = 'print(sum(map(int,input().split())))'

export function stats(samples) {
  const sorted = [...samples].sort((a, b) => a - b)
  const pct = p => +sorted[Math.ceil(p * sorted.length) - 1].toFixed(2)
  return { n: samples.length, p50: pct(.50), p95: pct(.95), p99: pct(.99) }
}

export function api(port, token) {
  return async (path, body, method = body ? 'POST' : 'GET', key) => {
    const res = await fetch('http://127.0.0.1:' + port + '/api' + path, {
      method, signal: AbortSignal.timeout(15000), redirect: 'error',
      headers: {
        ...(token && { Authorization: 'Bearer ' + token }),
        ...(key && { 'Idempotency-Key': key }),
        'Content-Type': 'application/json'
      },
      body: body && JSON.stringify(body)
    })
    const text = await res.text()
    if (!res.ok) throw Error(path + ' ' + res.status + ' ' + text.slice(0, 250))
    return text && JSON.parse(text)
  }
}

export async function waitFor(fn, timeout = 30000, step = 50) {
  const deadline = now() + timeout
  while (now() < deadline) {
    const value = await fn()
    if (value) return value
    await sleep(step)
  }
  throw Error('timeout: ' + String(fn).slice(0, 135))
}

export async function readLoad(client, workers = 8, rounds = 100) {
  const list = () => client('/problems')
  const rows = (await list()).length
  for (let i = 0; i < 30; i++) await list()
  const samples = []
  const start = now()
  await Promise.all(Array.from({ length: workers }, async () => {
    for (let i = 0; i < rounds; i++) {
      const t = now()
      assert.equal((await list()).length, rows)
      samples.push(now() - t)
    }
  }))
  const seconds = (now() - start) / 1000
  console.log({ rows, workers, seconds, qps: Math.round(samples.length / seconds), readMs: stats(samples) })
}

export async function submitLoad(clients, problemId, rounds = 8) {
  const post = [], e2e = [], ids = [], queue = [], busy = new Map()
  const start = now()
  await Promise.all(clients.map(async client => {
    for (let i = 0; i < rounds; i++) {
      const t = now()
      const { id } = await client('/submissions', {
        problemId, language: 'python', sourceCode: source
      }, 'POST', randomUUID())
      post.push(now() - t)
      ids.push(id)
      let active
      const accepted = now()
      const result = await waitFor(async () => {
        const { row } = await client('/submissions/' + id)
        if (!active && row.status === 'RUNNING') {
          active = now()
          queue.push(active - accepted)
        }
        return row.status === 'DONE' && row
      })
      if (active) busy.set(id, now() - active)
      assert.equal(result.verdict, 'AC')
      e2e.push(now() - t)
    }
  }))
  const seconds = (now() - start) / 1000
  assert.equal(new Set(ids).size, ids.length)
  console.log({ clients: clients.length, seconds, perSecond: +(ids.length / seconds).toFixed(2),
    queueObservedMs: queue.length && stats(queue), postMs: stats(post), endToEndMs: stats(e2e) })
  return { ids, busy, seconds }
}
