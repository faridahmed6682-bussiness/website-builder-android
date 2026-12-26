---
name: pdf-processing-pro
description: Production-ready PDF processing with forms, tables, OCR, validation, and batch operations. Use when working with complex PDF workflows in production environments, processing large volumes of PDFs, or requiring robust error handling and validation.
triggers: pdf processing pro, pdf, processing, ocr, pdfs, পিডিএফ, পিডিএফ প্রসেসিং, পিডিএফ ফর্ম
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/document-processing/pdf-processing-pro/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `pdf-processing-pro` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** script-free workflow guide (bundled helper scripts, `pip install`, and `chmod` commands removed for safe in-app use).

## Website Builder adaptation notes

- **No local shell or bundled Python scripts:** this Android app has no shell executor and ships no `.py`/`.sh` scripts. Treat every step below as a conceptual design and code-generation checklist for the user's web or Android project.
- **Website Builder role:** the **Planner** owns requirements and the validation checklist; the **Coder** implements the chosen library or UI; the **Reviewer** verifies privacy and safety; the **Tester** checks edge cases (corrupt, flat, encrypted, multi-page PDFs).
- **Privacy & security:** process sensitive PDFs locally or over HTTPS only, never hardcode API keys or secrets, never log full personal document contents, and always leave signature fields blank for the user.

# PDF Processing Pro

Structured guide for designing reliable PDF workflows: text extraction, form filling, table parsing, scanned-document OCR, merging/splitting, and validation.

## Core Workflows

### 1. Text Extraction
- Prefer selectable-text extraction first; fall back to OCR only when pages contain scanned images or empty text layers.
- Process multi-page documents page by page to avoid high memory usage on large files.
- Preserve page numbers, headings, and reading order (handle multi-column layouts carefully).
- Check for encrypted/password-protected PDFs and prompt the user clearly instead of crashing.

### 2. PDF Form Processing (AcroForm & Flat PDFs)
1. **Analyze structure:** inspect whether the PDF has fillable AcroForm fields (text, checkbox, radio, dropdown) or is a flat/scanned document requiring coordinate overlay.
2. **Define schema:** list required fields, data types, max lengths, date formats, and allowed enum values.
3. **Validate input before writing:** reject malformed dates, invalid emails, missing required fields, or overflowing strings early with clear field-level errors.
4. **Map & fill safely:** write values into matching fields without flattening originals unless explicitly requested; always save to a new output file so the template remains intact.
5. **Review visually:** verify alignment, font size, Unicode/Bengali glyph rendering, checkboxes, and page breaks; keep signature fields blank.

### 3. Table Extraction
- Detect ruled borders first, then whitespace-aligned columns for borderless reports.
- Handle multi-page tables by merging repeated headers and preserving row order.
- Validate merged cells, numeric formatting (commas, currency symbols, negative parentheses), and totals before exporting to CSV/JSON.

### 4. OCR for Scanned PDFs
- Preprocess page images (upright rotation/deskew, high contrast, reasonable DPI such as 200–300 DPI) before OCR.
- Pair OCR output with confidence scores and highlight low-confidence fields for human verification.
- On Android, prefer on-device ML Kit Text Recognition when Latin/supported scripts fit; for Bengali or complex layouts, disclose when cloud vision processing is required and avoid sending sensitive PII without user consent.

### 5. Merge, Split, and Integrity Checks
- Validate page count, file size limits, and PDF header integrity before batch work.
- Support partial-failure reporting per file (succeeded / skipped / failed with reason) so one corrupt PDF does not abort the whole batch.

## Recommended Library Choices (Conceptual)
- **Web / Browser (client-side):** `pdf-lib` (create/edit/fill forms, merge/split), `pdfjs-dist` (render previews and extract text).
- **Android (native):** `android.graphics.pdf.PdfRenderer` (preview pages), `PdfDocument` (generate simple PDFs), on-device ML Kit for scanned text where supported.
- **Validation & Safety:** enforce strict file-size and page-count caps, sanitize filenames on export, and never execute embedded JavaScript inside untrusted PDFs.
