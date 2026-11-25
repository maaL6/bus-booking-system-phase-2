#!/usr/bin/env python3
"""Run the Bus Booking security suite with disposable, loopback-only fixtures."""
import argparse
import base64
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import tempfile
import sys
import time
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True

from journeys import FixtureError, Journeys, TTL
from traffic import archive, exchange, filter_alerts, reconcile
from assessment import ACCEPTANCE_POLICY, assess, inventory, validate_manifest, api_scope, ui_evidence, case_group

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OPENAPI = ROOT / "docs/openapi.json"
SCOPE = ROOT / "docs/security-assessment-scope.md"
MANIFEST = HERE / "scope.json"
IMAGES = {
    "postgres": "postgres:16-alpine",
    "mailpit": "axllent/mailpit:v1.27.8",
    "zap": "zaproxy/zap-stable:2.17.0",
}


class StageError(Exception):
    pass


def emit(stage):
    print(stage, flush=True)


def output(*cmd, timeout=30):
    process = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, timeout=timeout)
    if process.returncode:
        raise StageError("command_failed")
    return process.stdout.strip()


def logged(cmd, path, *, cwd=ROOT, env=None):
    with path.open("w") as log:
        return subprocess.Popen(cmd, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def wait_for(check, timeout, error):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            if check():
                return
        except (OSError, StageError):
            pass
        time.sleep(0.5)
    raise StageError(error)


def java_environment():
    env = {name: value for name, value in os.environ.items()
           if not name.startswith(("SPRING_", "TEST_DB_", "BOOTSTRAP_", "AUTH_", "JWT_", "SMTP_", "DB_", "SERVER_", "LOGGING_", "MANAGEMENT_"))
           and name not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "MAVEN_ARGS", "MAVEN_OPTS",
                            "DEBUG", "TRACE",
                            "EMAIL_OTP_SECRET", "CORS_ALLOWED_ORIGINS", "API_DOCS_ENABLED"}}
    if not env.get("JAVA_HOME") and Path("/usr/libexec/java_home").exists():
        env["JAVA_HOME"] = output("/usr/libexec/java_home", "-v", "21")
    if env.get("JAVA_HOME"):
        env["PATH"] = str(Path(env["JAVA_HOME"]) / "bin") + os.pathsep + env["PATH"]
    java = subprocess.run(["java", "-version"], env=env, capture_output=True, text=True, timeout=15)
    version = re.search(r'version "(21[\d.+-]*)"', java.stderr)
    if java.returncode or not version:
        raise StageError("jdk_21_required")
    return env, version[1]


