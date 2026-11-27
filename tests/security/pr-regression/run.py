#!/usr/bin/env python3
"""Check the private response cache policy against the checkout's disposable backend."""

import argparse
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import shutil
import signal
import sys
import tempfile
from urllib.request import parse_http_list

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
# The parent has a runner with the same basename, so import it from its directory.
sys.path.insert(0, str(HERE.parent))
from journeys import FixtureError, Journeys, PHONE
from run import Fixture, IMAGES, ROOT, java_environment, output
from traffic import exchange

CACHE_DIRECTIVES = {"no-store", "no-cache", "private", "public", "must-revalidate",
                    "proxy-revalidate", "max-age", "s-maxage", "immutable"}
SHA = re.compile(r"[0-9a-f]{40}")


def revision():
    tested = output("git", "rev-parse", "HEAD")
    context = {"event": os.environ.get("GITHUB_EVENT_NAME", "local"), "testedSha": tested,
               "baseSha": None, "headSha": None, "prNumber": None,
               "runId": None, "runAttempt": None}
    if context["event"] == "pull_request":
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        pr = event["pull_request"]
        context.update(baseSha=pr["base"]["sha"], headSha=pr["head"]["sha"],
                       prNumber=event["number"], runId=os.environ["GITHUB_RUN_ID"],
                       runAttempt=os.environ["GITHUB_RUN_ATTEMPT"])
        if (tested != os.environ["GITHUB_SHA"] or not SHA.fullmatch(context["baseSha"]) or
                not SHA.fullmatch(context["headSha"])):
            raise FixtureError("checkout verification")
    if output("git", "status", "--porcelain", "--untracked-files=all", "--", "src", "pom.xml", ".mvn", "mvnw"):
        raise FixtureError("backend build inputs differ from checkout")
    return context


def make_backend(fixture, evidence):
    env, java = java_environment()
    evidence["javaVersion"] = java
    build = fixture.temp / "build"
    build.mkdir()
    for name in ("src", ".mvn"):
        shutil.copytree(ROOT / name, build / name)
    for name in ("pom.xml", "mvnw"):
        shutil.copyfile(ROOT / name, build / name)
    process = fixture.start(["sh", "./mvnw", "-B", "-ntp", "-Dmaven.test.skip=true", "package"],
                            "build.log", cwd=build, env=env)
    if process.wait(timeout=600):
        raise FixtureError("maven package")
    jars = list((build / "target").glob("busbooking-*.jar"))
    if len(jars) != 1:
        raise FixtureError("packaged jar")
    evidence["images"] = {name: fixture.ensure_image(IMAGES[name]) for name in ("postgres", "mailpit")}
    db = fixture.postgres(evidence["images"]["postgres"])
    smtp, mail = fixture.mailpit(evidence["images"]["mailpit"])
    port = fixture.backend(jars[0], env, db, smtp)
    evidence["backendReady"] = True
    return Journeys(port, mail, set(), fixture.passwords, fixture.sql, progress=lambda _line: None)


def verified_login(journey, email, password, persona):
    code, _ = journey.otp(email)
    _data, verification = journey.verify_otp("verify-fixture", email, code)
    if verification.status != 204:
        raise FixtureError("fixture verification")
    journey.login(email, password, persona)


def seed_owner(journey):
    email, user_id = journey.register("pr-owner")
    verified_login(journey, email, journey.passwords["user"], "owner")
    return {"userId": user_id, "userEmail": email}


def create(journey, path, payload, persona="root"):
    response, _capture = exchange(journey.port, "POST", path, payload, journey.tokens[persona])
    if response.status != 201:
        raise FixtureError("fixture resource creation")
    data = response.data()
    journey.identifier(data)
    return data


