---
name: pocock-implement-spec
description: Implement the result of pocock-to-spec and pocock-to-tickets in code: one integration branch, one parallel worker agent per ticket, TDD per ticket, code review at the end.
triggers: pocock implement spec, implement, spec, tdd
---

You have been provided a spec. This spec should have tickets associated with it, describing how to implement the spec. The spec and tickets are the Markdown files written by `pocock-to-spec` and `pocock-to-tickets` in the session workspace (in repo-work mode they may be GitHub issues instead).

The goal is the entire spec implemented on a single **integration branch**, with every ticket resolved by marking it done in its ticket file (or closing its issue in repo-work mode) and reporting the integration branch at the end.

The tickets are not a list of steps. They are a **task graph** with blocking relationships between them. This means there is always a **frontier** of tickets which are ready to be grabbed.

Delegate all hands-on work, including debugging, to parallel worker agents, each started with a fresh context window.

Communication to and from worker agents should be sparse. Communicate primarily through **context pointers**: to the spec, tickets, research notes, and previous commits. Don't duplicate information already available via pointers.

**Implementer worker agents** should be run in the background where possible for maximum concurrency.

## Steps

1. Read the spec and tickets to understand the task graph.

2. (optional) Use an **exploration worker agent** to conduct any exploration required by the tickets - relevant codebase files or external documentation. Ensure the exploration worker agent can save files - it should save its markdown notes in the session workspace, accessible by all future worker agents. This lets **implementer worker agents** focus on implementation rather than exploration.

3. Create the integration branch. Open a draft PR only if the user asks for one, after the first merge in step 5 (a branch with no commits ahead of main can't open one).

4. Use a fresh **implementer worker agent** for each ticket, each in its own worktree on its own branch. Each implementer worker agent:
   - confirms its worktree is based on the integration branch before starting, and resets onto it if not;
   - calls the read_skill tool with `pocock-tdd` to build the ticket;
   - merges the integration branch tip into its own branch before reporting done

5. Once an **implementer worker agent** completes, merge its work to the integration branch with a **merger worker agent**.

6. If this changes the **frontier** of available tickets, kick off more **implementer worker agents** to work on the new tickets. This allows for maximum concurrency.

7. Once all tickets are complete, call the read_skill tool with `pocock-code-review` on the integration branch. Fix all issues raised by the code review in a single fresh **implementer worker agent**.

8. If a draft PR exists, rewrite its body (keeping the closing references), comment the code review's reports on it and mark it ready for review. Otherwise, mark each ticket done in its ticket file (or close its issue in repo-work mode), and report the integration branch.

9. Clean up all **implementer worker agent** worktrees.
