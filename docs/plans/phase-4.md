# Phase 4: note summarizer (NVIDIA)

An addition to PLAN.md; its Phase 4 (encryption, US-06 to US-08) stays outstanding.

## Constraints from NVIDIA trial terms (v. 19 Sep 2025)
- Evaluation only, never production
- NVIDIA logs prompts and outputs and may train on them
- No personal or health data: synthetic only
- Redistributing output is restricted: generated text is not committed

So the feature is off unless `LLM_ENABLED=true`, for local demos.

## LlmClient
- `LlmClient` interface; `NvidiaLlmClient` using `RestClient`, no new dependencies
- `LLM_MODEL`, `NVIDIA_API_KEY`; fixed base URL; no model default in code
- Model checked live: `nvidia/nemotron-3.5-lightning-30b-a3b`
- Timeouts: connect 5 s, read 30 s
- One retry, only on connection failure, 429, 502 or 503
- Budget: 2,000 tokens per request (estimated input plus `max_tokens` 400)
- Thinking disabled; reasoning field ignored

## Endpoint
- `POST /api/notes/summary`, DOCTOR only; patient and admin 403
- Note text in the request, 4,000 characters maximum, nothing stored
- Per doctor: 5 a minute, 50 a day (in memory, single instance); 429
- Disabled or unconfigured: 503; upstream failure: 502, no upstream text
- System prompt includes: "Facts only. No diagnosis, interpretation, or advice." Note is passed as data

## Grounding check
Response: `summary`, `flagged`, `unsupported`. Numbers and significant words absent from the note are flagged. It cannot catch dropped negations or swapped values: a clinician must read the note.

## Helper script
`scripts/nemotron-helper.ps1`: test data and doc drafts from a typed topic. Reads no files, writes to an ignored folder, caps tokens, exits when `CI` or `GITHUB_ACTIONS` is set.

## Secrets and logs
Never log key, prompts, note or summary, including at DEBUG. `.env.example`: `LLM_ENABLED=false`, `LLM_MODEL`, empty `NVIDIA_API_KEY`; only the opt-in `docker-compose.llm.yml` passes the key from your environment to the app.

## Tests (mocked, no network)
Roles; size, budget and rate limits; retry and timeout; exact system prompt; invented content flagged; log capture; script refuses in CI; no workflow calls it.

## Also
Threat-model row, README warning.

## Decisions to approve
- DOCTOR only
- Limits above
- Off by default
- One manual live call with a synthetic note
