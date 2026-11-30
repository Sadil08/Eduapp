# API test suites (black-box, against a running backend)

Stdlib-only Python 3. They need a running backend + Postgres + Redis, and never call the AI marking service.

```bash
export API_BASE=http://localhost:8080
export PGHOST=localhost PGPORT=5433 PGUSER=postgres PGDATABASE=eduapp_db PGPASSWORD=...   # to promote test users / read DB state
export PAYHERE_MERCHANT_ID=... PAYHERE_MERCHANT_SECRET=...                                 # to sign simulated PayHere notifications
python3 scripts/api-tests/run_api_tests.py      # anonymous/auth/authz/catalogue/cart/custom bundles/payments/attempts/robustness/load
python3 scripts/api-tests/run_school_tests.py   # multi-tenant school tier
python3 scripts/api-tests/run_admin_tests.py    # admin surface
```

Options: `SKIP_LOAD=1` skips the load phase, `LOAD_REQUESTS`/`LOAD_CONCURRENCY` size it, `REPORT_DIR` is where the JSON results go.
The suites clear Redis `rl:*` rate-limit counters between sections (needs `redis-cli`), and create users named `apitest+…@example.test`.
Run them against a dev database, not production.

- `run_school_ai_tests.py` — AI marking of class-paper essays (24 checks): async marking, clamping, unanswered rows, failure + retry, override precedence, authz, MCQ-only papers never call the AI. Needs the fake Vertex (`GEMINI_BASE_URL`) or a real key.
- `run_ai_guardrail_tests.py` — AI guardrails (37 checks): hostile input/output, overuse limits, checkpoint/resume. Start the backend with `MARKING_BATCH_SIZE=4 MARKING_RETRY_BACKOFF_MS=200 MARKING_SCHOOL_SWEEPER_INITIAL_MS=5000 MARKING_SCHOOL_SWEEPER_DELAY_MS=5000 MARKING_SWEEPER_BACKOFF_SECONDS=2` and use the fake Vertex modes (`ok, partial, drop_once, fail_first, fail_after, evil_feedback, huge_feedback, weird, slow, overmark`).
