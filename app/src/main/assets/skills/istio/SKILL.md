---
name: istio
description: Operate a service mesh with Istio: sidecars, traffic routing, mTLS, observability, and resiliency. Use for Kubernetes service management.
triggers: istio, tls
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/devops/istio/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `istio` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Istio

> Running a service mesh on Kubernetes with Istio.

## Quick Start
```bash
istioctl install --set profile=default
kubectl label namespace default istio-injection=enabled
```

## When to Use
- Mutual TLS across services
- Fine-grained traffic routing and canaries
- Uniform telemetry (metrics, traces, logs)
- Resilience policies (timeouts, retries, circuit breakers)

## Best Practices

### Traffic Management
- Define VirtualServices for routing rules
- Use DestinationRules for subsets and load balancing
- Prefer canary via weight splits
- Keep rules explicit and reviewable

### Security
- Enable mTLS across the mesh
- Use PeerAuthentication for encryption
- Authorize with AuthorizationPolicy
- Use SPIFFE identities for services

### Observability
- Enable Prometheus metrics via sidecars
- Use Kiali for topology
- Add distributed tracing (Jaeger/Tempo)
- Monitor request volume, latency, and errors

### Resiliency
- Set timeouts and retries in VirtualServices
- Add circuit breakers via DestinationRules
- Test failure with fault injection
- Keep fail-open defaults for low-risk paths

## Dependencies
```bash
istioctl install --set profile=default
kubectl label namespace default istio-injection=enabled
```

## Examples
```yaml
# VirtualService with canary split
apiVersion: networking.istio.io/v1beta1
kind: VirtualService
metadata: { name: web }
spec:
  hosts: [web]
  http:
    - route:
        - destination: { host: web, subset: stable }
          weight: 90
        - destination: { host: web, subset: canary }
          weight: 10
```
```yaml
# DestinationRule subsets + circuit breaker
apiVersion: networking.istio.io/v1beta1
kind: DestinationRule
metadata: { name: web }
spec:
  host: web
  subsets:
    - name: stable
      labels: { version: v1 }
    - name: canary
      labels: { version: v2 }
  trafficPolicy:
    connectionPool:
      tcp: { maxConnections: 100 }
    outlierDetection:
      consecutive5xxErrors: 5
```
```yaml
# AuthorizationPolicy
apiVersion: security.istio.io/v1beta1
kind: AuthorizationPolicy
metadata: { name: require-jwt }
spec:
  action: ALLOW
  rules:
    - from:
        - source: { requestPrincipals: ["*"] }
```
```yaml
# mTLS peer authentication
apiVersion: security.istio.io/v1beta1
kind: PeerAuthentication
metadata: { name: default }
spec:
  mtls:
    mode: STRICT
```

## Step-by-Step
1. Install Istio and enable sidecar injection.
2. Label namespaces for injection.
3. Add DestinationRules with subsets.
4. Create VirtualServices for routing/canaries.
5. Enable mTLS and AuthorizationPolicies.
6. Turn on telemetry and tracing.
7. Add timeouts, retries, and circuit breakers.
8. Monitor with Kiali and dashboards.

## Validation
1. Sidecars are injected and healthy
2. mTLS encrypts service-to-service traffic
3. Canary splits route the correct weight
4. AuthorizationPolicy blocks unauthorized calls
5. Metrics/traces flow for all services

## Troubleshooting
- Sidecar not injected: check namespace label and restart pods.
- Routing wrong: review VirtualService host and subset labels.
- mTLS issues: check PeerAuthentication mode and certs.
