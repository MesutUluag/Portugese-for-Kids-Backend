---
name: missing-cache-prompt-analysis
description: >-
  Streamlined 4-step standard operating procedure for fetching and analyzing missing image
  cache prompts from Cloud Firestore `missed_image_prompts` (or fallback
  `non-showing-pictures-prompts.md`), fixing SemanticImageCache.java vocabulary/domain gaps
  (Type A), generating missing seed illustrations via Antigravity's built-in image-generator
  subagent using the exact verbatim frontend imagePrompt (Type B), publishing to GCS, and
  marking processed Firestore records RESOLVED with 14-day TTL.
license: Apache-2.0
metadata:
  version: 2.1.0
---

# Missing Cache Prompt Analysis & Remediation Skill

Use this skill whenever:
1. Checking Cloud Firestore (`missed_image_prompts`, status `PENDING`) for live story image requests that missed `SemanticImageCache` (interactive or via an Antigravity Scheduled Automation).
2. The user provides a manual batch of story prompts (e.g. `non-showing-pictures-prompts.md` or pasted into chat).
3. Fixing `SemanticImageCache.java` matching gaps (Type A) or generating and publishing missing illustrations (Type B).

> [!NOTE]
> For image formatting standards (`768x336`, 60% JPEG, GCS metadata contract), see the companion skill:
> **[`gcs-image-seeding`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/gcs-image-seeding/SKILL.md)**.

---

## 1. Core Architecture & Failure Categories

Every incoming story prompt passes through [`SemanticImageCache.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCache.java). A hit requires either an **`O(1)` exact string match** or **TF-IDF cosine similarity $\ge 0.55$ with no cross-domain conflict**.

When a genuine miss occurs in production (after GCS warmup completes and with Gemini image generation disabled or failed), [`FirestoreMissedImageStore.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/FirestoreMissedImageStore.java) asynchronously persists the **exact verbatim trimmed frontend `imagePrompt`** to Cloud Firestore under `missed_image_prompts/{sha256(prompt)}` with `missCount` and TF-IDF diagnostics.

Warm Cloud Run instances automatically pick up newly uploaded GCS illustrations every **30 minutes** via incremental GCS refresh (`GcsCacheRefreshConfig` / `SemanticImageCache.refreshFromGcs()`) — **no backend restart or redeploy is required** for Type B image uploads.

### Type A: Vocabulary / Cache Logic Gap (Fix in Java — Zero New Images)
An appropriate illustration already exists in the cache, but the query misses due to Domain Stem Contamination (cross-domain guard lock), missing `DOMAIN_STEMS`, missing `SYNONYMS`, uncontracted multi-word phrases in `tokenise()`, or non-visual filler words in `BOILERPLATE_WORDS`.
*Resolution:* Update `SemanticImageCache.java`, run `./mvnw test`, re-run `simulate_cache.py`, and resolve hashes with `--type TYPE_A_CACHE_RULE`.

### Type B: True Visual Gap (Generate Seed Image Using Exact Frontend Prompt)
No existing cached illustration depicts the scene.
*Resolution:* Generate via Antigravity's built-in **`image-generator` subagent** (NEVER Gemini Image API, NEVER Pollinations) using the **exact verbatim frontend `imagePrompt`**, process with `process_images.py --image ... --prompt ...`, and publish + resolve in one command with `upload_to_gcs.py --sha h1,h2 --resolve-firestore`.

---

## 2. Streamlined 4-Step Workflow

```mermaid
flowchart TD
    A["1. Fetch & Simulate (1 command)\nsimulate_cache.py --from-firestore"] --> Z{"0 pending?"}
    Z -->|"Yes"| DONE0["Exit cleanly (0 pending)"]
    Z -->|"No"| B{"Type A or Type B?"}
    B -->|"Type A"| TA["Fix SemanticImageCache.java\n+ ./mvnw test\n+ resolve TYPE_A_CACHE_RULE"]
    B -->|"Type B"| C["2. Generate & Visual QA\nAntigravity image-generator tool\n(exact frontend prompt, zero text)"]
    C --> D["3. Process (1 command/image)\nprocess_images.py --image P --prompt EXACT\n(auto M-XXX, updates manifest & prompts)"]
    D --> E["Checkpoint #2 (Interactive & Mode A):\nShow Previews & Request Approval"]
    E --> F["4. Publish & Close Loop (1 command)\nupload_to_gcs.py --sha h1,h2 --resolve-firestore\n(GCS image.jpg + Firestore RESOLVED 14d TTL)"]
    F --> G["Backend auto-refreshes GCS every 30 min\n(No restart or Git push needed!)"]
```

### Step 1: Fetch & Triage Pending Misses (1 Command)
Fetch `PENDING` misses from Firestore and simulate live `SemanticImageCache.java` rules in one step (requires `BypassSandbox: true` for `gcloud` credentials):
```bash
python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore
```
- If `0` pending prompts exist, it prints `"No pending prompt entries found ... — nothing to simulate."` and exits `0` — stop immediately.
- For manual `non-showing-pictures-prompts.md` dumps, run `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py` (no flags).
- Inspect `missCount`, `fallbackOutcome` (`ALL_FAILED_503` vs `POLLINATIONS_OK`), and `Domain-blocked candidate` to classify each miss as **Type A** or **Type B**.

*(If fixing Type A gaps interactively: edit `SemanticImageCache.java`, run `cd Portugese-for-Kids-Backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw test`, re-run `simulate_cache.py --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json --emit-hit-hashes ...`, and mark resolved with `fetch_missed_prompts.py resolve --type TYPE_A_CACHE_RULE`.)*

