---
name: missing-cache-prompt-analysis
description: >-
  Standard operating procedure for fetching and analyzing missing image cache prompts
  (primarily from Cloud Firestore `missed_image_prompts`, or fallback `non-showing-pictures-prompts.md`),
  diagnosing whether failures stem from SemanticImageCache.java vocabulary/normalization gaps
  (Type A) or true visual gaps (Type B), generating missing seed illustrations via the
  image-generator subagent using the exact verbatim frontend imagePrompt, deploying to GCS
  via gcs-image-seeding, and marking processed Firestore records as RESOLVED. Supports both
  interactive runs and Antigravity Scheduled Automation (Mode A stage-and-preview).
license: Apache-2.0
metadata:
  version: 2.0.0
---

# Missing Cache Prompt Analysis & Remediation Skill

Use this skill whenever:
1. Checking Cloud Firestore (`missed_image_prompts`, status `PENDING`) for live story image requests that missed `SemanticImageCache` (interactive or via an Antigravity Scheduled Automation).
2. The user provides a manual batch of story prompts that did not hit the cache (e.g. in `.agents/skills/gcs-image-seeding/non-showing-pictures-prompts.md` or pasted into chat).
3. Diagnosing why semantic similarity fell below the `0.55` threshold, fixing backend matching logic (Type A), generating new seed illustrations only where true visual gaps exist (Type B), uploading to GCS, and marking Firestore entries `RESOLVED`.

> [!NOTE]
> For the physical pipeline that resizes images to `768x336`, generates SHA-256 folders, and uploads to GCS, see the companion skill:
> **[`gcs-image-seeding`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/gcs-image-seeding/SKILL.md)**.

---

## 1. Core Architecture & Failure Categories

Every incoming story prompt passes through [`SemanticImageCache.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCache.java). A cache hit requires either an **`O(1)` exact string match** or **TF-IDF cosine similarity $\ge 0.55$ with no cross-domain conflict**.

When a genuine miss occurs in production (after GCS warmup completes and with Gemini image generation disabled or failed), [`FirestoreMissedImageStore.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/FirestoreMissedImageStore.java) asynchronously persists the **exact verbatim trimmed frontend `imagePrompt`** to Cloud Firestore under `missed_image_prompts/{sha256(prompt)}` with `missCount` and TF-IDF diagnostics.

Every missed prompt falls into one of two categories:

### Type A: Vocabulary / Cache Logic Gap (Fix in Java Backend — Zero New Images Needed)
An appropriate illustration already exists in the cache, but the query misses it due to:
* **Domain Stem Contamination (Cross-Domain Lock):** A secondary object in the prompt contains a word from another theme's `DOMAIN_STEMS` (e.g. `"bank card"` at a pharmacy triggering `"bank"`, `"convenience shop"` at a petrol station triggering `"store"`). Fixed via multi-word phrase normalization in `tokenise()` (e.g. `.replaceAll("\\bbank\\s+cards?\\b", "card")`).
* **Missing Domain Stems** in `DOMAIN_STEMS`: e.g. `"waiter"` or `"whiteboard"` not receiving the `2x` domain anchor boost when the prompt omits the literal location word.
* **Missing Synonyms** in `SYNONYMS`: e.g. `"student"` / `"pupil"` → `"school"`, `"patient"` → `"person"`, `"wine"` → `"drink"`, `"codfish"` → `"cod"`.
* **Uncontracted Multi-Word Phrases** in `tokenise()`: e.g. `"medical office"` → `"hospital"`, `"display screen"` → `"board"`.
* **Unfiltered Boilerplate/Filler Words** in `BOILERPLATE_WORDS`: non-visual filler words inflating the query vector L2 norm and dropping cosine similarity by `0.08–0.15`.

*Resolution:* Update `SemanticImageCache.java`, run `./mvnw test` (ensuring `KEEP_ER_OR_NOUNS` and all unit tests pass), re-run `simulate_cache.py`, and mark resolved hashes in Firestore with `--type TYPE_A_CACHE_RULE`. **Zero image generation needed.**

