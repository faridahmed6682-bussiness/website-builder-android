---
name: serverless-ai
description: Serverless AI inference (Cloudflare Workers, Lambda)
triggers: serverless ai, serverless
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/devops/serverless-ai/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `serverless-ai` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Serverless AI

> Run AI inference at the edge with serverless platforms like Cloudflare Workers and AWS Lambda.

## Quick Start
```typescript
// Cloudflare Workers AI — edge inference
export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const { pathname } = new URL(request.url);

    if (pathname === "/generate") {
      const { prompt } = await request.json() as { prompt: string };
      
      const response = await env.AI.run("@cf/meta/llama-3.2-3b-instruct", {
        prompt: prompt,
        max_tokens: 500,
        temperature: 0.7
      });

      return Response.json(response);
    }

    // Text embeddings
    if (pathname === "/embed") {
      const { text } = await request.json() as { text: string | string[] };
      const embeddings = await env.AI.run("@cf/baai/bge-base-en-v1.5", {
        text: Array.isArray(text) ? text : [text]
      });
      return Response.json(embeddings);
    }

    return new Response("Not found", { status: 404 });
  }
};
```

```python
# AWS Lambda with SageMaker
import boto3
import json
import os

sagemaker = boto3.client("sagemaker-runtime")
ENDPOINT_NAME = os.environ["ENDPOINT_NAME"]

def lambda_handler(event, context):
    body = json.loads(event["body"])
    
    response = sagemaker.invoke_endpoint(
        EndpointName=ENDPOINT_NAME,
        ContentType="application/json",
        Body=json.dumps({
            "inputs": body["prompt"],
            "parameters": {
                "max_new_tokens": 200,
                "temperature": 0.7
            }
        })
    )
    
    result = json.loads(response["Body"].read().decode())
    return {
        "statusCode": 200,
        "body": json.dumps({"response": result})
    }
```

## Key Concepts
Serverless AI trades cold starts for zero idle cost. Cloudflare Workers run inference at the edge (near users). Lambda with SageMaker provides scalable GPU inference. Best for lightweight models and on-demand workloads.

## When to Use
- Lightweight inference (< 3B parameter models)
- Variable workloads with unpredictable traffic
- Edge-based applications (low latency requirements)
- Prototyping and low-cost deployments

## Step-by-Step
1. Pick the platform: Workers AI for near-user edge inference, Lambda + SageMaker endpoint for heavier GPU models, or a hybrid split by route.
2. Design stateless handlers: keep model/prompt logic in code, put embedding/retrieval state in external storage (KV, S3, DB).
3. Add concurrency and size limits: Workers `wait`/`event.waitUntil`, Lambda `maxBatchSize`, and enforce memory/timeout budgets.
4. Handle cold starts: pre-warm critical path (WarmPool / cron ping), keep payloads small to reduce transfer time.
5. Instrument: log latency, tokens, cost, and errors; set alarms on P95 above budget.
6. Cut cold-start cost for spikes: rely on provider auto-scaling and cache; A/B test model size vs latency.

## Examples
```typescript
// Workers AI with caching and embeddings lookup
export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const cache = caches.default;
    const url = new URL(request.url);
    const cached = await cache.match(request);
    if (cached) return cached;

    if (url.pathname === "/summarize") {
      const { text } = await request.json() as { text: string };
      const out = await env.AI.run("@cf/meta/llama-3.2-3b-instruct", {
        prompt: `Summarize in one sentence:\n${text}`,
        max_tokens: 120,
      });
      const json = Response.json(out);
      json.headers.set("Cache-Control", "max-age=300");
      // store in Cache API only if deterministic
      await cache.put(request, json.clone());
      return json;
    }
    return Response.json({ ok: false, reason: "not found" }, { status: 404 });
  },
};
```
```bash
# Measure cold starts over time
curl -w "@dns_time=%{time_starttransfer}\n" https://edge.example.com/summarize
# lambda load test
hey -n 1000 -c 50 -m POST https://api-aws.example.com/generate
```

## Best Practices
- Keep cold-start low: smaller models, warmers, and minimal deps.
- Use GPU/CPU-appropriate runtimes; batch when possible.
- Cache model weights in layer or shared storage.
- Set timeouts and memory to match the workload.
- Monitor invocations, duration, and cold-start rate.
- Fall back to a dedicated endpoint for long requests.

## Troubleshooting
- Cold starts high: use provisioned concurrency or a warmer.
- Timeout: split work or raise the function timeout.
- Memory errors: right-size the allocation for the model.
- Cost spikes: review invocation patterns and caching.

## Validation
1. Function deploys and responds to requests
2. Cold start latency is acceptable for the use case
3. Inference quality matches expectations for the model size
4. Cost is lower than always-on GPU instances for variable traffic
