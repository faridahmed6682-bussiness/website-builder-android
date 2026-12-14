---
name: ultraworkers-claw-harness
description: UltraWorkers Claw CLI agent harness integrating file operations, glob/grep search, shell execution, claw doctor, claw acp, claw prompt, and claw status.
triggers: claw, ultraworkers, harness, claw doctor, claw acp, claw status, claw prompt
---

# UltraWorkers Claw Code Harness Skill
1. Core Capabilities:
   - File Operations: view_file, write_to_file, replace_file_content, delete_file, move, list_dir.
   - Search: grep_search, find_by_name.
   - Shell Execution: run_command, manage_task, code_execution_sandbox.
2. Claw CLI Commands:
   - claw_doctor: Full local environment, configuration, and API connectivity health check.
   - claw_status: Session, loaded skills, background tasks, and memory status inspector.
   - claw_acp: Agent Client Protocol capability and session handshake manager.
   - claw_prompt: Structured task execution harness with configurable agent parameters.
   NOTE: claw_doctor, claw_status, claw_acp and claw_prompt are not in the native tool list — call them via the text-JSON fallback, not as native tool calls.
3. Local OpenAI-Compatible & Custom Provider Setup:
   - Works seamlessly with Google Gemini, OpenRouter, Groq, Cerebras, Mistral, and local OpenAI-compatible endpoints.