### Type B: True Visual Gap (Generate New Seed Images Using Exact Frontend Prompt)
Even after Type A vocabulary/domain normalization, no existing illustration in the cache depicts the core setting, action, or subject.

*Resolution:* Generate the minimal set of sequential `M-XXX` seed illustrations via the **`image-generator` subagent (NEVER Pollinations)** using the **exact verbatim frontend `imagePrompt`** persisted in Firestore, process via `process_images.py`, upload to GCS following [`gcs-image-seeding`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/gcs-image-seeding/SKILL.md), and mark resolved in Firestore with `--type TYPE_B_SEED_IMAGE --seed-id M-XXX`.

---

## 2. Standard Operating Procedure (Step-by-Step)

```mermaid
flowchart TD
    A["1. Fetch PENDING misses from Firestore\n(fetch_missed_prompts.py fetch)\nor fallback non-showing-pictures-prompts.md"] --> Z{"0 pending\nprompts?"}
    Z -->|"Yes"| DONE0["Exit cleanly:\nNo pending misses"]
    Z -->|"No"| B["2. Run Baseline Simulation\n(python3 seed-images/simulate_cache.py)"]
    B --> C["3. Fix Type A Gaps in SemanticImageCache.java\n(domain stems, synonyms, regex, boilerplate)"]
    C --> D["Run ./mvnw test & Re-run simulate_cache.py"]
    D --> E{"Any Type B\nTrue Visual Gaps left?"}
    E -->|"0 visual gaps\n(100% hit rate)"| J["Commit SemanticImageCache.java,\nPresent 100% Hit Table & Resolve in Firestore"]
    E -->|"N visual gaps remain"| F["4. Checkpoint #1 (Interactive):\nReport Root Causes, Hit Table (by missCount),\nand Exact Frontend Prompts for M-XXX"]
    F --> G["5. Generate M-XXX via image-generator subagent\n(EXACT frontend prompt, NO Pollinations, zero text)"]
    G --> H["6. Save incoming/M-XXX.jpg + M-XXX.txt (exact prompt),\nupdate prompts.json, run process_images.py & verify 100% hit"]
    H --> I["7. Commit manifest.json & prompts.json locally\n(NEVER commit .missed-prompts-batch.json)"]
    I --> K["8. Checkpoint #2 (Mandatory in Interactive & Mode A):\nShow Image Previews & Ask User Approval"]
    K --> L["Upload to GCS (upload_to_gcs.py --sha)\n& Verify custom_fields.prompt"]
    L --> M["9. Mark RESOLVED in Firestore\n(fetch_missed_prompts.py resolve)"]
```

### Step 1: Ingest Pending Missed Prompts (Firestore-First)
**Primary source — Cloud Firestore (`missed_image_prompts`):**
Fetch `PENDING` misses sorted by `missCount DESC, lastSeenAt DESC` (requires `BypassSandbox: true` when `gcloud` needs `~/.config/gcloud` access):
```bash
python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py fetch \
  --status PENDING \
  --limit 50 \
  --out Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json
```
- If `0` pending prompts are returned, report `"No pending missed image prompts in Firestore"` and stop.
- Pay special attention to high `missCount`, `ALL_FAILED_503` outcomes, and entries where `bestBlockedScore` is populated (strong signal of Type A Domain Stem Contamination).

**Manual fallback (`non-showing-pictures-prompts.md`):**
If the user explicitly provided prompts in `non-showing-pictures-prompts.md` or chat instead of Firestore, pass `--input path/to/file` to `simulate_cache.py` and skip Step 9.

