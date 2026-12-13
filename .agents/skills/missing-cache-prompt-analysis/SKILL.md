---
name: missing-cache-prompt-analysis
description: >-
  Streamlined 4-step standard operating procedure for fetching pending missed image
  prompts from Cloud Firestore `missed_image_prompts` (or fallback
  `non-showing-pictures-prompts.md`), checking live cache coverage with `simulate_cache.py`,
  generating missing seed illustrations via Antigravity's built-in `image-generator`
  subagent using the exact verbatim frontend `imagePrompt` (zero Java code changes),
  loading them to GCS, and marking processed Firestore records `RESOLVED` with 14-day TTL.
license: Apache-2.0
metadata:
  version: 2.3.0
---

# Missing Cache Prompt Image Generation & Loading Skill

Use this skill whenever:
1. Checking Cloud Firestore (`missed_image_prompts`, status `PENDING`) for live story image requests that missed the cache (interactive or via an Antigravity Scheduled Automation).
2. The user provides a manual batch of story prompts (e.g. `non-showing-pictures-prompts.md` or pasted into chat).
3. Generating missing seed illustrations, processing them to `768×336` JPEGs, loading them to GCS, and marking covered Firestore entries `RESOLVED`.

> [!IMPORTANT]
> **Image Generation & Loading Only (Zero Code Changes):**
> Do **not** modify `SemanticImageCache.java` or propose Java/code changes as part of this workflow or scheduled job. Every prompt that still misses `simulate_cache.py` is resolved strictly by generating missing seed illustrations and loading them to GCS (plus resolving any sibling prompts that reach `>= 0.55` cosine similarity after staging).

> [!NOTE]
> For image formatting standards (`768x336`, 60% JPEG, GCS metadata contract), see the companion skill:
> **[`gcs-image-seeding`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/gcs-image-seeding/SKILL.md)**.

---

## 1. Core Architecture

Every incoming story prompt is matched against the GCS-backed semantic cache (exact `O(1)` string match or TF-IDF cosine similarity $\ge 0.55$ with no cross-domain conflict).

