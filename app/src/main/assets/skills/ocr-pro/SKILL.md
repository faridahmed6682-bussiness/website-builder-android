---
name: ocr-pro
description: Clean, script-free guide for designing reliable OCR pipelines: image preprocessing, engine choice (on-device vs cloud), confidence handling, and structured post-processing.
triggers: ocr pro, ocr, text extraction, scan to text, ওসিআর, ছবি থেকে লেখা, স্ক্যান টেক্সট
---

> **Source:** Local Website Builder playbook (script-free workflow, no external scripts or installers)
> **License:** MIT (original concise workflow for Website Builder Android)

## Adaptation Notes
- Pure Markdown workflow — **no Python scripts, no `pip install`, no system package installers**.
- Always ask before uploading private documents (IDs, invoices, medical/bank scans) to any remote vision API, and never hardcode API keys in client code.

# OCR Pro Playbook

Use this workflow when building document scanners, receipt/invoice readers, screenshot-to-text tools, or scanned-PDF extraction features for web or Android.

## 1. Choose the Right OCR Engine
- **On-device first (Android):** ML Kit Text Recognition is fast, private, and offline-friendly for supported scripts (Latin and regional models). Disclose language support limits clearly if Bengali or handwritten text needs higher accuracy.
- **Multimodal / Cloud Vision:** only when layout understanding (tables, receipts, Bengali mixed script, handwriting) exceeds on-device models — route through a secure backend or user-approved API key, with clear privacy disclosure.
- **Digital PDFs first:** check for an embedded text layer before running OCR so you do not degrade crisp digital text.

## 2. Image Preprocessing Checklist
- Auto-rotate using EXIF orientation or detected text baseline (deskew).
- Crop tightly to document edges to remove distracting backgrounds.
- Improve contrast and uneven lighting (shadows from phone cameras hurt accuracy far more than resolution).
- Use sensible resolution (keep memory safe on mobile; avoid huge uncompressed bitmaps that trigger OOM).

## 3. Extraction & Confidence Handling
- Preserve bounding boxes / reading order for multi-column pages and tables.
- Track per-line or per-field confidence when available; visually highlight low-confidence fields so the user can fix them quickly.
- Normalize common OCR errors carefully (e.g., `O` vs `0` in numeric totals, `l` vs `1` in dates) only using field-type rules — never silently alter names or IDs.

## 4. Structured Post-Processing & UX
- Parse domain fields (merchant, date, line items, subtotal, tax, total) and cross-check arithmetic (e.g., sum of line items vs subtotal).
- Offer one-tap Copy, Edit, and Export (TXT/JSON/CSV) alongside the original image preview so users can verify accuracy at a glance.
- Show helpful error states for blurry, too-dark, empty, or unsupported-language images.
