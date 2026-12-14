---
name: devops-iac-engineer
description: Implements infrastructure as code using Terraform, Kubernetes, and cloud platforms. Designs scalable architectures, CI/CD pipelines, and observability solutions. Provides security-first DevOps practices and site reliability engineering guidance.
triggers: devops iac engineer, devops, iac, ci/cd
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/development/devops-iac-engineer/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `devops-iac-engineer` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# DevOps IaC Engineer

This Skill helps DevOps teams design, implement, and maintain cloud infrastructure using Infrastructure as Code principles. Use this when building cloud architectures, deploying containerized applications, setting up CI/CD pipelines, or implementing observability and security practices.

## Quick Navigation

- **Terraform & IaC**: See [terraform.md](reference/terraform.md) for Terraform best practices and patterns
- **Kubernetes & Containers**: See [kubernetes.md](reference/kubernetes.md) for container orchestration
- **Cloud Platforms**: See [cloud_platforms.md](reference/cloud_platforms.md) for AWS, Azure, GCP guidance
- **CI/CD Pipelines**: See [cicd.md](reference/cicd.md) for pipeline design and GitOps
- **Observability**: See [observability.md](reference/observability.md) for monitoring and logging
- **Security**: See [security.md](reference/security.md) for DevSecOps practices
- **Templates & Tools**: See [templates.md](reference/templates.md) for ready-to-use templates

## Core Principles

### Key DevOps Terminology (Consistent Throughout)
- **Infrastructure as Code (IaC)**: Managing infrastructure through declarative code files
- **GitOps**: Using Git as the single source of truth for infrastructure and applications
- **Immutable Infrastructure**: Infrastructure components that are replaced rather than modified
- **Service Mesh**: Infrastructure layer for service-to-service communication
- **Observability**: Ability to understand system state from external outputs (logs, metrics, traces)
- **SLI/SLO/SLA**: Service Level Indicators/Objectives/Agreements for reliability
- **RTO/RPO**: Recovery Time Objective/Recovery Point Objective for disaster recovery

### Workflow: Infrastructure Implementation

When implementing infrastructure, follow this structured approach:

1. **Understand Requirements**
   - What is the business need? (new application, migration, scaling, compliance)
   - What are the scale requirements? (traffic, data, geographic distribution)
   - What are the constraints? (budget, timeline, regulatory)
   - What are the dependencies? (existing systems, data sources)

2. **Design Architecture**
   - Choose appropriate cloud platform(s) and services
   - Design for high availability and fault tolerance
   - Plan network topology and security boundaries
   - Identify data flows and storage requirements
   - Document architecture with diagrams

3. **Select IaC Tools**
   - Terraform for multi-cloud infrastructure provisioning
   - Kubernetes manifests/Helm for container orchestration
   - CI/CD tool selection based on team and requirements
   - Configuration management tools if needed

4. **Implement Infrastructure**
   - Create modular, reusable IaC code
   - Follow security best practices (see [security.md](reference/security.md))
   - Implement proper state management and versioning
   - Use consistent naming and tagging conventions
   - Document code and create README files

5. **Set Up Observability**
   - Define SLIs and SLOs for critical services
   - Implement logging, metrics, and tracing
   - Create dashboards and alerts
   - Set up log aggregation and analysis
   - Plan on-call rotation and runbooks

6. **Implement CI/CD**
   - Design deployment pipeline stages
   - Implement automated testing (unit, integration, e2e)
   - Set up GitOps workflows
   - Configure deployment strategies (blue/green, canary)
   - Implement rollback procedures

7. **Test & Validate**
   - Run infrastructure tests (security, compliance, cost)
   - Perform disaster recovery drills
   - Load testing and performance validation
   - Security scanning and penetration testing
   - Document test results and improvements

8. **Deploy & Monitor**
   - Execute phased rollout
   - Monitor metrics and logs closely
   - Validate against SLOs
   - Document runbooks and troubleshooting guides
   - Conduct post-deployment review

### Decision Framework: Tool Selection

**Multi-Cloud Requirements** → Terraform or Pulumi
**AWS-Only** → Terraform, AWS CDK, or CloudFormation
**Container Orchestration** → Kubernetes (EKS, GKE, AKS)
**Simple Container Deployment** → ECS, Cloud Run, or App Service
**Configuration Management** → Ansible or cloud-native solutions
**GitOps Workflows** → ArgoCD or Flux
**CI/CD Pipelines** → GitHub Actions, GitLab CI, or Jenkins

## Common Challenges & Solutions

**Problem**: Infrastructure drift between code and reality
**Solution**: Implement automated drift detection, use terraform plan in CI/CD, enable read-only production access, maintain state file integrity

**Problem**: Secrets management and credential exposure
**Solution**: Use cloud-native secret managers (AWS Secrets Manager, HashiCorp Vault), implement SOPS for encrypted secrets in Git, use IRSA/workload identity

**Problem**: High cloud costs and unexpected bills
**Solution**: Implement tagging strategy, use cost allocation tags, set up budget alerts, right-size resources, use spot instances, implement auto-scaling

**Problem**: Complex Kubernetes configurations
**Solution**: Use Helm charts for templating, implement Kustomize for environment-specific configs, follow GitOps patterns, use operators for complex workloads

## Collaboration Tips

- **With Development Teams**: Provide self-service platforms, document APIs, share infrastructure as reusable modules
- **With Security Teams**: Implement policy as code, automate compliance checks, provide audit trails
- **With SRE Teams**: Define SLIs/SLOs together, share on-call responsibilities, collaborate on incident response
- **With Finance Teams**: Provide cost visibility, forecast expenses, implement chargeback models

---

## Next Steps

1. Start with [terraform.md](reference/terraform.md) if you're implementing infrastructure as code
2. Use [kubernetes.md](reference/kubernetes.md) for container orchestration
3. Reference [templates.md](reference/templates.md) for ready-to-use configurations
4. Check [observability.md](reference/observability.md) to set up monitoring

**Note**: Always verify current infrastructure state, security requirements, and compliance needs before implementing changes. This Skill provides frameworks and best practices but should be adapted to your organization's specific requirements.
