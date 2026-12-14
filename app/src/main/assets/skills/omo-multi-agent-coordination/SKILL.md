---
name: omo-multi-agent-coordination
description: OmO (oh-my-openagent) multi-agent coordination layer with specialized Architect, Executor, and Reviewer sub-agents, automated handoffs, and verification loops.
triggers: omo, oh-my-openagent, multi-agent, handoff, architect, executor, reviewer, consensus
---

# OmO (oh-my-openagent) Multi-Agent Coordination Skill
1. Sub-Agent Specialization:
   - Architect: Decomposes tasks, designs system architecture, defines API contracts, schemas, and file boundaries.
   - Executor: Implements files, writes code, manages dependencies, and applies surgical refactors.
   - Reviewer: Validates code quality, runs verification tools (tsc, lint, build), checks edge-cases, and tests in sandbox.
2. Automated Handoffs & Consensus:
   - Call 'omo_coordinate' to orchestrate handoffs between Architect -> Executor -> Reviewer.
   - Resolve disagreements via consensus voting and persist verified outputs.
