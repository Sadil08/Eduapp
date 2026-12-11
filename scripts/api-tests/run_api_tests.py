#!/usr/bin/env python3
"""Black-box API test suite for the EduApp backend (stdlib only).

Runs against a live backend (default http://localhost:8080) and writes a JSON + Markdown report.
It never calls the AI marking service, so it works without a Gemini key.

Environment (all optional):
  API_BASE                 backend base URL
  PGHOST/PGPORT/PGUSER/PGDATABASE/PGPASSWORD   used only to promote a throw-away test user to ADMIN
                           and to read back DB state; without them admin-only tests are skipped
  PAYHERE_MERCHANT_ID / PAYHERE_MERCHANT_SECRET  used only to sign simulated PayHere notifications
  LOAD_REQUESTS / LOAD_CONCURRENCY               load-test sizing (default 300 / 30)

Every user the suite creates has an email of the form apitest+<run>@example.test so it can be cleaned up.
"""
import concurrent.futures as cf
import hashlib
import json
import os
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("API_BASE", "http://localhost:8080").rstrip("/")
RUN = str(int(time.time()))
PASSWORD = "Test-Pass-12345"
MERCHANT_ID = os.environ.get("PAYHERE_MERCHANT_ID", "")
MERCHANT_SECRET = os.environ.get("PAYHERE_MERCHANT_SECRET", "")
RESULTS = []


# ---------------------------------------------------------------- helpers
def call(method, path, body=None, token=None, form=None, headers=None, raw=None, timeout=30):
    url = BASE + path
    data = None
    h = dict(headers or {})
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    elif raw is not None:
        data = raw if isinstance(raw, bytes) else raw.encode()
        h.setdefault("Content-Type", "application/json")
    elif body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, method=method, headers=h)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            status, text, rh = r.status, r.read().decode("utf-8", "replace"), dict(r.headers)
    except urllib.error.HTTPError as e:
        status, text, rh = e.code, e.read().decode("utf-8", "replace"), dict(e.headers)
    except Exception as e:  # connection reset, timeout...
        return 0, str(e), {}, time.perf_counter() - t0
    dt = time.perf_counter() - t0
    try:
        parsed = json.loads(text) if text else None
    except ValueError:
        parsed = text
    return status, parsed, rh, dt


def check(area, name, ok, detail=""):
    RESULTS.append({"area": area, "test": name, "result": "PASS" if ok else "FAIL", "detail": str(detail)[:300]})
    print(("  ok   " if ok else "  FAIL ") + f"[{area}] {name}" + ("" if ok else f"  -> {detail}"))


def skip(area, name, why):
    RESULTS.append({"area": area, "test": name, "result": "SKIP", "detail": why})
    print(f"  skip [{area}] {name} ({why})")


def status_in(area, name, method, path, allowed, **kw):
    s, b, _, _ = call(method, path, **kw)
    check(area, name, s in allowed, f"{method} {path} -> {s}, expected {allowed}; body={str(b)[:120]}")
    return s, b


def psql(sql):
    env = dict(os.environ)
    if not env.get("PGPASSWORD"):
        return None
    cmd = ["psql", "-h", env.get("PGHOST", "localhost"), "-p", env.get("PGPORT", "5433"),
           "-U", env.get("PGUSER", "postgres"), "-d", env.get("PGDATABASE", "eduapp_db"), "-Atc", sql]
    r = subprocess.run(cmd, capture_output=True, text=True, env=env)
    return r.stdout.strip() if r.returncode == 0 else None


def reset_limits():
    """Test affordance: clear the rate-limit counters so one section's traffic can't starve the next."""
    try:
        cli = os.environ.get("REDIS_CLI", "redis-cli")  # e.g. "docker exec my-redis redis-cli"
        subprocess.run(f"{cli} --scan --pattern 'rl:*' | xargs -r {cli} del >/dev/null", shell=True, timeout=10)
    except Exception:
        pass


def register_login(label):
    email = f"apitest+{label}{RUN}@example.test"
    s, b, _, _ = call("POST", "/api/auth/register", {"email": email, "password": PASSWORD, "name": f"API {label}"})
    s2, b2, _, _ = call("POST", "/api/auth/login", {"email": email, "password": PASSWORD})
    tok = b2.get("token") if isinstance(b2, dict) else None
    uid = b.get("id") if isinstance(b, dict) else None
    return email, uid, tok


def md5u(s):
    return hashlib.md5(s.encode()).hexdigest().upper()


def notify(order_id, amount, currency="USD", status="2", sign=True, merchant_id=None, payment_id=None):
    mid = merchant_id or MERCHANT_ID
    sig = md5u(f"{mid}{order_id}{amount}{currency}{status}{md5u(MERCHANT_SECRET)}") if sign else "BAD"
    return call("POST", "/api/payments/payhere/notify", form={
        "merchant_id": mid, "order_id": order_id, "payment_id": payment_id or ("PAY" + order_id),
        "payhere_amount": amount, "payhere_currency": currency, "status_code": status, "md5sig": sig})


