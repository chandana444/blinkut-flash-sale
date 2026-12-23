import concurrent.futures
import json
import os
import time
import urllib.error
import urllib.request
import uuid

base_url = "http://localhost:8081"
store_id = "concurrency-" + uuid.uuid4().hex

def post(path, body, token=None):
    headers = {"Content-Type": "application/json"}
    if path.startswith("/api/eval/"):
        headers["X-Eval-Key"] = os.environ.get("EVAL_ACCESS_KEY", "local-development-eval-key")
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(base_url + path, data=json.dumps(body).encode(), headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, None

status, setup = post("/api/eval/setup", {
    "store_id": store_id, "product_id": "milk", "stock": 5, "users": 20
})
assert status == 200, "Enable EVAL_ENABLED=true for the inventory service"

def reserve(user):
    for attempt in range(12):
        status, _ = post("/api/cart/reserve", {
            "store_id": store_id, "product_id": "milk", "qty": 1
        }, user["token"])
        if status != 429:
            break
        time.sleep(1)
    return status

with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
    results = list(pool.map(reserve, setup["users"]))
print("Successful:", results.count(200), "Sold out:", results.count(409))
assert results.count(200) == 5 and results.count(409) == 15, results
