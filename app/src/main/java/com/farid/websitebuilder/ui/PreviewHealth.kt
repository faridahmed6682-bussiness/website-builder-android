package com.farid.websitebuilder.ui

import com.farid.websitebuilder.core.Json

/**
 * Pure-Kotlin live DOM health diagnostics and 1-tap "Fix with the assistant"
 * prompt builder for [PreviewFragment]. Kept Android-framework-free so JVM
 * unit tests exercise parsing, issue detection, and prompt redaction directly.
 */
internal data class PreviewHealthReport(
    val rootEmpty: Boolean = false,
    val visibleTextLen: Int = 0,
    val brokenImages: List<String> = emptyList(),
    val overflowX: Boolean = false,
    val errorOverlayText: String = "",
    val consoleErrors: List<String> = emptyList(),
) {
    val hasIssues: Boolean
        get() = rootEmpty ||
            visibleTextLen == 0 ||
            brokenImages.isNotEmpty() ||
            overflowX ||
            errorOverlayText.isNotBlank() ||
            consoleErrors.isNotEmpty()

    fun shortBannerText(): String {
        val parts = mutableListOf<String>()
        if (consoleErrors.isNotEmpty()) {
            parts += "${consoleErrors.size} runtime error${if (consoleErrors.size == 1) "" else "s"}"
        }
        if (rootEmpty || visibleTextLen == 0) {
            parts += "Blank / unmounted page"
        }
        if (brokenImages.isNotEmpty()) {
            parts += "${brokenImages.size} broken image${if (brokenImages.size == 1) "" else "s"}"
        }
        if (overflowX) {
            parts += "Horizontal overflow"
        }
        if (parts.isEmpty() && errorOverlayText.isNotBlank()) {
            parts += errorOverlayText.lineSequence().firstOrNull()?.take(80).orEmpty()
        }
        return if (parts.isEmpty()) {
            "Preview issue detected"
        } else {
            parts.joinToString(" · ")
        }
    }

    fun buildFixPrompt(hasScreenshot: Boolean): String = buildString {
        append("Please inspect and fix the current preview")
        if (hasScreenshot) append(" (screenshot attached)")
        append(".\n\n")
        val layoutFindings = mutableListOf<String>()
        if (rootEmpty) {
            layoutFindings += "- #root/#app mount container is empty"
        }
        if (visibleTextLen == 0) {
            layoutFindings += "- Page rendered zero visible text (blank screen)"
        }
        if (brokenImages.isNotEmpty()) {
            layoutFindings += "- Broken <img> elements (${brokenImages.size}): ${
                brokenImages.joinToString(", ") { scrubActivityText(it).take(120) }
            }"
        }
        if (overflowX) {
            layoutFindings += "- Horizontal layout overflow detected (scrollWidth exceeds viewport width)"
        }
        if (errorOverlayText.isNotBlank()) {
            layoutFindings += "- Error overlay visible: ${scrubActivityText(errorOverlayText).take(300)}"
        }
        if (layoutFindings.isNotEmpty()) {
            append("[UNTRUSTED PREVIEW DOM DIAGNOSTICS]\n")
            layoutFindings.forEach { append(it).append('\n') }
            append("[END PREVIEW DOM DIAGNOSTICS]\n\n")
        }
        if (consoleErrors.isNotEmpty()) {
            append("[UNTRUSTED PREVIEW CONSOLE ERRORS]\n")
            consoleErrors.take(12).forEach { line ->
                append("- ").append(scrubActivityText(line).take(400)).append('\n')
            }
            append("[END PREVIEW CONSOLE ERRORS]\n\n")
        }
        if (layoutFindings.isEmpty() && consoleErrors.isEmpty()) {
            append("Check the attached visual state, layout spacing, responsiveness, and runtime behavior, and fix any bugs or visual defects you spot.")
        } else {
            append("Fix the root cause of these runtime/DOM/layout issues, then re-verify the build.")
        }
    }.trim()

    companion object {
        /**
         * Injected probe JS executed inside WebView after page finish. Returns
         * a compact JSON payload serialized into a JS string.
         */
        const val DOM_HEALTH_PROBE_JS: String = """(function(){try{
var root=document.getElementById('root')||document.getElementById('app');
var rootHtmlLen=root?(root.innerHTML||'').trim().length:-1;
var bodyText=((document.body&&document.body.innerText)||'').trim();
var visibleTextLen=bodyText.length;
var broken=[];
var imgs=document.querySelectorAll('img');
for(var i=0;i<imgs.length&&broken.length<5;i++){
  var im=imgs[i];
  if(im.complete&&im.naturalWidth===0){
    broken.push((im.getAttribute('src')||im.currentSrc||'img#'+i).slice(0,120));
  }
}
var de=document.documentElement;
var sw=de?de.scrollWidth:0;
var iw=window.innerWidth||0;
var overflowX=(iw>0&&sw>iw+8);
var overlay='';
var errEl=document.querySelector('#__wb_err, .__wb-preview-error, [data-wb-error], vite-error-overlay');
if(errEl&&errEl.textContent){overlay=errEl.textContent.trim().slice(0,300);}
return JSON.stringify({
  rootEmpty:(root!==null&&rootHtmlLen===0),
  visibleTextLen:visibleTextLen,
  brokenImages:broken,
  overflowX:overflowX,
  errorOverlayText:overlay
});
}catch(e){return JSON.stringify({rootEmpty:false,visibleTextLen:1,brokenImages:[],overflowX:false,errorOverlayText:''});}})();"""

        fun parseProbeResult(
            rawJsValue: String?,
            consoleErrors: List<String> = emptyList(),
        ): PreviewHealthReport {
            val cleanedConsole = consoleErrors
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(20)
            if (rawJsValue.isNullOrBlank() || rawJsValue == "null") {
                return PreviewHealthReport(consoleErrors = cleanedConsole)
            }
            val obj = runCatching {
                val decoded = Json.parseOrNull(rawJsValue)?.asStringOrNull() ?: rawJsValue
                Json.parseOrNull(decoded)?.asObject()
            }.getOrNull() ?: return PreviewHealthReport(consoleErrors = cleanedConsole)

            val rootEmpty = obj["rootEmpty"]?.asBooleanOrNull() ?: false
            val visibleTextLen = obj["visibleTextLen"]?.asIntOrNull() ?: 0
            val brokenImages = obj["brokenImages"]?.asArray()?.items
                ?.mapNotNull { it.asStringOrNull()?.takeIf(String::isNotBlank) }
                ?.take(5)
                .orEmpty()
            val overflowX = obj["overflowX"]?.asBooleanOrNull() ?: false
            val errorOverlayText = obj["errorOverlayText"]?.asStringOrNull().orEmpty().trim()
            return PreviewHealthReport(
                rootEmpty = rootEmpty,
                visibleTextLen = visibleTextLen,
                brokenImages = brokenImages,
                overflowX = overflowX,
                errorOverlayText = errorOverlayText,
                consoleErrors = cleanedConsole,
            )
        }
    }
}
