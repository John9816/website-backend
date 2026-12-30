'use strict'
// LX Music user-api script host worker.
// Protocol: stdin/stdout JSON lines.
//   in : {id, action:'load', script} | {id, action:'musicUrl', source, type, musicInfo} | {id, action:'ping'}
//   out: {id, ok:true, data} | {id, ok:false, error}
// The user script runs in a vm context with only the lx preload API exposed:
// no require/process/fs. Network goes through lx.request -> host fetch with
// timeout, size cap and private-host SSRF guard.
const vm = require('node:vm')
const crypto = require('node:crypto')
const readline = require('node:readline')
const dns = require('node:dns').promises
const net = require('node:net')

const MAX_BODY = 2 * 1024 * 1024
const KEY = crypto.randomBytes(16).toString('hex')

let ctx = null
let initInfo = null
let pendingMusic = new Map() // requestKey -> {resolve, reject, timer}
let reqSeq = 0
const timers = new Map()

function send(obj) { process.stdout.write(JSON.stringify(obj) + '\n') }
function log(...a) { process.stderr.write('[lx-worker] ' + a.join(' ') + '\n') }

function isPrivateIp(ip) {
  if (net.isIPv4(ip)) {
    const p = ip.split('.').map(Number)
    return p[0] === 10 || p[0] === 127 || p[0] === 0 || p[0] >= 224
      || (p[0] === 169 && p[1] === 254)
      || (p[0] === 172 && p[1] >= 16 && p[1] <= 31)
      || (p[0] === 192 && p[1] === 168)
      || (p[0] === 100 && p[1] >= 64 && p[1] <= 127)
  }
  const s = ip.toLowerCase()
  return s === '::1' || s.startsWith('fe80:') || s.startsWith('fc') || s.startsWith('fd') || s.startsWith('::ffff:127.') || s.startsWith('::ffff:10.') || s.startsWith('::ffff:192.168.')
}

async function assertPublicUrl(urlStr) {
  const u = new URL(urlStr)
  if (u.protocol !== 'http:' && u.protocol !== 'https:') throw new Error('unsupported protocol')
  const host = u.hostname.toLowerCase()
  if (host === 'localhost' || host.endsWith('.local') || host.endsWith('.internal')) throw new Error('blocked host')
  if (net.isIP(host)) { if (isPrivateIp(host)) throw new Error('blocked ip'); return u }
  const addrs = await dns.lookup(host, { all: true })
  if (!addrs.length || addrs.some(a => isPrivateIp(a.address))) throw new Error('blocked resolved ip')
  return u
}

async function hostFetch(url, options = {}) {
  const u = await assertPublicUrl(url)
  const method = (options.method || 'get').toUpperCase()
  const headers = Object.assign({}, options.headers || {})
  let body
  if (options.body != null) {
    body = typeof options.body === 'string' ? options.body : JSON.stringify(options.body)
    if (typeof options.body !== 'string' && !Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) headers['Content-Type'] = 'application/json'
  } else if (options.form != null) {
    body = new URLSearchParams(options.form).toString()
    if (!Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded'
  } else if (options.formData != null) {
    const fd = new FormData()
    for (const [k, v] of Object.entries(options.formData)) fd.append(k, String(v))
    body = fd
  }
  const timeout = Math.min(Math.max(options.timeout || 15000, 1000), 30000)
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), timeout)
  try {
    const resp = await fetch(u, { method, headers, body: method === 'GET' || method === 'HEAD' ? undefined : body, signal: ctrl.signal, redirect: 'follow' })
    const buf = Buffer.from(await resp.arrayBuffer())
    if (buf.length > MAX_BODY) throw new Error('response too large')
    let respBody
    if (options.binary) {
      respBody = buf.toString('base64')
    } else {
      const text = buf.toString('utf8')
      try { respBody = JSON.parse(text) } catch { respBody = text }
    }
    const respHeaders = {}
    resp.headers.forEach((v, k) => { respHeaders[k] = v })
    return { statusCode: resp.status, statusMessage: resp.statusText, headers: respHeaders, body: respBody }
  } finally { clearTimeout(timer) }
}

function callJs(action, data) {
  if (!ctx || typeof ctx.__lx_native__ !== 'function') throw new Error('script not loaded')
  return ctx.__lx_native__(KEY, action, data == null ? null : JSON.stringify(data))
}

function nativeCall(key, action, dataJson) {
  if (key !== KEY) return
  let data
  try { data = JSON.parse(dataJson) } catch { return }
  switch (action) {
    case 'init':
      initInfo = data
      break
    case 'showUpdateAlert':
      log('updateAlert:', String(data.log || '').slice(0, 200))
      break
    case 'request': {
      const { requestKey, url, options } = data
      hostFetch(url, options || {})
        .then(response => { try { callJs('response', { requestKey, error: null, response }) } catch (e) { log('response cb err', e.message) } })
        .catch(err => { try { callJs('response', { requestKey, error: String(err && err.message || err), response: null }) } catch {} })
      break
    }
    case 'cancelRequest':
      break
    case 'response': {
      const pending = pendingMusic.get(data.requestKey)
      if (!pending) break
      pendingMusic.delete(data.requestKey)
      clearTimeout(pending.timer)
      if (data.status) pending.resolve(data.result)
      else pending.reject(new Error(data.errorMessage || 'script request failed'))
      break
    }
  }
}

