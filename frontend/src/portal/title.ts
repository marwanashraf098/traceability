/**
 * Returns portal title (V281) — the step-1 heading the merchant may set per language. The ONE client-side cleaning
 * rule (PortalSettingsService.cleanTitle mirrors it: trim, every whitespace run → one space) and the ONE choice of what
 * the portal shows: the language's own title, else that language's default copy. Always plain text.
 */

export const PORTAL_TITLE_MAX = 60

/** Trimmed, whitespace runs collapsed — what the backend stores ('' = none). */
export function cleanPortalTitle(raw: string | null | undefined): string {
  return (raw ?? '').replace(/\s+/gu, ' ').trim()
}

/** Characters as the backend counts them (code points). */
export function titleLength(raw: string): number {
  return Array.from(cleanPortalTitle(raw)).length
}

/** A line break, control character or bidi override the backend refuses (TITLE_FORMAT). */
export function titleHasBadCharacters(raw: string): boolean {
  // eslint-disable-next-line no-control-regex
  return /[\u0000-\u001f\u007f-\u009f\u2028\u2029\u202a-\u202e\u2066-\u2069]/u.test(raw)
}

/** The heading for this language: the store's title, else the default. */
export function portalTitle(titles: { titleEn?: string | null; titleAr?: string | null } | null | undefined,
                            lang: 'en' | 'ar', fallback: string): string {
  const own = cleanPortalTitle(lang === 'ar' ? titles?.titleAr : titles?.titleEn)
  return own || fallback
}
