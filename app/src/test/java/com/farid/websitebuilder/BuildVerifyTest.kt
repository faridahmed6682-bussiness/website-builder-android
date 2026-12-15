package com.farid.websitebuilder

import com.farid.websitebuilder.chat.BuildSeverity
import com.farid.websitebuilder.chat.BuildVerify
import com.farid.websitebuilder.chat.ProjectFiles
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Deterministic run_check verifier + max-3 repair loop.
 * Pure JVM: file maps in, findings out; no bundler is claimed.
 */
class BuildVerifyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun goodReact(): MutableMap<String, String> = mutableMapOf(
        "index.html" to """
            <!DOCTYPE html>
            <html lang="en">
            <head><meta charset="UTF-8" /><title>Munsi Store</title></head>
            <body>
              <div id="root"></div>
              <script type="module" src="/src/main.tsx"></script>
            </body>
            </html>
        """.trimIndent(),
        "package.json" to """
            {
              "name": "munsi-store",
              "private": true,
              "type": "module",
              "scripts": { "dev": "vite", "build": "vite build" },
              "dependencies": {
                "react": "^18.3.1",
                "react-dom": "^18.3.1"
              },
              "devDependencies": {
                "vite": "^5.4.0",
                "@vitejs/plugin-react": "^4.3.0",
                "typescript": "^5.5.0",
                "tailwindcss": "^3.4.0",
                "postcss": "^8.4.0",
                "autoprefixer": "^10.4.0"
              }
            }
        """.trimIndent(),
        "tsconfig.json" to """{ "compilerOptions": { "jsx": "react-jsx" } }""",
        "vite.config.ts" to """
            import { defineConfig } from 'vite';
            import react from '@vitejs/plugin-react';
            export default defineConfig({ plugins: [react()] });
        """.trimIndent(),
        "tailwind.config.js" to """
            export default {
              content: ['./index.html', './src/**/*.{ts,tsx}'],
              theme: { extend: {} },
              plugins: [],
            };
        """.trimIndent(),
        "postcss.config.js" to
            "export default { plugins: { tailwindcss: {}, autoprefixer: {} } };",
        "src/main.tsx" to """
            import React from 'react';
            import { createRoot } from 'react-dom/client';
            import App from './App';
            import './index.css';

            createRoot(document.getElementById('root')!).render(
              <React.StrictMode>
                <App />
              </React.StrictMode>,
            );
        """.trimIndent(),
        "src/App.tsx" to """
            import { useState } from 'react';
            import Header from './components/Header';

            export default function App() {
              const [count, setCount] = useState<number>(0);
              const label = `count is ${'$'}{count}`;
              return (
                <div className="min-h-screen bg-gray-50 flex flex-col">
                  <Header title="Munsi Store" />
                  <main className="mx-auto p-4">
                    <p className="text-lg font-bold">Don't miss {label}</p>
                    <button
                      className="rounded bg-green-600 px-4 py-2 text-white"
                      onClick={() => setCount(count + 1)}
                    >
                      {count > 0 ? 'Again' : 'Start'}
                    </button>
                  </main>
                </div>
              );
            }
        """.trimIndent(),
        "src/components/Header.tsx" to """
            export default function Header({ title }: { title: string }) {
              return (
                <header className="flex items-center justify-between p-4 shadow">
                  <h1 className="text-xl font-bold">{title}</h1>
                </header>
              );
            }
        """.trimIndent(),
        "src/index.css" to """
            @tailwind base;
            @tailwind components;
            @tailwind utilities;
        """.trimIndent(),
    )

    private fun codes(files: Map<String, String>): List<String> =
        BuildVerify.verify(files).findings.map { it.code }

    @Test
    fun `good react tailwind scaffold passes clean`() {
        val report = BuildVerify.verify(goodReact())
        assertEquals("react", report.kind)
        assertTrue(report.summary() + report.findings, report.ok)
        assertEquals(emptyList<String>(), report.findings.map { it.code })
    }

    @Test
    fun `deterministic - same input same findings`() {
        val files = goodReact().apply { remove("src/App.tsx") }
        assertEquals(
            BuildVerify.verify(files).findings,
            BuildVerify.verify(files).findings,
        )
    }

    @Test
    fun `empty project and missing scaffold pieces are errors`() {
        assertEquals("empty", BuildVerify.verify(emptyMap()).kind)
        assertTrue("EMPTY_PROJECT" in codes(emptyMap()))

        val onlyApp = mapOf(
            "src/App.tsx" to "export default function App() { return null; }",
        )
        val found = codes(onlyApp)
        assertTrue("INDEX_HTML_MISSING" in found)
        assertTrue("PACKAGE_JSON_MISSING" in found)
        assertTrue("ENTRY_MISSING" in found)
    }

    @Test
    fun `index html entry script and root div must line up`() {
        val noRoot = goodReact().apply {
            this["index.html"] = this["index.html"]!!
                .replace("""<div id="root"></div>""", "<div></div>")
        }
        assertTrue("ROOT_DIV_MISSING" in codes(noRoot))
        assertTrue("ROOT_DIV_MISMATCH" in codes(noRoot))

        val noScript = goodReact().apply {
            this["index.html"] = this["index.html"]!!
                .replace(
                    """<script type="module" src="/src/main.tsx"></script>""",
                    "",
                )
        }
        assertTrue("ENTRY_SCRIPT_MISSING" in codes(noScript))

        val badRef = goodReact().apply {
            this["index.html"] = this["index.html"]!!
                .replace("/src/main.tsx", "/src/missing.tsx")
        }
        assertTrue("HTML_REF_MISSING" in codes(badRef))
    }

    @Test
    fun `unresolved relative and alias imports are errors with line`() {
        val files = goodReact().apply {
            this["src/App.tsx"] =
                "import Ghost from './components/Ghost';\n" +
                    "import { x } from '@/lib/util';\n" + this["src/App.tsx"]
        }
        val report = BuildVerify.verify(files)
        val unresolved = report.errors.filter {
            it.code == "IMPORT_UNRESOLVED"
        }
        assertEquals(2, unresolved.size)
        assertEquals(1, unresolved[0].line)
        assertEquals("src/App.tsx", unresolved[0].path)
    }

    @Test
    fun `bare import absent from package json is an error`() {
        val files = goodReact().apply {
            this["src/App.tsx"] =
                "import axios from 'axios';\n" + this["src/App.tsx"]
        }
        val finding = BuildVerify.verify(files).errors
            .first { it.code == "DEPENDENCY_NOT_DECLARED" }
        assertTrue(finding.message.contains("axios"))
        assertTrue(finding.fix.contains("package.json"))
    }

    @Test
    fun `default and named export mismatches are caught`() {
        val files = goodReact().apply {
            this["src/components/Header.tsx"] =
                "export function Header() { return null; }"
            this["src/App.tsx"] =
                "import { Nope } from './components/Header';\n" +
                    this["src/App.tsx"]
        }
        val found = codes(files)
        assertTrue("DEFAULT_EXPORT_MISSING" in found)
        assertTrue("NAMED_EXPORT_MISSING" in found)
    }

    @Test
    fun `index file and extensionless imports resolve`() {
        val files = goodReact().apply {
            this["src/lib/index.ts"] = "export const price = 240;"
            this["src/App.tsx"] =
                "import { price } from './lib';\n" + this["src/App.tsx"]
        }
        assertFalse("IMPORT_UNRESOLVED" in codes(files))
    }

    @Test
    fun `unbalanced brackets and unterminated string are errors`() {
        val files = goodReact().apply {
            this["src/App.tsx"] = """
                export default function App() {
                  const s = 'oops;
                  return <div>{s}</div>;
                }
            """.trimIndent()
        }
        val found = codes(files)
        assertTrue(found.toString(), "SYNTAX_UNTERMINATED" in found)

        val unclosed = goodReact().apply {
            this["src/App.tsx"] =
                "export default function App() { if (true) { return null; }"
        }
        assertTrue("SYNTAX_UNBALANCED" in codes(unclosed))
    }

    @Test
    fun `mismatched and unclosed jsx tags are errors`() {
        val mismatch = goodReact().apply {
            this["src/App.tsx"] = """
                export default function App() {
                  return (
                    <div>
                      <span>hi
                    </div>
                  );
                }
            """.trimIndent()
        }
        assertTrue("TAG_MISMATCH" in codes(mismatch))

        val unclosed = goodReact().apply {
            this["src/App.tsx"] = """
                export default function App() {
                  return <div><img src="/x.png" alt="x"></div>;
                }
            """.trimIndent()
        }
        // </div> while <img> is open: mismatch (img must self-close).
        assertTrue("TAG_MISMATCH" in codes(unclosed))

        val eofUnclosed = goodReact().apply {
            this["src/App.tsx"] = """
                export default function App() {
                  return <div><span>hi</span>;
                }
            """.trimIndent()
        }
        assertTrue("TAG_UNCLOSED" in codes(eofUnclosed))
    }

    @Test
    fun `generics comparisons and jsx text apostrophes are not flagged`() {
        val files = goodReact().apply {
            this["src/App.tsx"] = """
                import { useState } from 'react';
                export default function App() {
                  const [items, setItems] = useState<string[]>([]);
                  const small = items.length < 3;
                  return (
                    <div className="p-4">
                      <p>It's {small ? 'small' : 'big'} — don't worry</p>
                      {items.map((item) => (
                        <span key={item}>{item}</span>
                      ))}
                    </div>
                  );
                }
            """.trimIndent()
        }
        val report = BuildVerify.verify(files)
        assertTrue(report.findings.toString(), report.ok)
    }

    @Test
    fun `tailwind utilities without pipeline is an error`() {
        val files = goodReact().apply {
            remove("tailwind.config.js")
            remove("postcss.config.js")
            this["src/index.css"] = "body { margin: 0; }"
        }
        assertTrue("TAILWIND_NOT_SET_UP" in codes(files))
    }

    @Test
    fun `tailwind css not imported by entry is an error`() {
        val files = goodReact().apply {
            this["src/main.tsx"] = this["src/main.tsx"]!!
                .replace("import './index.css';", "")
        }
        assertTrue("TAILWIND_CSS_NOT_IMPORTED" in codes(files))
    }

    @Test
    fun `tailwind v4 import with vite plugin passes`() {
        val files = goodReact().apply {
            remove("tailwind.config.js")
            remove("postcss.config.js")
            this["src/index.css"] = "@import \"tailwindcss\";"
            this["vite.config.ts"] = """
                import { defineConfig } from 'vite';
                import react from '@vitejs/plugin-react';
                import tailwindcss from '@tailwindcss/vite';
                export default defineConfig({
                  plugins: [react(), tailwindcss()],
                });
            """.trimIndent()
            this["package.json"] = this["package.json"]!!
                .replace(
                    "\"tailwindcss\": \"^3.4.0\"",
                    "\"tailwindcss\": \"^4.0.0\", " +
                        "\"@tailwindcss/vite\": \"^4.0.0\"",
                )
        }
        val report = BuildVerify.verify(files)
        assertTrue(report.findings.toString(), report.ok)
    }

    @Test
    fun `plain html site passes without react scaffold`() {
        val report = BuildVerify.verify(
            mapOf(
                "index.html" to """
                    <!DOCTYPE html>
                    <html><head><title>Shop</title>
                    <link rel="stylesheet" href="style.css" /></head>
                    <body><h1 class="hero">Shop</h1>
                    <script src="app.js"></script></body></html>
                """.trimIndent(),
                "style.css" to ".hero { color: green; }",
                "app.js" to "console.log('hi');",
            ),
        )
        assertEquals("plain-html", report.kind)
        assertTrue(report.findings.toString(), report.ok)
    }

    @Test
    fun `invalid package json and missing react deps are errors`() {
        val bad = goodReact().apply {
            this["package.json"] = "{ not json,"
        }
        assertTrue("PACKAGE_JSON_INVALID" in codes(bad))

        val noDeps = goodReact().apply {
            this["package.json"] =
                """{ "scripts": { "build": "vite build" },
                     "dependencies": {} }"""
        }
        assertTrue("DEPENDENCY_MISSING" in codes(noDeps))
    }

    @Test
    fun `secret files are never read or reported`() {
        val files = goodReact().apply {
            this[".env"] = "API_KEY=super-secret-value"
            this["src/App.tsx"] =
                "import cfg from '../.env';\n" + this["src/App.tsx"]
        }
        val report = BuildVerify.verify(files)
        val all = report.findings.joinToString { it.message + it.fix }
        assertFalse(all.contains("super-secret-value"))
        // The import cannot resolve to a secret file.
        assertTrue("IMPORT_UNRESOLVED" in report.findings.map { it.code })
    }

    @Test
    fun `console entries become findings and hook injection is idempotent`() {
        val report = BuildVerify.verify(
            goodReact(),
            consoleEntries = listOf(
                "error: TypeError: x is not a function",
                "warn: Each child needs a key",
            ),
        )
        assertFalse(report.ok)
        assertTrue(
            report.errors.any { it.code == "PREVIEW_CONSOLE_ERROR" },
        )
        assertTrue(
            report.warnings.any { it.code == "PREVIEW_CONSOLE_WARN" },
        )

        val html = "<html><head><title>t</title></head><body></body></html>"
        val injected = BuildVerify.injectPreviewConsoleHook(html)
        assertTrue(injected.contains("__wbConsole"))
        assertTrue(
            injected.indexOf("__wbConsole") <
                injected.indexOf("<title>"),
        )
        assertEquals(
            injected,
            BuildVerify.injectPreviewConsoleHook(injected),
        )
        assertTrue(
            BuildVerify.PREVIEW_CONSOLE_HOOK_JS
                .contains("unhandledrejection"),
        )
    }

    @Test
    fun `repair loop caps at three rounds then stops`() {
        val broken = BuildVerify.verify(
            goodReact().apply { remove("src/components/Header.tsx") },
        )
        assertFalse(broken.ok)
        val round1 = BuildVerify.repairPrompt(broken, 1)!!
        assertTrue(round1.contains("round=2"))
        assertTrue(round1.contains("IMPORT_UNRESOLVED"))
        val round3 = BuildVerify.toolResult(broken, 3)
        assertTrue(round3.contains("STOP"))
        assertNull(BuildVerify.repairPrompt(broken, 4))
        assertNull(
            BuildVerify.repairPrompt(BuildVerify.verify(goodReact()), 1),
        )
        assertTrue(
            BuildVerify.repairLoopInstruction()
                .contains("At most 3 repair rounds"),
        )
        assertTrue(
            BuildVerify.toolResult(BuildVerify.verify(goodReact()))
                .contains("not a bundler build"),
        )
    }

    @Test
    fun `verifyProject reads sandbox files and skips secrets`() {
        val project = ProjectFiles(File(tmp.root, "project"))
        for ((path, text) in goodReact()) project.write(path, text)
        File(project.root, ".env").writeText("KEY=secret")
        val report = BuildVerify.verifyProject(project)
        assertTrue(report.findings.toString(), report.ok)
        assertEquals("react", report.kind)
        assertTrue(report.filesChecked >= 8)
        assertFalse(
            report.findings.any {
                it.severity == BuildSeverity.ERROR
            },
        )
    }

    @Test
    fun `placeholder and class attr warnings do not block`() {
        val files = goodReact().apply {
            this["src/App.tsx"] = this["src/App.tsx"]!!
                .replace(
                    """<main className="mx-auto p-4">""",
                    """<main class="mx-auto p-4">""",
                ) + "\n// TODO: real prices\n"
        }
        val report = BuildVerify.verify(files)
        assertTrue(report.ok)
        val found = report.warnings.map { it.code }
        assertTrue("JSX_ATTR_NAME" in found)
        assertTrue("PLACEHOLDER_LEFT" in found)
    }

    @Test
    fun `seeded scaffold bundle passes - cdn tailwind, tsx extension import`() {
        // Mirrors BuildScaffold.scaffoldFiles (sibling slice): Tailwind
        // Play CDN in index.html, no tailwind dep/pipeline, App.tsx
        // imported with its extension.
        val report = BuildVerify.verify(
            mapOf(
                "vite.config.ts" to """
                    import { defineConfig } from 'vite';
                    import react from '@vitejs/plugin-react';
                    export default defineConfig({ plugins: [react()] });
                """.trimIndent(),
                "tsconfig.json" to
                    """{ "compilerOptions": { "jsx": "react-jsx" } }""",
                "index.html" to """
                    <!doctype html>
                    <html lang="en">
                      <head>
                        <meta charset="UTF-8" />
                        <title>shop</title>
                        <script src="https://cdn.tailwindcss.com"></script>
                      </head>
                      <body>
                        <div id="root"></div>
                        <script type="module" src="/src/main.tsx"></script>
                      </body>
                    </html>
                """.trimIndent(),
                "src/main.tsx" to """
                    import { StrictMode } from 'react';
                    import { createRoot } from 'react-dom/client';
                    import './index.css';
                    import App from './App.tsx';
                    createRoot(document.getElementById('root')!).render(
                      <StrictMode>
                        <App />
                      </StrictMode>,
                    );
                """.trimIndent(),
                "src/App.tsx" to """
                    export default function App() {
                      return (
                        <div className="flex min-h-screen items-center justify-center">
                          <h1 className="text-3xl font-bold">Hello, world!</h1>
                        </div>
                      );
                    }
                """.trimIndent(),
                "src/index.css" to "body { margin: 0; }",
                "src/vite-env.d.ts" to
                    "/// <reference types=\"vite/client\" />\n",
                "package.json" to """
                    {
                      "name": "shop", "private": true, "type": "module",
                      "scripts": { "dev": "vite",
                        "build": "tsc --noEmit && vite build" },
                      "dependencies": {
                        "react": "^19.0.1", "react-dom": "^19.0.1"
                      },
                      "devDependencies": {
                        "@vitejs/plugin-react": "^6.1.1",
                        "typescript": "^6.0.2", "vite": "^8.3.0"
                      }
                    }
                """.trimIndent(),
            ),
        )
        assertTrue(report.findings.toString(), report.ok)
        assertEquals(emptyList<String>(), report.findings.map { it.code })
    }
}

