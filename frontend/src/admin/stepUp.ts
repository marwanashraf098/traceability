import { adminApi, AdminApiError } from './api'
import { getPasskey } from './webauthn'

/** Runs `action`; when the server asks for a fresh passkey (STEP_UP_REQUIRED), confirms one and retries once. */
export async function withStepUp<T>(action: () => Promise<T>): Promise<T> {
  try {
    return await action()
  } catch (e) {
    if (!(e instanceof AdminApiError) || e.code !== 'STEP_UP_REQUIRED') throw e
    const options = await adminApi.stepUpOptions()
    await adminApi.stepUpFinish(await getPasskey(options))
    return action()
  }
}
