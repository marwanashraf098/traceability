// WebAuthn glue: the server sends the standard JSON options ({ publicKey: {...} } with base64url strings, from Yubico's
// toCredentialsCreateJson / toCredentialsGetJson); the browser API wants ArrayBuffers; the server wants the
// PublicKeyCredential JSON back (the shape of PublicKeyCredential.toJSON()). No library.

export function b64uToBytes(s: string): ArrayBuffer {
  const pad = '='.repeat((4 - (s.length % 4)) % 4)
  const bin = atob((s + pad).replace(/-/g, '+').replace(/_/g, '/'))
  const buf = new ArrayBuffer(bin.length)
  const out = new Uint8Array(buf)
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i)
  return buf
}

export function bytesToB64u(buf: ArrayBuffer | Uint8Array): string {
  const bytes = buf instanceof Uint8Array ? buf : new Uint8Array(buf)
  let bin = ''
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i])
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

type Json = Record<string, unknown>
interface Descriptor { type: string; id: string; transports?: string[] }

function descriptors(list: unknown): PublicKeyCredentialDescriptor[] | undefined {
  if (!Array.isArray(list)) return undefined
  return (list as Descriptor[]).map((d) => ({
    type: 'public-key',
    id: b64uToBytes(d.id),
    ...(d.transports ? { transports: d.transports as AuthenticatorTransport[] } : {}),
  }))
}

export function toCreationOptions(json: unknown): CredentialCreationOptions {
  const pk = (json as { publicKey: Json }).publicKey
  const user = pk.user as Json
  return {
    publicKey: {
      ...(pk as unknown as PublicKeyCredentialCreationOptions),
      challenge: b64uToBytes(pk.challenge as string),
      user: { ...(user as unknown as PublicKeyCredentialUserEntity), id: b64uToBytes(user.id as string) },
      excludeCredentials: descriptors(pk.excludeCredentials),
    },
  }
}

export function toRequestOptions(json: unknown): CredentialRequestOptions {
  const pk = (json as { publicKey: Json }).publicKey
  return {
    publicKey: {
      ...(pk as unknown as PublicKeyCredentialRequestOptions),
      challenge: b64uToBytes(pk.challenge as string),
      allowCredentials: descriptors(pk.allowCredentials),
    },
  }
}

export function credentialToJson(cred: PublicKeyCredential): Json {
  const r = cred.response as AuthenticatorAttestationResponse & AuthenticatorAssertionResponse
  const response: Json = { clientDataJSON: bytesToB64u(r.clientDataJSON) }
  if ('attestationObject' in r && r.attestationObject) {
    response.attestationObject = bytesToB64u(r.attestationObject)
    if (typeof r.getTransports === 'function') response.transports = r.getTransports()
  } else {
    response.authenticatorData = bytesToB64u(r.authenticatorData)
    response.signature = bytesToB64u(r.signature)
    if (r.userHandle) response.userHandle = bytesToB64u(r.userHandle)
  }
  return {
    id: cred.id,
    rawId: bytesToB64u(cred.rawId),
    type: cred.type,
    response,
    clientExtensionResults: cred.getClientExtensionResults ? cred.getClientExtensionResults() : {},
  }
}

export async function createPasskey(options: unknown): Promise<Json> {
  const cred = (await navigator.credentials.create(toCreationOptions(options))) as PublicKeyCredential | null
  if (!cred) throw new Error('No passkey was created.')
  return credentialToJson(cred)
}

export async function getPasskey(options: unknown): Promise<Json> {
  const cred = (await navigator.credentials.get(toRequestOptions(options))) as PublicKeyCredential | null
  if (!cred) throw new Error('No passkey was used.')
  return credentialToJson(cred)
}

/** A cancelled / timed-out browser prompt reads as a plain sentence. */
export function passkeyErrorMessage(e: unknown): string {
  if (e instanceof DOMException && (e.name === 'NotAllowedError' || e.name === 'AbortError')) {
    return 'The passkey prompt was cancelled or timed out. Try again.'
  }
  if (e instanceof DOMException && e.name === 'InvalidStateError') {
    return 'This passkey is already registered. Use a different one.'
  }
  return e instanceof Error ? e.message : 'The passkey step failed. Try again.'
}