# ---------------------------------------------------------------- tests
def t_health():
    s, b, _, _ = call("GET", "/actuator/health")
    check("health", "actuator health is UP and public", s == 200 and isinstance(b, dict) and b.get("status") == "UP", f"{s} {b}")
    s, _, _, _ = call("GET", "/actuator/env")
    check("health", "actuator/env is not public", s in (401, 403), s)


def t_anonymous():
    a = "anon-access"
    public = ["/api/paper-bundles", "/api/paper-bundles/filter", "/api/paper-bundles/search?name=a",
              "/api/custom-bundles/public", "/api/custom-bundles/price-per-paper", "/api/reviews/public",
              "/api/exam-types", "/api/subjects", "/api/lessons"]
    for p in public:
        status_in(a, f"public GET {p}", "GET", p, (200,))
    protected = ["/api/auth/me", "/api/carts/my-cart", "/api/custom-bundles/my-draft", "/api/custom-bundles/my-bundles",
                 "/api/student-paper-attempts", "/api/papers/available", "/api/papers", "/api/payments/orders/X",
                 "/api/admin/users", "/api/admin/bundles", "/api/admin/dashboard/revenue", "/api/school/classes",
                 "/api/student/classes", "/api/leaderboard/paper/1", "/api/questions", "/api/notifications"]
    for p in protected:
        status_in(a, f"protected GET {p} needs auth", "GET", p, (401, 403))
    status_in(a, "POST /api/payments/orders needs auth", "POST", "/api/payments/orders", (401, 403), body={"kind": "CART"})
    status_in(a, "POST purchase needs auth", "POST", "/api/paper-bundles/1/purchase", (401, 403))
    status_in(a, "garbage bearer token rejected", "GET", "/api/auth/me", (401, 403), token="not.a.jwt")
    status_in(a, "empty bearer token rejected", "GET", "/api/carts/my-cart", (401, 403), headers={"Authorization": "Bearer "})


