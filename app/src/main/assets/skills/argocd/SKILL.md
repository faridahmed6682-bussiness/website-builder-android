---
name: argocd
description: Deploy applications on Kubernetes with Argo CD: GitOps, applications, sync policies, health checks, and rollbacks. Use for declarative deployments.
triggers: argocd, gitops
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/devops/argocd/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `argocd` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Argo CD

> GitOps deployments on Kubernetes with Argo CD.

## Quick Start
```bash
kubectl create namespace argocd
kubectl apply -n argocd -f https://raw.githubusercontent.com/argoproj/argo-cd/stable/manifests/install.yaml
```

## When to Use
- Declarative GitOps deployments
- Multi-environment consistency
- Self-healing cluster state
- Auditability via git history

## Best Practices

### Git as Source of Truth
- Keep manifests in git; never apply directly
- Use Kustomize/Helm for templating
- One repo per app or a monorepo with paths
- Tag versions for traceability

### Applications
- Define an Application per service
- Use app-of-apps for large fleets
- Set sync policy (manual/automated) deliberately
- Add health checks via CRDs

### Sync & Self-Healing
- Enable automated sync with prune for CI repos
- Use `selfHeal` carefully with PR review
- Add sync waves for dependency order
- Monitor sync status and history

### Security
- Restrict who can sync (RBAC)
- Use SSO (dex/okta) for auth
- Keep repo credentials in secrets
- Approve destructive syncs

## Dependencies
```bash
kubectl apply -n argocd -f https://raw.githubusercontent.com/argoproj/argo-cd/stable/manifests/install.yaml
argocd login <server>
```

## Examples
```yaml
# Application manifest
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: web
  namespace: argocd
spec:
  project: default
  source:
    repoURL: https://github.com/org/app-config
    path: overlays/prod
    targetRevision: main
  destination:
    server: https://kubernetes.default.svc
    namespace: prod
  syncPolicy:
    automated:
      prune: true
      selfHeal: true
```
```yaml
# App-of-apps pattern
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: apps
  namespace: argocd
spec:
  source:
    repoURL: https://github.com/org/apps
    path: apps
    directory:
      recurse: true
```
```bash
# CLI sync and rollback
argocd app sync web
argocd app rollback web <revision>
argocd app get web
```

## Step-by-Step
1. Install Argo CD and expose the server.
2. Connect the git repo (with credentials).
3. Create an Application per service.
4. Define sync policy and health checks.
5. Enable automated sync with pruning where safe.
6. Add RBAC and SSO for access control.
7. Monitor sync status and history.
8. Roll back via git revert or argocd rollback.

## Validation
1. Apps sync from git to the desired state
2. Sync status is Healthy/Synced
3. Self-heal corrects drift
4. Rollback restores a prior revision
5. RBAC restricts who can sync

## Troubleshooting
- OutOfSync: drift detected — review and sync.
- Sync failed: check manifests and permissions.
- Health degraded: fix the workload probes.