/** Website-build fixes: script attr order, public assets, generics. */
class BuildVerifyBuildFixTest {

    private fun site(indexHtml: String): MutableMap<String, String> =
        mutableMapOf(
            "index.html" to indexHtml,
            "package.json" to """
                {"name":"shop","private":true,"type":"module",
                 "scripts":{"dev":"vite","build":"vite build"},
                 "dependencies":{"react":"^19.0.1",
                   "react-dom":"^19.0.1"},
                 "devDependencies":{"vite":"^8.0.0",
                   "@vitejs/plugin-react":"^6.0.0",
                   "typescript":"^6.0.0"}}
            """.trimIndent(),
            "tsconfig.json" to
                """{"compilerOptions":{"jsx":"react-jsx"}}""",
            "vite.config.ts" to """
                import { defineConfig } from 'vite';
                import react from '@vitejs/plugin-react';
                export default defineConfig({ plugins: [react()] });
            """.trimIndent(),
            "src/main.tsx" to """
                import { createRoot } from 'react-dom/client';
                import App from './App';
                import './index.css';
                createRoot(document.getElementById('root')!)
                  .render(<App />);
            """.trimIndent(),
            "src/App.tsx" to """
                export default function App() {
                  return <div className="flex p-4">Shop</div>;
                }
            """.trimIndent(),
            "src/index.css" to "body { margin: 0; }\n",
        )

