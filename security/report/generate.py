"""Render a Markdown report from existing GitHub Actions artifacts."""

import argparse
import io
import json
import re
import subprocess
from collections import defaultdict
from pathlib import Path, PurePosixPath
from urllib.parse import urlsplit
from zipfile import ZipFile


WORKFLOWS = {
    "Active DAST": ("active-dast.yaml", "zap-baseline.yml"),
    "Passive DAST": ("passive-dast.yaml", "zap-security.yml"),
    "SAST": ("sast.yaml", "semgrep-classroom.yml"),
}
ARTIFACTS = {
    "Active DAST": ("active-report.json", ("zap-active-report",)),
    "Passive DAST": ("zap-report.json", ("zap-evidence-clean-1", "zap-evidence-clean-2")),
    "SAST": ("verdict.json", ("semgrep-candidate-1", "semgrep-candidate-2")),
}


def gh(*args):
    return subprocess.check_output(["gh", "api", *args])


def pages(endpoint, key):
    return [
        item
        for page in json.loads(gh("--paginate", "--slurp", endpoint))
        for item in page[key]
    ]


def latest_runs(repo, sha):
    runs = pages(
        f"repos/{repo}/actions/runs?branch=security&head_sha={sha}&per_page=100",
        "workflow_runs",
    )
    selected = {}
    for name, paths in WORKFLOWS.items():
        candidates = [
            run for run in runs
            if PurePosixPath(run["path"].split("@", 1)[0]).name in paths
            and run["head_sha"] == sha
            and run["head_branch"] == "security"
            and run["head_repository"]["full_name"].lower() == repo.lower()
        ]
        if candidates:
            selected[name] = max(candidates, key=lambda run: (run["created_at"], run["id"]))
    return selected


def source_reports(repo, run, name):
    filename, expected_names = ARTIFACTS[name]
    available = pages(
        f"repos/{repo}/actions/runs/{run['id']}/artifacts?per_page=100", "artifacts"
    )
    for artifact_name in expected_names:
        matches = [item for item in available if item["name"] == artifact_name]
        if not matches:
            yield artifact_name, None, None
            continue

        artifact = max(matches, key=lambda item: (item["created_at"], item["id"]))
        if artifact["expired"]:
            yield artifact_name, None, None
            continue

        archive = gh(f"repos/{repo}/actions/artifacts/{artifact['id']}/zip")
        with ZipFile(io.BytesIO(archive)) as bundle:
            members = [item for item in bundle.infolist() if item.filename == filename]
            if len(members) != 1:
                yield artifact_name, None, None
                continue
            with bundle.open(members[0]) as report:
                payload = json.load(report)

        if name != "Active DAST" and payload.get("submission_sha") != run["head_sha"]:
            yield artifact_name, None, None
            continue

        source = f"{run['html_url']}/artifacts/{artifact['id']}"
        yield artifact_name, source, payload


def code(value):
    if value is None:
        value = "null"
    value = " ".join(str(value).splitlines())
    fence = "`" * (1 + max((len(part) for part in re.findall(r"`+", value)), default=0))
    return f"{fence} {value} {fence}" if len(fence) > 1 else f"{fence}{value}{fence}"


def fields(record, keys):
    return tuple(code(f"{key}: {record[key] if record[key] is not None else 'null'}")
                 for key in keys if key in record)


def active_findings(report):
    for site in report["site"]:
        for alert in site["alerts"]:
            operations = set()
            for instance in alert["instances"]:
                path = urlsplit(instance["uri"]).path
                if re.fullmatch(r"/api(?:/[a-zA-Z0-9_-]+)+/?", path):
                    operations.add(f"{instance['method']} {path}")
            yield (
                code(alert["alert"]),
                *fields(alert, ("pluginid", "riskdesc", "cweid")),
                *(code(operation) for operation in sorted(operations)),
            )


