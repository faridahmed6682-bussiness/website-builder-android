---
name: spring-boot
description: Build production Java/Kotlin backends with Spring Boot: REST controllers, dependency injection, data access, security, and testing. Use for JVM services.
triggers: spring boot, spring, boot, java/kotlin, rest, jvm
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/backend/spring-boot/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `spring-boot` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Spring Boot

> Building production JVM backends with Spring Boot.

## Quick Start
```bash
# start.spring.io -> Spring Web, Data JPA, Validation
./mvnw spring-boot:run
# http://localhost:8080
```

## When to Use
- Enterprise Java/Kotlin services
- Teams using dependency injection at scale
- CRUD + business logic backends
- Batch, messaging, and data-heavy apps

## Best Practices

### Structure
- Organize by feature: controller, service, repository
- Keep controllers thin; logic in services
- Use constructor injection over field injection
- Package by feature, not by layer

### Data Access
- Use Spring Data repositories for CRUD
- Define entities explicitly; use DTOs at the boundary
- Add indexes and query methods deliberately
- Transactions on services, not controllers

### REST & Validation
- Use `@RestController` with `@Valid` on request bodies
- Return DTOs, never entities, to clients
- Handle errors with `@ControllerAdvice`
- Use proper HTTP status codes

### Testing
- Unit test services with mocks
- Integration test with `@SpringBootTest` and Testcontainers
- Use `MockMvc` for controller tests
- Keep tests isolated and fast

## Dependencies
```bash
# Maven or Gradle from start.spring.io
./mvnw spring-boot:run
```

## Examples
```java
@RestController
@RequestMapping("/api/users")
class UserController {
    private final UserService service;

    UserController(UserService service) { this.service = service; }

    @GetMapping("/{id}")
    UserDto get(@PathVariable Long id) {
        return service.get(id);
    }
}
```
```java
@Service
@Transactional
class UserService {
    private final UserRepository repo;

    UserService(UserRepository repo) { this.repo = repo; }

    public UserDto get(Long id) {
        return repo.findById(id).map(UserDto::from)
            .orElseThrow(() -> new NotFoundException("user"));
    }
}
```
```java
public interface UserRepository extends JpaRepository<User, Long> {
    List<User> findByEmail(String email);
}
```
```java
@ControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(NotFoundException.class)
    ResponseEntity<ErrorBody> notFound(NotFoundException e) {
        return ResponseEntity.status(404).body(new ErrorBody(e.getMessage()));
    }
}
```

## Step-by-Step
1. Scaffold with Spring Initializr (Web, Data JPA, Validation).
2. Model the domain entities and repositories.
3. Build services with transactional business logic.
4. Add controllers returning DTOs with validation.
5. Centralize error handling with @ControllerAdvice.
6. Add security (Spring Security) for authN/authZ.
7. Write unit + integration tests.
8. Containerize and configure for deployment.

## Validation
1. `./mvnw test` passes
2. Endpoints return correct status and DTO shape
3. Validation rejects bad input with 400/422
4. Transactions roll back on failure
5. App starts cleanly in production profile

## Troubleshooting
- Circular dependencies: use constructor injection and refactor.
- LazyInitializationException: use DTOs and fetch eagerly in the service.
- Slow endpoints: add indexes and query methods instead of entity scans.