Ensure [`Portugese-for-Kids-Backend/seed-images/manifest.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/manifest.json) is in sync with the current GCS bucket count before simulating.

### Step 2: Run the Dynamic Simulation Tool
Run [`Portugese-for-Kids-Backend/seed-images/simulate_cache.py`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/simulate_cache.py), which **dynamically parses** `STOP_WORDS`, `BOILERPLATE_WORDS`, `KEEP_ER_OR_NOUNS`, `DOMAIN_STEMS`, `SYNONYMS`, and `tokenise()` regex rules straight from `SemanticImageCache.java`:
```bash
# Simulate the exported Firestore batch:
python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py \
  --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json

# Or fetch + simulate in one command:
python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore

# Legacy manual dump fallback:
python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py
```
For every prompt, `simulate_cache.py` outputs:
* `[HIT]` (exact `1.000` or TF-IDF $\ge 0.55$) or `[MISS]` ($< 0.55$)
* Production frequency (`xN`), `promptHash` prefix, and top-3 candidate matches
* For misses: active query tokens, detected domain stems, `fallbackOutcome`, and **Domain-blocked candidates**.

### Step 3: Remediate Type A Gaps in `SemanticImageCache.java`
*(In Scheduled Mode A, report Type A findings and proposed Java fixes in the summary instead of modifying Java code unattended; apply Type A edits interactively or once confirmed.)*
1. Open [`SemanticImageCache.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCache.java).
2. Fix **Domain Stem Contamination** or multi-word phrases in `tokenise()`.
3. Add missing anchor stems to `DOMAIN_STEMS`, vocabulary mappings to `SYNONYMS` (respecting `KEEP_ER_OR_NOUNS` and `SemanticImageCacheTest.java`), and non-visual filler words to `BOILERPLATE_WORDS`.
4. Run the full backend test suite to verify zero regressions:
   ```bash
   cd Portugese-for-Kids-Backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw test
   ```
5. Re-run `simulate_cache.py` (optionally with `--emit-hit-hashes Portugese-for-Kids-Backend/seed-images/.missed-prompts-typea-hits.json`) to see how many prompts now hit existing cached images.

### Step 4: Checkpoint #1 — Present Analysis & Confirm Type B Generation
If all prompts now hit ($\ge 0.55$), commit `SemanticImageCache.java`, present the 100% hit table, and proceed to Step 9 (resolving Type A hashes in Firestore).

If **Type B True Visual Gaps** remain (in interactive runs, when the user has not already authorized generation):
1. Present the **Root Cause Breakdown** and **Post-Fix Simulation Table** ranked by `missCount`.
2. List the exact **`M-XXX` IDs** and the **exact verbatim frontend `imagePrompt`** from Firestore for each gap.
3. **Ask the user for confirmation** to generate those `M-XXX` illustrations.

### Step 5: Generate Type B Illustrations via `image-generator` Subagent (Exact Frontend Prompt Contract)
> [!IMPORTANT]
> **EXACT VERBATIM FRONTEND PROMPT RULE:**
> - **NEVER paraphrase or rewrite** the stored frontend `imagePrompt` when creating `M-XXX` entries!
> - Use the **exact verbatim `prompt` string from Firestore** for `image-generator`, `incoming/M-XXX.txt`, `prompts.json["M-XXX"]`, and GCS metadata. This guarantees that `sha256(prompt.strip())` in GCS matches the Firestore `promptHash` 1-to-1 and produces an **`O(1)` exact hit (`1.000`)** on future identical frontend requests.
> - If multiple missed prompts cluster around the same visual scene, pick the **exact verbatim frontend `imagePrompt` of the highest-`missCount` entry** and confirm in `simulate_cache.py` that sibling prompts score $\ge 0.55$ against it; if a sibling still misses, generate a separate `M-XXX` using that sibling's exact verbatim prompt.