When a genuine miss occurs in production (after GCS warmup completes and with Gemini image generation disabled or failed), [`FirestoreMissedImageStore.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/FirestoreMissedImageStore.java) asynchronously persists the **exact verbatim trimmed frontend `imagePrompt`** to Cloud Firestore under `missed_image_prompts/{sha256(prompt)}` with `missCount` and lookup diagnostics.

Warm Cloud Run instances automatically pick up newly uploaded GCS illustrations every **4 hours** via incremental GCS refresh (`GcsCacheRefreshConfig` / `SemanticImageCache.refreshFromGcs()`) — **no backend code changes, restart, or redeploy is required**.

---

## 2. Streamlined 4-Step Workflow

```mermaid
flowchart TD
    A["1. Fetch & Simulate\nfetch_missed_prompts.py + simulate_cache.py"] --> Z{"0 pending?"}
    Z -->|"Yes"| DONE0["Exit cleanly (0 pending)"]
    Z -->|"No"| B["2. Generate & Visual QA\nAntigravity image-generator tool\n(exact frontend prompt, zero text)"]
    B --> C["3. Process & Re-Simulate\nprocess_images.py --image P --prompt EXACT --id M-XXX\n(updates manifest & prompts, confirms exact + sibling hits)"]
    C --> D{"Mode?"}
    D -->|"Interactive"| D1["Checkpoint:\nShow Previews, Hit Table & Approval Commands"]
    D1 --> E["4. Load to GCS & Close Loop\nupload_to_gcs.py --sha h1,h2 --resolve-firestore\n(+ resolve covered sibling hits in Firestore)"]
    D -->|"Scheduled Mode B (Auto)"| E
    E --> F["Backend auto-refreshes GCS every 4 hours\n(No code changes, restart, or Git push needed!)"]
```

### Step 1: Fetch & Check Cache Coverage
Fetch `PENDING` misses from Firestore and run `simulate_cache.py` to see which prompts already hit the current corpus vs still miss (requires `BypassSandbox: true` for `gcloud` credentials):
```bash
python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore
```
- Or run explicitly in two commands (`fetch_missed_prompts.py fetch --status PENDING --limit 50 --out .../.missed-prompts-batch.json` followed by `simulate_cache.py --input .../.missed-prompts-batch.json`).
- If `0` pending prompts exist, stop cleanly (`"No pending missed image prompts in Firestore."`).
- For manual `non-showing-pictures-prompts.md` dumps, run `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py` (no flags).
- Any prompt that already shows `[HIT]` in the current corpus needs no new image — include its hash in the Firestore `resolve` command.

### Step 2: Generate Missing Illustrations & Visual QA
> [!CAUTION]
> 1. **ALWAYS use Antigravity's built-in `image-generator` subagent tool (`invoke_subagent`, `TypeName: "image-generator"`).**
> 2. **NEVER call the Gemini Image Creation API (`GEMINI_API_KEY`, `gemini-api` CLI, or `google-genai` SDK) and NEVER use Pollinations.**
> 3. **EXACT VERBATIM FRONTEND PROMPT RULE:** NEVER paraphrase or rewrite the stored frontend `imagePrompt`. Using the exact verbatim string guarantees a 1-to-1 SHA-256 match with Firestore and an `O(1)` exact cache hit (`1.000`).

*(In interactive runs without prior confirmation, present the missing prompts and confirm before invoking `image-generator`. In Scheduled Mode B, proceed directly for up to `MAX_IMAGES_PER_RUN = 5` highest-`missCount` missing prompts — when tied, prioritize prompts that cover the broadest set of missing scenes, deferring any overflow to the next run.)*

1. Determine the next sequential `M-XXX` IDs from `prompts.json` and invoke `image-generator` subagents (sequentially or at most 2 at a time to avoid HTTP 503 capacity errors; retry sequentially once on 503) with each entry's **exact verbatim frontend `imagePrompt`** (wide landscape banner composition, cute colorful kids storybook art, strictly zero visible text/letters/numbers).
2. Inspect every generated image via `read_file` to verify storybook style and **strictly zero visible text, letters, or numbers** (regenerate once if any text appears).

### Step 3: Process, Register & Re-Simulate
Run `process_images.py` directly on each generated image path (resizes to `768×336` 60% white-flattened JPEG, writes `processed/<sha256>/image.jpg`, and automatically updates both `manifest.json` and `prompts.json` without touching `incoming/`):
```bash
python3 Portugese-for-Kids-Backend/seed-images/process_images.py \
  --image /absolute/path/to/generated.jpg \
  --prompt "<exact verbatim frontend imagePrompt>" \
  --id M-XXX
```
- Re-run `simulate_cache.py --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json` to confirm `1.000` exact hits for the newly staged `M-XXX` seeds and detect any sibling pending prompts that now hit (`>= 0.55`).

### Step 4: Load to GCS & Resolve in Firestore
1. **Interactive runs only:** Stop to present generated image previews (`![M-XXX](/abs/path/to/image.jpg)`), processed sizes, SHA-256 hashes, before/after simulation hit table, and any remaining misses deferred to the next run, and ask for explicit user approval before mutating GCS or Firestore. *(In **Scheduled Mode B**, skip the approval pause and execute steps 2–3 automatically.)*
2. Once approved, publish all new hashes to GCS (`image.jpg` with `custom-metadata=prompt=...`) **and** mark them `RESOLVED` (`TYPE_B_SEED_IMAGE`, 14-day `expireAt` TTL) in Firestore in **one single command** (use `BypassSandbox: true` for `gcloud` access):
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py \
     --sha <hash1>,<hash2>,<hash3> \
     --resolve-firestore
   ```
   *(Preview first anytime with `--dry-run`.)*
3. If any additional pending prompts already hit existing or newly staged images (`>= 0.55`), resolve their hashes in Firestore as well:
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve \
     --hashes <covered_hash1>,<covered_hash2> \
     --type TYPE_B_SEED_IMAGE
   ```
4. **No backend code change, restart, or Git push needed:**
   - Warm Cloud Run instances automatically load new GCS images within 4 hours via incremental GCS refresh (`SemanticImageCache.refreshFromGcs()`), and the 24h reopen cooldown prevents stale misses in the meantime.
   - `manifest.json` and `prompts.json` can be committed locally whenever convenient (`.github/workflows/deploy.yml` ignores `seed-images/**`, `.agents/**`, `README.md`, and `AGENT.md` so doc/manifest commits never trigger pointless Cloud Run redeploys).

> [!WARNING]
> **Git Safety Guardrails:**
> 1. **NEVER commit `non-showing-pictures-prompts.md`, `.missed-prompts-batch.json`, or `missed-prompts-*.json` to Git.**
> 2. **NEVER run `git push` without explicit user confirmation.**

---

## 3. Scheduled Automation Profile (Stage 2 — Mode B: Autonomous End-to-End)

When invoked unattended by the `missed-image-cache-sync` Antigravity Scheduled Automation in **Mode B** (autonomous image generation, GCS loading, and Firestore resolution — zero Java code changes, no approval pause):
1. Fetch pending prompts from Firestore (`BypassSandbox: true`) and run `simulate_cache.py`. If `0` pending prompts exist, reply `"No pending missed image prompts in Firestore."` and stop cleanly.
2. Do **not** edit Java code or include `SemanticImageCache.java` / Type A recommendations. Note any prompts that already show `[HIT]` so their hashes are resolved in Step 5.
3. For up to **`MAX_IMAGES_PER_RUN = 5`** highest-`missCount` still-missing prompts (when tied, prioritize prompts covering the broadest cluster of missing scenes; defer any overflow to the next run): generate via Antigravity's built-in `image-generator` subagent (sequentially or at most 2 in parallel to avoid HTTP 503 capacity errors; retry sequentially once on 503) using the exact verbatim frontend `imagePrompt`, and visually inspect every image via `read_file` to verify storybook style and strictly zero visible text/letters/numbers (regenerate once if text appears).
4. Process each verified image in its own direct command (do not chain with `&&`) via `process_images.py --image <path> --prompt "<exact>" --id M-XXX` (updates `prompts.json` and `manifest.json`), then re-run `simulate_cache.py` to confirm `1.000` exact hits and identify all sibling/already-cached prompts hitting `>= 0.55`.
5. **Automatically publish & resolve without asking approval (`BypassSandbox: true`):**
   - Upload all newly staged hashes to GCS and mark them `RESOLVED` (14-day TTL) in Firestore: `upload_to_gcs.py --sha <new_hash1,new_hash2,...> --resolve-firestore`.
   - Resolve any additional already-cached or newly covered sibling hashes (`>= 0.55`) in Firestore: `fetch_missed_prompts.py resolve --hashes <covered_hash1,covered_hash2,...> --type TYPE_B_SEED_IMAGE`.
6. Do **not** commit `.missed-prompts-batch.json` and do **not** run `git commit` or `git push` unattended. Present a final report with image previews, before/after hit table, uploaded GCS hashes, resolved Firestore hashes, and any deferred misses.

---

## 4. Quick Reference Commands

| Action | Command |
|---|---|
| Fetch & Simulate Pending Firestore Misses | `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore` |
| Process Single Image (Updates Manifest + Prompts) | `python3 Portugese-for-Kids-Backend/seed-images/process_images.py --image <path> --prompt "<exact>" --id M-XXX` |
| Dry-Run Combined GCS Upload + Firestore Resolve | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore --dry-run` |
| Load to GCS + Mark RESOLVED (14d TTL) in 1 Shot | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore` |
| Resolve Covered Sibling / Already-Cached Hashes | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve --hashes <h1,h2> --type TYPE_B_SEED_IMAGE` |
| Check Firestore Miss Stats | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py stats` |
