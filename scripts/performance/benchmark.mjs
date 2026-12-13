import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { mkdirSync, openSync, closeSync } from 'node:fs'
import { resolve } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { api, now, readLoad, source, submitLoad, waitFor } from './loadtest.mjs'

const dbPort = Number(process.env.JX_IT_PORT)
const password = process.env.JX_BENCH_PASS
const schema = process.env.JX_BENCH_DB || 'jx_bench'
assert(/^jx_bench(_[a-z0-9]+)?$/.test(schema))
assert(Number.isInteger(dbPort) && dbPort > 1024 && dbPort !== 3306 && password)
const dir = resolve('tmp', 'bench-' + randomUUID())
mkdirSync(dir, { recursive: true })
console.log(dir)
const jar = resolve('backend/target/judgex-backend-1.0.0.jar')
const children = new Set()
const studentPass = process.env.JX_STUDENT_PASS || randomUUID()
const adminPass = process.env.JX_ADMIN_PASS || randomUUID()
const jwt = randomUUID() + randomUUID()
const prefix = randomUUID() + ':'
const redisPort = 36393

function sql(query) {
  return execFileSync('mysql', ['--no-defaults', '-h', '127.0.0.1', '-P', String(dbPort),
    '-u', 'lab', '-NB', schema, '-e', query], {
    windowsHide: true, encoding: 'utf8', env: { ...process.env, MYSQL_PWD: password }
  }).trim()
}

function start(name, cmd, args, env = {}) {
  const fd = openSync(resolve(dir, name + '.log'), 'a')
  const proc = spawn(cmd, args, { cwd: dir, windowsHide: true,
    stdio: ['ignore', fd, fd], env: { ...process.env, ...env } })
  closeSync(fd)
  children.add(proc)
  proc.once('exit', () => children.delete(proc))
  return proc
}

function startRedis() {
  return start('redis', 'redis-server', ['--bind', '127.0.0.1', '--port', String(redisPort),
    '--appendonly', 'no', '--dbfilename', 'bench.rdb'])
}

async function node(port, worker, cache = true) {
  const id = 'bench-' + port
  const proc = start(id, 'java', ['-Xmx320m', '-jar', jar, '--judgex.worker.lease-seconds=6',
    '--judgex.worker.heartbeat-interval-ms=1000', '--judgex.worker.safety-sweep-ms=1000',
    '--judgex.redis.key-prefix=' + prefix, '--server.address=127.0.0.1'], {
    JUDGEX_DB_URL: 'jdbc:mysql://127.0.0.1:' + dbPort + '/' + schema + '?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai',
    JUDGEX_DB_USER: 'lab', JUDGEX_DB_PASSWORD: password, JUDGEX_JWT_SECRET: jwt,
    JUDGEX_ADMIN_PASSWORD: adminPass, JUDGEX_STUDENT_PASSWORD: studentPass,
    JUDGEX_WORKER_ID: id, JUDGEX_PORT: String(port), JUDGEX_WORKER_ENABLED: String(worker),
    JUDGEX_WORKER_CONCURRENCY: '1', JUDGEX_IDLE_POLL_MS: '200', JUDGEX_SUBMIT_RATE: '200',
    JUDGEX_SANDBOX: 'local', JUDGEX_WORK_DIR: resolve(dir, id), JUDGEX_MQ_ENABLED: 'false',
    JUDGEX_REDIS_PORT: String(redisPort), JUDGEX_REDIS_HOST: '127.0.0.1', JUDGEX_REDIS_ENABLED: String(cache)
  })
  await waitFor(async () => {
    assert(children.has(proc), 'see ' + id + '.log')
    const health = await api(port)('/health').catch(() => null)
    return health?.worker === id && health.redis === (cache ? 'UP' : 'DISABLED')
  }, 90000, 500)
  console.log('ready', id, { worker, cache })
  return proc
}

const port = 19361
const login = async username => (await api(port)('/auth/login', {
  username, password: username === 'admin' ? adminPass : studentPass
})).token

async function stream(id, token, firstOnly = false) {
  const res = await fetch('http://127.0.0.1:' + port + '/api/submissions/' + id + '/events', {
    headers: { Authorization: 'Bearer ' + token }, signal: AbortSignal.timeout(90000)
  })
  assert.equal(res.status, 200)
  const events = []
  let buffer = ''
  for await (const chunk of res.body.pipeThrough(new TextDecoderStream())) {
    buffer += chunk
    const frames = buffer.split(/\r?\n\r?\n/)
    buffer = frames.pop()
    for (const frame of frames) {
      const type = frame.match(/^event:\s*(.*)$/m)?.[1]
      const payload = JSON.parse(frame.match(/^data:\s*(.*)$/m)[1])
      events.push(type)
      if (firstOnly) return payload.submission
      if (type === 'submission:done' || payload.submission?.row.status === 'DONE') {
        const row = payload.payload?.row ?? payload.submission.row
        assert.equal(row.verdict, 'AC')
        return events
      }
    }
  }
  throw Error('SSE ended before verdict')
}

