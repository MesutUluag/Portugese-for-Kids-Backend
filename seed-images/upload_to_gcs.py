#!/usr/bin/env python3
"""
Uploads processed image cache entries to Google Cloud Storage and optionally
marks them RESOLVED (with 14-day Firestore TTL) in `missed_image_prompts`.

Features:
- Preserves exact contract required by GcsImageStore.java (`custom-metadata: prompt`)
- Automatically checks existing GCS hashes and skips already-uploaded entries (unless --force)
- Supports comma-separated `--sha h1,h2,h3` to publish multiple items in one command
- Uploads `image.jpg` with custom metadata only by default (use `--include-prompt-txt` for legacy sibling file)
- Supports `--resolve-firestore` to close the Firestore missed-prompt loop in one shot
- Supports `--dry-run` to preview uploads and Firestore updates without mutating GCP
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
MANIFEST_FILE = BASE_DIR / "manifest.json"
DEFAULT_BUCKET = "gs://portugese-kids-image-cache"


def get_existing_gcs_shas(bucket: str) -> set[str]:
    try:
        res = subprocess.run(
            ["gcloud", "storage", "objects", "list", f"{bucket}/image-cache/**/image.jpg"],
            capture_output=True,
            text=True,
            check=True,
        )
        return set(re.findall(r"image-cache/([a-f0-9]{64})/image\.jpg", res.stdout))
    except Exception:
        return set()


def resolve_in_firestore(
    uploaded: list[tuple[str, str]],
    ttl_days: int | None = None,
    project: str | None = None,
    dry_run: bool = False,
) -> int:
    """Mark uploaded (sha, seed_id) pairs as RESOLVED in Firestore. Returns error count."""
    if not uploaded:
        return 0

    fetch_script = BASE_DIR / "fetch_missed_prompts.py"
    if not fetch_script.exists():
        print(f"Warning: {fetch_script} not found; skipping Firestore resolution.")
        return len(uploaded)

    resolve_errors = 0
    print(f"\nResolving {len(uploaded)} uploaded prompt(s) in Firestore...")
    for sha, seed_id in uploaded:
        cmd = [
            sys.executable,
            str(fetch_script),
            "resolve",
            "--hashes",
            sha,
            "--type",
            "TYPE_B_SEED_IMAGE",
            "--seed-id",
            seed_id,
        ]
        if ttl_days is not None:
            cmd.extend(["--ttl-days", str(ttl_days)])
        if project:
            cmd.extend(["--project", project])
        if dry_run:
            cmd.append("--dry-run")

        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.stdout:
            print(res.stdout.rstrip())
        if res.returncode != 0:
            if res.stderr:
                print(res.stderr.rstrip(), file=sys.stderr)
            resolve_errors += 1
    return resolve_errors


def upload(
    bucket: str = DEFAULT_BUCKET,
    target_sha: str | None = None,
    dry_run: bool = False,
    force: bool = False,
    include_prompt_txt: bool = False,
    resolve_firestore: bool = False,
    ttl_days: int | None = None,
    project: str | None = None,
):
    if not MANIFEST_FILE.exists():
        print(f"Error: {MANIFEST_FILE} not found. Run process_images.py first.")
        sys.exit(1)

    with open(MANIFEST_FILE, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    if target_sha:
        prefixes = [p.strip().lower() for p in target_sha.split(",") if p.strip()]
        manifest = [
            m
            for m in manifest
            if any(m["sha256"].lower().startswith(pref) for pref in prefixes)
        ]
        if not manifest:
            print(f"No entry in manifest matches SHA prefix(es) '{target_sha}'.")
            return
    elif not force:
        existing_shas = get_existing_gcs_shas(bucket)
        if existing_shas:
            before = len(manifest)
            manifest = [m for m in manifest if m["sha256"] not in existing_shas]
            skipped = before - len(manifest)
            if skipped:
                print(f"Skipping {skipped} already-uploaded entries in {bucket} (use --force to re-upload).")

    total = len(manifest)
    if total == 0:
        print("All manifest entries are already present in GCS. Nothing to upload.")
        return

    action = "[DRY RUN] Would upload" if dry_run else "Uploading"
    print(f"{action} {total} new entries to {bucket}...")

    success = 0
    errors = 0
    uploaded_entries: list[tuple[str, str]] = []

    for i, item in enumerate(manifest, 1):
        item_id = item.get("id", "custom")
        sha = item["sha256"]
        prompt = item["prompt"]

        local_img = BASE_DIR / "processed" / sha / "image.jpg"
        local_txt = BASE_DIR / "processed" / sha / "prompt.txt"
        gcs_img = f"{bucket}/image-cache/{sha}/image.jpg"
        gcs_txt = f"{bucket}/image-cache/{sha}/prompt.txt"

        if not local_img.exists():
            print(f"[{i}/{total}] Skipping {item_id} ({sha[:8]}): Missing {local_img}.")
            errors += 1
            continue

        print(f"\n[{i}/{total}] {item_id} ({sha[:8]}...) -> {gcs_img}")

        cmd_img = [
            "gcloud",
            "storage",
            "cp",
            str(local_img),
            gcs_img,
            f"--custom-metadata=^:^prompt={prompt}",
        ]
        cmd_txt = ["gcloud", "storage", "cp", str(local_txt), gcs_txt]

        if dry_run:
            print(f"  CMD: {' '.join(cmd_img)}")
            if include_prompt_txt and local_txt.exists():
                print(f"  CMD: {' '.join(cmd_txt)}")
            success += 1
            uploaded_entries.append((sha, item_id))
            continue

        try:
            subprocess.run(cmd_img, check=True, capture_output=True, text=True)
            if include_prompt_txt and local_txt.exists():
                subprocess.run(cmd_txt, check=True, capture_output=True, text=True)
                print("  ✓ Uploaded image.jpg (with prompt metadata) & prompt.txt")
            else:
                print("  ✓ Uploaded image.jpg (with custom prompt metadata)")
            success += 1
            uploaded_entries.append((sha, item_id))
        except subprocess.CalledProcessError as e:
            err_msg = e.stderr.strip()
            print(f"  ✗ Failed: {err_msg}")
            errors += 1
            if "Operation not permitted" in err_msg or "PermissionError" in err_msg:
                print("Aborting early due to sandbox/permission restriction on gcloud credentials.")
                sys.exit(1)

    if resolve_firestore and uploaded_entries:
        errors += resolve_in_firestore(
            uploaded=uploaded_entries,
            ttl_days=ttl_days,
            project=project,
            dry_run=dry_run,
        )

    print("\n==========================================")
    print(f"Done. Successfully processed: {success}/{total}. Errors: {errors}")


def main():
    parser = argparse.ArgumentParser(description="Upload image cache entries to GCS (and optionally resolve Firestore)")
    parser.add_argument("--bucket", default=DEFAULT_BUCKET, help="Target GCS bucket")
    parser.add_argument("--sha", help="SHA-256 hash prefix(es) to upload (comma-separated supported)")
    parser.add_argument("--dry-run", action="store_true", help="Print commands without mutating GCS or Firestore")
    parser.add_argument("--force", action="store_true", help="Re-upload even if SHA already exists in GCS")
    parser.add_argument(
        "--include-prompt-txt",
        action="store_true",
        help="Also upload legacy sibling prompt.txt (default: image.jpg with custom-metadata prompt only)",
    )
    parser.add_argument(
        "--resolve-firestore",
        action="store_true",
        help="Mark each uploaded hash RESOLVED (TYPE_B_SEED_IMAGE, 14d TTL) in Firestore missed_image_prompts",
    )
    parser.add_argument("--ttl-days", type=int, default=None, help="Override Firestore TTL days (default: 14)")
    parser.add_argument("--project", help="Optional GCP project ID for Firestore resolution")
    args = parser.parse_args()

    upload(
        bucket=args.bucket,
        target_sha=args.sha,
        dry_run=args.dry_run,
        force=args.force,
        include_prompt_txt=args.include_prompt_txt,
        resolve_firestore=args.resolve_firestore,
        ttl_days=args.ttl_days,
        project=args.project,
    )


if __name__ == "__main__":
    main()