const nativeUtils = {
  __lx_native_call__set_timeout(id, ms) {
    const t = setTimeout(() => { timers.delete(id); try { callJs('__set_timeout__', id) } catch (e) { log('timeout cb err', e.message) } }, Math.min(Math.max(ms || 0, 0), 60000))
    timers.set(id, t)
  },
  __lx_native_call__utils_str2b64(str) { return Buffer.from(String(str), 'utf8').toString('base64') },
  __lx_native_call__utils_b642buf(b64) { return JSON.stringify(Array.from(Buffer.from(String(b64), 'base64'))) },
  __lx_native_call__utils_str2md5(str) {
    let s = String(str)
    try { s = decodeURIComponent(s) } catch {}
    return crypto.createHash('md5').update(s, 'utf8').digest('hex')
  },
  __lx_native_call__utils_aes_encrypt(dataB64, keyB64, ivB64, mode) {
    const data = Buffer.from(String(dataB64), 'base64')
    const key = Buffer.from(String(keyB64), 'base64')
    let cipher
    if (String(mode).includes('CBC')) {
      cipher = crypto.createCipheriv('aes-128-cbc', key, Buffer.from(String(ivB64), 'base64'))
    } else {
      cipher = crypto.createCipheriv('aes-128-ecb', key, null)
      cipher.setAutoPadding(false)
    }
    return Buffer.concat([cipher.update(data), cipher.final()]).toString('base64')
  },
  __lx_native_call__utils_rsa_encrypt(dataB64, keyBody, padding) {
    const pem = '-----BEGIN PUBLIC KEY-----\n' + String(keyBody).replace(/\s+/g, '') + '\n-----END PUBLIC KEY-----'
    const data = Buffer.from(String(dataB64), 'base64')
    const out = crypto.publicEncrypt({ key: pem, padding: crypto.constants.RSA_NO_PADDING }, data)
    return out.toString('base64')
  },
}

function loadScript(script, preload) {
  for (const t of timers.values()) clearTimeout(t)
  timers.clear()
  pendingMusic.clear()
  initInfo = null
  const sandbox = Object.assign(Object.create(null), nativeUtils, {
    __lx_native_call__: nativeCall,
    console: { log: (...a) => log('[script]', ...a.map(String)), error: (...a) => log('[script-err]', ...a.map(String)), warn: (...a) => log('[script]', ...a.map(String)) },
  })
  ctx = vm.createContext(sandbox, { codeGeneration: { strings: false, wasm: false } })
  vm.runInContext(preload, ctx, { timeout: 5000, filename: 'user-api-preload.js' })
  if (typeof ctx.lx_setup !== 'function') throw new Error('preload lx_setup missing')
  // Parse @name etc. from script header comment
  const meta = {}
  for (const m of script.matchAll(/@(name|description|version|author|homepage)\s+(.+)/g)) meta[m[1]] = m[2].trim()
  ctx.lx_setup(KEY, 'lx-script', meta.name || 'lx-script', meta.description || '', meta.version || '', meta.author || '', meta.homepage || '', script)
  vm.runInContext(script, ctx, { timeout: 10000, filename: 'lx-source.js' })
  if (!initInfo) throw new Error('script did not send inited')
  if (!initInfo.status) throw new Error('script init failed: ' + (initInfo.errorMessage || 'unknown'))
  return initInfo.info
}

function musicUrl(source, type, musicInfo, timeoutMs) {
  return new Promise((resolve, reject) => {
    const requestKey = 'm' + (++reqSeq)
    const timer = setTimeout(() => { pendingMusic.delete(requestKey); reject(new Error('script musicUrl timeout')) }, timeoutMs || 20000)
    pendingMusic.set(requestKey, { resolve, reject, timer })
    try {
      callJs('request', { requestKey, data: { source, action: 'musicUrl', info: { type, musicInfo } } })
    } catch (e) {
      pendingMusic.delete(requestKey)
      clearTimeout(timer)
      reject(e)
    }
  })
}

const rl = readline.createInterface({ input: process.stdin })
rl.on('line', async line => {
  if (!line.trim()) return
  let msg
  try { msg = JSON.parse(line) } catch { return }
  try {
    let data
    if (msg.action === 'ping') data = { alive: true, inited: !!initInfo }
    else if (msg.action === 'load') data = loadScript(msg.script, msg.preload)
    else if (msg.action === 'musicUrl') data = await musicUrl(msg.source, msg.type, msg.musicInfo, msg.timeoutMs)
    else throw new Error('unknown action ' + msg.action)
    send({ id: msg.id, ok: true, data })
  } catch (e) {
    send({ id: msg.id, ok: false, error: String(e && e.message || e) })
  }
})
rl.on('close', () => process.exit(0))