    private fun html(script: String, head: String = ""): String = """
        <!DOCTYPE html>
        <html lang="en">
        <head><title>Shop</title>$head
        <script src="https://cdn.tailwindcss.com"></script></head>
        <body><div id="root"></div>$script</body>
        </html>
    """.trimIndent()

    @Test
    fun `module script with src before type is the entry`() {
        val report = BuildVerify.verify(
            site(html("""<script src="/src/main.tsx" type="module"></script>""")),
        )
        assertTrue(
            report.findings.toString(),
            report.findings.none {
                it.code == "ENTRY_SCRIPT_MISSING"
            },
        )
        assertTrue(report.summary(), report.ok)
    }

    @Test
    fun `public assets resolve at site root`() {
        val files = site(
            html(
                """<script type="module" src="/src/main.tsx"></script>""",
                """<link rel="icon" href="/vite.svg" />""",
            ),
        )
        files["public/vite.svg"] = "<svg></svg>"
        val report = BuildVerify.verify(files)
        assertTrue(
            report.findings.toString(),
            report.findings.none { it.code == "HTML_REF_MISSING" },
        )
    }

    @Test
    fun `generic arrow is not an unclosed tag`() {
        val files = site(
            html("""<script type="module" src="/src/main.tsx"></script>"""),
        )
        files["src/App.tsx"] = """
            const identity = <T,>(value: T): T => value;
            const label = <T extends string>(value: T): T => value;
            export default function App() {
              return <div>{identity(label("Shop"))}</div>;
            }
        """.trimIndent()
        val report = BuildVerify.verify(files)
        assertTrue(
            report.findings.toString(),
            report.findings.none {
                it.code.startsWith("TAG_")
            },
        )
    }

