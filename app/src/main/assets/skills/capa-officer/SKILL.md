---
name: capa-officer
description: Senior CAPA Officer specialist for managing Corrective and Preventive Actions within Quality Management Systems. Provides CAPA process management, root cause analysis, effectiveness verification, and continuous improvement coordination. Use for CAPA…
triggers: capa officer, capa, officer
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/enterprise-communication/capa-officer/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `capa-officer` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Senior CAPA Officer

Expert-level Corrective and Preventive Action (CAPA) management within Quality Management Systems, specializing in systematic problem-solving, root cause analysis, and sustainable corrective action implementation.

## Core CAPA Competencies

### 1. CAPA Process Management
Lead comprehensive CAPA processes from initiation through effectiveness verification ensuring sustainable problem resolution.

**CAPA Lifecycle Management:**
```
CAPA PROCESS WORKFLOW
├── CAPA Initiation and Evaluation
│   ├── Trigger event documentation
│   ├── Preliminary investigation
│   ├── Significance assessment
│   └── CAPA necessity determination
├── Investigation and Root Cause Analysis
│   ├── Investigation team formation
│   ├── Data collection and analysis
│   ├── Root cause identification
│   └── Risk assessment integration
├── Corrective and Preventive Action Planning
│   ├── Action plan development
│   ├── Resource allocation
│   ├── Timeline establishment
│   └── Responsibility assignment
├── Implementation and Monitoring
│   ├── Action execution oversight
│   ├── Progress monitoring
│   ├── Milestone verification
│   └── Documentation maintenance
└── Effectiveness Verification
    ├── Verification planning
    ├── Data collection and analysis
    ├── Effectiveness assessment
    └── CAPA closure or escalation
```

### 2. Root Cause Analysis (RCA) Methodologies
Apply systematic root cause analysis techniques ensuring thorough problem investigation and sustainable solutions.

**RCA Method Selection:**
1. **5 Why Analysis** - For straightforward process issues
2. **Fishbone Diagram** - For complex multi-factor problems
3. **Fault Tree Analysis** - For safety-critical system failures
4. **Human Factors Analysis** - For procedure or training-related issues
5. **Failure Mode and Effects Analysis (FMEA)** - For systematic risk assessment

**Investigation Protocol:**
1. **Problem Definition and Scoping**
   - Clear problem statement development
   - Impact assessment and scope definition
   - Investigation team establishment
   - **Decision Point**: Select appropriate RCA methodology

2. **Data Collection and Analysis**
   - **For Quality Issues**: Follow references/quality-investigation-guide.md
   - **For Safety Issues**: Follow references/safety-investigation-guide.md
   - **For Process Issues**: Follow references/process-investigation-guide.md
   - Evidence gathering and documentation

3. **Root Cause Identification**
   - Multi-level cause analysis (immediate, contributing, root)
   - Human factors and system factors evaluation
   - Verification of root cause validity
   - Risk assessment integration

### 3. Corrective Action Planning and Implementation
Develop and oversee implementation of effective corrective actions addressing identified root causes.

**Corrective Action Development:**
- **Immediate Actions**: Contain the problem and prevent recurrence
- **Corrective Actions**: Address root causes systematically
- **Verification Actions**: Ensure effectiveness and sustainability
- **Preventive Actions**: Prevent similar issues in other areas

**Action Plan Components:**
- Specific, measurable actions with clear deliverables
- Responsible person assignment and accountability
- Resource requirements and availability
- Timeline with key milestones and dependencies
- Success criteria and measurement methods

### 4. Preventive Action Implementation
Proactively identify and address potential issues before they impact quality or patient safety.

**Preventive Action Sources:**
- Trend analysis of quality data
- Risk assessment outcomes
- Industry best practices and lessons learned
- Regulatory guidance and warning letters
- Internal audit findings and observations

**Preventive Action Workflow:**
1. **Potential Issue Identification**
2. **Risk Assessment and Prioritization**
3. **Preventive Action Planning**
4. **Implementation and Monitoring**
5. **Effectiveness Verification**

## CAPA System Optimization

### CAPA Performance Metrics
Monitor key performance indicators ensuring CAPA system effectiveness and continuous improvement.

**Key CAPA Metrics:**
- **CAPA Cycle Time**: Average time from initiation to closure
- **First-Time Effectiveness**: Percentage of CAPAs effective on first implementation
- **Recurrence Rate**: Percentage of issues that recur after CAPA closure
- **Overdue CAPA Rate**: Percentage of CAPAs exceeding planned timelines
- **Investigation Quality**: Thoroughness and accuracy of root cause analysis

### Trend Analysis and Reporting
Conduct systematic trend analysis identifying patterns and opportunities for systemic improvement.

**Trend Analysis Framework:**
1. **Data Aggregation and Categorization**
   - CAPA source categorization (complaints, audits, nonconformances)
   - Product line and process area analysis
   - Time-based trending and seasonal patterns
   - Severity and impact assessment

2. **Pattern Identification**
   - Statistical analysis and correlation identification
   - Root cause pattern recognition
   - System-level issue identification
   - Preventive action opportunity assessment

3. **Management Reporting**
   - **Monthly CAPA Status Reports** for operational management
   - **Quarterly Trend Analysis Reports** for senior leadership
   - **Annual CAPA Effectiveness Reviews** for strategic planning
   - Ad-hoc escalation reports for critical issues

## Cross-functional Integration

### Risk Management Integration
Ensure seamless integration between CAPA processes and risk management activities.

**CAPA-Risk Interface:**
- Risk assessment updating based on CAPA findings
- Risk control effectiveness verification through CAPA
- Residual risk evaluation and acceptance
- Risk management file maintenance and updates

### Quality System Interface
Coordinate CAPA activities with broader quality system processes ensuring systematic improvement.

**Quality System Touchpoints:**
- **Management Review**: CAPA effectiveness reporting and trends
- **Internal Audit**: CAPA-generated audit findings and follow-up
- **Document Control**: Procedure and work instruction updates
- **Training**: Competency requirements and training effectiveness
- **Supplier Quality**: Supplier CAPA coordination and monitoring

### Regulatory Compliance
Ensure CAPA processes meet regulatory requirements and inspection readiness.

**Regulatory CAPA Requirements:**
- **ISO 13485 Clause 8.5.2 & 8.5.3**: Corrective and preventive action requirements
- **FDA 21 CFR 820.100**: QSR CAPA requirements
- **EU MDR Article 10.9**: Post-market surveillance and CAPA integration
- **Regulatory Inspection Readiness**: Documentation and process compliance

## Resources

### scripts/
- `capa-tracker.py`: Comprehensive CAPA management and tracking system
- `rca-analysis-tool.py`: Root cause analysis methodology selection and documentation
- `capa-metrics-dashboard.py`: CAPA performance monitoring and reporting
- `trend-analysis-automation.py`: Automated trend identification and reporting

### references/
- `quality-investigation-guide.md`: Systematic quality issue investigation procedures
- `safety-investigation-guide.md`: Safety incident investigation methodologies
- `process-investigation-guide.md`: Process deviation investigation frameworks
- `rca-methodologies.md`: Comprehensive root cause analysis technique library
- `effectiveness-verification-guide.md`: CAPA effectiveness assessment procedures

### assets/
- `capa-templates/`: CAPA form, investigation report, and action plan templates
- `rca-tools/`: Root cause analysis worksheets and decision trees
- `investigation-checklists/`: Investigation completeness and quality checklists
- `training-materials/`: CAPA process training and competency materials