def seed_booking(journey, identity):
    verified_login(journey, "root@security.example.com", journey.passwords["root"], "root")
    admin = "/api/admin"
    location = {"province": "Fixture Province", "address": "Fixture Street"}
    origin = create(journey, admin + "/locations", {**location, "name": "Fixture Origin"})["id"]
    destination = create(journey, admin + "/locations", {**location, "name": "Fixture Destination"})["id"]
    operator = create(journey, admin + "/operators", {"name": "Fixture Operator", "address": "Fixture Depot",
                      "email": "pr-operator@security.example.com", "phone": PHONE})["id"]
    route = create(journey, admin + "/routes", {"originId": origin, "destinationId": destination,
                   "estimatedDurationMinutes": 90})["id"]
    vehicle = create(journey, admin + "/vehicles", {"operatorId": operator, "licensePlate": "29B12345",
                     "vehicleType": "Coach", "seatCapacity": 3})["id"]
    departure = datetime.now(timezone.utc).replace(tzinfo=None, microsecond=0) + timedelta(days=2)
    trip_id = create(journey, admin + "/trips", {"routeId": route, "vehicleId": vehicle,
                     "departureTime": departure.isoformat(),
                     "arrivalTime": (departure + timedelta(hours=2)).isoformat(), "price": 125})["id"]
    payload = {"tripId": trip_id, "passengerName": "Fixture Passenger", "passengerPhone": PHONE, "quantity": 1}
    primary = create(journey, "/api/bookings", payload, "owner")
    # A second reservation of the same owner provides an isolated wrong-record control.
    alternative = create(journey, "/api/bookings", {**payload, "passengerName": "Fixture Alternate"}, "owner")
    if (primary["id"] == alternative["id"] or not isinstance(primary.get("bookingCode"), str) or
            journey.sql("SELECT user_id FROM bookings WHERE id = " + str(int(primary["id"]))) != str(identity["userId"])):
        raise FixtureError("fixture booking ownership")
    return {**identity, "bookingId": primary["id"], "bookingCode": primary["bookingCode"], "tripId": trip_id}


def receipt(case_id, status, reason, *, matches=None, cache_control=None):
    return {"caseId": case_id, "status": status, "reason": reason,
            "identityMatches": matches, "cacheControl": cache_control}


def check_response(journey, case, identity, directive):
    route = case["route"].format_map(identity)
    response, capture = exchange(journey.port, case["method"], route, token=journey.tokens["owner"])
    case_id = case["caseId"]
    if response.status != case["status"]:
        return receipt(case_id, "MISSING_EVIDENCE", "RESPONSE_STATUS_MISMATCH")
    if response.headers.get("content-type", "").partition(";")[0].strip().lower() != case["mediaType"]:
        return receipt(case_id, "MISSING_EVIDENCE", "RESPONSE_MEDIA_TYPE_MISMATCH")
    data = response.data()
    if not isinstance(data, dict):
        return receipt(case_id, "MISSING_EVIDENCE", "RESPONSE_JSON_MISSING")
    matches = all(type(data.get(key)) is type(identity[field]) and data[key] == identity[field]
                  for key, field in case["identity"].items())
    if not matches:
        return receipt(case_id, "MISSING_EVIDENCE", "RESPONSE_IDENTITY_MISMATCH", matches=False)

    # Keep only recognized directive names. Values and arbitrary parameters can contain private data.
    directives = {part.strip().lower() for header in capture["response"]["headers"]
                  if header["name"].lower() == "cache-control"
                  for part in parse_http_list(header["value"])}
    approved_names = {part.partition("=")[0].strip() for part in directives} & CACHE_DIRECTIVES
    if directive not in directives:
        approved_names.discard(directive)
        return receipt(case_id, "REGRESSION", "CACHE_NO_STORE_MISSING", matches=True,
                       cache_control=sorted(approved_names))
    return receipt(case_id, "PASS", "CACHE_NO_STORE_PRESENT", matches=True,
                   cache_control=sorted(approved_names))