def passive_findings(report):
    for alert in report["alerts"]:
        yield (
            f"Rule {code(alert['rule_id'])}",
            *fields(alert, ("risk", "confidence", "cwe_id")),
            code(alert["route"]),
        )


def semgrep_findings(report):
    for finding in (report["scan"] or {}).get("findings", []):
        yield (
            code(finding["rule_id"]),
            *fields(finding, ("severity", "cwe", "owasp_api", "property")),
            code(f"{finding['path']}:{finding['line']}"),
        )


def workflow_section(repo, runs, name, findings):
    run = runs.get(name)
    if not run or run["status"] != "completed":
        return [f"- **{name}** · Chưa có lượt chạy hoàn tất cho commit này."]

    entries = defaultdict(list)
    notes = []
    for artifact, url, payload in source_reports(repo, run, name):
        if payload is None:
            notes.append(f"- **{name}** · Thiếu artifact hợp lệ {code(artifact)}. [Lượt chạy]({run['html_url']})")
            continue
        rows = tuple(findings(payload))
        if name == "SAST" and payload["verdict"] == "invalid":
            notes.append(f"- **SAST** · {code(artifact)} có verdict {code('invalid')}. [{artifact}]({url})")
        elif not rows:
            notes.append(f"- **{name}** · Không có phát hiện trong [{artifact}]({url}).")
        for row in dict.fromkeys(rows):
            entries[row].append(f"[{artifact}]({url})")

    return [
        f"- {' · '.join(row)}. {' · '.join(links)}"
        for row, links in entries.items()
    ] + notes


def observation_section(sha):
    registry = Path(__file__).with_name("observations.json")
    observations = json.loads(registry.read_text(encoding="utf-8")).get(sha, [])
    return [
        f"- **{item['classification']} · {item['title']}.** {item['observation']} "
        + " · ".join(f"[{source['text']}]({source['url']})" for source in item["evidence"])
        for item in observations
    ] or ["- Chưa có quan sát đã rà soát cho commit này."]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, help="GitHub owner/repository")
    parser.add_argument("--sha", required=True, help="Full security branch commit SHA")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--run-id", type=int, help="Use artifacts from this workflow run")
    parser.add_argument("--skip-active", action="store_true", help="Mark Active DAST as skipped")
    parser.add_argument("--require-complete", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9_.-]+/[a-z0-9_.-]+", args.repo, re.IGNORECASE):
        parser.error("--repo must be owner/repository")
    if not re.fullmatch(r"[a-f0-9]{40}", args.sha):
        parser.error("--sha must be a full 40-character SHA")

    if args.run_id:
        # Reusable workflows share their caller's run and artifact namespace. The
        # caller checks out the security SHA in each scan, not the caller's SHA.
        run = {
            "id": args.run_id,
            "head_sha": args.sha,
            "status": "completed",
            "html_url": f"https://github.com/{args.repo}/actions/runs/{args.run_id}",
        }
        runs = {name: run for name in WORKFLOWS}
    else:
        runs = latest_runs(args.repo, args.sha)
    if args.require_complete and any(
        name not in runs or runs[name]["status"] != "completed" for name in WORKFLOWS
    ):
        print(f"Chưa có đủ ba lượt chạy hoàn tất cho {args.sha}.")
        return

    active = (
        ["- **Active DAST** · Đã bỏ qua."]
        if args.skip_active
        else workflow_section(args.repo, runs, "Active DAST", active_findings)
    )
    lines = [
        "# Phát hiện bảo mật — Bus Booking System",
        "",
        f"Commit {code(args.sha)}",
        "",
        "## ZAP",
        "",
        *active,
        *workflow_section(args.repo, runs, "Passive DAST", passive_findings),
        "",
        "## Semgrep",
        "",
        *workflow_section(args.repo, runs, "SAST", semgrep_findings),
        "",
        "## Quan sát",
        "",
        *observation_section(args.sha),
    ]
    args.output.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