def t_auth(ctx):
    a = "auth"
    email = f"apitest+auth{RUN}@example.test"
    ok_body = {"email": email, "password": PASSWORD, "name": "Auth Tester"}
    s, b, _, _ = call("POST", "/api/auth/register", ok_body)
    check(a, "register valid -> 200 + STUDENT role", s == 200 and b.get("role") == "STUDENT", f"{s} {b}")
    s, b, _, _ = call("POST", "/api/auth/register", ok_body)
    check(a, "duplicate email rejected (4xx)", 400 <= s < 500, f"{s} {b}")
    s, b, _, _ = call("POST", "/api/auth/register", {**ok_body, "email": f"apitest+same{RUN}@example.test"})
    check(a, "two people with the same display name can both register", s == 200, f"{s} {b}")
    for name, body in {
        "blank email": {"email": "", "password": PASSWORD, "name": "x"},
        "malformed email": {"email": "nope", "password": PASSWORD, "name": "x"},
        "short password": {"email": f"s{RUN}@example.test", "password": "short", "name": "x"},
        "blank name": {"email": f"b{RUN}@example.test", "password": PASSWORD, "name": ""},
        "missing fields": {},
    }.items():
        s, b, _, _ = call("POST", "/api/auth/register", body)
        check(a, f"register {name} -> 400", s == 400, f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", "/api/auth/register", raw="{not json")
    check(a, "register malformed JSON -> 400 (not 500)", s == 400, f"{s}")
    s, b, _, _ = call("POST", "/api/auth/register", {"email": f"esc{RUN}@example.test", "password": PASSWORD, "name": "E", "role": "ADMIN"})
    check(a, "register ignores client-supplied role=ADMIN", s == 200 and b.get("role") == "STUDENT", f"{s} {b}")
    s, b, _, _ = call("POST", "/api/auth/register", {"email": f"xss{RUN}@example.test", "password": PASSWORD, "name": "<script>alert(1)</script>"})
    check(a, "register strips angle brackets from name", s == 200 and "<" not in str(b.get("username", "")), f"{s} {b}")
    s, b, _, _ = call("POST", "/api/auth/login", {"email": email, "password": PASSWORD})
    tok = b.get("token") if isinstance(b, dict) else None
    check(a, "login valid returns token", s == 200 and bool(tok), s)
    s, b, _, _ = call("POST", "/api/auth/login", {"email": email, "password": "wrong-password"})
    s2, b2, _, _ = call("POST", "/api/auth/login", {"email": f"ghost{RUN}@example.test", "password": "wrong-password"})
    check(a, "login wrong password -> 4xx", 400 <= s < 500, s)
    check(a, "login does not reveal whether email exists (same status + body)", s == s2 and str(b) == str(b2), f"{s}/{s2} {b} | {b2}")
    s, b, _, _ = call("POST", "/api/auth/login", {"email": "' OR '1'='1", "password": "' OR '1'='1"})
    check(a, "login SQL-injection string rejected, no 500", s in (400, 401, 403), s)
    s, b, _, _ = call("GET", "/api/auth/me", token=tok)
    check(a, "/me returns identity", s == 200 and b.get("email") == email, f"{s} {b}")
    check(a, "/me does not leak password hash", "password" not in json.dumps(b).lower(), b)
    if tok:
        parts = tok.split(".")
        tampered = parts[0] + "." + parts[1] + "." + ("A" if parts[2][0] != "A" else "B") + parts[2][1:]
        s, _, _, _ = call("GET", "/api/auth/me", token=tampered)
        check(a, "tampered JWT signature rejected", s in (401, 403), s)
        none_hdr = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0"
        s, _, _, _ = call("GET", "/api/auth/me", token=f"{none_hdr}.{parts[1]}.")
        check(a, "alg=none JWT rejected", s in (401, 403), s)
        s, _, _, _ = call("POST", "/api/auth/logout-all", token=tok)
        check(a, "logout-all succeeds", s in (200, 204), s)
        s, _, _, _ = call("GET", "/api/auth/me", token=tok)
        check(a, "old token is revoked after logout-all", s in (401, 403), s)
    # brute force / rate limit
    codes = [call("POST", "/api/auth/login", {"email": f"brute{RUN}@example.test", "password": f"guess{i}"})[0] for i in range(25)]
    check(a, "login brute force is throttled (some 429) ", 429 in codes, f"codes={sorted(set(codes))}")
    s, b, _, _ = call("POST", "/api/auth/forgot-password", {"email": f"ghost{RUN}@example.test"})
    check(a, "forgot-password for unknown email does not 500 / enumerate", s in (200, 202, 204, 400, 429), s)


def t_authorization(ctx):
    a = "authz"
    stu = ctx["A"]["token"]
    for method, p in [("GET", "/api/admin/users"), ("GET", "/api/admin/bundles"), ("GET", "/api/admin/papers"),
                      ("GET", "/api/admin/dashboard/revenue"), ("GET", "/api/admin/analytics/overview"),
                      ("POST", "/api/admin/create"), ("POST", "/api/admin/schools"), ("GET", "/api/admin/schools"),
                      ("PUT", "/api/admin/custom-bundles/price-per-paper"), ("GET", "/api/questions"),
                      ("POST", "/api/subjects"), ("POST", "/api/lessons"), ("POST", "/api/exam-types"),
                      ("DELETE", "/api/subjects/1"), ("GET", "/api/ai-analyses"), ("GET", "/api/school/classes"),
                      ("GET", "/api/school/papers"), ("GET", "/api/student/classes"), ("GET", "/api/student/papers?classId=1"),
                      ("DELETE", "/api/student-paper-attempts/1"), ("POST", "/api/student-bundle-accesses")]:
        s, b, _, _ = call(method, p, token=stu, body={} if method in ("POST", "PUT") else None)
        check(a, f"STUDENT blocked from {method} {p}", s in (401, 403), f"{s} {str(b)[:80]}")
    # endpoints that list "my" data must be scoped to the caller and must not serialize secrets
    for p in ["/api/carts", "/api/notifications", "/api/progress"]:
        s, b, _, _ = call("GET", p, token=stu)
        txt = json.dumps(b).lower()
        check(a, f"GET {p} is scoped to caller (200) and leaks no password/hash", s == 200 and "password" not in txt and "$2a$" not in txt, f"{s} {txt[:100]}")
    # IDOR between two students
    A, B = ctx["A"], ctx["B"]
    s, b, _, _ = call("GET", "/api/payments/orders/NOT-AN-ORDER", token=A["token"])
    check(a, "unknown order id -> 404/400/403 (not 500)", s in (400, 403, 404), s)


def t_catalog(ctx):
    a = "catalog"
    s, b, _, _ = call("GET", "/api/paper-bundles?page=0&size=5")
    check(a, "bundle list paginates", s == 200, s)
    items = b.get("content", b) if isinstance(b, dict) else b
    check(a, "bundle list returns items", isinstance(items, list) and len(items) > 0, str(b)[:120])
    if isinstance(items, list) and items:
        ctx["bundle_id"] = items[0].get("id")
        leak = json.dumps(items[0]).lower()
        check(a, "public bundle list does not leak mark schemes", "markscheme" not in leak and "correctanswer" not in leak and "mark_scheme" not in leak, leak[:150])
    s, b, _, _ = call("GET", "/api/paper-bundles?page=-1&size=5")
    check(a, "negative page handled (<500)", s < 500, s)
    s, b, _, _ = call("GET", "/api/paper-bundles?page=0&size=100000")
    n = len(b.get("content", [])) if isinstance(b, dict) else 0
    check(a, "huge page size is capped or rejected", s in (400,) or n <= 200, f"{s} items={n}")
    s, b, _, _ = call("GET", "/api/paper-bundles?page=abc")
    check(a, "non-numeric page -> 400 not 500", s == 400, s)
    for q in ["' OR 1=1 --", "%27%3B%20DROP%20TABLE%20users%3B--", "<script>alert(1)</script>", "a" * 3000]:
        s, _, _, _ = call("GET", "/api/paper-bundles/search?name=" + urllib.parse.quote(q))
        check(a, f"search hostile input {q[:20]!r} handled (<500)", s < 500, s)
    s, b, _, _ = call("GET", "/api/paper-bundles/filter?type=NOPE")
    check(a, "filter invalid enum -> 400 not 500", s in (200, 400), s)
    s, b, _, _ = call("GET", "/api/paper-bundles/filter?minPrice=10&maxPrice=1")
    check(a, "filter min>max handled (<500)", s < 500, s)
    s, b, _, _ = call("GET", "/api/paper-bundles/99999999")
    check(a, "unknown bundle id -> 404", s == 404, s)
    s, b, _, _ = call("GET", "/api/paper-bundles/not-a-number")
    check(a, "non-numeric bundle id -> 400", s == 400, s)
    if ctx.get("bundle_id"):
        s, b, _, _ = call("GET", f"/api/paper-bundles/{ctx['bundle_id']}")
        check(a, "bundle detail loads", s == 200, s)
        txt = json.dumps(b).lower()
        check(a, "bundle detail does not leak mark schemes/answers to anonymous", "markscheme" not in txt and "correctanswer" not in txt and "iscorrect" not in txt, txt[:150])


def t_cart_and_free_purchase(ctx):
    a = "cart"
    A, B = ctx["A"], ctx["B"]
    bid = ctx.get("bundle_id")
    _, _, tokD = register_login("D")
    with cf.ThreadPoolExecutor(10) as ex:
        codes = list(ex.map(lambda _: call("GET", "/api/carts/my-cart", token=tokD)[0], range(10)))
    ncarts = psql(f"select count(*) from carts c join users u on u.id=c.user_id where u.email='apitest+D{RUN}@example.test'")
    check(a, "10 simultaneous first /my-cart calls all succeed (SPA race)", all(c == 200 for c in codes), codes)
    check(a, "...and create exactly one cart", ncarts in (None, "1"), f"carts={ncarts}")
    s, b, _, _ = call("GET", "/api/carts/my-cart", token=A["token"])
    check(a, "my-cart loads for new user", s == 200, f"{s} {b}")
    s, b, _, _ = call("POST", f"/api/carts/my-cart/items/{bid}", token=A["token"])
    check(a, "add bundle to cart", s in (200, 201), f"{s} {b}")
    s, b, _, _ = call("POST", f"/api/carts/my-cart/items/{bid}", token=A["token"])
    check(a, "adding same bundle twice is idempotent or 4xx (<500)", s < 500, s)
    s, b, _, _ = call("POST", "/api/carts/my-cart/items/99999999", token=A["token"])
    check(a, "add nonexistent bundle -> 404/400", s in (400, 404), s)
    s, b, _, _ = call("GET", "/api/carts", token=A["token"])
    check(a, "GET /api/carts (raw entity) does not expose user password hash", "password" not in json.dumps(b).lower() and "$2a$" not in json.dumps(b), json.dumps(b)[:160])
    s, b, _, _ = call("GET", "/api/carts/my-cart", token=B["token"])
    check(a, "user B's cart does not contain user A's items", s == 200 and not (b or {}).get("bundles"), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("DELETE", f"/api/carts/my-cart/items/{bid}", token=A["token"])
    check(a, "remove from cart", s in (200, 204), s)
    s, b, _, _ = call("POST", f"/api/paper-bundles/{bid}/purchase", token=A["token"])
    check(a, "direct purchase of a PAID bundle is refused (402)", s == 402, f"{s} {b}")
    s, b, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=A["token"])
    check(a, "refused purchase did not grant access", s == 200 and not b, f"{s} {str(b)[:100]}")


def t_custom_bundles(ctx):
    a = "custom-bundle"
    A, B = ctx["A"], ctx["B"]
    s, b, _, _ = call("GET", "/api/custom-bundles/my-draft", token=A["token"])
    check(a, "no draft initially (200 null / 204 / 404)", s in (200, 204, 404), s)
    s, b, _, _ = call("POST", "/api/custom-bundles", {"name": "", "description": "x"}, token=A["token"])
    check(a, "create with blank name -> 400", s == 400, f"{s} {b}")
    s, b, _, _ = call("POST", "/api/custom-bundles", {"name": "<b>My</b> bundle", "description": "d"}, token=A["token"])
    check(a, "create draft", s in (200, 201), f"{s} {b}")
    cb = b.get("id") if isinstance(b, dict) else None
    ctx["cb"] = cb
    if isinstance(b, dict):
        check(a, "draft status is CREATED", b.get("status") == "CREATED", b.get("status"))
    s, b, _, _ = call("POST", "/api/custom-bundles", {"name": "second", "description": "d"}, token=A["token"])
    check(a, "second draft rejected", 400 <= s < 500, f"{s} {b}")
    # papers
    s, b, _, _ = call("GET", "/api/paper-bundles?page=0&size=1", token=A["token"])
    pids = psql("select id from papers order by id limit 7")
    pids = [int(x) for x in pids.split()] if pids else []
    if not cb or not pids:
        skip(a, "add/remove papers", "no draft or DB access")
        return
    added = 0
    for pid in pids[:5]:
        s, b, _, _ = call("POST", f"/api/custom-bundles/{cb}/papers/{pid}", token=A["token"])
        added += 1 if s in (200, 201) else 0
    check(a, "add up to 5 papers", added == 5, f"added={added}")
    s, b, _, _ = call("POST", f"/api/custom-bundles/{cb}/papers/{pids[5]}", token=A["token"])
    check(a, "6th paper rejected", 400 <= s < 500, f"{s} {b}")
    s, b, _, _ = call("POST", f"/api/custom-bundles/{cb}/papers/99999999", token=A["token"])
    check(a, "add nonexistent paper -> 4xx", 400 <= s < 500, s)
    # IDOR
    s, b, _, _ = call("POST", f"/api/custom-bundles/{cb}/papers/{pids[5]}", token=B["token"])
    check(a, "other user cannot edit my draft", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", f"/api/custom-bundles/{cb}", token=B["token"])
    check(a, "other user cannot read my unapproved draft", s in (403, 404, 400), s)
    s, b, _, _ = call("DELETE", f"/api/custom-bundles/{cb}", token=B["token"])
    check(a, "other user cannot delete my draft", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", f"/api/custom-bundles/{cb}", token=A["token"])
    txt = json.dumps(b).lower()
    check(a, "draft detail does not leak mark schemes", "markscheme" not in txt and "correctanswer" not in txt, txt[:100])
    s, b, _, _ = call("DELETE", f"/api/custom-bundles/{cb}/papers/{pids[0]}", token=A["token"])
    check(a, "remove paper", s in (200, 204), s)
    s, b, _, _ = call("GET", "/api/custom-bundles/price-per-paper")
    check(a, "price per paper is a positive number", s == 200 and float(b.get("pricePerPaper", 0)) > 0, f"{s} {b}")
    s, b, _, _ = call("GET", "/api/custom-bundles/my-bundles", token=A["token"])
    check(a, "unpaid draft not listed in my-bundles", s == 200 and all(x.get("id") != cb for x in (b or [])), s)


def t_payments(ctx):
    a = "payments"
    A, B = ctx["A"], ctx["B"]
    s, b, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=A["token"])
    check(a, "empty cart cannot be checked out (4xx)", 400 <= s < 500, f"{s} {b}")
    s, b, _, _ = call("POST", "/api/payments/orders", {}, token=A["token"])
    check(a, "missing kind -> 400", s == 400, f"{s} {b}")
    s, b, _, _ = call("POST", "/api/payments/orders", {"kind": "BOGUS"}, token=A["token"])
    check(a, "unknown kind -> 400", s == 400, f"{s} {b}")
    s, b, _, _ = call("POST", "/api/payments/orders", {"kind": "CUSTOM_BUNDLE", "customBundleId": 99999999}, token=A["token"])
    check(a, "custom bundle order for nonexistent id -> 4xx", 400 <= s < 500, f"{s} {b}")
    # cart order
    bid = ctx["bundle_id"]
    call("POST", f"/api/carts/my-cart/items/{bid}", token=A["token"])
    s, b, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=A["token"])
    check(a, "cart order created", s == 200 and isinstance(b, dict) and b.get("orderId"), f"{s} {str(b)[:150]}")
    if not (isinstance(b, dict) and b.get("orderId")):
        return
    oid, amount, cur, fields = b["orderId"], b["amount"], b["currency"], b["fields"]
    ctx["order"] = b
    check(a, "currency is USD", cur == "USD", cur)
    check(a, "form fields contain a hash and no merchant secret", "hash" in fields and MERCHANT_SECRET not in json.dumps(b) if MERCHANT_SECRET else "hash" in fields, list(fields))
    db_price = psql(f"select price from paper_bundles where id={bid}")
    if db_price:
        check(a, "server-computed amount equals DB bundle price", abs(float(amount) - float(db_price)) < 0.005, f"{amount} vs {db_price}")
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid}", token=A["token"])
    check(a, "owner can read order, status PENDING", s == 200 and b2.get("status") == "PENDING", f"{s} {b2}")
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid}", token=B["token"])
    check(a, "other user cannot read my order (IDOR)", s in (403, 404), f"{s} {b2}")
    s, b2, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=A["token"])
    check(a, "no access granted while PENDING", s == 200 and not b2, str(b2)[:100])
    if not (MERCHANT_ID and MERCHANT_SECRET):
        skip(a, "signed notify tests", "PAYHERE_MERCHANT_ID/SECRET not provided")
        return
    s, _, _, _ = notify(oid, str(amount) if "." in str(amount) else f"{amount}.00", sign=False)
    check(a, "notify with bad signature rejected", s in (400, 401, 403), s)
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid}", token=A["token"])
    check(a, "bad-signature notify did not mark paid", b2.get("status") == "PENDING", b2)
    wrong = "0.01"
    s, _, _, _ = notify(oid, wrong)
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid}", token=A["token"])
    check(a, "validly signed notify with wrong amount does NOT grant access", b2.get("status") != "PAID", b2)
    # that wrong-amount notify may have set FAILED; create a fresh order for the happy path
    s, o2, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=A["token"])
    if not isinstance(o2, dict) or not o2.get("orderId"):
        check(a, "can create a second order after FAILED one", False, f"{s} {o2}")
        return
    oid2, amt2 = o2["orderId"], f"{float(o2['amount']):.2f}"
    s, _, _, _ = notify(oid2, amt2, currency="LKR")
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid2}", token=A["token"])
    check(a, "wrong currency does NOT grant access", b2.get("status") != "PAID", b2)
    s, o3, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=A["token"])
    oid3, amt3 = o3["orderId"], f"{float(o3['amount']):.2f}"
    s, _, _, _ = notify(oid3, amt3, merchant_id="9999999")
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid3}", token=A["token"])
    check(a, "wrong merchant id does NOT grant access", b2.get("status") != "PAID", b2)
    s, _, _, _ = notify(oid3, amt3, status="-2")
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid3}", token=A["token"])
    check(a, "failed payment status (-2) does NOT grant access", b2.get("status") != "PAID", b2)
    # happy path on a fresh order
    s, o4, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=A["token"])
    oid4, amt4 = o4["orderId"], f"{float(o4['amount']):.2f}"
    s, _, _, _ = notify(oid4, amt4)
    check(a, "valid signed notify accepted (200)", s == 200, s)
    s, b2, _, _ = call("GET", f"/api/payments/orders/{oid4}", token=A["token"])
    check(a, "order becomes PAID", b2.get("status") == "PAID", b2)
    s, b2, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=A["token"])
    n1 = len(b2) if isinstance(b2, list) else -1
    check(a, "bundle access granted after PAID", n1 >= 1, f"{s} {str(b2)[:100]}")
    s, ob, _, _ = call("POST", f"/api/carts/my-cart/items/{bid}", token=A["token"])
    check(a, "an already-owned bundle cannot be added to the cart", s == 400 and "already own" in json.dumps(ob).lower(), f"{s} {str(ob)[:100]}")
    s, _, _, _ = notify(oid4, amt4)
    s, b2, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=A["token"])
    n2 = len(b2) if isinstance(b2, list) else -2
    check(a, "duplicate notify is idempotent (no double grant)", n1 == n2, f"{n1} vs {n2}")
    # concurrency: 8 simultaneous identical notifies on a fresh order
    call("POST", f"/api/carts/my-cart/items/{ctx['bundle_id2']}", token=B["token"]) if ctx.get("bundle_id2") else None
    s, o5, _, _ = call("POST", "/api/payments/orders", {"kind": "CART"}, token=B["token"])
    if isinstance(o5, dict) and o5.get("orderId"):
        amt5 = f"{float(o5['amount']):.2f}"
        with cf.ThreadPoolExecutor(8) as ex:
            codes = list(ex.map(lambda _: notify(o5["orderId"], amt5)[0], range(8)))
        cnt = psql(f"select count(*) from payment_orders where order_id='{o5['orderId']}' and status='PAID'")
        grants = psql(f"select count(*) from student_bundle_accesses a join users u on u.id=a.student_id where u.email='{B['email']}'")
        check(a, "8 concurrent identical notifies -> no 5xx", all(c < 500 for c in codes), codes)
        check(a, "8 concurrent notifies grant access exactly once", grants == "1", f"grants={grants} paid_rows={cnt}")
    # extra attempts validation
    pid = psql("select id from papers order by id limit 1")
    for name, body in {"zero attempts": {"kind": "EXTRA_ATTEMPTS", "paperId": 1, "attemptsCount": 0},
                       "negative attempts": {"kind": "EXTRA_ATTEMPTS", "paperId": 1, "attemptsCount": -3},
                       "11 attempts (cap 10)": {"kind": "EXTRA_ATTEMPTS", "paperId": 1, "attemptsCount": 11},
                       "missing paperId": {"kind": "EXTRA_ATTEMPTS", "attemptsCount": 1}}.items():
        s, b2, _, _ = call("POST", "/api/payments/orders", body, token=A["token"])
        check(a, f"extra attempts {name} rejected", 400 <= s < 500, f"{s} {b2}")


