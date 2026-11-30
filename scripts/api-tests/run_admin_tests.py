#!/usr/bin/env python3
"""Admin-surface API tests: catalogue CRUD validation, free-bundle purchase, manual access grants, pricing.

A throw-away user is promoted to ADMIN by SQL (needs the PG* env). Everything it creates is prefixed
"apitest-" and removed at the end.
"""
import json
import os
import sys

import run_api_tests as t
from run_api_tests import call, check, psql, reset_limits, register_login, RUN, RESULTS

A = "admin"


def main():
    if not os.environ.get("PGPASSWORD"):
        print("PGPASSWORD required")
        sys.exit(2)
    reset_limits()
    email, uid, _ = register_login("adm")
    psql(f"update users set role='ADMIN' where email='{email}'")
    s, b, _, _ = call("POST", "/api/auth/login", {"email": email, "password": t.PASSWORD})
    adm = b["token"]
    _, stu_id, stu_tok = register_login("admstu")
    reset_limits()

    # ---- bundles
    s, b, _, _ = call("GET", "/api/admin/bundles", token=adm)
    check(A, "admin lists bundles", s == 200, s)
    s, b, _, _ = call("GET", "/api/admin/bundles/stats", token=adm)
    check(A, "admin bundle stats", s == 200, s)
    s, bun, _, _ = call("POST", "/api/admin/bundles", {"name": f"apitest-free-{RUN}", "description": "free", "price": 0, "type": "MCQ", "isPastPaper": False}, token=adm)
    check(A, "admin creates a FREE bundle", s in (200, 201) and bun.get("id"), f"{s} {str(bun)[:150]}")
    free_id = (bun or {}).get("id")
    s, b, _, _ = call("POST", "/api/admin/bundles", {"name": "", "price": 5}, token=adm)
    check(A, "bundle with blank name rejected", s == 400, f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", "/api/admin/bundles", {"name": f"apitest-neg-{RUN}", "price": -5, "type": "MCQ"}, token=adm)
    check(A, "bundle with NEGATIVE price rejected", 400 <= s < 500, f"{s} {str(b)[:150]}")
    if s in (200, 201) and isinstance(b, dict) and b.get("id"):
        call("DELETE", f"/api/admin/bundles/{b['id']}", token=adm)
    s, b, _, _ = call("POST", "/api/admin/bundles", {"name": f"apitest-null-{RUN}", "type": "MCQ"}, token=adm)
    check(A, "bundle with missing price handled (<500)", s < 500, f"{s} {str(b)[:100]}")
    if s in (200, 201) and isinstance(b, dict) and b.get("id"):
        call("DELETE", f"/api/admin/bundles/{b['id']}", token=adm)
    s, b, _, _ = call("POST", "/api/admin/bundles", {"name": f"apitest-huge-{RUN}", "price": 99999999999, "type": "MCQ"}, token=adm)
    check(A, "absurdly large price handled (<500)", s < 500, f"{s} {str(b)[:100]}")
    if s in (200, 201) and isinstance(b, dict) and b.get("id"):
        call("DELETE", f"/api/admin/bundles/{b['id']}", token=adm)

    # ---- free purchase works for free bundle, student side
    if free_id:
        s, b, _, _ = call("POST", f"/api/paper-bundles/{free_id}/purchase", token=stu_tok)
        check(A, "student can take a FREE bundle (200/204)", s in (200, 204), f"{s} {str(b)[:100]}")
        s, b, _, _ = call("POST", f"/api/paper-bundles/{free_id}/purchase", token=stu_tok)
        check(A, "taking the free bundle twice is idempotent", s in (200, 204), s)
        n = psql(f"select count(*) from student_bundle_accesses where student_id={stu_id} and bundle_id={free_id}")
        check(A, "exactly one access row after double purchase", n == "1", n)
        s, b, _, _ = call("GET", f"/api/paper-bundles/{free_id}", token=stu_tok)
        check(A, "owner reads own bundle detail", s == 200, s)

    # ---- manual grant / revoke
    bid = psql("select id from paper_bundles where price>0 order by id limit 1")
    s, b, _, _ = call("POST", f"/api/admin/users/{stu_id}/bundles", {"userId": stu_id, "bundleId": int(bid), "reason": "apitest"}, token=adm)
    check(A, "admin grants a paid bundle to a student", s in (200, 201, 204), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=stu_tok)
    check(A, "student sees the granted bundle", s == 200 and any(x.get("bundleId") == int(bid) for x in b), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", f"/api/admin/users/{stu_id}/bundles", {"userId": stu_id, "bundleId": 99999999}, token=adm)
    check(A, "granting a nonexistent bundle -> 4xx", 400 <= s < 500, s)
    s, b, _, _ = call("DELETE", f"/api/admin/users/{stu_id}/bundles/{bid}", token=adm)
    check(A, "admin revokes the bundle", s in (200, 204), s)
    s, b, _, _ = call("GET", "/api/student-bundle-accesses/my-bundles", token=stu_tok)
    check(A, "student no longer sees revoked bundle", s == 200 and not any(x.get("bundleId") == int(bid) for x in b), str(b)[:100])

    # ---- users / dashboards
    s, b, _, _ = call("GET", "/api/admin/users", token=adm)
    txt = json.dumps(b).lower()
    check(A, "admin user list works", s == 200, s)
    check(A, "admin user list leaks no password hashes", "$2a$" not in txt and '"password"' not in txt, txt[:120])
    for p in ["/api/admin/dashboard/revenue", "/api/admin/analytics/overview", "/api/admin/analytics/users", "/api/admin/analytics/bundles",
              "/api/admin/custom-bundles/pending", "/api/admin/custom-bundles/stats", "/api/admin/feedback/stats", "/api/admin/schools"]:
        s, b, _, _ = call("GET", p, token=adm)
        check(A, f"admin GET {p}", s == 200, f"{s} {str(b)[:80]}")

    # ---- pricing config
    s, b, _, _ = call("GET", "/api/custom-bundles/price-per-paper")
    old = (b or {}).get("pricePerPaper", 2)
    s, b, _, _ = call("PUT", "/api/admin/custom-bundles/price-per-paper", {"price": -1}, token=adm)
    check(A, "negative per-paper price rejected", 400 <= s < 500, f"{s} {str(b)[:100]}")
    s, b, _, _ = call("PUT", "/api/admin/custom-bundles/price-per-paper", {"price": 0}, token=adm)
    zero_ok = s in (200, 204)
    s2, b2, _, _ = call("GET", "/api/custom-bundles/price-per-paper")
    check(A, "per-paper price of 0 is rejected (would make custom bundles free)", not zero_ok or float(b2.get("pricePerPaper", 1)) > 0, f"{s} -> price now {b2}")
    s, b, _, _ = call("PUT", "/api/admin/custom-bundles/price-per-paper", {"price": old}, token=adm)  # restore
    s, b, _, _ = call("PUT", "/api/admin/custom-bundles/price-per-paper", {}, token=adm)
    check(A, "per-paper price missing -> 4xx", 400 <= s < 500, f"{s} {str(b)[:100]}")
    call("PUT", "/api/admin/custom-bundles/price-per-paper", {"price": old}, token=adm)

    # ---- admin creating users obeys role matrix / validation
    s, b, _, _ = call("POST", "/api/admin/create", {"email": f"apitest+newadmin{RUN}@example.test", "password": "short", "name": "x"}, token=adm)
    check(A, "admin create with short password -> 400", s == 400, s)

    # cleanup
    if free_id:
        psql(f"delete from student_bundle_accesses where bundle_id={free_id}")
        call("DELETE", f"/api/admin/bundles/{free_id}", token=adm)
    p_ = sum(r["result"] == "PASS" for r in RESULTS)
    fails = [r for r in RESULTS if r["result"] == "FAIL"]
    out = os.environ.get("REPORT_DIR", os.path.dirname(os.path.abspath(__file__)))
    with open(os.path.join(out, f"admin-test-results-{RUN}.json"), "w") as f:
        json.dump(RESULTS, f, indent=1)
    print(f"\n=== {p_} passed, {len(fails)} failed ===")
    for r in fails:
        print(f"FAIL {r['test']}: {r['detail']}")


if __name__ == "__main__":
    main()
