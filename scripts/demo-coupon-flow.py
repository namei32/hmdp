#!/usr/bin/env python3
"""Run the coupon lifecycle against an explicitly configured local demo application."""
import datetime as dt
import json
import os
import urllib.request
import uuid
import time

base = os.environ.get("HMDP_DEMO_BASE_URL", "http://127.0.0.1:8081").rstrip("/")
merchant = os.environ["HMDP_DEMO_MERCHANT_TOKEN"]
buyer = os.environ["HMDP_DEMO_BUYER_TOKEN"]
shop = int(os.environ.get("HMDP_DEMO_SHOP_ID", "1"))

def request(path, body=None, token=None, method="POST"):
    headers = {"Content-Type": "application/json", "Idempotency-Key": str(uuid.uuid4())}
    if token:
        headers["Authorization"] = "Bearer " + token.removeprefix("Bearer ")
    data = None if body is None else json.dumps(body, ensure_ascii=False).encode()
    with urllib.request.urlopen(urllib.request.Request(base+path, data=data, headers=headers, method=method), timeout=10) as response:
        result = json.load(response)
    if result.get("success") is not True:
        raise RuntimeError(result.get("errorMsg", "business request failed"))
    return result.get("data")

now = dt.datetime.now()
voucher = request("/voucher/seckill", {
    "shopId": shop, "title": "链路演示 "+str(uuid.uuid4())[:8],
    "payValue": 500, "actualValue": 1000, "stock": 10,
    "beginTime": (now-dt.timedelta(minutes=1)).isoformat(timespec="seconds"),
    "endTime": (now+dt.timedelta(days=1)).isoformat(timespec="seconds"),
    "rules": "演示券，每人限购一张"
}, merchant)
result = request("/voucher-order/seckill/"+str(voucher), token=buyer)
request_id = result["requestId"]
deadline = time.monotonic() + 15
while result["status"] not in ("SUCCEEDED", "REJECTED") and time.monotonic() < deadline:
    time.sleep(.5)
    result = request("/seckill/requests/"+request_id, token=buyer, method="GET")
if result["status"] != "SUCCEEDED":
    raise RuntimeError("Purchase did not finish: "+str(result))
order = result["orderId"]
payment = request("/orders/"+str(order)+"/payment", token=buyer)
paid = request("/payments/"+payment["paymentNo"]+"/simulate", token=buyer)
assert paid["status"] == "PAID", paid
used = request("/merchant/shops/"+str(shop)+"/redemptions", {"code": paid["redeemCode"]}, merchant)
assert used["status"] == "USED", used
detail = request("/orders/"+str(order), token=buyer, method="GET")
assert detail["status"] == "USED", detail
print(json.dumps({"voucherId": str(voucher), "orderId": str(order),
                  "flow": ["PUBLISHED", "UNPAID", "PAID", "USED"],
                  "payment": "MOCK", "verified": True}, ensure_ascii=False))