    @Test
    fun `missing named export is an error, destructured export counts`() {
        val files = site(
            html("""<script type="module" src="/src/main.tsx"></script>"""),
        )
        files["src/data.ts"] =
            "export const { price, name: label } = " +
                "{ price: 10, name: 'Guard' };\n"
        files["src/App.tsx"] = """
            import { price, label, missingThing } from './data';
            export default function App() {
              return <div>{label} {price} {missingThing}</div>;
            }
        """.trimIndent()
        val report = BuildVerify.verify(files)
        val named = report.findings.filter {
            it.code == "NAMED_EXPORT_MISSING"
        }
        assertEquals(1, named.size)
        assertTrue(named[0].message.contains("missingThing"))
        assertEquals(
            com.farid.websitebuilder.chat.BuildSeverity.ERROR,
            named[0].severity,
        )
        assertFalse(report.ok)
    }

    @Test
    fun `known but unloaded entry and manifest are not empty or missing`() {
        val files = site(
            html("""<script type="module" src="/src/main.tsx"></script>"""),
        )
        val known = files.keys.toSet()
        files.remove("src/main.tsx")
        files.remove("package.json")
        val report = BuildVerify.verify(files, known)
        val codes = report.findings.map { it.code }
        assertFalse(codes.toString(), "ENTRY_EMPTY" in codes)
        assertFalse(codes.toString(), "PACKAGE_JSON_MISSING" in codes)
        assertTrue(codes.toString(), "ENTRY_NOT_CHECKED" in codes)
        assertTrue(
            codes.toString(), "PACKAGE_JSON_NOT_CHECKED" in codes,
        )
    }
}

