---
name: gemini-api-cli
description: Call the Gemini API from a shell/CI with the gemini-api CLI: media generation, file and video analysis, transcription and research tasks. Note: this app has no shell, so use it only where a terminal exists.
triggers: gemini api cli, gemini-api cli, gemini cli tool, gemini from shell, gemini command line api
---

# Gemini API from the command line

Adapted as a concise local summary of the `gemini-api-cli` skill from [google-gemini/gemini-skills](https://github.com/google-gemini/gemini-skills) (Apache License 2.0). The upstream body is not bundled verbatim; for current model names, parameters and limits, check the live Gemini API documentation first with the Docs MCP tools `mcp_gemini_docs_gemini_search_docs` (search) and `mcp_gemini_docs_gemini_get_doc` (read one page) when they are advertised this turn, instead of trusting memory — model ids and quotas change faster than this bundle.

## When to use

One-off or scripted Gemini API work from a terminal or CI job
(media generation, analysing files, transcription, research
tasks) where writing SDK code would be heavier than a command.
For calls inside application code, use the `gemini-api-dev`
skill instead.

## Honest limit in this app

This Android app has no shell, so the CLI cannot run here.
Use this skill when writing scripts/instructions the user will
run on a computer or server, or when a connected worker with a
terminal is actually available — never claim a CLI command was
run on the phone.

## Workflow

1. Verify before writing commands: search the current docs
   with `mcp_gemini_docs_gemini_search_docs`, then read the exact
   page with `mcp_gemini_docs_gemini_get_doc` for the current
   install method, subcommand names and flags. Do not invent
   flags from memory.
2. Auth: the key comes from an environment variable / secret
   store on that machine only. Never paste a key into chat, a
   script, a committed file, or a command line that will be
   logged; prefer the documented env-var route.
3. Prefer dry-run/preview options when the docs offer them,
   write generated media to explicit output paths, and check
   exit codes in scripts instead of assuming success.
4. Batch work: respect rate limits with pacing/backoff, make
   scripts resumable (skip already-produced outputs), and warn
   about metered cost before a large run.
