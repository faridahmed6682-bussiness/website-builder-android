---
name: testing
description: Write and reason about tests: what to cover, how to structure cases, and how to verify honestly when tests cannot run on the device.
triggers: test, tests, testing, unit test, test case, coverage, verify it works, টেস্ট
---

# Testing

There is no shell or test runner on the device. Tests you write
here run in CI / on the user's computer. Your job is tests that
would actually catch the bug, plus honest reporting of what was
and was not run.

## Workflow in this app

1. `list_files` + `search_files` for existing tests; match the
   project's framework and naming (Vitest/Jest for web, JUnit for
   Android). Read one existing test file with `read_file` before
   writing new ones.
2. Test behaviour, not implementation: inputs → observable
   outputs / state. A test that breaks on every refactor but
   passes with the bug present is worse than none.
3. Write with `write_file` / `edit_file` next to the existing
   tests, following their layout.

## What to cover

- The happy path once, then the edges: empty, one, many; blank
  and whitespace strings; very long input; Unicode/Bengali text;
  boundary values (0, -1, max, max+1).
- Error paths: invalid input rejected with the right message,
  network failure, missing file, permission denied.
- Regression test for every bug fix: first write the test that
  fails on the old code (mentally trace it), then fix.
- Pure logic (parsers, pricing, validation, formatting) gets
  direct unit tests — extract it from UI/Android code if needed
  so it is testable. Mock only at the boundary (network, clock,
  storage), never the thing under test.
- Name tests as sentences: `rejects blank name`,
  `total includes delivery charge`. One behaviour per test;
  arrange / act / assert kept visually separate.
- Deterministic only: no real clock, randomness, network or
  order dependence. Inject fakes for time and ids.

## Honest verification

- Never say "tests pass" when nothing ran. Say: tests written,
  not run on device; CI / the user runs them. If
  `github_actions_runs` is available and the user pushed, read
  the real CI result instead of guessing.
- Verify by reading: re-`read_file` the test and the code under
  test, check imports, fixture shapes and expected values by
  hand-tracing one case with concrete numbers.
- If a test's expected value came from running the buggy code,
  it proves nothing — derive expectations from the requirement.