class Fixture:
    def __init__(self, temp):
        self.temp = temp
        self.prefix = "bus-security-" + secrets.token_hex(6)
        self.containers = []
        self.processes = []
        self.passwords = {role: "Fixture!" + secrets.token_urlsafe(21) for role in ("db", "root", "user", "wrong")}
        self.jwt_key = base64.b64encode(secrets.token_bytes(36)).decode()
        self.otp_key = base64.b64encode(secrets.token_bytes(36)).decode()

    def ensure_image(self, image):
        try:
            image_id = output("docker", "image", "inspect", "--format", "{{.Id}}", image)
        except StageError:
            pull = self.start(["docker", "pull", image], "image-pull.log")
            if pull.wait(timeout=600):
                raise StageError("image_pull_failed")
            image_id = output("docker", "image", "inspect", "--format", "{{.Id}}", image)
        return image_id

    def service(self, kind, image, params, variables=None):
        name = self.prefix + "-" + kind
        self.containers.append(name)
        env = {**os.environ, **(variables or {})}
        command = ["docker", "run", "-d", "--name", name]
        for key in variables or {}:
            command += ["-e", key]
        process = self.start([*command, *params, image], kind + "-start.log", env=env)
        if process.wait(timeout=45):
            raise StageError(kind + "_start_failed")
        return name

    def start(self, cmd, log, **options):
        process = logged(cmd, self.temp / log, **options)
        self.processes.append(process)
        return process

    def port(self, name, internal):
        address = output("docker", "port", name, str(internal) + "/tcp")
        if not re.fullmatch(r"127\.0\.0\.1:[0-9]+", address):
            raise StageError("fixture_port_is_not_loopback")
        return int(address.rsplit(":", 1)[-1])

    def postgres(self, image):
        self.db = self.service("postgres", image, ["-p", "127.0.0.1::5432"],
                              {"POSTGRES_DB": "security_live", "POSTGRES_USER": "fixture",
                               "POSTGRES_PASSWORD": self.passwords["db"]})
        wait_for(lambda: output("docker", "exec", self.db, "pg_isready", "-h", "127.0.0.1",
                                "-U", "fixture", "-d", "security_live"), 75, "postgres_readiness")
        self.sql("CREATE DATABASE busbooking_test")
        return self.port(self.db, 5432)

    def sql(self, statement):
        return output("docker", "exec", self.db, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                      "-U", "fixture", "-d", "security_live", "-c", statement)

    def mailpit(self, image):
        name = self.service("mailpit", image, ["-p", "127.0.0.1::1025", "-p", "127.0.0.1::8025"])
        smtp, api = self.port(name, 1025), self.port(name, 8025)
        wait_for(lambda: exchange(api, "GET", "/api/v1/messages")[0].status == 200, 40, "mailpit_readiness")
        return smtp, api

    def backend(self, jar, base_env, db_port, smtp):
        env = {**base_env, "SPRING_PROFILES_ACTIVE": "dev", "SERVER_PORT": "0", "SERVER_ADDRESS": "127.0.0.1",
               "DB_URL": f"jdbc:postgresql://127.0.0.1:{db_port}/security_live", "DB_USERNAME": "fixture",
               "DB_PASSWORD": self.passwords["db"], "JWT_SECRET": self.jwt_key, "EMAIL_OTP_SECRET": self.otp_key,
               "JWT_EXPIRATION_MS": str(TTL * 1000), "SMTP_PORT": str(smtp), "API_DOCS_ENABLED": "true",
               "BOOTSTRAP_SUPER_ADMIN_ENABLED": "true", "BOOTSTRAP_SUPER_ADMIN_EMAIL": "root@security.example.com",
               "BOOTSTRAP_SUPER_ADMIN_PASSWORD": self.passwords["root"],
               "BOOTSTRAP_SUPER_ADMIN_FULL_NAME": "Fixture Root", "BOOTSTRAP_SUPER_ADMIN_PHONE": "0901234567"}
        backend = self.start(["java", "-Duser.timezone=UTC", "-jar", str(jar)], "app.log", env=env)

        def port_ready():
            if backend.poll() is not None:
                raise FixtureError("application exited at startup")
            match = re.search(r"Tomcat started on port (\d+)", (self.temp / "app.log").read_text(errors="replace"))
            if match:
                port = int(match[1])
                if exchange(port, "GET", "/api/locations")[0].status == 200:
                    self.app_port = port
                    return True
            return False

        wait_for(port_ready, 90, "backend_readiness")
        return self.app_port

    def cleanup(self, checks):
        problems = []
        for process in reversed(self.processes):
            if process.poll() is None:
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait(timeout=10)
                except ProcessLookupError:
                    process.wait(timeout=10)
                except (OSError, subprocess.TimeoutExpired):
                    problems.append("process_cleanup")
        checks["processes"] = all(process.poll() is not None for process in self.processes)
        for name in reversed(self.containers):
            try:
                subprocess.run(["docker", "rm", "-f", "-v", name], capture_output=True, timeout=30)
            except (OSError, subprocess.TimeoutExpired):
                problems.append("container_remove")
        leftover = output("docker", "ps", "-aq", "--filter", "name=" + self.prefix) if self.containers else ""
        checks["containers"] = not leftover
        if leftover:
            problems.append("container_cleanup")
        return problems


def maven_summary(directory, *, partial=False):
    cases = {}
    for file in sorted(directory.glob("TEST-*.xml")):
        try:
            suite = ET.parse(file).getroot()
        except (ET.ParseError, OSError):
            if not partial:
                raise
            continue
        for case in suite.findall("testcase"):
            name = f"{case.get('classname').rsplit('.', 1)[-1]}#{case.get('name')}"
            if case.find("failure") is not None or case.find("error") is not None:
                status = "FAIL"
            elif case.find("skipped") is not None:
                status = "MISSING"
            else:
                status = "PASS"
            cases[name] = status
    return cases


