---
name: gcs-image-seeding
description: >-
  Standard operating procedure and reusable toolchain for formatting, processing,
  and syncing illustration images to the Google Cloud Storage semantic image cache
  (`gs://portugese-kids-image-cache/image-cache/`).
license: Apache-2.0
metadata:
  version: 2.1.0
---

# GCS Image Seeding Skill

Use this skill whenever you need to add, inspect, format, or upload story illustration images to the Portuguese for Kids semantic image cache in Google Cloud Storage (`gs://portugese-kids-image-cache/`).

> [!TIP]
> **Need to analyze missing cache prompts or fetch live cache misses from Firestore?**
> If you are pulling `PENDING` misses from Firestore (`missed_image_prompts`) or diagnosing why prompts in `non-showing-pictures-prompts.md` failed to hit cached images, use the companion skill:
> **[`missing-cache-prompt-analysis`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/.agents/skills/missing-cache-prompt-analysis/SKILL.md)**.
> It fetches pending Firestore misses, separates `SemanticImageCache.java` gaps (Type A) from true visual gaps (Type B), generates new images using the exact verbatim frontend `imagePrompt`, uploads to GCS, and marks Firestore entries `RESOLVED`.

---

## 1. Quick Start Workflow

To add new images to the cache:

### Step 1: Provide the Image & Prompt
Choose one of these methods to stage files into [`Portugese-for-Kids-Backend/seed-images/incoming/`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/incoming/):

* **Method A (Sequential `M-XXX` ID + Sidecar `.txt` — Recommended):**  
  1. Name the image with the next sequential ID (e.g. `M-150.jpg`) and place a companion `M-150.txt` in `Portugese-for-Kids-Backend/seed-images/incoming/` containing the exact prompt text.
  2. Register `"M-150": "<exact prompt>"` in [`Portugese-for-Kids-Backend/seed-images/prompts.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/prompts.json).
* **Method B (Known Story ID / Code in `prompts.json`):**  
  Name the file with a known ID from `prompts.json` (e.g. `M-01.jpg`, `school-02.png`).
* **Method C (CLI single file):**  
  ```bash
  python3 Portugese-for-Kids-Backend/seed-images/process_images.py --image path/to/my_image.png --prompt "exact prompt string" --id "M-150"
  ```

### Step 2: Process & Validate Locally
Run the automated image processing pipeline (requires `Pillow`; use host Python or `BypassSandbox: true` if run by a sandboxed agent):
```bash
python3 Portugese-for-Kids-Backend/seed-images/process_images.py
```
This automatically:
1. Flattens transparency onto a solid white background (`#FFFFFF`).
2. Resizes the image to the standard desktop/mobile ratio: **`768 x 336`** pixels.
3. Compresses to baseline **JPEG at 60% quality** (`~40–60 KB`).
4. Generates the exact SHA-256 hash matching `prompt.strip()` UTF-8 bytes.
5. Stages `image.jpg` and `prompt.txt` in [`Portugese-for-Kids-Backend/seed-images/processed/<sha256>/`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/processed/).
6. Updates [`Portugese-for-Kids-Backend/seed-images/manifest.json`](file:///Users/mesutuluag/Documents/codingProjects/practice-portuguese/Portugese-for-Kids-Backend/seed-images/manifest.json).

### Step 3: Simulate or Audit Cache Coverage (Optional)
* **Simulate natural story prompts** (live rules from `SemanticImageCache.java`):
  ```bash
  python3 Portugese-for-Kids-Backend/seed-images/simulate_cache.py
  ```
* **Audit canonical story prompt templates**:
  ```bash
  python3 Portugese-for-Kids-Backend/seed-images/audit_cache.py
  ```

### Step 4: Upload to Google Cloud Storage (Requires Explicit User Approval)
Preview changes first with dry-run:
```bash
python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <hash_prefix> --dry-run
```

Once explicitly confirmed by the user, upload to GCS (requires `BypassSandbox: true` for `gcloud` credentials access):
```bash
python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py --sha <hash_prefix>
```
*(Or upload all un-uploaded manifest entries: `python3 Portugese-for-Kids-Backend/seed-images/upload_to_gcs.py`)*

Finally, verify the uploaded object and its `custom_fields.prompt` metadata in GCS:
```bash
gcloud storage objects describe "gs://portugese-kids-image-cache/image-cache/<full_sha256>/image.jpg"
```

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
    └── SKILL.md                  # Gap analysis, SemanticImageCache fix, and seeding workflow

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
> 1. **NEVER PUSH TO GCS WITHOUT EXPLICIT USER CONFIRMATION.**
>    Always display the list or manifest of staged files and verify `gcloud` authentication before initiating any upload to `gs://portugese-kids-image-cache/`.
> 2. **ALWAYS USE ANTIGRAVITY'S BUILT-IN `image-generator` SUBAGENT TOOL (`invoke_subagent`, `TypeName: "image-generator"`).**
>    **NEVER call the Gemini Image Creation API (`GEMINI_API_KEY`, `gemini-api` CLI, or `google-genai` SDK) and NEVER use Pollinations** to generate seed images. Always pass the **exact verbatim frontend `imagePrompt`** for Firestore-sourced misses.
> 3. **NEVER COMMIT `non-showing-pictures-prompts.md` OR `.missed-prompts-batch.json` TO GIT.**
>    Story prompt test dumps, Firestore export batches, and audit scratchpads must remain untracked.
