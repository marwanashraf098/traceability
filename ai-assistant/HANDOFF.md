# AI3: Chatwoot draft-reply assistant (handoff, 2026-12-08)

Status: **design only. No code written, nothing deployed, no server touched.**

## What it does

A small service receives the Chatwoot account webhook (`message_created`) for Chatwoot Cloud account 201482
(WhatsApp, Instagram, Messenger). For each customer message it asks Claude for a reply and posts it as a
**private note** ("🤖 Draft reply: …", plus "⚠️ Needs you: <reason>" when needed). A person reads the draft and sends
it themselves. Nothing ever goes to a customer automatically.

## Decisions so far

- **Hosting:** the Hetzner server 91.98.117.222 (ex-Chatwoot, becoming staging; NOT prod 167.233.46.223), as its
  own Docker container behind `assistant.tracedtech.com`. **Not Supabase.** The service holds no DB credentials of
  any kind and reads nothing from Traced.
- **Drafts are private notes only.** One write path in the code (`postPrivateNote`, `private: true` hard-coded), and
  a test that proves no other Chatwoot POST exists.
- **Test contact allowlist** (env `ASSISTANT_TEST_CONTACT_IDS`) in phase 1: messages from anyone else are ignored and
  never sent to Claude. Removing the variable turns it on for everyone.
- **Latest message only:** wait ~15 s after a customer message; if a newer incoming message arrived in that time,
  skip (the newer one drafts). Bursts of 3 messages → one draft.
- **Model:** `claude-sonnet-5-5` (env `CLAUDE_MODEL`), structured JSON output
  `{reply, needs_human, reason, language}`, effort low, rules + facts prompt-cached. About 1–2 US cents per draft.
- **facts.md** = Marawan's exported facts sheet, used as is (he supplies it; it is not in the repo yet).
- **Security:** webhook URL carries `?key=<WEBHOOK_SECRET>` (constant-time compare); also check Chatwoot's
  `X-Chatwoot-Signature` HMAC if the Cloud form offers a secret. Logs: ids and outcome only, never message text or
  secrets. Duplicate guard: hidden marker `draft-for:<message_id>` in the note.

## Facts checked (Step 0)

- Chatwoot API: `GET /api/v1/accounts/{acc}/conversations/{id}/messages` (latest page, ~20 messages) and
  `POST` same path with `{content, message_type:"outgoing", private:true}`; header `api_access_token`.
- Webhook payload sends `message_type` as a string ("incoming"); the REST API as an int (incoming 0, outgoing 1,
  activity 2, template 3) — accept both. Act only when: incoming, not private, sender is a contact, account 201482,
  conversation not resolved, contact on the allowlist. Our own notes are outgoing + private → no loop.
- Chatwoot's webhook timeout is **5 s** and account webhooks are not retried → answer 200 at once, do the work in the
  background.
- To confirm on the first real payload: the exact `sender.type` value, and whether an HTML comment survives in a note
  (else the marker is a small visible last line).

## Built and tested

Nothing yet.

## Left to do

1. Service code (language/runtime to pick at start; small HTTP server + Anthropic SDK), Dockerfile, compose entry.
2. System prompt (draft is in the Step 0 report — rules: answer only from facts.md, never invent prices / limits /
   features / dates / couriers, never promise "Not built yet", Egyptian Arabic or English, short, one question).
3. Tests with stubbed fetch: filters, allowlist, 15 s latest-only, duplicate marker, private:true only, bad key → 401.
4. Deploy on 91.98.117.222 with TLS for assistant.tracedtech.com; secrets in a server-side env file (never committed).
5. Live test from the WhatsApp test number: Arabic + English questions in facts.md, one not in facts (⚠️), a prompt
   injection (⚠️), 3 quick messages (one draft), a resolved conversation (nothing), wrong key (401). Check nothing
   reaches the phone.

## Open items (Marawan)

- Do Chatwoot Cloud webhooks need a paid plan? (deciding on Startups)
- Test contact's Chatwoot contact ID (for the allowlist).
- Does the Cloud webhook form show a secret? (yes/no → HMAC check)
- DNS: `assistant` A record → 91.98.117.222 — not added yet.
- facts.md export to drop into `ai-assistant/facts.md`.

## Next step when we resume

Get the five open items above, then write the service + tests on this branch (no deploy), run them locally against a
saved sample payload with Chatwoot and Claude stubbed, and report before any deploy.
