---
name: pytest
description: Write reliable Python tests with pytest: fixtures, parametrize, mocking, async tests, and CI integration. Use for any Python testing.
triggers: pytest
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/qa/pytest/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `pytest` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# pytest

> Writing reliable Python tests with pytest.

## Quick Start
```bash
pip install pytest pytest-cov
pytest tests/ -v --cov=src --cov-report=term-missing
```

## When to Use
- Unit tests for functions and classes
- Integration tests with real services
- Regression suites in CI
- Testing async code and data pipelines

## Best Practices

### Test Structure
- Name tests clearly: `test_<behavior>`
- Arrange, act, assert per test
- One behavior per test
- Put tests in `tests/` mirroring the package

### Fixtures
- Use fixtures for setup/teardown and shared resources
- Scope fixtures (`function`, `session`, `module`)
- Make fixtures narrow and composable
- Yield fixtures for cleanup

### Parametrization
- Use `@pytest.mark.parametrize` for input variants
- Cover boundaries and error cases
- Use `pytest.raises` for expected exceptions
- Use `monkeypatch` for env and side effects

### Isolation
- Mock external calls (`mock.patch`)
- Avoid network and filesystem in unit tests
- Use `tmp_path` for file-based tests
- Keep tests deterministic and fast

## Dependencies
```bash
pip install pytest pytest-cov pytest-asyncio
# mocking: pytest-mock
```

## Examples
```python
# Basic test with parametrize
import pytest

def add(a, b):
    return a + b

@pytest.mark.parametrize("a,b,expected", [
    (1, 2, 3),
    (0, 0, 0),
    (-1, 1, 0),
])
def test_add(a, b, expected):
    assert add(a, b) == expected
```
```python
# Fixtures with cleanup
import pytest

@pytest.fixture
def temp_db(tmp_path):
    db = create_db(tmp_path / "test.db")
    yield db
    db.close()
```
```python
# Async test
import pytest
import pytest_asyncio

@pytest.mark.asyncio
async def test_fetch():
    data = await fetch_data()
    assert "items" in data
```
```python
# Mocking external call
from unittest.mock import patch

def test_api(mock_session):
    with patch("app.client.get", return_value={"ok": True}):
        result = app.client.get("/health")
    assert result == {"ok": True}
```

## Step-by-Step
1. Install pytest and set up a `tests/` directory.
2. Write focused tests for the core behavior.
3. Extract setup into fixtures.
4. Parametrize input variants and edge cases.
5. Mock external services for isolation.
6. Add coverage measurement and a threshold.
7. Wire pytest into CI on every PR.
8. Run with `-x`, `--ff`, and `-p no:cacheprovider` for speed.

## Validation
1. All tests pass locally and in CI
2. Coverage meets the project threshold
3. No tests depend on network or fixed absolute paths
4. Tests are deterministic across runs
5. Failures point to the specific behavior

## Troubleshooting
- Flaky tests: find shared state or timing dependence.
- Slow suite: mark integration tests and run unit separately.
- Coverage gaps: check which branches lack assertions.
