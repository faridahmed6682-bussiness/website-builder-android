package com.farid.websitebuilder.core

/**
 * Key shapes every redactor in the app must know, in ONE place so
 * the per-surface pattern lists (AgentToolPolicy, GitHubFence,
 * MemoryTools, ActivityFeed scrub) cannot drift apart again. The
 * console/activity scrub was narrower than the other lists and
 * leaked sbp_/rnd_/ya29/sk_live/whsec/SG/telegram/slack/discord/
 * dckr_pat/sq0atp/shpat/lin_api/AccountKey shapes plus the value
 * after an `Authorization: Token …` scheme, so the union of the
 * shapes any surface fences lives here and every surface appends
 * [ALL]:
 *
 *  - Gemini `AQ.…` keys (the newer Gemini API-key shape, alongside
 *    the older `AIza…` shape each list already had).
 *  - Jina AI `jina_…` keys (the optional web-reader key this app
 *    itself stores, see KeyCodec.detectProvider).
 *  - Provider/service shapes (Supabase, Render, Google OAuth,
 *    Stripe, SendGrid, Telegram, Slack/Discord webhooks, Docker,
 *    Square, Shopify, Linear, Azure, NVIDIA, Perplexity,
 *    Replicate, Cerebras, DigitalOcean, Slack app tokens).
 *  - `Authorization:` header rules: any auth scheme (Bearer,
 *    Basic, Token, Digest, OAuth, ApiKey, Hawk, Signature,
 *    Negotiate, NTLM) plus its value — including Digest-style
 *    `name="value", …` parameter lists — and a bare scheme-less
 *    value. The header name alone marks the value a credential;
 *    masking only the scheme word leaves the secret behind.
 *  - Session `Cookie:` headers.
 *
 * Bare shape only: no assignment context is needed, so a key echoed
 * alone in a tool result, file, issue or console line is still
 * caught. AQ.…/jina_… carry no word boundary (glued to a
 * preceding word character still caught, like the `AIza…`
 * patterns in each list); the provider shapes keep the `\b` and
 * length floors the GitHubFence/MemoryTools lists already used,
 * so refusal behaviour there does not widen. Pure Kotlin, no
 * Android deps, so JVM unit tests exercise the exact patterns.
 */
internal object SecretShapes {

    val GEMINI_AQ_KEY: Regex = Regex("""AQ\.[A-Za-z0-9_-]{10,}""")

    val JINA_KEY: Regex = Regex("""jina_[A-Za-z0-9_-]{10,}""")

    /**
     * `Authorization: <scheme> <value>` for every scheme, not just
     * Bearer/Basic. Group 1 is the `Authorization: <scheme>`
     * prefix, for surfaces that keep the label and mask only the
     * value; other surfaces replace the whole match. The value is
     * a plain token or a Digest-style parameter list
     * (`username="…", response="…"`), consumed whole so no
     * parameter value survives.
     */
    val AUTHORIZATION_SCHEME: Regex = Regex(
        """(?i)(\bAuthorization\s*[:=]\s*(?:Bearer|Basic|Token|""" +
            """Digest|OAuth|ApiKey|API-Key|Hawk|Signature|""" +
            """Negotiate|NTLM))\s+""" +
            """(?:[A-Za-z][A-Za-z0-9_-]*=(?:"[^"\n]*"|""" +
            """[A-Za-z0-9._~+/=-]+)""" +
            """(?:\s*,\s*[A-Za-z][A-Za-z0-9_-]*=(?:"[^"\n]*"|""" +
            """[A-Za-z0-9._~+/=-]+))*""" +
            """|[A-Za-z0-9._~+/=-]{8,})""",
    )

    /** Scheme-less `Authorization: <value>` (long value only). */
    val AUTHORIZATION_BARE: Regex = Regex(
        """(?i)\bAuthorization\s*:\s*[A-Za-z0-9._~+/=-]{16,}""",
    )

    /** Session cookie header: `Cookie: … session=…`. */
    val COOKIE_HEADER: Regex = Regex(
        """(?i)\bCookie\s*:[^\n]*\b(?:session|auth|token|sid)""" +
            """[A-Za-z0-9_-]*\s*=\s*[A-Za-z0-9._~+/=-]{6,}""",
    )

