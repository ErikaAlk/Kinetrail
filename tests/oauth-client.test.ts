import { createExecutionContext, waitOnExecutionContext } from 'cloudflare:test'
import { env } from 'cloudflare:workers'
import { describe, expect, it } from 'vitest'
import { CHATGPT_CLIENT_ID, REGISTER_PATH } from '../src/clients'
import { createWorker } from '../src/index'
import { b64url, encoder, randomToken } from '../src/util'
import { ORIGIN, testDeps } from './helpers'

// 合成 OIDC 证书：/authorize 只把浏览器重定向到 IdP，不会在测试里访问它。
const IDP = 'https://idp.synthetic.test'
const authEnv = {
  ...env,
  ACCESS_OIDC_ISSUER: IDP,
  ACCESS_OIDC_AUTHORIZATION_ENDPOINT: `${IDP}/authorize`,
  ACCESS_OIDC_TOKEN_ENDPOINT: `${IDP}/token`,
  ACCESS_OIDC_JWKS_URL: `${IDP}/jwks`,
  ACCESS_CLIENT_ID: 'access-client',
  ACCESS_CLIENT_SECRET: 'synthetic-access-client-secret', // SYNTHETIC-SECRET
  OWNER_OIDC_SUB: 'owner-subject',
} as Env

const CHATGPT_REDIRECT_URI = 'https://chatgpt.com/connector_platform_oauth_redirect'

const worker = createWorker(testDeps())

let ipCounter = 0
const ip = () => `198.51.100.${++ipCounter}`

async function call(request: Request): Promise<Response> {
  const ctx = createExecutionContext()
  const response = await worker.fetch(request, authEnv, ctx)
  await waitOnExecutionContext(ctx)
  return response
}

async function authorize(clientId: string, redirectUri: string) {
  const verifier = randomToken()
  const challenge = b64url(new Uint8Array(await crypto.subtle.digest('SHA-256', encoder.encode(verifier))))
  const params = new URLSearchParams({
    client_id: clientId,
    redirect_uri: redirectUri,
    response_type: 'code',
    scope: 'body:read workout:read',
    state: 'client-state',
    code_challenge: challenge,
    code_challenge_method: 'S256',
    resource: `${ORIGIN}/mcp`,
  })
  return call(new Request(`${ORIGIN}/authorize?${params}`, { headers: { 'cf-connecting-ip': ip() } }))
}

const register = (redirectUris: string[]) =>
  call(
    new Request(`${ORIGIN}${REGISTER_PATH}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'cf-connecting-ip': ip() },
      body: JSON.stringify({
        client_name: 'ChatGPT',
        redirect_uris: redirectUris,
        token_endpoint_auth_method: 'none',
        grant_types: ['authorization_code', 'refresh_token'],
        response_types: ['code'],
      }),
    }),
  )

describe('ChatGPT 客户端身份', () => {
  it('用元数据文档 URL 作为 client_id 时不需要抓取 chatgpt.com', async () => {
    const response = await authorize(CHATGPT_CLIENT_ID, CHATGPT_REDIRECT_URI)
    expect(response.status).toBe(302)
    expect(response.headers.get('location')?.startsWith(`${IDP}/authorize?`)).toBe(true)
  })

  it('静态登记更新回调地址时保留首次登记时间，旧地址失效', async () => {
    const key = `client:${CHATGPT_CLIENT_ID}`
    const oldUri = 'https://chatgpt.com/old-callback'
    await env.OAUTH_KV.put(
      key,
      JSON.stringify({ clientId: CHATGPT_CLIENT_ID, redirectUris: [oldUri], registrationDate: 123 }),
    )
    expect((await authorize(CHATGPT_CLIENT_ID, CHATGPT_REDIRECT_URI)).status).toBe(302)
    expect((await authorize(CHATGPT_CLIENT_ID, oldUri)).status).toBe(400)
    expect(await env.OAUTH_KV.get(key, 'json')).toMatchObject({
      registrationDate: 123,
      redirectUris: [CHATGPT_REDIRECT_URI],
    })
  })

  it('发现文档声明支持动态注册并关闭 CIMD', async () => {
    const metadata = await (await call(new Request(`${ORIGIN}/.well-known/oauth-authorization-server`))).json<
      Record<string, unknown>
    >()
    expect(metadata.registration_endpoint).toBe(`${ORIGIN}${REGISTER_PATH}`)
    expect(metadata.client_id_metadata_document_supported).toBe(false)
  })
})

describe('动态注册准入', () => {
  it('只接受 ChatGPT 域名的 https 回调，注册后可直接授权', async () => {
    const created = await register([CHATGPT_REDIRECT_URI])
    expect(created.status).toBe(201)
    const { client_id } = await created.json<{ client_id: string }>()
    expect(client_id).toBeTruthy()

    const response = await authorize(client_id, CHATGPT_REDIRECT_URI)
    expect(response.status).toBe(302)
    expect(response.headers.get('location')?.startsWith(`${IDP}/authorize?`)).toBe(true)
  })

  it('拒绝非信任域名的回调，且不写进 KV', async () => {
    const before = await env.OAUTH_KV.list({ prefix: 'client:' })
    const rejected = await register(['https://evil.test/callback'])
    expect(rejected.status).toBe(400)
    expect(await rejected.text()).toContain('invalid_redirect_uri')
    const after = await env.OAUTH_KV.list({ prefix: 'client:' })
    expect(after.keys.length).toBe(before.keys.length)
  })

  it('拒绝非 https 回调', async () => {
    const rejected = await register(['http://chatgpt.com/connector_platform_oauth_redirect'])
    expect(rejected.status).toBe(400)
  })
})
