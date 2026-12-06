#!/usr/bin/env python3
"""
Fetches and updates missed story image prompts persisted in Cloud Firestore
(`missed_image_prompts` collection).

Uses only Python standard library + `gcloud` IAM credentials (zero extra pip deps)
and Firestore v1 REST API single-field queries (zero composite indexes required).

Usage:
  # Fetch PENDING misses sorted by missCount DESC and export for simulate_cache.py:
  python3 seed-images/fetch_missed_prompts.py fetch --status PENDING --out seed-images/.missed-prompts-batch.json

  # Preview marking resolved entries:
  python3 seed-images/fetch_missed_prompts.py resolve --hashes a1b2c3d4 --type TYPE_B_SEED_IMAGE --seed-id M-152 --dry-run

  # Mark entries resolved in Firestore:
  python3 seed-images/fetch_missed_prompts.py resolve --hashes a1b2c3d4 --type TYPE_B_SEED_IMAGE --seed-id M-152

  # Show status counts:
  python3 seed-images/fetch_missed_prompts.py stats
"""

from __future__ import annotations

import argparse
import datetime
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

BASE_DIR = Path(__file__).resolve().parent
BACKEND_DIR = BASE_DIR.parent
DEFAULT_COLLECTION = "missed_image_prompts"
DEFAULT_BATCH_FILE = BASE_DIR / ".missed-prompts-batch.json"
DEFAULT_RESOLVED_TTL_DAYS = 14
FIRESTORE_API_BASE = "https://firestore.googleapis.com/v1"


class FirestoreTimestamp:
    """Wrapper to encode a datetime as a native Firestore timestampValue (required for TTL)."""

    def __init__(self, dt: datetime.datetime):
        self.dt = dt.astimezone(datetime.timezone.utc)

    def to_rfc3339(self) -> str:
        return self.dt.strftime("%Y-%m-%dT%H:%M:%SZ")

    def __repr__(self) -> str:
        return f"Timestamp({self.to_rfc3339()})"


# ---------------------------------------------------------------------------
# GCP Project & Auth Helpers
# ---------------------------------------------------------------------------