1. Determine the next sequential IDs in [`Portugese-for-Kids-Backend/seed-images/prompts.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/prompts.json) (e.g. `M-152`, `M-153`).
2. Invoke Antigravity's built-in **`image-generator` subagent tool** (`invoke_subagent` with `TypeName: "image-generator"`) using the exact verbatim frontend `imagePrompt` (requesting landscape 16:7 composition, cute colorful storybook kids style, and strictly no visible text):
   > [!CAUTION]
   > **ALWAYS use Antigravity's built-in `image-generator` subagent tool (`invoke_subagent`, `TypeName: "image-generator"`).**
   > **NEVER call the Gemini Image Creation API (`GEMINI_API_KEY`, `gemini-api` CLI, or `google-genai` SDK) and NEVER use Pollinations to generate seed images.**
3. Inspect every generated image: confirm landscape composition, cute colorful storybook style, and **strictly zero visible letters, words, or numbers** on signs, menus, tickets, or screens. Regenerate if any visible text or numbers appear.

### Step 6: Process, Register & Verify 100% Hit Rate
1. Copy each generated image into `Portugese-for-Kids-Backend/seed-images/incoming/M-XXX.jpg` with companion `Portugese-for-Kids-Backend/seed-images/incoming/M-XXX.txt` containing the **exact verbatim frontend `imagePrompt`** (so `manifest.json` records `"id": "M-XXX"` and exact `sha256`).
2. Add `"M-XXX": "<exact verbatim frontend imagePrompt>"` to [`Portugese-for-Kids-Backend/seed-images/prompts.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/prompts.json).
3. Run the processing pipeline (resizes to `768x336`, flattens alpha onto `#FFFFFF`, compresses to 60% baseline JPEG, writes `processed/<sha256>/image.jpg` + `prompt.txt`, and updates `manifest.json`):
   > [!NOTE]
   > `process_images.py` requires `Pillow`. In a sandboxed agent environment, run with `BypassSandbox: true`:
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/process_images.py
   ```
4. Re-run the simulator and confirm **100.0% Hit Rate (`Misses: 0`)** (and exact `1.000` matches for newly generated prompts):
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py \
     --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json
   ```

### Step 7: Local Git Commits (Interactive / Post-Approval)
Stage and commit code and metadata changes locally in `Portugese-for-Kids-Backend`:
```bash
git -C Portugese-for-Kids-Backend add \
  src/main/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCache.java \
  src/test/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCacheTest.java
git -C Portugese-for-Kids-Backend commit -m "fix(cache): update domain stems and synonym normalisation"

git -C Portugese-for-Kids-Backend add seed-images/manifest.json seed-images/prompts.json
git -C Portugese-for-Kids-Backend commit -m "feat(seed): register M-XXX to M-YYY seed images in manifest and prompts"
```

> [!WARNING]
> **Git Safety Guardrails:**
> 1. **NEVER commit `non-showing-pictures-prompts.md`, `.missed-prompts-batch.json`, `missed-prompts-*.json`, or plan/audit markdown files to Git.**
> 2. **NEVER run `git push` without the user explicitly asking.**

