---
name: clean-architecture
description: Structure codebases with clean architecture: layers, dependency rule, use cases, ports and adapters. Use for maintainable large codebases.
triggers: clean architecture, clean, architecture
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/engineering/clean-architecture/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `clean-architecture` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Clean Architecture

> Organizing codebases for maintainability and testability.

## Quick Start
```text
Layers (outer -> inner):
  Frameworks/Drivers -> Interface -> Application -> Domain
Dependency rule: dependencies point inward only.
```

## When to Use
- Large, long-lived codebases
- Complex business domains
- Teams needing testability
- Systems with changing infrastructure

## Best Practices

### Dependency Rule
- Dependencies point inward only
- Domain has no framework imports
- Outer layers depend on interfaces
- Invert dependencies with DI

### Layers
- Domain: entities and business rules
- Application: use cases and ports
- Interface: controllers/presenters
- Infrastructure: DB, HTTP, external

### Use Cases
- Model each business action as a use case
- Keep use cases thin and focused
- Ports define interfaces to the outside
- Adapters implement ports

### Boundaries
- Cross boundaries with interfaces
- Map data at the boundary (DTOs)
- Keep frameworks at the edges
- Test each layer in isolation

## Dependencies
```bash
# language-agnostic; DI container helps
```

## Examples
```python
# Domain entity (no framework imports)
class Order:
    def __init__(self, items: list[float]):
        if any(i <= 0 for i in items):
            raise ValueError("invalid item")
        self.items = items

    def total(self) -> float:
        return sum(self.items)
```
```python
# Port (interface to the outside)
from abc import ABC, abstractmethod

class OrderRepository(ABC):
    @abstractmethod
    def save(self, order: Order) -> None: ...

    @abstractmethod
    def find(self, order_id: int) -> Order | None: ...
```
```python
# Use case in the application layer
class CreateOrder:
    def __init__(self, repo: OrderRepository):
        self._repo = repo

    def execute(self, items: list[float]) -> Order:
        order = Order(items)
        self._repo.save(order)
        return order
```
```python
# Adapter implementing the port
class SqlOrderRepository(OrderRepository):
    def save(self, order: Order) -> None:
        db.insert("orders", {"items": order.items})
```

## Step-by-Step
1. Define the domain entities and business rules first.
2. Identify use cases (actions) the app must support.
3. Define ports (interfaces) the domain needs.
4. Implement adapters (DB, HTTP) outside the domain.
5. Wire everything with dependency injection.
6. Keep frameworks at the edges.
7. Test domain and use cases without infra.
8. Keep the dependency rule enforced.

## Validation
1. Domain has no framework imports
2. Dependencies point inward
3. Use cases are testable without infra
4. Changing a DB/HTTP lib doesn't ripple through the core
5. Each layer is independently testable

## Troubleshooting
- Framework creep: move framework code to adapters.
- Anemic domain: put business rules in entities.
- Leaky boundaries: map data at the boundaries with DTOs.