def verify(document, requested, directive):
    if not isinstance(document, dict) or document.get("status") != "PASS":
        return 1
    fixture = document.get("fixture")
    cleanup = document.get("cleanup")
    rows = document.get("cases")
    if (not isinstance(fixture, dict) or fixture.get("backendReady") is not True or
            not isinstance(cleanup, dict) or cleanup.get("processes") is not True or
            cleanup.get("containers") is not True or cleanup.get("error") or
            not isinstance(rows, list) or not requested or len(rows) != len(requested)):
        return 1
    for row, case_id in zip(rows, requested, strict=True):
        if (not isinstance(row, dict) or row.get("caseId") != case_id or
                row.get("status") != "PASS" or row.get("reason") != "CACHE_NO_STORE_PRESENT" or
                row.get("identityMatches") is not True or
                not isinstance(row.get("cacheControl"), list) or directive not in row["cacheControl"] or
                any(not isinstance(name, str) or name not in CACHE_DIRECTIVES for name in row["cacheControl"])):
            return 1
    return 0


def abort(*_arguments):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--out", type=Path, help="new directory for the filtered receipt")
    mode.add_argument("--verify", type=Path, help="read back a receipt and check its gate")
    manifest = json.loads((HERE / "cases.json").read_text())
    by_id = {item["caseId"]: item for item in manifest["cases"]}
    if len(by_id) != len(manifest["cases"]) or set(by_id) != {"profile-read", "booking-read-owner"}:
        parser.error("case manifest must contain both independent obligations")
    parser.add_argument("--case", choices=by_id, help="run only this case")
    args = parser.parse_args()
    requested = [args.case] if args.case else list(by_id)
    if args.verify:
        try:
            document = json.loads(args.verify.read_text())
        except (OSError, ValueError):
            print("Unable to read the receipt", file=sys.stderr)
            return 1
        if verify(document, requested, manifest["requireCacheDirective"]):
            print("Receipt does not satisfy the requested PASS contract", file=sys.stderr)
            return 1
        print(json.dumps(document, indent=2))
        return 0

    args.out.mkdir(parents=True, exist_ok=False)
    evidence = {"criterionId": manifest["criterionId"], "fixture": {"backendReady": False},
                "revisions": {}, "cleanup": {}, "cases": []}
    stage = "CHECKOUT"
    signal.signal(signal.SIGTERM, abort)
    with tempfile.TemporaryDirectory(prefix="bus-pr-regression-") as temporary:
        fixture = Fixture(Path(temporary))
        try:
            evidence["revisions"] = revision()
            stage = "BACKEND"
            journey = make_backend(fixture, evidence["fixture"])
            stage = "SEED_OWNER"
            identity = seed_owner(journey)
            for case_id in requested:
                stage = "SEED_BOOKING" if case_id == "booking-read-owner" else "HTTP"
                try:
                    case_identity = seed_booking(journey, identity) if case_id == "booking-read-owner" else identity
                    stage = "HTTP"
                    result = check_response(journey, by_id[case_id], case_identity, manifest["requireCacheDirective"])
                except Exception:
                    result = receipt(case_id, "EXECUTION_ERROR", stage + "_ERROR")
                evidence["cases"].append(result)
        except (Exception, KeyboardInterrupt):
            complete = {item["caseId"] for item in evidence["cases"]}
            evidence["cases"].extend(receipt(case_id, "EXECUTION_ERROR", stage + "_ERROR")
                                     for case_id in requested if case_id not in complete)
        finally:
            try:
                cleanup_errors = fixture.cleanup(evidence["cleanup"])
                if cleanup_errors:
                    evidence["cleanup"]["error"] = "FIXTURE_CLEANUP_ERROR"
            except Exception:
                evidence["cleanup"]["error"] = "FIXTURE_CLEANUP_ERROR"
    evidence["status"] = "PASS"
    status = verify(evidence, requested, manifest["requireCacheDirective"])
    if status:
        evidence["status"] = "FAIL"
    result_path = args.out / "receipt.json"
    result_path.write_text(json.dumps(evidence, indent=2) + "\n")
    for case in evidence["cases"]:
        print(case["caseId"], case["status"], case["reason"])
    print(result_path)
    return status


if __name__ == "__main__":
    raise SystemExit(main())
