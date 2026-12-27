// OAuth 客户端身份：ChatGPT 用公开元数据文档的 URL 作为 client_id（CIMD）。
// 抓取该文档要求 Worker 访问 chatgpt.com，而 Cloudflare 运行时会强制给子请求加 Cf-Worker 头，
// chatgpt.com 据此直接拒绝（HTTP 403，页面提示 Unable to load site），CIMD 解析必然失败，
// /authorize 只能回“客户端或回调地址无效”。因此关闭 CIMD：按 Provider 的 KV 形状静态登记
// ChatGPT 客户端，同时开放受限的动态注册端点，让 ChatGPT 在发现 CIMD 不受支持后自己注册。

import type {
  ClientRegistrationCallbackOptions,
  ClientRegistrationCallbackResult,
} from '@cloudflare/workers-oauth-provider'
import { canonicalStringify } from './util'

export const CHATGPT_CLIENT_ID = 'https://chatgpt.com/oauth/client.json'
export const REGISTER_PATH = '/oauth/register'

const CHATGPT_REDIRECT_URI = 'https://chatgpt.com/connector_platform_oauth_redirect'

// 动态注册端点是公开的，回调地址是授权码唯一能去的出口；只信任 ChatGPT 连接器的域名。
const TRUSTED_REDIRECT_HOSTS = ['chatgpt.com']

// 字段与 @cloudflare/workers-oauth-provider 0.10.3 的存储形状一致（camelCase）。
// 升级 Provider 后必须重新核对 getClient 的读取格式与 createClient 的写入格式。
const CHATGPT_CLIENT_RECORD = {
  clientId: CHATGPT_CLIENT_ID,
  redirectUris: [CHATGPT_REDIRECT_URI],
  clientName: 'ChatGPT',
  grantTypes: ['authorization_code', 'refresh_token'],
  responseTypes: ['code'],
  tokenEndpointAuthMethod: 'none',
  authMethodExplicit: true,
}

/** 只同步静态客户端，配置一致时跳过写入。 */
export async function ensureStaticClients(kv: KVNamespace, nowMs: number): Promise<void> {
  const key = `client:${CHATGPT_CLIENT_ID}`
  const stored = await kv.get<{ registrationDate?: number }>(key, 'json')
  const registrationDate = stored?.registrationDate
  const record = {
    ...CHATGPT_CLIENT_RECORD,
    registrationDate: Number.isSafeInteger(registrationDate) ? registrationDate : Math.floor(nowMs / 1000),
  }
  if (canonicalStringify(stored) !== canonicalStringify(record)) await kv.put(key, JSON.stringify(record))
}

function trustedRedirectUri(uri: string): boolean {
  let parsed: URL
  try {
    parsed = new URL(uri)
  } catch {
    return false
  }
  if (parsed.protocol !== 'https:') return false
  return TRUSTED_REDIRECT_HOSTS.some(
    (host) => parsed.hostname === host || parsed.hostname.endsWith(`.${host}`),
  )
}

/** 动态注册（RFC 7591）的准入规则：只要一条回调地址不在受限域名内就整条拒绝。 */
export function registrationPolicy({
  clientMetadata,
}: ClientRegistrationCallbackOptions): ClientRegistrationCallbackResult | undefined {
  const redirectUris = clientMetadata.redirect_uris
  if (!Array.isArray(redirectUris) || redirectUris.length === 0) {
    return {
      code: 'invalid_redirect_uri',
      description: 'redirect_uris must list the client callback',
      status: 400,
    }
  }
  if (!redirectUris.every((uri) => typeof uri === 'string' && trustedRedirectUri(uri))) {
    return {
      code: 'invalid_redirect_uri',
      description: 'redirect_uris must be https on a trusted host',
      status: 400,
    }
  }
}