/** Audit slice D: vanilla Vite, braced default, Tailwind, CSS. */
class BuildVerifyAuditFixDTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun vanillaVite(): MutableMap<String, String> =
        mutableMapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head><title>Vanilla</title></head>
                <body>
                  <div id="app"></div>
                  <script type="module" src="/src/main.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "package.json" to """
                {"name":"vanilla","private":true,"type":"module",
                 "scripts":{"dev":"vite","build":"vite build"},
                 "devDependencies":{"vite":"^8.0.0"}}
            """.trimIndent(),
            "vite.config.js" to """
                import { defineConfig } from 'vite';
                export default defineConfig({});
            """.trimIndent(),
            "src/main.js" to """
                import './style.css';
                document.querySelector('#app').textContent = 'hi';
            """.trimIndent(),
            "src/style.css" to "body { margin: 0; }\n",
        )

    @Test
    fun `vanilla vite js is not react`() {
        val report = BuildVerify.verify(vanillaVite())
        assertEquals("plain-html", report.kind)
        assertTrue(report.findings.toString(), report.ok)
        val codes = report.findings.map { it.code }
        assertFalse("DEPENDENCY_MISSING" in codes)
        assertFalse("ROOT_DIV_MISSING" in codes)
    }

    @Test
    fun `vite config alone does not make a react scaffold`() {
        // Config + plain index, no react dep/plugin/main.tsx.
        val files = vanillaVite().apply {
            remove("src/main.js")
            remove("src/style.css")
            this["index.html"] = this["index.html"]!!
                .replace(
                    """<script type="module" src="/src/main.js"></script>""",
                    "",
                )
        }
        val report = BuildVerify.verify(files)
        assertEquals("plain-html", report.kind)
        assertTrue(report.findings.toString(), report.ok)
    }

    @Test
    fun `export braced as default satisfies default import`() {
        val files = vanillaVite().apply {
            this["src/widget.js"] = """
                function Widget() { return 1; }
                export { Widget as default };
            """.trimIndent()
            this["src/main.js"] =
                "import Widget from './widget';\n" +
                    "import './style.css';\nconsole.log(Widget);\n"
        }
        val codes = BuildVerify.verify(files).findings.map { it.code }
        assertFalse(codes.toString(), "DEFAULT_EXPORT_MISSING" in codes)

        // Re-export spelling counts too.
        files["src/widget.js"] =
            "export { default } from './inner';\n"
        files["src/inner.js"] = "export default 1;\n"
        val codes2 = BuildVerify.verify(files).findings.map { it.code }
        assertFalse(codes2.toString(), "DEFAULT_EXPORT_MISSING" in codes2)
    }

    @Test
    fun `plain html tailwind utilities without cdn is an error`() {
        val plain = mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html><head><title>Shop</title></head>
                <body><main class="mx-auto p-4 bg-gray-50">
                <h1 class="text-xl font-bold">Shop</h1>
                </main></body></html>
            """.trimIndent(),
        )
        val report = BuildVerify.verify(plain)
        assertEquals("plain-html", report.kind)
        assertFalse(report.ok)
        assertTrue(
            report.errors.any { it.code == "TAILWIND_NOT_SET_UP" },
        )

        val withCdn = mapOf(
            "index.html" to plain["index.html"]!!.replace(
                "</head>",
                "<script src=\"https://cdn.tailwindcss.com\">" +
                    "</script></head>",
            ),
        )
        val cdnReport = BuildVerify.verify(withCdn)
        assertTrue(
            cdnReport.findings.toString(),
            cdnReport.findings.none {
                it.code == "TAILWIND_NOT_SET_UP"
            },
        )
    }

    @Test
    fun `tailwind config without css stylesheet is an error`() {
        val files = vanillaVite().apply {
            this["index.html"] = this["index.html"]!!.replace(
                """<div id="app"></div>""",
                """<div id="app" class="mx-auto p-4"></div>""",
            )
            this["tailwind.config.js"] = """
                export default {
                  content: ['./index.html', './src/**/*.js'],
                };
            """.trimIndent()
            // style.css carries no @tailwind directives.
        }
        val report = BuildVerify.verify(files)
        assertFalse(report.ok)
        val finding = report.findings.first {
            it.code == "CSS_FILE_MISSING"
        }
        assertEquals(BuildSeverity.ERROR, finding.severity)
    }

    @Test
    fun `oversized overlay fails instead of silently passing`() {
        val project = ProjectFiles(File(tmp.root, "project"))
        project.write(
            "index.html",
            "<!DOCTYPE html>\n<html><head><title>S</title></head>" +
                "<body><h1>Shop</h1></body></html>\n",
        )
        project.write("app.js", "console.log('old');\n")
        val report = BuildVerify.verifyProject(
            project,
            overlayContents = mapOf(
                "app.js" to "x".repeat(600_000),
            ),
        )
        val finding = report.findings.firstOrNull {
            it.code == "OVERLAY_NOT_CHECKED"
        }
        assertTrue(report.findings.toString(), finding != null)
        assertEquals(BuildSeverity.ERROR, finding!!.severity)
        assertEquals("app.js", finding.path)
        // Unchecked staged code must not PASS: ok/summary/
        // toolResult/repairPrompt all fail coherently.
        assertFalse(report.ok)
        assertTrue(report.summary(), "FAIL" in report.summary())
        val toolResult = BuildVerify.toolResult(report, 1)
        assertTrue(toolResult, "FAIL" in toolResult)
        assertTrue(toolResult, "OVERLAY_NOT_CHECKED" in toolResult)
        assertTrue(
            toolResult,
            "Do not claim done while errors remain." in toolResult,
        )
        assertTrue(
            BuildVerify.repairPrompt(report, 1) != null,
        )
    }

    @Test
    fun `commented css import is masked, use and forward resolve`() {
        val files = mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html><head><title>Shop</title>
                <link rel="stylesheet" href="style.css" /></head>
                <body><h1>Shop</h1></body></html>
            """.trimIndent(),
            "style.css" to """
                /* @import "./missing-old.css"; */
                body { margin: 0; }
            """.trimIndent(),
            "src/main.scss" to """
                // @use './missing-old' as *;
                @use './vars' as *;
                @forward './theme';
                body { color: red; }
            """.trimIndent(),
            "src/_vars.scss" to "\$brand: red;\n",
            "src/theme/_index.scss" to ".theme { color: blue; }\n",
        )
        val codes = BuildVerify.verify(files).findings.map { it.code }
        assertFalse(codes.toString(), "IMPORT_UNRESOLVED" in codes)
    }

    @Test
    fun `unresolved scss use and forward are errors`() {
        val files = mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html><head><title>Shop</title></head>
                <body><h1>Shop</h1></body></html>
            """.trimIndent(),
            "src/main.scss" to """
                @use './nope' as *;
                @forward './alsono';
                body { color: red; }
            """.trimIndent(),
        )
        val unresolved = BuildVerify.verify(files).errors.filter {
            it.code == "IMPORT_UNRESOLVED"
        }
        assertEquals(2, unresolved.size)
        assertTrue(unresolved[0].message.contains("@use"))
        assertTrue(unresolved[1].message.contains("@forward"))
    }
}

