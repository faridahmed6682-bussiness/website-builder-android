---
name: performance-optimization
description: Make built sites fast: small bundles, lazy images, no render-blocking bloat, fast first paint. Check the built page for the obvious performance mistakes before presenting it.
triggers: fast, performance, speed, slow, optimize, optimise, loading time, lighthouse, bundle size, lazy load
---

# Performance Optimization Skill
1. Keep it light: one CSS file, one JS bundle where possible; no framework for a simple page (vanilla HTML/CSS/JS beats a 200KB framework for a landing page). Tree-shake and minify before deploy.
2. Images: lazy-load below-the-fold images (loading="lazy"), width/height attributes to avoid layout shift, modern formats (WebP/AVIF) with fallbacks, never serve a 2MB photo as a thumbnail.
3. Fonts: system font stack first; if a web font is needed, use font-display: swap and at most two weights.
4. First paint: critical CSS inline, scripts deferred (defer/async), no render-blocking third-party scripts.
5. Before presenting a build, check the preview: total page weight, image sizes, and whether the page renders without waiting on slow requests. Fix the obvious bloat — a slow build is not a finished build.
