import concurrent.futures
import json
import subprocess
import urllib.error
import urllib.request

def reserve(_):
    body = json.dumps({"store_id": "day1-test", "product_id": "milk", "qty": 1}).encode()
    request = urllib.request.Request("http://localhost:8081/api/cart/reserve", data=body,
                                     headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code

subprocess.run(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "blinkut",
                "-d", "blinkut", "-v", "ON_ERROR_STOP=1", "-c",
                "INSERT INTO inventory VALUES ('day1-test','milk',5) ON CONFLICT (store_id,product_id) DO UPDATE SET available=5;"], check=True)
with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
    results = list(pool.map(reserve, range(20)))
print("Successful:", results.count(200), "Sold out:", results.count(409))
assert results.count(200) == 5 and results.count(409) == 15, results