async function main() {
  assert.equal(sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()"), '0',
    'use an empty disposable jx_bench schema')
  let redis = startRedis()
  await sleep(800)
  assert(children.has(redis), 'test Redis port unavailable')
  await node(port, false)
  await sleep(1200)
  const tokens = await Promise.all(['admin', 'student', 'chen'].map(login))
  const clients = tokens.map(t => api(port, t))
  const [admin, student] = clients
  const problem = { slug: 'bench-ab', title: 'Original', statement: 'Sum', difficulty: 'EASY',
    tags: '', published: true, timeLimitMs: 3000, memoryLimitMb: 256, judgeMode: 'STDIN' }
  const { summary: { id: problemId } } = await admin('/admin/problems', problem)
  const path = '/admin/problems/' + problemId
  const cases = Array.from({ length: 4 }, (_, i) => ({
    ordinal: i + 1, input: i + ' 1', expectedOutput: String(i + 1), points: 25, hidden: i > 0
  }))
  await admin(path + '/cases', cases, 'PUT')
  const submit = (code = source, key = randomUUID()) =>
    student('/submissions', { problemId, language: 'python', sourceCode: code }, 'POST', key)
  const key = randomUUID()
  const replays = await Promise.all(Array.from({ length: 8 }, () => submit(source, key)))
  const { id } = replays[0]
  assert(replays.every(row => row.id === id))
  await admin(path, { ...problem, title: 'Edited', timeLimitMs: 1500 }, 'PUT')
  await admin(path + '/cases', [{ ...cases[0], expectedOutput: 'incorrect' }], 'PUT')
  assert.equal((await stream(id, tokens[1], true)).row.status, 'QUEUED')
  const live = stream(id, tokens[1])
  live.catch(() => {})
  const [b, uncached] = await Promise.all([node(19362, true), node(19363, false, false)])
  const events = await live
  console.log('replays, disconnect, cross-node and version', id, events)
  assert.equal(events.filter(e => e === 'case').length, 4)
  assert.equal(events.filter(e => e === 'submission:done').length, 1)
  const history = await stream(id, tokens[1], true)
  assert.equal(history.row.problemTitle, 'Original')
  assert.equal(history.cases.length, 4)
  assert(history.cases.slice(1).every(c => !c.stdout))
  await admin(path + '/cases', cases, 'PUT')
  await sleep(6100)
  console.log('Redis enabled')
  await readLoad(student)
  console.log('Redis disabled')
  await readLoad(api(19363, tokens[1]))
  uncached.kill()
  async function measure(slots) {
    console.log('slots', slots)
    const { ids, busy, seconds } = await submitLoad(clients, problemId)
    const rows = sql('SELECT submission_id,worker_id,attempts,status FROM judge_tasks WHERE submission_id IN (' + ids.join(',') + ')')
    const loads = {}
    for (const line of rows.split('\n')) {
      const [sid, worker, attempts, state] = line.trim().split('\t')
      assert.equal(state, 'DONE')
      assert.equal(attempts, '1')
      loads[worker] = (loads[worker] || 0) + busy.get(Number(sid)) / (seconds * 1000)
    }
    assert.equal(busy.size, ids.length)
    assert.equal(Object.keys(loads).length, slots)
    console.log('observed busy fractions', loads)
  }
  await measure(1)
  redis.kill()
  await sleep(700)
  const offline = await submit()
  console.log('Redis offline', await stream(offline.id, tokens[1]))
  redis = startRedis()
  await waitFor(async () => (await api(port)('/health')).redis === 'UP')
  const c = await node(19364, true)
  await measure(2)
  const slow = await submit('import time; time.sleep(0.55)\n' + source)
  const owner = await waitFor(() => sql("SELECT worker_id FROM judge_tasks t JOIN submissions s ON s.id=t.submission_id WHERE s.status='RUNNING' AND s.id=" + slow.id))
  const current = owner === 'bench-19362' ? b : c
  const watch = stream(slow.id, tokens[1])
  watch.catch(() => {})
  await waitFor(async () => (await student('/submissions/' + slow.id)).cases.length > 0)
  console.log('stopping after first persisted case')
  const t = now()
  current.kill()
  const takeover = await waitFor(() => sql("SELECT worker_id FROM judge_tasks WHERE attempts=2 AND submission_id=" + slow.id), 20000, 100)
  const ms = now() - t
  assert.notEqual(takeover, owner)
  const final = await watch
  assert(final.includes('status'))
  assert.equal(final.slice(final.lastIndexOf('status')).filter(e => e === 'case').length, 4)
  console.log('failover', { owner, takeover, claimMs: ms, doneMs: now() - t, final })
  assert.equal(sql('SELECT COUNT(*) FROM test_results WHERE submission_id=' + slow.id), '4')
  assert.equal(sql('SELECT COUNT(*) FROM judge_tasks t JOIN submissions s ON s.id=t.submission_id WHERE t.status<>"DONE" OR s.status<>"DONE"'), '0')
  const totals = sql('SELECT submissions,accepted FROM problem_stats WHERE problem_id=' + problemId)
  assert.equal(totals, '51\t51')
  console.log('submissions, accepted', totals)
}

try {
  await main()
} finally {
  for (const proc of children) proc.kill()
}