### Step 2: Generate Type B Illustrations & Visual QA
> [!CAUTION]
> 1. **ALWAYS use Antigravity's built-in `image-generator` subagent tool (`invoke_subagent`, `TypeName: "image-generator"`).**
> 2. **NEVER call the Gemini Image Creation API (`GEMINI_API_KEY`, `gemini-api` CLI, or `google-genai` SDK) and NEVER use Pollinations.**
> 3. **EXACT VERBATIM FRONTEND PROMPT RULE:** NEVER paraphrase or rewrite the stored frontend `imagePrompt`. Using the exact verbatim string guarantees a 1-to-1 SHA-256 match with Firestore and an `O(1)` exact cache hit (`1.000`).

*(In interactive runs without prior confirmation, present the Type B list and confirm before invoking `image-generator`. In Scheduled Mode A, proceed directly for up to `MAX_IMAGES_PER_RUN = 5` highest-`missCount` Type B gaps.)*

1. Invoke `image-generator` subagents in parallel with each entry's **exact verbatim frontend `imagePrompt`** (landscape wide banner composition, cute colorful kids storybook art, strictly zero visible text/letters/numbers).
2. Inspect every generated image via `read_file` to verify storybook style and **strictly zero visible text, letters, or numbers** (regenerate once if any text appears).

### Step 3: Process & Register (1 Command Per Image — Zero `incoming/` Boilerplate)
Run `process_images.py` directly on each generated image path (auto-assigns the next sequential `M-XXX` ID, resizes to `768×336` 60% white-flattened JPEG, writes `processed/<sha256>/image.jpg`, and automatically updates both `manifest.json` and `prompts.json` without touching `incoming/` or re-processing old images):
```bash
python3 Portugese-for-Kids-Backend/seed-images/process_images.py \
  --image /absolute/path/to/generated.jpg \
  --prompt "<exact verbatim frontend imagePrompt>"
```
- Because each Type B seed uses the exact verbatim frontend `imagePrompt`, an `O(1)` exact hit (`1.000`) is guaranteed; re-run `simulate_cache.py` only if you generated 1 image to cover multiple different prompts or edited `SemanticImageCache.java`.

### Step 4: Checkpoint #2 (Approval) → Publish to GCS & Resolve in Firestore (1 Command)
1. **STOP (Interactive & Mode A):** Present generated image previews (`![M-XXX](/abs/path/to/image.jpg)`), processed sizes, and SHA-256 hashes, and ask for explicit user approval before mutating GCS or Firestore.
2. Once approved, publish all new hashes to GCS (`image.jpg` with `custom-metadata=prompt=...`) **and** mark them `RESOLVED` (`TYPE_B_SEED_IMAGE`, 14-day `expireAt` TTL) in Firestore in **one single command** (use `BypassSandbox: true` for `gcloud` access):
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py \
     --sha <hash1>,<hash2>,<hash3> \
     --resolve-firestore
   ```
   *(Preview first anytime with `--dry-run`.)*
3. **No backend restart or Git push needed for Type B seeds:**
   - Warm Cloud Run instances automatically load new GCS images within 30 minutes via incremental GCS refresh (`SemanticImageCache.refreshFromGcs()`), and the 24h reopen cooldown prevents stale misses in the meantime.
   - `manifest.json` and `prompts.json` can be committed locally whenever convenient (`.github/workflows/deploy.yml` ignores `seed-images/**`, `.agents/**`, `README.md`, and `AGENT.md` so doc/manifest commits never trigger pointless Cloud Run redeploys).

> [!WARNING]
> **Git Safety Guardrails:**
> 1. **NEVER commit `non-showing-pictures-prompts.md`, `.missed-prompts-batch.json`, or `missed-prompts-*.json` to Git.**
> 2. **NEVER run `git push` without explicit user confirmation.**

---

## 3. Scheduled Automation Profile (Stage 1 — Mode A: Stage & Preview)

When invoked unattended by an Antigravity Scheduled Automation in **Mode A**:
1. Run `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore` (`BypassSandbox: true`). If `0` pending prompts exist, stop cleanly.
2. Report any **Type A** findings for human review (do not edit Java code unattended).
3. For up to **`MAX_IMAGES_PER_RUN = 5`** highest-`missCount` **Type B** gaps: generate via Antigravity's built-in `image-generator` subagent using the exact verbatim frontend `imagePrompt` (zero text verified via `read_file`), and process each via `process_images.py --image <path> --prompt "<exact>"`.
4. **STOP before** running `upload_to_gcs.py`, `fetch_missed_prompts.py resolve`, `git commit`, or `git push`. Present image previews and the single ready-to-run `upload_to_gcs.py --sha h1,h2 --resolve-firestore` command awaiting user approval.

---

## 4. Quick Reference Commands

| Action | Command |
|---|---|
| Fetch & Simulate Pending Firestore Misses | `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore` |
| Process Single Image (Auto `M-XXX`, Updates Manifest + Prompts) | `python3 Portugese-for-Kids-Backend/seed-images/process_images.py --image <path> --prompt "<exact>"` |
| Dry-Run Combined GCS Upload + Firestore Resolve | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore --dry-run` |
| Publish to GCS + Mark RESOLVED (14d TTL) in 1 Shot | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore` |
| Check Firestore Miss Stats | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py stats` |
| Mark Type A / Ignored Hashes in Firestore | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve --hashes <h1,h2> --type TYPE_A_CACHE_RULE` |
| Run Full Backend Unit Tests | `cd Portugese-for-Kids-Backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw test` |
