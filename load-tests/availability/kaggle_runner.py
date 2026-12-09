#!/usr/bin/env python3
"""
Kaggle CPU native availability & resilience before/after harness.

Runs both Baseline (commit f75202b) and Upgraded (current availability branch) natively on the
exact same Kaggle CPU Linux host (no Docker daemon required):
  - Native PostgreSQL 16 (Primary + Streaming Standby with pg_basebackup + pg_promote)
  - Native Redis (redis-edge + redis-app), RabbitMQ, Mailpit, HAProxy
  - Multi-instance Gateway & Backend/Read/Worker JVMs
  - k6 workload + live fault injection (backend restart, gateway restart, SMTP outage,
    redis-app outage, PostgreSQL primary failover, backup/restore DR drill, seat contention S3)
"""

from __future__ import annotations

import base64
import json
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from pathlib import Path
from typing import Any


def port_open(host: str, port: int, timeout: float = 1.0) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def wait_http_200(url: str, timeout_s: int = 90) -> bool:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as resp:
                if 200 <= resp.status < 300:
                    return True
        except Exception:
            pass
        time.sleep(1)
    return False


def http_get_text(url: str, timeout: float = 3.0) -> tuple[int, str]:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, str(exc)


def http_post_json(url: str, body: dict[str, Any], headers: dict[str, str] | None = None, timeout: float = 10.0) -> tuple[int, str, float]:
    data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method="POST")
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace"), (time.perf_counter() - started) * 1000.0
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", errors="replace"), (time.perf_counter() - started) * 1000.0
    except Exception as exc:
        return 0, str(exc), (time.perf_counter() - started) * 1000.0


def generate_rsa_pkcs8_and_x509_b64() -> tuple[str, str]:
    """Generates a 2048-bit RSA keypair using openssl and returns (private_pkcs8_b64, public_x509_b64)."""
    with tempfile.TemporaryDirectory() as tmp:
        priv_pem = Path(tmp) / "priv.pem"
        priv_der = Path(tmp) / "priv.der"
        pub_der = Path(tmp) / "pub.der"
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(priv_pem)], check=True)
        subprocess.run(["openssl", "pkcs8", "-topk8", "-inform", "PEM", "-outform", "DER", "-nocrypt", "-in", str(priv_pem), "-out", str(priv_der)], check=True)
        subprocess.run(["openssl", "rsa", "-pubout", "-in", str(priv_pem), "-outform", "DER", "-out", str(pub_der)], check=True)
        return (
            base64.b64encode(priv_der.read_bytes()).decode("ascii"),
            base64.b64encode(pub_der.read_bytes()).decode("ascii"),
        )


def parse_k6_summary(summary_path: Path) -> dict[str, Any]:
    data = json.loads(summary_path.read_text(encoding="utf-8"))
    metrics = data.get("metrics", {})

    def count(name: str) -> int:
        return int(metrics.get(name, {}).get("count", 0))

    c2 = count("http_2xx")
    c4 = count("http_4xx")
    c5 = count("http_5xx")
    cerr = count("http_conn_err")
    total = c2 + c4 + c5 + cerr
    avail = (100.0 * (c2 + c4) / total) if total > 0 else 0.0
    lat = metrics.get("ok_latency_ms", {})
    return {
        "total": total,
        "2xx": c2,
        "4xx": c4,
        "5xx": c5,
        "conn_err": cerr,
        "availability_pct": round(avail, 2),
        "p50_ms": round(float(lat.get("med", 0.0)), 2),
        "p95_ms": round(float(lat.get("p(95)", 0.0)), 2),
        "p99_ms": round(float(lat.get("p(99)", 0.0)), 2),
        "max_ms": round(float(lat.get("max", 0.0)), 2),
    }


def run_k6_probe(
    k6_bin: str,
    script_path: Path,
    out_summary: Path,
    env_vars: dict[str, str],
    fault_fn: Any | None = None,
    fault_delay_s: float = 8.0,
) -> dict[str, Any]:
    env = os.environ.copy()
    env.update(env_vars)
    proc = subprocess.Popen(
        [k6_bin, "run", "--summary-export", str(out_summary), str(script_path)],
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    fault_result: dict[str, Any] = {}
    if fault_fn is not None:
        def _trigger() -> None:
            time.sleep(fault_delay_s)
            fault_result["info"] = fault_fn()

        t = threading.Thread(target=_trigger, daemon=True)
        t.start()
        stdout, _ = proc.communicate()
        t.join(timeout=60)
    else:
        stdout, _ = proc.communicate()

    if proc.returncode not in (0, 99):
        raise RuntimeError(f"k6 failed ({proc.returncode}):\n{stdout[-2000:]}")
    parsed = parse_k6_summary(out_summary)
    if fault_result:
        parsed["fault"] = fault_result["info"]
    return parsed


def collect_hardware_manifest(java_bin: str, k6_bin: str) -> dict[str, Any]:
    lscpu_out = subprocess.check_output(["bash", "-lc", "lscpu || true"], text=True)
    mem_out = subprocess.check_output(["bash", "-lc", "free -m || true"], text=True)
    java_ver = subprocess.run([java_bin, "-version"], capture_output=True, text=True).stderr.splitlines()[0]
    k6_ver = subprocess.check_output([k6_bin, "version"], text=True).strip()
    return {
        "cpu_logical": os.cpu_count(),
        "lscpu": lscpu_out.strip(),
        "memory": mem_out.strip(),
        "java": java_ver,
        "k6": k6_ver,
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }


def terminate_proc(proc: subprocess.Popen[Any] | None, graceful_s: float = 25.0) -> None:
    if proc is None or proc.poll() is not None:
        return
    proc.send_signal(signal.SIGTERM)
    try:
        proc.wait(timeout=graceful_s)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=5)
