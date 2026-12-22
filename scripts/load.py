"""Trading load for the live kill demo: the demo account sells INFY and TCS, four new traders buy.
Usage: python scripts/load.py <seconds>   (needs the dev or kafka profile, which seed the demo account)"""
import json, random, sys, threading, time, urllib.request, urllib.error, uuid

BASE = "http://localhost:8081"
DURATION = float(sys.argv[1]) if len(sys.argv) > 1 else 20
REF = {"INFY": 1561.30, "TCS": 3908.65}
stats = {"placed": 0, "rejected": 0, "errors": 0}
lock = threading.Lock()


def call(method, path, body=None, token=None, key=None):
    req = urllib.request.Request(BASE + path, method=method, data=json.dumps(body).encode() if body else None)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if key:
        req.add_header("Idempotency-Key", key)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"null")


def trader(token, side, seed):
    rnd = random.Random(seed)
    end = time.time() + DURATION
    while time.time() < end:
        sym = rnd.choice(list(REF))
        ticks = round(REF[sym] / 0.05) + rnd.randint(-6, 6)
        body = {"symbol": sym, "side": side, "type": "LIMIT", "price": round(ticks * 0.05, 2), "qty": rnd.randint(1, 3)}
        try:
            status, _ = call("POST", "/v1/orders", body, token, str(uuid.uuid4()))
            with lock:
                stats["placed" if status == 201 else "rejected"] += 1
        except Exception:
            with lock:
                stats["errors"] += 1
        time.sleep(rnd.uniform(0.02, 0.08))


demo = call("POST", "/v1/auth/login", {"email": "demo@bullvane.dev", "password": "demo-trader-2026"})[1]["accessToken"]
buyers = [call("POST", "/v1/auth/signup", {"email": f"load-{uuid.uuid4().hex[:8]}@test.dev", "password": "load-test-pass",
                                           "displayName": "Load"})[1]["accessToken"] for _ in range(4)]
threads = [threading.Thread(target=trader, args=(demo, "SELL", 1))]
threads += [threading.Thread(target=trader, args=(t, "BUY", i + 2)) for i, t in enumerate(buyers)]
start = time.time()
for t in threads:
    t.start()
for t in threads:
    t.join()
print(f"load: {stats['placed']} orders accepted, {stats['rejected']} rejected, {stats['errors']} errors in {time.time() - start:.1f}s")