def scan(fixture, entries, scope, image):
    directory = fixture.temp / "zap"
    directory.mkdir()
    plan = directory / "zap.yaml"
    shutil.copyfile(fixture.temp / "zap-plan.yaml", plan)
    sent = archive(entries)
    (directory / "traffic.har").write_text(json.dumps(sent))
    # The private parent is mode 0700. The ZAP UID can write only inside the mount.
    directory.chmod(0o777)
    name = fixture.prefix + "-zap"
    fixture.containers.append(name)
    process = fixture.start(["docker", "run", "--rm", "--name", name, "--network", "none",
                             "-v", f"{directory}:/zap/wrk", "--entrypoint", "sh", image,
                             "-c", "ls /zap/plugin > /zap/wrk/addons.txt && "
                             "zap.sh -cmd -config autoupdate.checkOnStart=false -autorun /zap/wrk/zap.yaml"],
                            "zap.log")
    code = process.wait(timeout=720)
    result = {"exit_code": code, "method": "passive", "self_check": False, "alerts": [], "addons_bundled": [],
              "sent": len(sent["log"]["entries"]), "operations": [], "status": "MISSING"}
    if (directory / "addons.txt").is_file():
        result["addons_bundled"] = [name for name in (directory / "addons.txt").read_text().splitlines()
                                    if re.fullmatch(r"(pscanrules|pscan|automation|exim|reports)-[\w.-]+\.zap", name)]
    if (directory / "processed.har").is_file():
        exported = json.loads((directory / "processed.har").read_text())
        result.update(reconcile(sent["log"]["entries"], exported["log"]["entries"], scope))
    if (directory / "alerts.json").is_file():
        raw = json.loads((directory / "alerts.json").read_text())
        result["version"] = str(raw.get("@version", "unknown"))
        result["self_check"], result["alerts"] = filter_alerts(raw, scope)
    if code == 0 and result["self_check"] and result.get("missing") == 0 and result.get("unexpected") == 0:
        result["status"] = "PASS"
    return result


def stage_timeout(*_):
    raise StageError("stage_timeout")


def section(report, name, action, *, timeout=None, category="tool"):
    emit(name)
    started = time.monotonic()
    report["stages"][name] = {"status": "MISSING", "reason": "stage_incomplete", "category": category,
                              "timeout_seconds": timeout}
    if timeout:
        signal.setitimer(signal.ITIMER_REAL, timeout)
    try:
        result = action()
        report["stages"][name].update(status="PASS", reason=None)
        return result
    except (StageError, FixtureError, OSError, ValueError, KeyError, TypeError, ET.ParseError, subprocess.TimeoutExpired) as error:
        stage = report["stages"][name]
        stage.update(error=type(error).__name__, reason=str(error) if isinstance(error, StageError) else None)
        if isinstance(error, FixtureError):
            stage.update(category="fixture")
        emit(f"{name}: MISSING")
        return None
    finally:
        if timeout:
            signal.setitimer(signal.ITIMER_REAL, 0)
        report["stages"][name]["seconds"] = round(time.monotonic() - started, 2)


def metadata():
    status = output("git", "status", "--porcelain", "--untracked-files=all")
    return {
        "sha": output("git", "rev-parse", "HEAD"),
        "dirty": bool(status), "checkout_status_sha256": hashlib.sha256(status.encode()).hexdigest(),
        "repository_openapi_sha256": digest(OPENAPI), "scope_sha256": digest(SCOPE), "manifest_sha256": digest(MANIFEST),
        "zap_plan_sha256": digest(HERE / "zap.yaml"),
        "suite_files_sha256": {str(path.relative_to(ROOT)): digest(path)
                               for path in sorted(HERE.iterdir()) if path.is_file()},
        "maven_distribution": re.search(r"apache-maven-([\d.]+)-bin",
            (ROOT / ".mvn/wrapper/maven-wrapper.properties").read_text())[1],
        "github_run_id": os.environ.get("GITHUB_RUN_ID") if os.environ.get("GITHUB_RUN_ID", "").isdigit() else None,
        "github_run_attempt": os.environ.get("GITHUB_RUN_ATTEMPT") if os.environ.get("GITHUB_RUN_ATTEMPT", "").isdigit() else None,
    }


