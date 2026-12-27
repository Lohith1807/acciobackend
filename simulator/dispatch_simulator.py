#!/usr/bin/env python3
"""
Tomato Live Dispatch & Moving-Rider Simulator

Supports:
- Mode A (Eval Mandatory): 100 moving riders, 300 orders over a 2-minute window
- Mode B (Good-to-have):   100 moving riders, 200 orders
- Concurrent rider offer acceptance, capacity verification, zero duplicate assignments
- Detailed latency percentiles (avg, P95, P99), throughput, and invariant verification.

Requires only Python 3.11+ standard library (or httpx if installed; uses urllib + ThreadPoolExecutor).
"""

import argparse
import hashlib
import hmac
import json
import math
import os
import random
import statistics
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Tuple


def http_json(
    method: str,
    url: str,
    payload: Optional[dict] = None,
    headers: Optional[Dict[str, str]] = None,
    raw_body: Optional[bytes] = None,
    timeout: float = 15.0,
) -> Tuple[int, dict, float]:
    req_headers = {"Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    data = raw_body
    if payload is not None and raw_body is None:
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8")
            latency_ms = (time.perf_counter() - t0) * 1000.0
            return resp.status, (json.loads(body) if body else {}), latency_ms
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8")
        latency_ms = (time.perf_counter() - t0) * 1000.0
        try:
            parsed = json.loads(body) if body else {}
        except Exception:
            parsed = {"raw": body}
        return e.code, parsed, latency_ms
    except Exception as e:
        latency_ms = (time.perf_counter() - t0) * 1000.0
        return 0, {"error": str(e)}, latency_ms


def sign_webhook(secret: str, raw_body: bytes) -> str:
    ts = int(time.time())
    signed = f"{ts}.".encode("utf-8") + raw_body
    sig = hmac.new(secret.encode("utf-8"), signed, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


@dataclass
class SimMetrics:
    lock: threading.Lock = field(default_factory=threading.Lock)
    orders_created: int = 0
    orders_ready: int = 0
    orders_assigned: int = 0
    orders_delivered: int = 0
    failed_requests: int = 0
    duplicate_assignments: int = 0
    capacity_violations: int = 0
    dispatch_latencies_ms: List[float] = field(default_factory=list)
    http_latencies_ms: List[float] = field(default_factory=list)
    rider_active_orders: Dict[str, int] = field(default_factory=dict)
    order_assigned_riders: Dict[str, List[str]] = field(default_factory=dict)

    def record_http(self, ok: bool, latency_ms: float):
        with self.lock:
            self.http_latencies_ms.append(latency_ms)
            if not ok:
                self.failed_requests += 1


def percentile(values: List[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(math.ceil((p / 100.0) * len(s))) - 1))
    return s[idx]


def run_simulation(
    base_url: str,
    webhook_secret: str,
    riders_count: int,
    orders_count: int,
    duration_seconds: float,
    rider_capacity: int,
) -> dict:
    base_url = base_url.rstrip("/")
    near = {"lat": 12.9716, "lng": 77.5946}

    status, actors, _ = http_json(
        "POST",
        f"{base_url}/api/eval/actors",
        {
            "riders": riders_count,
            "restaurants": 15,
            "customers": 40,
            "near": near,
            "rider_capacity": rider_capacity,
        },
    )
    if status != 200:
        raise RuntimeError(f"Failed to seed actors ({status}): {actors}")

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    metrics = SimMetrics()
    stop_event = threading.Event()
    ready_timestamps: Dict[str, float] = {}
    ts_lock = threading.Lock()

    # Track initial positions for 100 moving riders
    rider_positions = {
        r["id"]: [
            near["lat"] + random.uniform(-0.02, 0.02),
            near["lng"] + random.uniform(-0.02, 0.02),
        ]
        for r in riders
    }

    def rider_loop(rider: dict):
        rid = rider["id"]
        token = rider["token"]
        headers = {"Authorization": f"Bearer {token}"}
        while not stop_event.is_set():
            lat, lng = rider_positions[rid]
            lat += random.uniform(-0.0005, 0.0005)
            lng += random.uniform(-0.0005, 0.0005)
            rider_positions[rid] = [lat, lng]

            st, _, ms = http_json("POST", f"{base_url}/api/riders/{rid}/location", {"lat": lat, "lng": lng}, headers)
            metrics.record_http(st == 200, ms)

            st, offers_body, ms = http_json("GET", f"{base_url}/api/riders/{rid}/offers", headers=headers)
            metrics.record_http(st == 200, ms)

            if st == 200:
                for offer in offers_body.get("offers", []):
                    offer_id = offer["offer_id"]
                    order_id = offer["order_id"]
                    acc_st, acc_body, acc_ms = http_json(
                        "POST",
                        f"{base_url}/api/riders/{rid}/offers/{offer_id}/accept",
                        headers=headers,
                    )
                    metrics.record_http(acc_st in (200, 409), acc_ms)
                    if acc_st == 200:
                        with metrics.lock:
                            metrics.orders_assigned += 1
                            assigned_list = metrics.order_assigned_riders.setdefault(order_id, [])
                            assigned_list.append(rid)
                            if len(assigned_list) > 1:
                                metrics.duplicate_assignments += 1
                            metrics.rider_active_orders[rid] = metrics.rider_active_orders.get(rid, 0) + 1
                            if metrics.rider_active_orders[rid] > rider_capacity:
                                metrics.capacity_violations += 1
                        with ts_lock:
                            t_ready = ready_timestamps.get(order_id)
                        if t_ready:
                            with metrics.lock:
                                metrics.dispatch_latencies_ms.append((time.perf_counter() - t_ready) * 1000.0)

                        # Complete delivery shortly after acceptance to free capacity in 2-min sim
                        http_json("POST", f"{base_url}/api/orders/{order_id}/status", {"status": "PICKED_UP"}, headers)
                        http_json("POST", f"{base_url}/api/orders/{order_id}/status", {"status": "DELIVERED"}, headers)
                        with metrics.lock:
                            metrics.orders_delivered += 1
                            metrics.rider_active_orders[rid] = max(0, metrics.rider_active_orders[rid] - 1)
            time.sleep(0.5)

    def create_and_ready_order(idx: int):
        customer = customers[idx % len(customers)]
        restaurant = restaurants[idx % len(restaurants)]
        cust_headers = {
            "Authorization": f"Bearer {customer['token']}",
            "Idempotency-Key": f"sim-order-{idx}-{int(time.time())}",
        }
        rest_headers = {"Authorization": f"Bearer {restaurant['token']}"}

        st, order, ms = http_json(
            "POST",
            f"{base_url}/api/orders",
            {
                "restaurantId": restaurant["id"],
                "total": 25.00,
                "dropoffLat": near["lat"] + random.uniform(-0.015, 0.015),
                "dropoffLng": near["lng"] + random.uniform(-0.015, 0.015),
            },
            cust_headers,
        )
        metrics.record_http(st == 201, ms)
        if st != 201:
            return
        with metrics.lock:
            metrics.orders_created += 1
        order_id = order["id"]

        webhook_body = json.dumps(
            {
                "id": f"evt_sim_{order_id}",
                "type": "payment.succeeded",
                "data": {"order_id": order_id, "amount": 25.00},
            },
            separators=(",", ":"),
        ).encode("utf-8")
        wh_st, _, wh_ms = http_json(
            "POST",
            f"{base_url}/api/payments/webhook",
            headers={"Content-Type": "application/json", "X-Signature": sign_webhook(webhook_secret, webhook_body)},
            raw_body=webhook_body,
        )
        metrics.record_http(wh_st == 200, wh_ms)

        acc_st, _, acc_ms = http_json("POST", f"{base_url}/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest_headers)
        metrics.record_http(acc_st == 200, acc_ms)

        with ts_lock:
            ready_timestamps[order_id] = time.perf_counter()
        rdy_st, _, rdy_ms = http_json("POST", f"{base_url}/api/orders/{order_id}/status", {"status": "READY"}, rest_headers)
        metrics.record_http(rdy_st == 200, rdy_ms)
        if rdy_st == 200:
            with metrics.lock:
                metrics.orders_ready += 1

    start_time = time.perf_counter()
    with ThreadPoolExecutor(max_workers=riders_count + 32) as pool:
        rider_futures = [pool.submit(rider_loop, r) for r in riders]

        interval = duration_seconds / max(1, orders_count)
        order_futures = []
        for i in range(orders_count):
            order_futures.append(pool.submit(create_and_ready_order, i))
            time.sleep(interval)

        for f in as_completed(order_futures):
            f.result()

        # Allow remaining READY orders to be picked up & accepted
        deadline = time.perf_counter() + 15.0
        while time.perf_counter() < deadline:
            with metrics.lock:
                if metrics.orders_assigned >= metrics.orders_ready:
                    break
            time.sleep(0.5)

        stop_event.set()
        for rf in rider_futures:
            rf.result()

    elapsed = time.perf_counter() - start_time
    success_rate = (metrics.orders_assigned / metrics.orders_ready * 100.0) if metrics.orders_ready else 0.0
    report = {
        "riders": riders_count,
        "orders_target": orders_count,
        "orders_created": metrics.orders_created,
        "orders_ready": metrics.orders_ready,
        "orders_assigned": metrics.orders_assigned,
        "orders_delivered": metrics.orders_delivered,
        "assignment_success_rate_pct": round(success_rate, 2),
        "dispatch_throughput_orders_per_sec": round(metrics.orders_assigned / max(0.1, elapsed), 2),
        "avg_dispatch_latency_ms": round(statistics.mean(metrics.dispatch_latencies_ms), 2) if metrics.dispatch_latencies_ms else 0.0,
        "p95_dispatch_latency_ms": round(percentile(metrics.dispatch_latencies_ms, 95), 2),
        "p99_dispatch_latency_ms": round(percentile(metrics.dispatch_latencies_ms, 99), 2),
        "failed_requests": metrics.failed_requests,
        "duplicate_assignments": metrics.duplicate_assignments,
        "rider_capacity_violations": metrics.capacity_violations,
        "elapsed_seconds": round(elapsed, 2),
    }
    return report


def main():
    parser = argparse.ArgumentParser(description="Tomato Live Dispatch & Moving-Rider Simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--webhook-secret", default=os.environ.get("PAYMENT_WEBHOOK_SECRET", ""))
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--orders", type=int, default=300)
    parser.add_argument("--duration-seconds", type=float, default=120.0)
    parser.add_argument("--capacity", type=int, default=2)
    args = parser.parse_args()

    report = run_simulation(
        base_url=args.base_url,
        webhook_secret=args.webhook_secret,
        riders_count=args.riders,
        orders_count=args.orders,
        duration_seconds=args.duration_seconds,
        rider_capacity=args.capacity,
    )
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