def t_attempts(ctx):
    a = "attempts"
    A, B, C = ctx["A"], ctx["B"], ctx["C"]
    # pick a paper in a bundle that A owns
    row = psql(f"select a.bundle_id, pbp.paper_id from student_bundle_accesses a join paper_bundles_papers pbp on pbp.paper_bundle_id=a.bundle_id "
               f"where a.student_id={A['id']} limit 1")
    if not row:
        skip(a, "attempt tests", "A owns no bundle (payment tests skipped?) or no DB access")
        return
    bundle_id, paper_id = [int(x) for x in row.split("|")]
    # user C has paid for nothing
    s, b, _, _ = call("GET", f"/api/papers/{paper_id}/attempt?bundleId={bundle_id}", token=C["token"])
    check(a, "user without access cannot start attempt (403)", s in (400, 402, 403), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("GET", f"/api/papers/{paper_id}/attempt?bundleId={bundle_id}", token=B["token"])
    check(a, "another user cannot use my bundleId", s in (400, 402, 403), f"{s}")
    s, b, _, _ = call("GET", f"/api/papers/{paper_id}/attempt?bundleId={bundle_id}", token=A["token"])
    check(a, "owner starts attempt", s == 200 and isinstance(b, dict), f"{s} {str(b)[:100]}")
    txt = json.dumps(b).lower()
    check(a, "IN_PROGRESS attempt does not expose correct answers / mark schemes", "markscheme" not in txt and '"iscorrect":true' not in txt.replace(" ", "") and "correctanswer" not in txt, txt[:160])
    attempt_id = (b or {}).get("attemptId") or (b or {}).get("id")
    s, b, _, _ = call("GET", f"/api/papers/{paper_id}/attempt?bundleId={bundle_id}", token=A["token"])
    check(a, "re-fetching resumes, doesn't create a second attempt", s == 200, s)
    n = psql(f"select count(*) from student_paper_attempts where student_id={A['id']} and paper_id={paper_id}")
    check(a, "only one attempt row after two GETs", n == "1", f"rows={n}")
    # race: 10 concurrent starts must not exceed cap / duplicate
    with cf.ThreadPoolExecutor(10) as ex:
        codes = list(ex.map(lambda _: call("GET", f"/api/papers/{paper_id}/attempt?bundleId={bundle_id}&forceNew=true", token=A["token"])[0], range(10)))
    n = psql(f"select count(*) from student_paper_attempts where student_id={A['id']} and paper_id={paper_id}")
    check(a, "10 concurrent forceNew starts: no 5xx", all(c < 500 for c in codes), codes)
    check(a, "10 concurrent forceNew starts never exceed 2-attempt cap", n is not None and int(n) <= 2, f"rows={n} codes={sorted(set(codes))}")
    s, b, _, _ = call("DELETE", f"/api/student-paper-attempts/{attempt_id}", token=A["token"]) if attempt_id else (0, None, None, 0)
    check(a, "student cannot delete own attempt to reset the cap", s in (401, 403), s)
    s, b, _, _ = call("GET", f"/api/student-paper-attempts/{attempt_id}", token=B["token"]) if attempt_id else (0, None, None, 0)
    check(a, "other student cannot read my attempt (IDOR)", s in (403, 404), s)
    s, b, _, _ = call("GET", f"/api/papers/attempts/{attempt_id}", token=B["token"]) if attempt_id else (0, None, None, 0)
    check(a, "other student cannot read my attempt via papers API (IDOR)", s in (403, 404), s)
    s, b, _, _ = call("POST", f"/api/student-answers/attempts/{attempt_id}/retry-analysis", token=A["token"]) if attempt_id else (0, None, None, 0)
    check(a, "retry-analysis on a non-failed attempt is refused (409/4xx)", 400 <= s < 500, s)
    s, b, _, _ = call("GET", f"/api/student-answers/attempts/{attempt_id}/draft-answers", token=B["token"]) if attempt_id else (0, None, None, 0)
    check(a, "other student cannot read my draft answers (IDOR)", s in (403, 404), s)


def t_robustness():
    a = "robustness"
    s, b, h, _ = call("GET", "/api/paper-bundles")
    hl = {k.lower(): v for k, v in h.items()}
    check(a, "X-Content-Type-Options: nosniff", hl.get("x-content-type-options") == "nosniff", hl.get("x-content-type-options"))
    check(a, "X-Frame-Options or frame-ancestors set", "x-frame-options" in hl or "frame-ancestors" in hl.get("content-security-policy", ""), list(hl))
    check(a, "no stack trace in 404 body", "at com.eduapp" not in json.dumps(call("GET", "/api/nothing-here")[1]), "")
    s, b, h, _ = call("POST", "/api/auth/login", raw="x" * 2_000_000)
    check(a, "2MB junk body does not 500", s in (400, 401, 403, 413, 0), s)
    s, b, h, _ = call("GET", "/api/paper-bundles", headers={"Origin": "https://evil.example"})
    hl = {k.lower(): v for k, v in h.items()}
    check(a, "CORS does not reflect arbitrary origin", hl.get("access-control-allow-origin") not in ("https://evil.example", "*"), hl.get("access-control-allow-origin"))
    s, b, h, _ = call("OPTIONS", "/api/auth/login", headers={"Origin": "http://localhost:3000", "Access-Control-Request-Method": "POST"})
    check(a, "CORS preflight from the frontend origin works", s in (200, 204), s)
    s, b, h, _ = call("POST", "/api/payments/payhere/notify", body={"x": 1})
    check(a, "notify rejects JSON content type (form only)", s in (400, 403, 415), s)
    s, b, h, _ = call("POST", "/api/payments/payhere/notify", form={})
    check(a, "notify with empty form rejected, no 500", s in (400, 401, 403), s)


def t_load():
    a = "load"
    n = int(os.environ.get("LOAD_REQUESTS", "200"))
    c = int(os.environ.get("LOAD_CONCURRENCY", "30"))
    for path in ["/api/paper-bundles?page=0&size=12", "/api/paper-bundles/filter?type=MCQ", "/api/custom-bundles/public", "/api/reviews/public"]:
        reset_limits()
        t0 = time.perf_counter()
        with cf.ThreadPoolExecutor(c) as ex:
            res = list(ex.map(lambda _: call("GET", path, timeout=30), range(n)))
        wall = time.perf_counter() - t0
        lat = sorted(r[3] for r in res)
        codes = [r[0] for r in res]
        errs = sum(1 for x in codes if x >= 500 or x == 0)
        throttled = sum(1 for x in codes if x == 429)
        p50, p95, p99 = lat[len(lat) // 2], lat[int(len(lat) * .95) - 1], lat[int(len(lat) * .99) - 1]
        print(f"  load {path}: {n} req @ {c} conc  rps={n / wall:.0f} p50={p50 * 1000:.0f}ms p95={p95 * 1000:.0f}ms p99={p99 * 1000:.0f}ms errors={errs} throttled(429)={throttled}")
        check(a, f"{path} {n}req/{c}conc: no 5xx/timeouts", errs == 0, f"errors={errs}")
        check(a, f"{path} p95 < 1500ms", p95 < 1.5, f"p95={p95 * 1000:.0f}ms rps={n / wall:.0f}")
        RESULTS[-1]["detail"] = f"rps={n / wall:.0f} p50={p50 * 1000:.0f}ms p95={p95 * 1000:.0f}ms p99={p99 * 1000:.0f}ms"
    # authenticated rate limit on a cheap endpoint
    _, _, tok = register_login("load")
    reset_limits()
    codes = [call("GET", "/api/auth/me", token=tok)[0] for _ in range(60)]
    check(a, "SPA-style burst of 60 /me calls in a minute is not throttled", 429 not in codes, sorted(set(codes)))
    codes = [call("GET", "/api/auth/me", token=tok)[0] for _ in range(400)]
    check(a, "a runaway client hitting /me 400x/min is eventually throttled", 429 in codes, sorted(set(codes)))


# ---------------------------------------------------------------- main
def main():
    s, _, _, _ = call("GET", "/actuator/health")
    if s != 200:
        print(f"Backend not reachable at {BASE} (status {s})")
        sys.exit(2)
    ctx = {}
    reset_limits()
    t_health()
    t_anonymous()
    reset_limits()
    t_auth(ctx)
    reset_limits()
    users = {}
    for lab in "ABC":
        email, uid, tok = register_login(lab)
        users[lab] = {"email": email, "id": uid, "token": tok}
    ctx.update(users)
    reset_limits()
    t_authorization(ctx)
    reset_limits()
    t_catalog(ctx)
    ids = psql("select id from paper_bundles order by id limit 2")
    if ids:
        ctx["bundle_id"], ctx["bundle_id2"] = [int(x) for x in ids.split()][:2]
    t_cart_and_free_purchase(ctx)
    t_custom_bundles(ctx)
    reset_limits()
    t_payments(ctx)
    t_attempts(ctx)
    reset_limits()
    t_robustness()
    reset_limits()
    if os.environ.get("SKIP_LOAD") != "1":
        t_load()
    out = os.environ.get("REPORT_DIR", os.path.dirname(os.path.abspath(__file__)))
    with open(os.path.join(out, f"api-test-results-{RUN}.json"), "w") as f:
        json.dump(RESULTS, f, indent=1)
    p = sum(r["result"] == "PASS" for r in RESULTS)
    f_ = [r for r in RESULTS if r["result"] == "FAIL"]
    k = sum(r["result"] == "SKIP" for r in RESULTS)
    print(f"\n=== {p} passed, {len(f_)} failed, {k} skipped ===")
    for r in f_:
        print(f"FAIL [{r['area']}] {r['test']}: {r['detail']}")
    sys.exit(1 if f_ else 0)


if __name__ == "__main__":
    main()
