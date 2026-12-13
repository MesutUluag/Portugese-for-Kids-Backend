---
name: gcs-image-seeding
description: >-
  Standard operating procedure and reusable toolchain for formatting, processing,
  and syncing illustration images to the Google Cloud Storage semantic image cache
  (`gs://portugese-kids-image-cache/image-cache/`).
license: Apache-2.0
metadata:
  version: 2.3.0
---

# GCS Image Seeding Skill

Use this skill whenever you need to add, inspect, format, or upload story illustration images to the Portuguese for Kids semantic image cache in Google Cloud Storage (`gs://portugese-kids-image-cache/`).

> [!TIP]
> **Need to analyze missing cache prompts or fetch live cache misses from Firestore?**
> If you are pulling `PENDING` misses from Firestore (`missed_image_prompts`) or diagnosing why prompts in `non-showing-pictures-prompts.md` failed to hit cached images, use the companion skill:
> **[`missing-cache-prompt-analysis`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/missing-cache-prompt-analysis/SKILL.md)**.
> It fetches pending Firestore misses, checks live cache coverage, generates missing illustrations using the exact verbatim frontend `imagePrompt` (no Java code changes), uploads to GCS, and marks Firestore entries `RESOLVED`.

---

## 1. Quick Start Workflow

To add new images to the cache:

### Step 1 & 2: Process & Auto-Register (Recommended Single Command)
Pass any generated image directly to `process_images.py` — it auto-assigns the next sequential `M-XXX` ID, resizes to **`768 × 336`** (alpha flattened onto `#FFFFFF`, **60% baseline JPEG** ~35–65 KB), computes `sha256(prompt.strip())`, writes `processed/<sha256>/image.jpg`, and updates both [`manifest.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/manifest.json) and [`prompts.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/prompts.json) without touching `incoming/`:
```bash
python3 Portugese-for-Kids-Backend/seed-images/process_images.py \
  --image /path/to/generated.jpg \
  --prompt "<exact verbatim frontend prompt>"
```
*(Batch fallback: drop `M-XXX.jpg` + `M-XXX.txt` into `seed-images/incoming/` and run `python3 Portugese-for-Kids-Backend/seed-images/process_images.py`.)*

### Step 3: Upload to GCS & Close Firestore Loop (Interactive Confirmation / Automated in Scheduled Mode B)
Preview first with `--dry-run` (interactive runs):
```bash
python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore --dry-run
```

Once confirmed by the user (or automatically in pre-authorized **Scheduled Mode B** runs of `missed-image-cache-sync`), upload `image.jpg` (with `custom-metadata=prompt=...`) and mark the hashes `RESOLVED` (14-day TTL) in Firestore in one command (`BypassSandbox: true` for `gcloud` credentials):
```bash
python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <h1,h2> --resolve-firestore
```
*(Pass `--include-prompt-txt` only if you also want the legacy sibling `prompt.txt`. Warm Cloud Run instances automatically pick up newly uploaded GCS images within 4 hours via incremental refresh — no restart needed.)*

---

## 2. Technical Standards (`GcsImageStore` Contract)

All cached images must conform strictly to the backend expectations in [`GcsImageStore.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/GcsImageStore.java) and [`SemanticImageCache.java`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/src/main/java/com/mesutuluag/portugeseforkidsbackend/image/SemanticImageCache.java):

| Parameter | Specification | Notes |
| :--- | :--- | :--- |
| **Dimensions** | `768 x 336` px | 16:7 ratio optimized for story banners on mobile & web |
| **Format** | Baseline JPEG (`image/jpeg`) | Alpha flattened to white background |
| **Quality** | `0.60` (60%) | Targets ~30–50 KB per asset |
| **Hash Key** | `sha256(prompt.strip())` | Lowercase hexadecimal string |
| **Primary Blob** | `image-cache/<sha256>/image.jpg` | Includes custom metadata: `prompt: "<prompt>"` |
| **Companion Blob** | `image-cache/<sha256>/prompt.txt` | UTF-8 plain text for fallback & audits |

---

## 3. Directory Layout

```
.agents/skills/
├── gcs-image-seeding/
│   └── SKILL.md                  # This skill definition
└── missing-cache-prompt-analysis/
    └── SKILL.md                  # Missed prompt fetch, image generation, and GCS loading workflow

Portugese-for-Kids-Backend/
└── seed-images/
    ├── incoming/                 # Drop incoming raw files here (.png, .jpg, .webp, .txt)
    ├── processed/                # Auto-generated 768x336 JPEG & prompt.txt folders
    │   └── <sha256>/
    │       ├── image.jpg
    │       └── prompt.txt
    ├── manifest.json             # Registry of processed images & their targets
    ├── prompts.json              # Custom ID-to-prompt overrides (e.g. M-01 to M-151)
    ├── fetch_missed_prompts.py   # Fetches PENDING Firestore misses & marks entries RESOLVED
    ├── process_images.py         # Automated resizing, conversion & hash staging script
    ├── simulate_cache.py         # TF-IDF cosine similarity simulator matching SemanticImageCache
    ├── upload_to_gcs.py          # GCS upload script (supports --dry-run and --sha)
    └── audit_cache.py            # Audit tool verifying coverage against story prompts
```

---

## 4. Safety & Authorization Guardrails

> [!CAUTION]
> 1. **NEVER PUSH TO GCS WITHOUT EXPLICIT USER CONFIRMATION IN INTERACTIVE RUNS.**
>    In interactive runs, always display the list or manifest of staged files and verify `gcloud` authentication before initiating any upload to `gs://portugese-kids-image-cache/`. *(Exception: pre-authorized unattended **Scheduled Mode B** runs of `missed-image-cache-sync`, capped at 5 visually verified zero-text illustrations per run.)*
> 2. **ALWAYS USE ANTIGRAVITY'S BUILT-IN `image-generator` SUBAGENT TOOL (`invoke_subagent`, `TypeName: "image-generator"`).**
>    **NEVER call the Gemini Image Creation API (`GEMINI_API_KEY`, `gemini-api` CLI, or `google-genai` SDK) and NEVER use Pollinations** to generate seed images. Always pass the **exact verbatim frontend `imagePrompt`** for Firestore-sourced misses.
> 3. **NEVER COMMIT `non-showing-pictures-prompts.md` OR `.missed-prompts-batch.json` TO GIT.**
>    Story prompt test dumps, Firestore export batches, and audit scratchpads must remain untracked.