def parse_env_file(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            key = key.strip()
            val = val.strip().strip('"').strip("'")
            if key and val:
                values[key] = val
    except Exception:
        pass
    return values


def resolve_project_id(explicit_project: str | None) -> str:
    if explicit_project and explicit_project.strip():
        return explicit_project.strip()

    for env_key in ("FIRESTORE_PROJECT_ID", "GOOGLE_CLOUD_PROJECT", "CLOUDSDK_CORE_PROJECT"):
        val = os.environ.get(env_key, "").strip()
        if val:
            return val

    for env_file in (BACKEND_DIR / ".env.local", Path.cwd() / ".env.local"):
        env_vals = parse_env_file(env_file)
        for key in ("FIRESTORE_PROJECT_ID", "GOOGLE_CLOUD_PROJECT"):
            val = env_vals.get(key, "").strip()
            if val and not val.startswith("your-"):
                return val

    try:
        res = subprocess.run(
            ["gcloud", "config", "get-value", "project", "--quiet"],
            capture_output=True,
            text=True,
            check=True,
        )
        proj = res.stdout.strip()
        if proj and proj != "(unset)":
            return proj
    except Exception:
        pass

    print(
        "Error: Could not determine GCP project ID. Pass --project <PROJECT_ID>, "
        "set FIRESTORE_PROJECT_ID / GOOGLE_CLOUD_PROJECT, or configure gcloud.",
        file=sys.stderr,
    )
    sys.exit(1)


def get_access_token() -> tuple[str, bool]:
    """Return (access_token, is_env_token)."""
    env_token = os.environ.get("CLOUDSDK_AUTH_ACCESS_TOKEN", "").strip()
    if env_token:
        return env_token, True

    token_file = os.environ.get("CLOUDSDK_AUTH_ACCESS_TOKEN_FILE", "").strip()
    if token_file and Path(token_file).is_file():
        token = Path(token_file).read_text(encoding="utf-8").strip()
        if token:
            return token, True

    try:
        res = subprocess.run(
            ["gcloud", "auth", "print-access-token"],
            capture_output=True,
            text=True,
            check=True,
        )
        token = res.stdout.strip()
        if not token:
            raise RuntimeError("Empty access token returned by gcloud")
        return token, False
    except subprocess.CalledProcessError as e:
        err = (e.stderr or "").strip()
        if "Operation not permitted" in err or "PermissionError" in err:
            print(
                "Error: Sandbox restricted access to gcloud credentials. "
                "Re-run with BypassSandbox: true or from a local terminal.",
                file=sys.stderr,
            )
        else:
            print(
                f"Error: Failed to acquire GCP access token ({err}). Run: gcloud auth login",
                file=sys.stderr,
            )
        sys.exit(1)
    except FileNotFoundError:
        print("Error: `gcloud` CLI not found in PATH.", file=sys.stderr)
        sys.exit(1)


# ---------------------------------------------------------------------------
# Firestore REST v1 Codec & HTTP Helpers
# ---------------------------------------------------------------------------


def decode_firestore_value(val: dict[str, Any]) -> Any:
    if "stringValue" in val:
        return val["stringValue"]
    if "integerValue" in val:
        return int(val["integerValue"])
    if "doubleValue" in val:
        return float(val["doubleValue"])
    if "booleanValue" in val:
        return bool(val["booleanValue"])
    if "nullValue" in val:
        return None
    if "timestampValue" in val:
        return val["timestampValue"]
    if "arrayValue" in val:
        return [decode_firestore_value(v) for v in val["arrayValue"].get("values", [])]
    if "mapValue" in val:
        return {
            k: decode_firestore_value(v)
            for k, v in val["mapValue"].get("fields", {}).items()
        }
    return None


def encode_firestore_value(val: Any) -> dict[str, Any]:
    if val is None:
        return {"nullValue": None}
    if isinstance(val, FirestoreTimestamp):
        return {"timestampValue": val.to_rfc3339()}
    if isinstance(val, bool):
        return {"booleanValue": val}
    if isinstance(val, int):
        return {"integerValue": str(val)}
    if isinstance(val, float):
        return {"doubleValue": val}
    if isinstance(val, str):
        return {"stringValue": val}
    if isinstance(val, list):
        return {"arrayValue": {"values": [encode_firestore_value(v) for v in val]}}
    if isinstance(val, dict):
        return {"mapValue": {"fields": {k: encode_firestore_value(v) for k, v in val.items()}}}
    return {"stringValue": str(val)}


def decode_document(doc: dict[str, Any]) -> dict[str, Any]:
    doc_id = doc["name"].rsplit("/", 1)[-1]
    raw_fields = doc.get("fields", {})
    decoded = {k: decode_firestore_value(v) for k, v in raw_fields.items()}
    prompt = str(decoded.get("prompt") or "").strip()
    decoded["promptHash"] = str(decoded.get("promptHash") or doc_id)
    decoded["prompt"] = prompt
    decoded["imagePrompt"] = prompt  # Alias consumed directly by simulate_cache.py
    decoded.setdefault("status", "PENDING")
    decoded["missCount"] = int(decoded.get("missCount") or 0)
    decoded["bestScore"] = float(decoded.get("bestScore") or 0.0)
    decoded["firstSeenAt"] = int(decoded.get("firstSeenAt") or 0)
    decoded["lastSeenAt"] = int(decoded.get("lastSeenAt") or 0)
    return decoded


def firestore_request(
    method: str,
    url: str,
    token: str,
    project: str,
    is_env_token: bool,
    payload: dict[str, Any] | None = None,
) -> Any:
    headers = {
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
    }
    if is_env_token:
        headers["X-Goog-User-Project"] = project

    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = resp.read().decode("utf-8")
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        print(f"Firestore HTTP {e.code} error for {method} {url}:\n{err_body}", file=sys.stderr)
        sys.exit(1)
    except urllib.error.URLError as e:
        print(f"Network error calling Firestore ({e.reason}).", file=sys.stderr)
        sys.exit(1)


def run_status_query(
    project: str,
    collection: str,
    token: str,
    is_env_token: bool,
    status: str | None = None,
    select_fields: list[str] | None = None,
) -> list[dict[str, Any]]:
    structured_query: dict[str, Any] = {
        "from": [{"collectionId": collection}],
    }
    if status and status.upper() != "ALL":
        structured_query["where"] = {
            "fieldFilter": {
                "field": {"fieldPath": "status"},
                "op": "EQUAL",
                "value": {"stringValue": status.upper()},
            }
        }
    if select_fields:
        structured_query["select"] = {
            "fields": [{"fieldPath": f} for f in select_fields]
        }

    url = f"{FIRESTORE_API_BASE}/projects/{project}/databases/(default)/documents:runQuery"
    response = firestore_request(
        "POST",
        url,
        token,
        project,
        is_env_token,
        payload={"structuredQuery": structured_query},
    )
    docs: list[dict[str, Any]] = []
    if isinstance(response, list):
        for row in response:
            if isinstance(row, dict) and "document" in row:
                docs.append(decode_document(row["document"]))
    return docs


# ---------------------------------------------------------------------------
# Subcommand: fetch
# ---------------------------------------------------------------------------


def format_epoch_ms(epoch_ms: int) -> str:
    if not epoch_ms:
        return "-"
    dt = datetime.datetime.fromtimestamp(epoch_ms / 1000.0, tz=datetime.timezone.utc)
    return dt.strftime("%Y-%m-%d %H:%M")


def cmd_fetch(args: argparse.Namespace) -> None:
    project = resolve_project_id(args.project)
    token, is_env_token = get_access_token()

    docs = run_status_query(
        project=project,
        collection=args.collection,
        token=token,
        is_env_token=is_env_token,
        status=args.status,
    )

    filtered = [d for d in docs if d.get("missCount", 0) >= args.min_misses]
    filtered.sort(key=lambda d: (-int(d.get("missCount", 0)), -int(d.get("lastSeenAt", 0))))
    if args.limit and args.limit > 0:
        filtered = filtered[: args.limit]

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(filtered, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if args.format == "json":
        print(json.dumps(filtered, indent=2, ensure_ascii=False))
        return

    print("=" * 96)
    print(
        f"FIRESTORE MISSED IMAGE PROMPTS | project={project} | collection={args.collection} | "
        f"status={args.status} | count={len(filtered)}"
    )
    print("=" * 96)
    if not filtered:
        print(f"No {args.status} missed image prompts found.")
        return

    header = f"{'#':>3}  {'Hash':8}  {'Miss':>4}  {'Score':>5}  {'Blocked':>7}  {'Outcome':15}  {'Last Seen (UTC)':16}  Prompt"
    print(header)
    print("-" * 96)
    for idx, item in enumerate(filtered, 1):
        h = item["promptHash"][:8]
        misses = item.get("missCount", 0)
        score = float(item.get("bestScore", 0.0))
        blocked = item.get("bestBlockedScore")
        blocked_str = f"{float(blocked):.3f}" if blocked else "  -  "
        outcome = str(item.get("fallbackOutcome", "-"))[:15]
        seen = format_epoch_ms(int(item.get("lastSeenAt", 0)))
        prompt = item.get("prompt", "")
        short_prompt = prompt if len(prompt) <= 68 else prompt[:65] + "..."
        print(f"{idx:>3}  {h:8}  {misses:>4}  {score:>5.3f}  {blocked_str:>7}  {outcome:15}  {seen:16}  {short_prompt}")

    if args.out:
        print(f"\nExported {len(filtered)} prompts to {args.out}")


# ---------------------------------------------------------------------------
# Subcommand: resolve
# ---------------------------------------------------------------------------


def load_hashes_from_file(path: Path) -> list[str]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    hashes: list[str] = []
    if isinstance(raw, list):
        for entry in raw:
            if isinstance(entry, str) and entry.strip():
                hashes.append(entry.strip())
            elif isinstance(entry, dict):
                h = entry.get("promptHash") or entry.get("sha256")
                if isinstance(h, str) and h.strip():
                    hashes.append(h.strip())
    return hashes


def expand_hash_prefixes(
    requested: list[str],
    project: str,
    collection: str,
    token: str,
    is_env_token: bool,
    hint_file: Path | None,
) -> list[str]:
    full_hex_re = re.compile(r"^[a-f0-9]{64}$")
    needs_lookup = any(not full_hex_re.match(h.lower()) for h in requested)
    known_hashes: set[str] = set()

    if needs_lookup:
        for candidate_file in (hint_file, DEFAULT_BATCH_FILE):
            if candidate_file and candidate_file.exists():
                try:
                    known_hashes.update(h.lower() for h in load_hashes_from_file(candidate_file))
                except Exception:
                    pass

        if any(
            not full_hex_re.match(h.lower())
            and not any(kh.startswith(h.lower()) for kh in known_hashes)
            for h in requested
        ):
            docs = run_status_query(
                project=project,
                collection=collection,
                token=token,
                is_env_token=is_env_token,
                status="ALL",
                select_fields=["promptHash"],
            )
            known_hashes.update(d["promptHash"].lower() for d in docs)

    resolved: list[str] = []
    for raw_h in requested:
        h = raw_h.strip().lower()
        if not h:
            continue
        if full_hex_re.match(h):
            if h not in resolved:
                resolved.append(h)
            continue
        matches = sorted(kh for kh in known_hashes if kh.startswith(h))
        if len(matches) == 1:
            if matches[0] not in resolved:
                resolved.append(matches[0])
        elif len(matches) == 0:
            print(f"Error: Hash prefix '{raw_h}' did not match any known document.", file=sys.stderr)
            sys.exit(1)
        else:
            print(
                f"Error: Hash prefix '{raw_h}' is ambiguous ({len(matches)} matches: {matches[:3]}). "
                "Provide a longer prefix.",
                file=sys.stderr,
            )
            sys.exit(1)
    return resolved


def cmd_resolve(args: argparse.Namespace) -> None:
    raw_hashes: list[str] = []
    if args.hashes:
        raw_hashes.extend(part.strip() for part in args.hashes.split(",") if part.strip())
    if args.from_file:
        from_path = Path(args.from_file)
        if not from_path.exists():
            print(f"Error: File not found: {from_path}", file=sys.stderr)
            sys.exit(1)
        raw_hashes.extend(load_hashes_from_file(from_path))

    if not raw_hashes:
        print("Error: Provide --hashes <h1,h2> and/or --from-file <path>.", file=sys.stderr)
        sys.exit(1)

    project = resolve_project_id(args.project)
    token, is_env_token = get_access_token()

    full_hashes = expand_hash_prefixes(
        requested=raw_hashes,
        project=project,
        collection=args.collection,
        token=token,
        is_env_token=is_env_token,
        hint_file=Path(args.from_file) if args.from_file else None,
    )

    resolution_type = args.type
    new_status = "IGNORED" if resolution_type == "IGNORED" else "RESOLVED"
    now_dt = datetime.datetime.now(datetime.timezone.utc)
    now_ms = int(now_dt.timestamp() * 1000)

    # Default TTL: 14 days for RESOLVED (safely past the 24h reopen cooldown),
    # persistent for IGNORED unless --ttl-days is explicitly provided.
    ttl_days = args.ttl_days
    if ttl_days is None:
        ttl_days = 0 if resolution_type == "IGNORED" else DEFAULT_RESOLVED_TTL_DAYS

    update_fields: dict[str, Any] = {
        "status": new_status,
        "resolvedAt": now_ms,
        "resolutionType": resolution_type,
    }
    if args.seed_id:
        update_fields["resolvedBySeedId"] = args.seed_id.strip()
    if args.note:
        update_fields["resolutionNote"] = args.note.strip()
    if ttl_days > 0:
        expire_dt = now_dt + datetime.timedelta(days=ttl_days)
        update_fields["expireAt"] = FirestoreTimestamp(expire_dt)

    mask_params = [("updateMask.fieldPaths", k) for k in update_fields]
    mask_params.append(("currentDocument.exists", "true"))
    query_str = urllib.parse.urlencode(mask_params)
    payload = {"fields": {k: encode_firestore_value(v) for k, v in update_fields.items()}}

    ttl_note = (
        f", expireAt={update_fields['expireAt'].to_rfc3339()} ({ttl_days}d TTL)"
        if "expireAt" in update_fields
        else ", no TTL"
    )
    prefix_label = "[DRY RUN] Would mark" if args.dry_run else "Marking"
    print(
        f"{prefix_label} {len(full_hashes)} document(s) as {new_status} "
        f"({resolution_type}{ttl_note}) in {project}/{args.collection}:"
    )

    for idx, sha in enumerate(full_hashes, 1):
        url = (
            f"{FIRESTORE_API_BASE}/projects/{project}/databases/(default)/documents/"
            f"{args.collection}/{sha}?{query_str}"
        )
        if args.dry_run:
            print(f"  [{idx}/{len(full_hashes)}] PATCH {sha} -> {update_fields}")
            continue
        firestore_request("PATCH", url, token, project, is_env_token, payload=payload)
        print(f"  [{idx}/{len(full_hashes)}] ✓ Updated {sha[:12]}... -> {new_status}")

    print("Done.")


# ---------------------------------------------------------------------------
# Subcommand: stats
# ---------------------------------------------------------------------------


def cmd_stats(args: argparse.Namespace) -> None:
    project = resolve_project_id(args.project)
    token, is_env_token = get_access_token()

    docs = run_status_query(
        project=project,
        collection=args.collection,
        token=token,
        is_env_token=is_env_token,
        status="ALL",
        select_fields=["status", "missCount", "postResolutionMissCount"],
    )

    counts: dict[str, int] = {"PENDING": 0, "RESOLVED": 0, "IGNORED": 0}
    misses: dict[str, int] = {"PENDING": 0, "RESOLVED": 0, "IGNORED": 0}

    for d in docs:
        st = str(d.get("status") or "PENDING").upper()
        counts[st] = counts.get(st, 0) + 1
        misses[st] = misses.get(st, 0) + int(d.get("missCount") or 0)

    print("=" * 60)
    print(f"MISSED IMAGE PROMPTS STATS | project={project} | collection={args.collection}")
    print("=" * 60)
    for st in sorted(counts):
        print(f"  {st:<10} : {counts[st]:>5} unique prompts ({misses[st]:>6} total misses)")
    print("-" * 60)
    print(f"  {'TOTAL':<10} : {sum(counts.values()):>5} unique prompts ({sum(misses.values()):>6} total misses)")


# ---------------------------------------------------------------------------
# CLI Entrypoint
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Fetch and resolve missed story image prompts in Cloud Firestore."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_fetch = sub.add_parser("fetch", help="Fetch missed prompts from Firestore")
    p_fetch.add_argument("--status", default="PENDING", choices=["PENDING", "RESOLVED", "IGNORED", "ALL"])
    p_fetch.add_argument("--collection", default=DEFAULT_COLLECTION)
    p_fetch.add_argument("--limit", type=int, default=50)
    p_fetch.add_argument("--min-misses", type=int, default=1)
    p_fetch.add_argument("--out", help="Optional output JSON path for simulate_cache.py")
    p_fetch.add_argument("--format", default="table", choices=["table", "json"])
    p_fetch.add_argument("--project", help="GCP Project ID (auto-detected if omitted)")
    p_fetch.set_defaults(func=cmd_fetch)

    p_resolve = sub.add_parser("resolve", help="Mark missed prompts as RESOLVED or IGNORED")
    p_resolve.add_argument("--hashes", help="Comma-separated SHA-256 hashes or unique prefixes")
    p_resolve.add_argument("--from-file", help="JSON file containing prompt objects or hash strings")
    p_resolve.add_argument(
        "--type",
        required=True,
        choices=["TYPE_A_CACHE_RULE", "TYPE_B_SEED_IMAGE", "IGNORED"],
    )
    p_resolve.add_argument("--seed-id", help="Seed ID (e.g. M-152) for TYPE_B_SEED_IMAGE")
    p_resolve.add_argument("--note", help="Optional resolution note")
    p_resolve.add_argument(
        "--ttl-days",
        type=int,
        default=None,
        help="Days until automatic Firestore TTL deletion via expireAt (default: 14 for RESOLVED, 0/disabled for IGNORED)",
    )
    p_resolve.add_argument("--collection", default=DEFAULT_COLLECTION)
    p_resolve.add_argument("--project", help="GCP Project ID (auto-detected if omitted)")
    p_resolve.add_argument("--dry-run", action="store_true", help="Preview updates without mutating Firestore")
    p_resolve.set_defaults(func=cmd_resolve)

    p_stats = sub.add_parser("stats", help="Show document counts by status")
    p_stats.add_argument("--collection", default=DEFAULT_COLLECTION)
    p_stats.add_argument("--project", help="GCP Project ID (auto-detected if omitted)")
    p_stats.set_defaults(func=cmd_stats)

    return parser


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