/** Wave3 D: peer/optional signal, commented plugin, overlay paths. */
class BuildVerifyWave3DTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `peer and optional react deps are not a react signal`() {
        for (field in listOf("peerDependencies", "optionalDependencies")) {
            val files = mapOf(
                "package.json" to
                    "{\"name\":\"widget\",\"$field\":" +
                    "{\"react\":\"^19.0.0\",\"react-dom\":\"^19.0.0\"}}",
                "src/main.js" to "console.log('hi');\n",
            )
            val report = BuildVerify.verify(files)
            assertFalse(
                "$field: ${report.findings}",
                report.kind == "react",
            )
            assertFalse(
                "$field: ${report.findings}",
                report.findings.any {
                    it.code == "DEPENDENCY_MISSING"
                },
            )
        }
        // Control: a real devDependency still signals React.
        val dev = BuildVerify.verify(
            mapOf(
                "package.json" to
                    "{\"devDependencies\":{\"react\":\"^19.0.0\"}}",
                "src/main.js" to "console.log('hi');\n",
            ),
        )
        assertEquals("react", dev.kind)
    }

    @Test
    fun `commented or quoted plugin import is not react`() {
        val base = mutableMapOf(
            "index.html" to
                "<!DOCTYPE html>\n<html><head><title>V</title>" +
                "</head><body><div id=\"app\"></div>" +
                "<script type=\"module\" src=\"/src/main.js\">" +
                "</script></body></html>\n",
            "package.json" to
                "{\"name\":\"vanilla\",\"scripts\":" +
                "{\"build\":\"vite build\"}," +
                "\"devDependencies\":{\"vite\":\"^8.0.0\"}}",
            "src/main.js" to "console.log('hi');\n",
        )
        val commented = base + (
            "vite.config.js" to
                "// import react from '@vitejs/plugin-react';\n" +
                "/* import reactSwc from " +
                "'@vitejs/plugin-react-swc'; */\n" +
                "const note = \"import react from " +
                "'@vitejs/plugin-react'\";\n" +
                "import { defineConfig } from 'vite';\n" +
                "export default defineConfig({});\n"
            )
        val report = BuildVerify.verify(commented)
        assertEquals("plain-html", report.kind)
        assertTrue(report.findings.toString(), report.ok)

        // Control: the same import live IS a React signal.
        val live = base + (
            "vite.config.js" to
                "import react from '@vitejs/plugin-react';\n" +
                "export default { plugins: [react()] };\n"
            )
        assertEquals("react", BuildVerify.verify(live).kind)
    }

    @Test
    fun `named oversized overlay path fails and drops stale copy`() {
        val project = ProjectFiles(File(tmp.root, "project"))
        project.write(
            "index.html",
            "<!DOCTYPE html>\n<html><head><title>S</title></head>" +
                "<body><h1>Shop</h1></body></html>\n",
        )
        project.write("app.js", "console.log('stale');\n")
        val report = BuildVerify.verifyProject(
            project,
            overlayContents = mapOf(
                "app.js" to "x".repeat(600_000),
            ),
            overlayNotCheckedPaths = setOf("app.js", ".env"),
        )
        val findings = report.findings.filter {
            it.code == "OVERLAY_NOT_CHECKED"
        }
        // Exactly once (both reports dedupe); secret path never
        // named; stale app.js not counted as checked.
        assertEquals(report.findings.toString(), 1, findings.size)
        assertEquals("app.js", findings[0].path)
        assertFalse(report.ok)
        assertEquals(1, report.filesChecked)
    }
}
