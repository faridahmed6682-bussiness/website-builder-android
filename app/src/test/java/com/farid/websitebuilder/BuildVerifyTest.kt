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