def run(report, temp, fixture, manifest):
    mode = report["mode"]
    selected = report["selected_case"]
    group = case_group(manifest, selected) if selected else None
    long = mode == "long" or group in {"race", "jwt", "otp", "rate_recovery", "long_auth"}
    quick = mode == "quick"
    scan_required = not quick and not selected
    report["docker_version"] = section(report, "docker", lambda: output("docker", "version", "--format",
                                       "{{.Server.Version}}"), timeout=35)
    if not report["docker_version"]:
        return
    java = section(report, "java", java_environment, timeout=50)
    if not java:
        return
    env, report["java_version"] = java
    maven_dir = temp / "maven"
    maven_dir.mkdir()
    for path in ("src", ".mvn"):
        shutil.copytree(ROOT / path, maven_dir / path)
    for path in ("pom.xml", "mvnw"):
        shutil.copyfile(ROOT / path, maven_dir / path)

    def build():
        process = fixture.start(["sh", "./mvnw", "-B", "-DskipTests", "package"], "build.log",
                                cwd=maven_dir, env=env)
        if process.wait(timeout=600):
            raise StageError("maven_package_failed")
        jar = next((maven_dir / "target").glob("busbooking-*.jar"), None)
        if jar is None:
            raise StageError("packaged_jar_missing")
        report["backend_jar_sha256"] = digest(jar)
        return jar

    jar = section(report, "maven_package", build, timeout=610)
    if jar is None:
        return
    for name, image in IMAGES.items():
        if name == "zap" and not scan_required:
            continue
        report["images"][name] = {"reference": image,
                                  "id": section(report, "image_" + name, lambda: fixture.ensure_image(image), timeout=640)}
    images = {name: item["id"] for name, item in report["images"].items()}
    db_port = section(report, "postgres", lambda: fixture.postgres(images["postgres"]), timeout=125, category="fixture") if images["postgres"] else None
    mail = section(report, "mailpit", lambda: fixture.mailpit(images["mailpit"]), timeout=90, category="fixture") if images["mailpit"] else None
    if db_port and not selected:
        test_env = {**env, "TEST_DB_URL": f"jdbc:postgresql://127.0.0.1:{db_port}/busbooking_test",
                    "TEST_DB_USERNAME": "fixture", "TEST_DB_PASSWORD": fixture.passwords["db"],
                    "SPRING_APPLICATION_JSON": json.dumps({"jwt": {"secret": fixture.jwt_key},
                        "auth": {"email-otp-secret": fixture.otp_key}})}
        command = ["sh", "./mvnw", "-B"]
        if quick:
            command.append("-Dtest=" + ",".join(manifest["quick"]["maven_classes"]))
        def collect():
            maven = fixture.start([*command, "test"], "maven.log", cwd=maven_dir, env=test_env)
            code = maven.wait(timeout=600)
            report["maven"] = maven_summary(maven_dir / "target/surefire-reports")
            if not report["maven"]:
                raise StageError("surefire_evidence_missing")
            if code and "FAIL" not in report["maven"].values():
                raise StageError("maven_incomplete")
            if quick:
                classes = {case.split("#", 1)[0] for case in report["maven"] if report["maven"][case] != "MISSING"}
                if set(manifest["quick"]["maven_classes"]) - classes:
                    raise StageError("quick_maven_classes_missing")
            return code

        report["maven_exit"] = section(report, "maven_tests", collect, timeout=610)
    if db_port and mail:
        smtp, mail_api = mail
        port = section(report, "backend", lambda: fixture.backend(jar, env, db_port, smtp),
                       timeout=100, category="fixture")

        def get_openapi():
            response, _ = exchange(port, "GET", "/v3/api-docs")
            if response.status != 200 or not isinstance(response.data(), dict):
                raise StageError("live_openapi_unavailable")
            openapi = response.data()
            report["openapi_sha256"] = hashlib.sha256(json.dumps(
                {key: value for key, value in openapi.items() if key != "servers"},
                sort_keys=True, separators=(",", ":")).encode()).hexdigest()
            report["scope"] = api_scope(openapi)
            declared = set(manifest["operations"])
            actual = set(report["scope"]["operations"])
            report["scope"]["manifest_added"] = sorted(actual - declared)
            report["scope"]["manifest_removed"] = sorted(declared - actual)
            if actual != declared:
                raise StageError("live_openapi_differs_from_manifest")
            return openapi

        openapi = section(report, "runtime_openapi", get_openapi, timeout=20, category="fixture") if port else None
        if openapi:
            scope = set(report["scope"]["operations"])
            journeys = Journeys(port, mail_api, scope, fixture.passwords, fixture.sql,
                                progress=emit, ownership=manifest["ownership"],
                                required_response=manifest.get("required_response_assertions"))
            report["http"] = journeys.results

            def traffic_run():
                journeys.auth(long)
                if not selected or group == "profile":
                    journeys.profile()
                if not selected or group in {"catalog", "booking", "finish", "race"}:
                    journeys.catalog()
                if not selected or group in {"booking", "finish"}:
                    journeys.booking()
                if long and (not selected or group == "race"):
                    cycle = int(next(part for part in selected.split("-") if part.isdigit())) if selected else None
                    journeys.long_concurrency(cycle)
                if not selected or group == "finish":
                    journeys.finish()
                if not selected or group in {"rate", "rate_recovery"}:
                    return journeys.rate()
                return True

            try:
                deadline = section(report, "http_journeys", traffic_run, timeout=160, category="fixture")
                if deadline and long and (not selected or group in {"jwt", "otp", "rate_recovery"}):
                    section(report, "http_long_temporal", lambda: journeys.long_temporal(deadline, group),
                            timeout=680, category="fixture")
                if scan_required and images.get("zap") and journeys.entries:
                    report["zap"] = section(report, "zap",
                        lambda: scan(fixture, journeys.entries, scope, images["zap"]), timeout=730) or {}
            finally:
                report["last_http_step"] = journeys.last_progress
                report["http_exchange_count"] = len(journeys.entries)
                logs = (temp / "app.log").read_text(errors="replace")
                report["static"].update(inventory(ROOT, openapi, logs, journeys.markers, fixture, journeys.entries))


