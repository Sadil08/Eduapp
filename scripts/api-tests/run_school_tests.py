#!/usr/bin/env python3
"""School-tier (multi-tenant) API tests: tenant isolation, class enrolment, paper release.

Fixture: two throw-away schools are inserted directly in the DB and test users are promoted by SQL
(the invite e-mail flow is not under test here). Needs the same PG* env as run_api_tests.py.
"""
import json
import os
import sys
import time

import run_api_tests as t
from run_api_tests import call, check, psql, reset_limits, register_login, RUN, RESULTS

A = "school"


def promote(email, role, school_id):
    psql(f"update users set role='{role}', school_id={school_id} where email='{email}'")


def login(email):
    s, b, _, _ = call("POST", "/api/auth/login", {"email": email, "password": t.PASSWORD})
    return b.get("token") if isinstance(b, dict) else None


def user(label, role=None, school_id=None):
    email, uid, tok = register_login(label)
    if role:
        promote(email, role, school_id)
        tok = login(email)
    return {"email": email, "id": uid, "token": tok}


def main():
    if not os.environ.get("PGPASSWORD"):
        print("PGPASSWORD required for school fixture")
        sys.exit(2)
    reset_limits()
    s1 = psql(f"insert into schools(name,plan_tier,status,created_at) values ('apitest-S1-{RUN}','PILOT','ACTIVE',now()) returning id")
    s2 = psql(f"insert into schools(name,plan_tier,status,created_at) values ('apitest-S2-{RUN}','PILOT','ACTIVE',now()) returning id")
    s1, s2 = int(s1.split()[0]), int(s2.split()[0])
    sa1 = user("sa1", "SCHOOL_ADMIN", s1)
    t1 = user("t1", "TEACHER", s1)
    t2 = user("t2", "TEACHER", s2)
    pub = user("pub")                       # plain public student who will join via class code
    inS1 = user("inS1", "SCHOOL_STUDENT", s1)   # school student, NOT enrolled in the class
    inS2 = user("inS2", "SCHOOL_STUDENT", s2)
    reset_limits()

    # --- classes
    s, cls, _, _ = call("POST", "/api/school/classes", {"name": "Maths 11A", "subject": "Maths", "yearGroup": "11"}, token=t1["token"])
    check(A, "teacher creates a class", s in (200, 201) and cls.get("classCode"), f"{s} {cls}")
    cid, code = cls.get("id"), cls.get("classCode")
    s, b, _, _ = call("GET", "/api/school/classes", token=t1["token"])
    check(A, "teacher sees own class", s == 200 and any(c["id"] == cid for c in b), s)
    s, b, _, _ = call("GET", "/api/school/classes", token=t2["token"])
    check(A, "teacher of ANOTHER school does not see the class (tenant isolation)", s == 200 and all(c["id"] != cid for c in b), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("GET", f"/api/school/classes/{cid}", token=t2["token"])
    check(A, "other-school teacher cannot read class by id", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", f"/api/school/classes/{cid}/roster", token=t2["token"])
    check(A, "other-school teacher gets an empty roster (no cross-tenant data)", s in (400, 403, 404) or (s == 200 and b == []), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", "/api/school/classes", {"name": ""}, token=t1["token"])
    check(A, "class with blank name rejected", s == 400, f"{s} {b}")

    # --- papers
    s, p, _, _ = call("POST", "/api/school/papers", {"name": "Term test", "description": "d", "type": "MIXED"}, token=t1["token"])
    check(A, "teacher creates a draft paper", s in (200, 201) and p.get("id"), f"{s} {p}")
    pid = p.get("id")
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/questions", {"text": "2+2=?", "type": "MCQ", "marks": 1,
                      "options": [{"text": "3", "correct": False, "isCorrect": False}, {"text": "4", "correct": True, "isCorrect": True}]}, token=t1["token"])
    check(A, "teacher adds an MCQ question", s in (200, 201), f"{s} {str(b)[:160]}")
    for bad, label in [(-3, "negative"), (0, "zero"), (100000, "absurdly large")]:
        s, b, _, _ = call("POST", f"/api/school/papers/{pid}/questions", {"text": "q", "type": "ESSAY", "marks": bad}, token=t1["token"])
        check(A, f"question with {label} marks rejected", s == 400, f"{s} {str(b)[:100]}")
    s, empty, _, _ = call("POST", "/api/school/papers", {"name": "Empty", "type": "ESSAY"}, token=t1["token"])
    s, b, _, _ = call("POST", f"/api/school/papers/{empty['id']}/approve", token=t1["token"])
    check(A, "approving a paper with no questions is refused WITH a reason the teacher can read", s == 400 and "no questions" in json.dumps(b).lower(), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("GET", f"/api/school/papers/{pid}", token=t2["token"])
    check(A, "other-school teacher cannot read the paper", s in (400, 403, 404), s)
    s, b, _, _ = call("PUT", f"/api/school/papers/{pid}", {"name": "pwned", "description": "x"}, token=t2["token"])
    check(A, "other-school teacher cannot edit the paper", s in (400, 403, 404), s)
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/questions", {"text": "x", "type": "ESSAY", "marks": 1}, token=t2["token"])
    check(A, "other-school teacher cannot add questions", s in (400, 403, 404), s)
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/assign", {"classId": cid}, token=t2["token"])
    check(A, "other-school teacher cannot assign the paper", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", "/api/school/papers", token=t2["token"])
    check(A, "other-school paper list excludes it", s == 200 and all(x["id"] != pid for x in b), s)
    s, b, _, _ = call("GET", f"/api/school/analytics/papers/{pid}/summary", token=t2["token"])
    check(A, "other-school teacher cannot read paper analytics", s in (400, 403, 404), s)
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/approve", token=t1["token"])
    check(A, "teacher approves paper", s in (200, 201), f"{s} {str(b)[:120]}")
    now = time.time()
    iso = lambda x: time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(x))
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/assign",
                      {"classId": cid, "examWindowStart": iso(now - 3600), "examWindowEnd": iso(now + 7200), "timeLimitMinutes": 30}, token=t1["token"])
    check(A, "teacher assigns paper to own class", s in (200, 201), f"{s} {str(b)[:160]}")
    s, b, _, _ = call("POST", f"/api/school/papers/{pid}/assign", {"classId": cid, "examWindowStart": iso(now + 9000), "examWindowEnd": iso(now)}, token=t1["token"])
    check(A, "assign with window end before start rejected", 400 <= s < 500, f"{s} {str(b)[:120]}")

    # --- students: access control
    for who, label in [(pub, "public STUDENT"), (inS1, "same-school student NOT enrolled"), (inS2, "other-school student")]:
        s, b, _, _ = call("GET", f"/api/student/papers?classId={cid}", token=who["token"])
        check(A, f"{label} cannot list the class's papers", s in (400, 403, 404), f"{s} {str(b)[:100]}")
        s, b, _, _ = call("GET", f"/api/student/papers/{pid}", token=who["token"])
        check(A, f"{label} cannot open the assigned paper", s in (400, 403, 404), f"{s} {str(b)[:100]}")
    for who, label in [(pub, "STUDENT"), (inS1, "SCHOOL_STUDENT")]:
        for path in ["/api/school/papers", "/api/school/classes", "/api/admin/users"]:
            s, _, _, _ = call("GET", path, token=who["token"])
            check(A, f"{label} blocked from {path}", s in (401, 403), s)

    # join by code
    s, b, _, _ = call("POST", "/api/enrolments/join", {"classCode": "ZZZZZZ"}, token=pub["token"])
    check(A, "joining with a wrong class code -> 4xx, no 500", 400 <= s < 500, f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", "/api/enrolments/join", {"classCode": ""}, token=pub["token"])
    check(A, "joining with a blank code -> 400", s == 400, s)
    s, b, _, _ = call("POST", "/api/enrolments/join", {"classCode": code}, token=pub["token"])
    check(A, "public student joins class by code", s == 200, f"{s} {str(b)[:120]}")
    enrol_id = (b or {}).get("id")
    s, b2, _, _ = call("POST", "/api/enrolments/join", {"classCode": code}, token=pub["token"])
    check(A, "joining the same class twice is handled (<500)", s < 500, s)
    s, b, _, _ = call("GET", f"/api/student/papers?classId={cid}", token=pub["token"])
    check(A, "PENDING enrolment grants no access to papers", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", "/api/enrolments/mine", token=pub["token"])
    check(A, "student sees own pending enrolment", s == 200 and any(e.get("id") == enrol_id for e in b), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("POST", f"/api/school/classes/{cid}/enrolments/{enrol_id}/accept", token=t2["token"])
    check(A, "other-school teacher cannot accept an enrolment", s in (400, 403, 404), s)
    s, b, _, _ = call("POST", f"/api/school/classes/{cid}/enrolments/{enrol_id}/accept", token=t1["token"])
    check(A, "teacher accepts the enrolment", s in (200, 201), f"{s} {str(b)[:120]}")
    pub["token"] = login(pub["email"])
    s, me, _, _ = call("GET", "/api/auth/me", token=pub["token"])
    check(A, "accepted student becomes SCHOOL_STUDENT of that school", s == 200 and me.get("role") == "SCHOOL_STUDENT" and me.get("schoolId") == s1, str(me))
    s, b, _, _ = call("GET", f"/api/student/papers?classId={cid}", token=pub["token"])
    check(A, "ACTIVE student sees the assigned paper", s == 200 and any(x["id"] == pid for x in b), f"{s} {str(b)[:100]}")
    s, b, _, _ = call("GET", f"/api/student/papers/{pid}", token=pub["token"])
    txt = json.dumps(b).lower()
    check(A, "paper metadata does not leak questions or answers", s == 200 and "correct" not in txt and "options" not in txt, txt[:120])
    import concurrent.futures as cf
    with cf.ThreadPoolExecutor(6) as ex:
        codes = list(ex.map(lambda _: call("POST", "/api/student/attempts/start", {"paperId": pid}, token=pub["token"])[0], range(6)))
    check(A, "6 simultaneous starts (double-click/reload) all resume the same attempt", all(c == 200 for c in codes), codes)
    n = psql(f"select count(*) from school_paper_attempts where student_id={pub['id']} and school_paper_id={pid}")
    check(A, "...and create exactly one attempt row", n in (None, "1"), f"rows={n}")
    s, b, _, _ = call("POST", "/api/student/attempts/start", {"paperId": pid}, token=pub["token"])
    check(A, "ACTIVE student can start an attempt on the released paper", s in (200, 201), f"{s} {str(b)[:160]}")
    atxt = json.dumps(b).lower()
    check(A, "started attempt does not reveal correct answers", "iscorrect\": true" not in atxt.replace(" ", "") and "correctanswer" not in atxt, atxt[:160])
    aid = (b or {}).get("attemptId") or (b or {}).get("id")
    s, b, _, _ = call("GET", f"/api/student/attempts/{aid}/result", token=inS1["token"]) if aid else (0, None, None, 0)
    check(A, "another student cannot read my attempt result (IDOR)", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", f"/api/student/attempts/{aid}/result", token=inS2["token"]) if aid else (0, None, None, 0)
    check(A, "other-school student cannot read my attempt result (IDOR)", s in (400, 403, 404), s)
    s, b, _, _ = call("POST", f"/api/student/attempts/{aid}/answers", {"questionId": 1, "answerText": "x"}, token=inS1["token"]) if aid else (0, None, None, 0)
    check(A, "another student cannot write answers into my attempt", s in (400, 403, 404), s)
    s, b, _, _ = call("GET", f"/api/school/attempts?paperId={pid}", token=t2["token"])
    check(A, "other-school teacher's attempt list has no foreign attempts", s == 200 and all(str(a.get("studentId")) != str(pub["id"]) for a in (b if isinstance(b, list) else b.get("content", []))), str(b)[:100])

    # full class-paper lifecycle: answer -> submit -> results hidden -> teacher releases -> student sees marks
    if aid:
        s, qs, _, _ = call("GET", f"/api/school/papers/{pid}/questions", token=t1["token"])
        s, b, _, _ = call("POST", f"/api/student/attempts/{aid}/answers", {"questionId": qs[0]["id"], "answerText": "x"}, token=pub["token"])
        s, sb, _, _ = call("POST", f"/api/student/attempts/{aid}/submit", token=pub["token"])
        check(A, "student submits the class paper", s == 200 and sb.get("status") == "SUBMITTED", f"{s} {str(sb)[:100]}")
        s, b, _, _ = call("POST", f"/api/student/attempts/{aid}/answers", {"questionId": qs[0]["id"], "answerText": "changed"}, token=pub["token"])
        check(A, "answers cannot be changed after submitting", 400 <= s < 500, s)
        s, b, _, _ = call("POST", f"/api/student/attempts/{aid}/submit", token=pub["token"])
        check(A, "submitting twice is refused", 400 <= s < 500, s)
        s, st, _, _ = call("POST", "/api/student/attempts/start", {"paperId": pid}, token=pub["token"])
        check(A, "re-opening a submitted paper returns the submitted attempt (so the UI can show results)", s == 200 and st.get("status") == "SUBMITTED", f"{s} {str(st)[:100]}")
        s, r, _, _ = call("GET", f"/api/student/attempts/{aid}/result", token=pub["token"])
        check(A, "before release: result shows no marks or answers", s == 200 and not r.get("released") and not r.get("answers") and r.get("mark") is None, str(r)[:160])
        s, b, _, _ = call("POST", f"/api/school/papers/{pid}/release-results", token=t2["token"])
        check(A, "other-school teacher cannot release my paper's results", s in (400, 403, 404), s)
        s, b, _, _ = call("POST", f"/api/school/papers/{pid}/release-results", token=t1["token"])
        check(A, "teacher releases results", s in (200, 201), f"{s} {str(b)[:80]}")
        s, r, _, _ = call("GET", f"/api/student/attempts/{aid}/result", token=pub["token"])
        check(A, "after release: student sees marks and per-question breakdown", s == 200 and r.get("released") and r.get("answers"), str(r)[:160])
        s, r2, _, _ = call("GET", f"/api/student/attempts/{aid}/result", token=inS1["token"])
        check(A, "other student still cannot read it", s in (403, 404), s)

    # design observation: what can a converted school student still do in the public store?
    s, b, _, _ = call("GET", "/api/carts/my-cart", token=pub["token"])
    RESULTS.append({"area": A, "test": "NOTE: SCHOOL_STUDENT (converted public student) can still use public cart", "result": "PASS" if s == 200 else "FAIL", "detail": f"status {s}"})
    print(f"  note [school] converted student GET /api/carts/my-cart -> {s}")

    p_ = sum(r["result"] == "PASS" for r in RESULTS)
    fails = [r for r in RESULTS if r["result"] == "FAIL"]
    out = os.environ.get("REPORT_DIR", os.path.dirname(os.path.abspath(__file__)))
    with open(os.path.join(out, f"school-test-results-{RUN}.json"), "w") as f:
        json.dump(RESULTS, f, indent=1)
    print(f"\n=== {p_} passed, {len(fails)} failed ===")
    for r in fails:
        print(f"FAIL {r['test']}: {r['detail']}")
    psql(f"delete from school_enrolments where school_id in ({s1},{s2})")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