    // Provider/service key shapes, verbatim from the
    // GitHubFence/MemoryTools lists that already fenced them.
    val SUPABASE_PAT: Regex = Regex("""\bsbp_[A-Za-z0-9_-]{16,}""")
    val RENDER_KEY: Regex = Regex("""\brnd_[A-Za-z0-9_-]{16,}""")
    // No word boundary: glued-prefix tokens must still match,
    // like GEMINI_AQ_KEY/JINA_KEY above.
    val GOOGLE_OAUTH_TOKEN: Regex = Regex(
        """ya29\.[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]+)*""",
    )
    val GOOGLE_OAUTH_ACCESS_TOKEN: Regex = GOOGLE_OAUTH_TOKEN
    val GOOGLE_CLIENT_SECRET: Regex =
        Regex("""GOCSPX-[A-Za-z0-9_-]{10,}""")
    val STRIPE_KEY: Regex = Regex("""\b[sr]k_(?:live|test)_[A-Za-z0-9]{16,}""")
    val STRIPE_WEBHOOK_SECRET: Regex = Regex("""\bwhsec_[A-Za-z0-9]{16,}""")
    val SENDGRID_KEY: Regex = Regex(
        """\bSG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,}""",
    )
    val TELEGRAM_BOT_TOKEN: Regex = Regex(
        """\b\d{8,10}:AA[A-Za-z0-9_-]{30,}\b""",
    )
    val SLACK_WEBHOOK: Regex = Regex(
        """hooks\.slack\.com/services/[A-Za-z0-9/]+""",
    )
    val SLACK_APP_TOKEN: Regex = Regex("""\bxapp-[A-Za-z0-9-]{10,}""")
    val DISCORD_WEBHOOK: Regex = Regex(
        """discord(?:app)?\.com/api/webhooks/\d+/[A-Za-z0-9_-]+""",
    )
    val DOCKER_PAT: Regex = Regex("""\bdckr_pat_[A-Za-z0-9_-]{16,}""")
    val SQUARE_TOKEN: Regex = Regex("""\bsq0(?:atp|csp)-[A-Za-z0-9_-]{16,}""")
    val SHOPIFY_TOKEN: Regex = Regex("""\bshpat_[A-Za-z0-9]{16,}""")
    val LINEAR_KEY: Regex = Regex("""\blin_api_[A-Za-z0-9]{16,}""")
    val AZURE_ACCOUNT_KEY: Regex = Regex(
        """(?i)\bAccountKey\s*=\s*[A-Za-z0-9+/=]{20,}""",
    )
    val NVIDIA_KEY: Regex = Regex("""\bnvapi-[A-Za-z0-9_-]{20,}""")
    val PERPLEXITY_KEY: Regex = Regex("""\bpplx-[A-Za-z0-9]{20,}""")
    val REPLICATE_TOKEN: Regex = Regex("""\br8_[A-Za-z0-9]{20,}""")
    val CEREBRAS_KEY: Regex = Regex("""\bcsk-[A-Za-z0-9_-]{16,}""")
    val DIGITALOCEAN_TOKEN: Regex = Regex("""\bdop_v1_[A-Za-z0-9]{32,}""")

    /** Every shared shape; append to a surface's own pattern list. */
    val ALL: List<Regex> = listOf(
        AUTHORIZATION_SCHEME,
        AUTHORIZATION_BARE,
        COOKIE_HEADER,
        SUPABASE_PAT,
        RENDER_KEY,
        GOOGLE_OAUTH_TOKEN,
        GOOGLE_CLIENT_SECRET,
        STRIPE_KEY,
        STRIPE_WEBHOOK_SECRET,
        SENDGRID_KEY,
        TELEGRAM_BOT_TOKEN,
        SLACK_WEBHOOK,
        SLACK_APP_TOKEN,
        DISCORD_WEBHOOK,
        DOCKER_PAT,
        SQUARE_TOKEN,
        SHOPIFY_TOKEN,
        LINEAR_KEY,
        AZURE_ACCOUNT_KEY,
        NVIDIA_KEY,
        PERPLEXITY_KEY,
        REPLICATE_TOKEN,
        CEREBRAS_KEY,
        DIGITALOCEAN_TOKEN,
        GEMINI_AQ_KEY,
        JINA_KEY,
    )
}