def write_json(path, data):
    pending = path.with_suffix(".tmp")
    pending.write_text(json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
    pending.replace(path)


def write_report(directory, report):
    coverage = report["coverage"]
    maven = Counter(report["maven"].values())
    alerts = report.get("zap", {}).get("alerts", [])
    frontend = report["frontend"]
    spider = frontend["client_spider"]

    def count(item):
        denominator = item["declared"]
        return f"{item['observed']}/{denominator}" if denominator is not None else f"{item['observed']}/chưa xác định"

    rows = [
        "# Đánh giá bảo mật Bus Booking", "",
        f"- Gate thực thi **{report['gate']}** · Nghiệm thu **{report['acceptance']}** · Chế độ `{report['mode']}`",
        f"- Lượt `{report['run_id']}` · Revision BE `{report['sha']}` · checkout có thay đổi {report['dirty']}",
        f"- Tiêu chí có bằng chứng đánh giá {count(coverage['criteria'])} · {coverage['criteria']['statuses']}",
        f"- Operation HTTP có assertion đạt {count(coverage['http_operations'])}",
        f"- Operation có traffic ZAP đối soát {count(coverage['zap_operations'])}",
        f"- Tình huống HTTP có assertion đạt {count(coverage['http_situations'])}",
        f"- Đối chứng quan hệ sở hữu {count(coverage['ownership_situations'])}",
        f"- Maven {maven['PASS']} PASS, {maven['FAIL']} FAIL, {maven['MISSING']} MISSING",
        f"- ZAP thụ động {report.get('zap', {}).get('status', 'MISSING')} · {len(alerts)} nhóm",
        f"- Baseline {report['baseline']['status']}",
        f"- Cleanup **{report['cleanup']}** · {report['duration_seconds']:.1f}s toàn lượt",
        "", "## Phiên và frontend", "",
        f"- Client Spider **{spider['status']}** · {count(spider)} màn hình",
        f"- E2E qua ZAP **{frontend['e2e']['status']}** · {frontend['reason']}",
    ]
    for role, spec in frontend["e2e"]["roles"].items():
        session = report["http_sessions"][role]
        rows.append(f"- {role} · phiên HTTP **{session['status']}** · E2E **{spec['status']}** {count(spec)} luồng")
    rows += ["", "## Giai đoạn", ""]
    rows += [f"- `{stage}` **{item['status']}** · {item.get('seconds', 0):.2f}s · {item['category']}"
             + (f" · {item['reason']}" if item.get("reason") else "")
             for stage, item in report["stages"].items()]
    rows += ["", "## Tiêu chí", ""]
    rows += [f"- `{key}` **{value['status']}** · {value['title']}" for key, value in report["criteria"].items()]
    rows += ["", "## Điều kiện nghiệm thu chưa đạt", ""]
    rows += [f"- `{item['id']}` **{item['status']}**" + (f" · {item['reason']}" if item.get("reason") else "")
             for item in report["security_acceptance"]["blockers"]]
    rows += ["", "## Ca cần chú ý", ""]
    rows += [f"- `{case}` **{status}**" for case, status in report["http_case_status"].items() if status != "PASS"]
    rows += [f"- Maven `{test}` **{status}**" for test, status in report["maven"].items() if status != "PASS"]
    rows += ["", "## Lệch hợp đồng", ""]
    rows += [f"- `{item['operation']}` **{item['runtime_status']}** · HTTP quan sát {item['observed_http']}"
             + (f" · OpenAPI {item['openapi_success']} · hợp đồng {item['contract_success']}"
                if "contract_success" in item else f" · {item['contract_note']}")
             for item in report["contract_drift"]]
    rows += ["", "## Cảnh báo ZAP", ""]
    rows += [f"- Rule `{alert['rule_id']}` · risk {alert['risk']} · confidence {alert['confidence']} · "
             f"`{alert['operation']}` · {alert['instances']} instance · {alert['baseline']} · {alert['triage']['status']}"
             for alert in alerts]
    rows += ["", "## Checklist nhận ca", "",
             "- [ ] Kiểm gate, revision, digest, thời lượng, mốc kết thúc và cleanup.",
             "- [ ] Đối chiếu operation, tình huống, bốn vai trò và bằng chứng frontend còn thiếu.",
             "- [ ] Đối chiếu baseline tương thích. Gán người xử lý và bước kiểm lại cho mỗi cảnh báo mới.",
             "- [ ] Mở ca FAIL/MISSING và bằng chứng REVIEW. Ghi quyết định nghiệm thu."]
    (directory / "summary.md").write_text("\n".join(rows) + "\n")
    write_json(directory / "results.json", report)


def write_manifest(directory, report):
    fields = ("run_id", "started_at", "finished_at", "mode", "selected_case", "owner", "triage_owner", "expected_minutes",
              "sha", "dirty", "checkout_status_sha256", "backend_jar_sha256", "scope_sha256", "manifest_sha256",
              "openapi_sha256", "repository_openapi_sha256", "zap_plan_sha256", "suite_files_sha256", "images",
              "java_version", "python_version", "docker_version", "maven_distribution", "github_run_id",
              "github_run_attempt")
    data = {key: report.get(key) for key in fields}
    data["frontend"] = {key: report["frontend"][key]
                        for key in ("revision", "start_command", "status", "reason")}
    zap = report.get("zap", {})
    data["zap"] = {key: zap.get(key) for key in ("version", "addons_bundled", "method")}
    data["acceptance_policy"] = ACCEPTANCE_POLICY
    write_json(directory / "manifest.json", data)


def interrupt(*_):
    raise KeyboardInterrupt


def exit_code(report, require_acceptance):
    execution_code = {"PASS": 0, "FAIL": 1, "MISSING": 2}[report["gate"]]
    return execution_code or (3 if require_acceptance and report["acceptance"] != "PASS" else 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--long", action="store_true", help="alias for --mode long")
    modes.add_argument("--mode", choices=("quick", "full", "long"))
    parser.add_argument("--case", help="rerun a named HTTP or PostgreSQL case with its dependencies")
    parser.add_argument("--owner", help="operator identifier for the run manifest")
    parser.add_argument("--triage-owner", help="person or team responsible for passive alert review")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--baseline", type=Path, help="reviewed baseline under an identical ZAP configuration")
    parser.add_argument("--require-acceptance", action="store_true",
                        help="return 3 when execution passes but security acceptance does not")
    parser.add_argument("--validate", action="store_true", help="validate scope and evidence references without fixtures")
    args = parser.parse_args()
    manifest = json.loads(MANIFEST.read_text())
    openapi = json.loads(OPENAPI.read_text())
    snapshot = api_scope(openapi)
    scope, exclusions = snapshot["operations"], snapshot["excluded"]
    validate_manifest(ROOT, manifest, scope, SCOPE)
    if args.validate:
        emit(f"{len(manifest['criteria'])} criteria, {len(scope)} API operations, {len(exclusions)} excluded operations")
        return 0
    if args.case and not case_group(manifest, args.case):
        parser.error("unknown HTTP/PostgreSQL case ID")
    if args.output and (args.output.exists() and
                        (not args.output.is_dir() or any(args.output.iterdir()))):
        parser.error("--output must be new or empty to preserve earlier evidence")
    if args.baseline and (args.case or args.mode == "quick"):
        parser.error("--baseline requires a complete full or long run")
    mode = "long" if args.long else args.mode or "full"
    report = {**metadata(), "mode": "case" if args.case else mode, "selected_case": args.case,
              "owner": args.owner, "triage_owner": args.triage_owner or args.owner or "security-reviewer",
              "expected_minutes": manifest["expected_minutes"]["case" if args.case else mode],
              "python_version": sys.version.split()[0], "images": {}, "stages": {}, "http": [], "maven": {},
              "static": inventory(ROOT, openapi), "openapi_sha256": None,
              "scope": {"operations": [], "excluded": [], "status": "MISSING", "repository_expected_count": len(scope)},
              "frontend": ui_evidence(manifest["frontend"]),
              "capabilities": {
                  "active_scan": {"status": "MISSING", "reason": "outside_this_measurement"},
                  "authenticated_active_dast": {"status": "MISSING", "reason": "no_verified_active_scan_evidence"},
              }}
    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGALRM, stage_timeout)
    start = time.monotonic()
    temp = tempfile.TemporaryDirectory(prefix="bus-booking-security-")
    fixture = Fixture(Path(temp.name))
    shutil.copyfile(HERE / "zap.yaml", fixture.temp / "zap-plan.yaml")
    report["run_id"] = fixture.prefix
    report["started_at"] = datetime.now(timezone.utc).isoformat()
    directory = args.output or ROOT / "target/security" / fixture.prefix
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    write_manifest(directory, report)
    emit(f"{fixture.prefix} · {directory}")
    cleanup_errors = []
    try:
        section(report, "assessment", lambda: run(report, fixture.temp, fixture, manifest))
    except KeyboardInterrupt:
        report["interrupted"] = True
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        cleanup_start = time.monotonic()
        emit("cleanup")
        report["cleanup_checks"] = {"temporary_files": False, "containers": False, "processes": False}
        try:
            cleanup_errors.extend(fixture.cleanup(report["cleanup_checks"]))
        except (OSError, StageError, subprocess.TimeoutExpired):
            cleanup_errors.append("docker_cleanup_verification")
        surefire = fixture.temp / "maven/target/surefire-reports"
        if report.get("maven_exit") is None and surefire.is_dir():
            section(report, "maven_partial_results", lambda: report["maven"].update(
                maven_summary(surefire, partial=True)), timeout=30)
        try:
            temp.cleanup()
            report["cleanup_checks"]["temporary_files"] = not fixture.temp.exists()
            if not report["cleanup_checks"]["temporary_files"]:
                cleanup_errors.append("temporary_files_cleanup")
        except OSError:
            cleanup_errors.append("temporary_files_cleanup")
    report["cleanup"] = "FAIL" if cleanup_errors else "PASS"
    report["cleanup_errors"] = cleanup_errors
    report["stages"]["cleanup"] = {"status": report["cleanup"], "category": "cleanup",
                                   "seconds": round(time.monotonic() - cleanup_start, 2)}
    report["finished_at"] = datetime.now(timezone.utc).isoformat()
    report["duration_seconds"] = round(time.monotonic() - start, 2)
    assess(report, manifest, args.baseline)
    write_manifest(directory, report)
    write_report(directory, report)
    emit(f"Security acceptance {report['acceptance']}")
    emit(f"{report['gate']} · {directory / 'summary.md'}")
    return exit_code(report, args.require_acceptance)


if __name__ == "__main__":
    raise SystemExit(main())