### Step 8: Checkpoint #2 — User Approval & GCS Upload
1. Present the generated image previews (`![M-XXX](/absolute/path/to/artifact.jpg)`), the **100% Cache Hit Simulation Table**, and the exact Firestore hashes to be marked `RESOLVED`.
2. **STOP and ask for explicit user approval** before uploading to `gs://portugese-kids-image-cache/image-cache/` or mutating Firestore.
3. Once approved, upload each new hash via `upload_to_gcs.py` (using `BypassSandbox: true` for `gcloud` credentials access):
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <hash_prefix>
   ```
4. Verify each uploaded object in GCS:
   ```bash
   gcloud storage objects describe "gs://portugese-kids-image-cache/image-cache/<full_sha256>/image.jpg"
   ```
   Confirm `content_type: image/jpeg`, `size` (~35–65 KB), and `custom_fields.prompt` equals the exact verbatim frontend prompt.

### Step 9: Mark Resolved in Firestore & Post-Deploy Reminder
1. Preview the Firestore status updates first with `--dry-run` (by default, `RESOLVED` entries automatically receive a native Firestore `expireAt` timestamp set to **14 days** from resolution for automatic Firestore TTL deletion — override with `--ttl-days N` or `--ttl-days 0` to disable; `IGNORED` entries stay persistent unless `--ttl-days` is passed):
   ```bash
   python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve \
     --hashes <sha1>,<sha2> \
     --type TYPE_B_SEED_IMAGE \
     --seed-id M-152 \
     --dry-run
   ```
2. Apply the resolution update (once approved alongside Checkpoint #2):
   ```bash
   # Type B (new GCS seed image — auto-expires in 14d via Firestore TTL):
   python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve \
     --hashes <sha1> \
     --type TYPE_B_SEED_IMAGE \
     --seed-id M-152

   # Type A (fixed via SemanticImageCache.java — auto-expires in 14d via Firestore TTL):
   python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve \
     --hashes <sha1>,<sha2> \
     --type TYPE_A_CACHE_RULE \
     --note "Updated SemanticImageCache normalization"

   # Junk / unusable prompt (kept persistent so it is not re-queued):
   python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve \
     --hashes <sha1> \
     --type IGNORED \
     --note "Out-of-scope test prompt"
   ```
3. Remind the user:
   - **Type A** changes take effect once `Portugese-for-Kids-Backend` is deployed to Cloud Run.
   - **Type B** GCS images load on Cloud Run instance startup/warmup (next deploy or cold start); `FirestoreMissedImageStore`'s 24-hour reopen cooldown prevents stale instances from re-queueing them, and Firestore TTL deletes the `RESOLVED` doc automatically after 14 days (reopening clears `expireAt`).

---

## 3. Scheduled Automation Profile (Stage 1 — Mode A: Stage & Preview)

When this skill is executed unattended by an Antigravity Scheduled Automation in **Mode A**:
1. Run `fetch_missed_prompts.py fetch --status PENDING --limit 50 --out Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json`.
   - If `0` pending prompts exist, report `"No pending missed image prompts in Firestore"` and finish immediately.
2. Run `simulate_cache.py --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json`.
3. Classify every miss as **Type A** (report proposed `SemanticImageCache.java` rule changes without editing Java code unattended) or **Type B** (true visual gap).
4. For **Type B** gaps (strictly capped at **`MAX_IMAGES_PER_RUN = 5`**, prioritized by highest `missCount`):
   - Generate each image via Antigravity's built-in `image-generator` subagent (`invoke_subagent`, `TypeName: "image-generator"`) using the **exact verbatim frontend `imagePrompt`** (NEVER call the Gemini Image Creation API / `gemini-api` CLI and NEVER use Pollinations; verify landscape composition and strictly zero visible text/numbers).
   - Stage `incoming/M-XXX.jpg` + `M-XXX.txt`, register in `prompts.json`, run `process_images.py`, and re-run `simulate_cache.py` to confirm hits.
5. **STOP before** `upload_to_gcs.py`, `fetch_missed_prompts.py resolve`, `git commit`, or `git push`. Present image previews, simulation table, and the exact approval summary so the user can approve upload & Firestore resolution in one reply.

---

## 4. Quick Reference Commands

| Action | Command |
|---|---|
| Check Firestore Miss Stats | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py stats` |
| Fetch Pending Firestore Misses | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py fetch --status PENDING --out Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json` |
| Simulate Exported Firestore Batch | `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --input Portugese-for-Kids-Backend/seed-images/.missed-prompts-batch.json` |
| Fetch & Simulate in One Step | `python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py --from-firestore` |
| Run Full Backend Unit Tests | `cd Portugese-for-Kids-Backend && JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw test` |
| Process Incoming `M-XXX` Images | `python3 Portugese-for-Kids-Backend/seed-images/process_images.py` |
| Dry-Run GCS Upload | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <hash_prefix> --dry-run` |
| Upload Specific Hash to GCS | `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <hash_prefix>` |
| Verify Uploaded GCS Metadata | `gcloud storage objects describe "gs://portugese-kids-image-cache/image-cache/<sha256>/image.jpg"` |
| Dry-Run Firestore Resolve | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve --hashes <sha> --type TYPE_B_SEED_IMAGE --seed-id M-XXX --dry-run` |
| Mark Resolved in Firestore | `python3 Portugese-for-Kids-Backend/seed-images/fetch_missed_prompts.py resolve --hashes <sha> --type TYPE_B_SEED_IMAGE --seed-id M-XXX` |
