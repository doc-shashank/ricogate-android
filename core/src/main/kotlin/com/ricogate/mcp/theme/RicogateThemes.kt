package com.ricogate.mcp.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

enum class RicogateThemeId {
    ORIGINAL_DARK,
    ORIGINAL_LIGHT,
    OLIVE,
    PURPLE,
    BLUE,
    YELLOW
}

data class RicogateThemeSpec(
    val id: RicogateThemeId,
    val isDark: Boolean,
    val bgHex: Long,
    val cardHex: Long,
    val cardElevatedHex: Long,
    val borderHex: Long,
    val textHex: Long,
    val mutedHex: Long,
    val goldHex: Long,
    val flameHex: Long,
    val btnGradientStartHex: Long,
    val btnGradientEndHex: Long,
    val btnTextHex: Long,
    val okHex: Long,
    val errHex: Long,
    val icoReadHex: Long,
    val icoWriteHex: Long,
    val icoGitHex: Long,
    val icoWorkflowHex: Long,
    val radiusDp: Int,
    val radiusSmDp: Int
)

object RicogateThemes {
    private val specs: Map<RicogateThemeId, RicogateThemeSpec> = mapOf(
        RicogateThemeId.ORIGINAL_DARK to RicogateThemeSpec(
            id = RicogateThemeId.ORIGINAL_DARK,
            isDark = true,
            bgHex = 0xFF0D0C0AL,
            cardHex = 0xFF151311L,
            cardElevatedHex = 0xFF1A1715L,
            borderHex = 0xFF29241FL,
            textHex = 0xFFF5F0EBL,
            mutedHex = 0xFF96897BL,
            goldHex = 0xFFF59E0BL,
            flameHex = 0xFFEA580CL,
            btnGradientStartHex = 0xFFF59E0BL,
            btnGradientEndHex = 0xFFD9480FL,
            btnTextHex = 0xFFFFFFFFL,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF7DD3FCL,
            icoWriteHex = 0xFFF59E0BL,
            icoGitHex = 0xFFC4B5FDL,
            icoWorkflowHex = 0xFFF472B6L,
            radiusDp = 14,
            radiusSmDp = 8
        ),
        RicogateThemeId.ORIGINAL_LIGHT to RicogateThemeSpec(
            id = RicogateThemeId.ORIGINAL_LIGHT,
            isDark = false,
            bgHex = 0xFFFAF7F2L,
            cardHex = 0xFFFFFFFFL,
            cardElevatedHex = 0xFFFCFBFAL,
            borderHex = 0xFFE8E0D5L,
            textHex = 0xFF1D1916L,
            mutedHex = 0xFF6F6254L,
            goldHex = 0xFFF59E0BL,
            flameHex = 0xFFEA580CL,
            btnGradientStartHex = 0xFFF59E0BL,
            btnGradientEndHex = 0xFFD9480FL,
            btnTextHex = 0xFFFFFFFFL,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF0284C7L,
            icoWriteHex = 0xFFD97706L,
            icoGitHex = 0xFF7C3AEDL,
            icoWorkflowHex = 0xFFDB2777L,
            radiusDp = 14,
            radiusSmDp = 8
        ),
        RicogateThemeId.OLIVE to RicogateThemeSpec(
            id = RicogateThemeId.OLIVE,
            isDark = true,
            bgHex = 0xFF090A09L,
            cardHex = 0xFF111311L,
            cardElevatedHex = 0xFF181B17L,
            borderHex = 0xFF242922L,
            textHex = 0xFFF1F3EEL,
            mutedHex = 0xFF8B9386L,
            goldHex = 0xFFA3B856L,
            flameHex = 0xFF6A7D2BL,
            btnGradientStartHex = 0xFFA6BC56L,
            btnGradientEndHex = 0xFF7A8F31L,
            btnTextHex = 0xFF0A0C08L,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF7DD3FCL,
            icoWriteHex = 0xFFF59E0BL,
            icoGitHex = 0xFFC4B5FDL,
            icoWorkflowHex = 0xFFF472B6L,
            radiusDp = 10,
            radiusSmDp = 6
        ),
        RicogateThemeId.PURPLE to RicogateThemeSpec(
            id = RicogateThemeId.PURPLE,
            isDark = true,
            bgHex = 0xFF09080CL,
            cardHex = 0xFF111016L,
            cardElevatedHex = 0xFF181620L,
            borderHex = 0xFF252230L,
            textHex = 0xFFF5F3FAL,
            mutedHex = 0xFF8F8AA0L,
            goldHex = 0xFFB682FFL,
            flameHex = 0xFF7C3AEDL,
            btnGradientStartHex = 0xFF9B5CFFL,
            btnGradientEndHex = 0xFF6D28D9L,
            btnTextHex = 0xFFFFFFFFL,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF7DD3FCL,
            icoWriteHex = 0xFFF59E0BL,
            icoGitHex = 0xFFC4B5FDL,
            icoWorkflowHex = 0xFFF472B6L,
            radiusDp = 14,
            radiusSmDp = 8
        ),
        RicogateThemeId.BLUE to RicogateThemeSpec(
            id = RicogateThemeId.BLUE,
            isDark = true,
            bgHex = 0xFF080A0EL,
            cardHex = 0xFF101319L,
            cardElevatedHex = 0xFF161B24L,
            borderHex = 0xFF212835L,
            textHex = 0xFFF0F4F8L,
            mutedHex = 0xFF8492A6L,
            goldHex = 0xFF4DA6FFL,
            flameHex = 0xFF2563EBL,
            btnGradientStartHex = 0xFF3B82F6L,
            btnGradientEndHex = 0xFF1D4ED8L,
            btnTextHex = 0xFFFFFFFFL,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF7DD3FCL,
            icoWriteHex = 0xFFF59E0BL,
            icoGitHex = 0xFFC4B5FDL,
            icoWorkflowHex = 0xFFF472B6L,
            radiusDp = 12,
            radiusSmDp = 7
        ),
        RicogateThemeId.YELLOW to RicogateThemeSpec(
            id = RicogateThemeId.YELLOW,
            isDark = true,
            bgHex = 0xFF09090BL,
            cardHex = 0xFF121215L,
            cardElevatedHex = 0xFF1A1A1FL,
            borderHex = 0xFF26262DL,
            textHex = 0xFFF6F6F3L,
            mutedHex = 0xFF90909CL,
            goldHex = 0xFFF7CF1DL,
            flameHex = 0xFFD4A106L,
            btnGradientStartHex = 0xFFF7CF1DL,
            btnGradientEndHex = 0xFFE0AC06L,
            btnTextHex = 0xFF09090BL,
            okHex = 0xFF22C55EL,
            errHex = 0xFFEF4444L,
            icoReadHex = 0xFF7DD3FCL,
            icoWriteHex = 0xFFF59E0BL,
            icoGitHex = 0xFFC4B5FDL,
            icoWorkflowHex = 0xFFF472B6L,
            radiusDp = 8,
            radiusSmDp = 5
        )
    )

    fun specOf(id: RicogateThemeId): RicogateThemeSpec = specs.getValue(id)
}

object OAuthConsentHtml {
    const val AGPL_SOURCE_URL = "https://github.com/doc-shashank/ricogate-android"

    private fun hexCss(argb: Long): String = String.format("#%06x", argb and 0xFFFFFFL)

    private fun escapeHtml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun render(
        theme: RicogateThemeId,
        workspaceName: String,
        clientName: String,
        verifyCode: String,
        scopeList: List<String>,
        reqId: String = "",
        oauthPrefix: String = "",
        nonce: String = "",
        error: String = "",
        showFallbackOpen: Boolean = false
    ): String {
        val spec = RicogateThemes.specOf(theme)
        val bg = hexCss(spec.bgHex)
        val card = hexCss(spec.cardHex)
        val border = hexCss(spec.borderHex)
        val text = hexCss(spec.textHex)
        val muted = hexCss(spec.mutedHex)
        val gold = hexCss(spec.goldHex)
        val flame = hexCss(spec.flameHex)
        val errColor = hexCss(spec.errHex)
        val btnStart = hexCss(spec.btnGradientStartHex)
        val btnEnd = hexCss(spec.btnGradientEndHex)
        val btnText = hexCss(spec.btnTextHex)

        val safeWorkspace = escapeHtml(workspaceName)
        val safeClient = escapeHtml(clientName)
        val safeCode = escapeHtml(verifyCode)
        val safePrefix = escapeHtml(oauthPrefix)
        val safeReqId = escapeHtml(reqId)
        val encodedReqId = if (reqId.isNotEmpty()) {
            URLEncoder.encode(reqId, StandardCharsets.UTF_8.name())
        } else {
            ""
        }
        val scopeHtml = if (scopeList.isEmpty()) {
            "<span class=\"chip\">mcp</span>"
        } else {
            scopeList.joinToString(" ") { "<span class=\"chip\">${escapeHtml(it)}</span>" }
        }
        val errorHtml = if (error.isNotBlank()) {
            """<div class="err">${escapeHtml(error)}</div>"""
        } else {
            ""
        }
        val interactiveHtml = if (reqId.isNotEmpty()) {
            val openAttr = if (showFallbackOpen) " open" else ""
            val nonceAttr = if (nonce.isNotBlank()) """ nonce="${escapeHtml(nonce)}"""" else ""
            val jsReqId = Json.encodeToString(reqId)
            val jsPrefix = Json.encodeToString(oauthPrefix)
            """
                <div class="status" id="authStatus">Waiting for Approve / Deny confirmation on your Android device&hellip;</div>
                <noscript><p class="muted">JavaScript is disabled. After confirming on your phone, <a href="$safePrefix/oauth/authorize/complete?req_id=$encodedReqId">click here to continue</a>.</p></noscript>
                <details$openAttr>
                  <summary>Approve with Workspace Bearer Token instead</summary>
                  <form method="POST" action="$safePrefix/oauth/authorize">
                    <input type="hidden" name="req_id" value="$safeReqId" />
                    <input type="password" name="token" placeholder="Paste workspace bearer token" autocomplete="off" required />
                    <div class="row">
                      <button type="submit" name="decision" value="deny" class="btn-deny" formnovalidate>Deny</button>
                      <button type="submit" name="decision" value="approve" class="btn-ok">Approve Access</button>
                    </div>
                  </form>
                </details>
                <script$nonceAttr>
                (function(){
                  var reqId = $jsReqId;
                  var oauthPrefix = $jsPrefix;
                  var statusEl = document.getElementById('authStatus');
                  var timer = setInterval(function(){
                    fetch(oauthPrefix + '/oauth/authorize/status?req_id=' + encodeURIComponent(reqId), { cache: 'no-store' })
                      .then(function(r){ return r.json(); })
                      .then(function(d){
                        if (!d || d.status === 'pending') return;
                        clearInterval(timer);
                        if (d.status === 'approved' || d.status === 'denied') {
                          if (statusEl) statusEl.textContent = d.status === 'approved' ? 'Approved — redirecting back to client...' : 'Denied — redirecting back to client...';
                          window.location.replace(oauthPrefix + '/oauth/authorize/complete?req_id=' + encodeURIComponent(reqId));
                        } else if (d.status === 'expired') {
                          if (statusEl) statusEl.textContent = 'Authorization request expired. Please restart from your AI client.';
                        }
                      })
                      .catch(function(){});
                  }, 1500);
                })();
                </script>
            """.trimIndent()
        } else {
            ""
        }

        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>Ricogate MCP — Authorize $safeClient</title>
              <style>
                body { margin:0; padding:24px; font-family:system-ui,-apple-system,sans-serif; background:$bg; color:$text; }
                .card { max-width:440px; margin:24px auto; background:$card; border:1px solid $border; border-radius:${spec.radiusDp}px; padding:24px; }
                .brand { font-size:20px; font-weight:700; letter-spacing:0.12em; background:linear-gradient(90deg,$gold,$flame); -webkit-background-clip:text; -webkit-text-fill-color:transparent; }
                .rule { height:2px; background:linear-gradient(90deg,$flame,$gold); margin:10px 0 18px; border-radius:2px; }
                .muted { color:$muted; font-size:13px; }
                .err { background:rgba(239,68,68,0.12); border:1px solid $errColor; color:$errColor; border-radius:${spec.radiusSmDp}px; padding:10px 12px; font-size:13px; margin:10px 0; }
                .code { font-family:ui-monospace,monospace; font-size:28px; font-weight:700; letter-spacing:0.22em; color:$gold; text-align:center; padding:14px; border:1px dashed $border; border-radius:${spec.radiusSmDp}px; margin:16px 0; }
                .chips { display:flex; flex-wrap:wrap; gap:6px; margin:12px 0 18px; }
                .chip { font-family:ui-monospace,monospace; font-size:12px; padding:4px 10px; border-radius:999px; border:1px solid $border; color:$text; }
                .hint { padding:12px; border-radius:${spec.radiusSmDp}px; background:linear-gradient(135deg,$btnStart,$btnEnd); color:$btnText; font-weight:600; text-align:center; font-size:14px; }
                .status { margin-top:12px; font-size:13px; color:$muted; text-align:center; }
                details { margin-top:16px; border:1px solid $border; border-radius:${spec.radiusSmDp}px; padding:10px 12px; }
                summary { cursor:pointer; font-size:13px; color:$muted; }
                input[type=password] { width:100%; box-sizing:border-box; margin-top:10px; padding:10px; border-radius:${spec.radiusSmDp}px; border:1px solid $border; background:$bg; color:$text; }
                .row { display:flex; gap:8px; margin-top:10px; }
                .row button { flex:1; padding:10px; border-radius:${spec.radiusSmDp}px; border:none; font-weight:600; cursor:pointer; }
                .btn-ok { background:linear-gradient(135deg,$btnStart,$btnEnd); color:$btnText; }
                .btn-deny { background:transparent; border:1px solid $border !important; color:$muted; }
                footer { margin-top:18px; font-size:12px; color:$muted; text-align:center; }
                footer a { color:$gold; text-decoration:none; }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="brand">RICOGATE MCP</div>
                <div class="rule"></div>
                <p><strong>$safeClient</strong> requests access to workspace <strong>$safeWorkspace</strong>.</p>
                $errorHtml
                <p class="muted">Match this verification code in the Ricogate MCP Android notification:</p>
                <div class="code">$safeCode</div>
                <div class="chips">$scopeHtml</div>
                <div class="hint">Approve or Deny from the Ricogate notification shade</div>
                $interactiveHtml
                <footer>
                  Licensed under AGPL-3.0-only &middot; <a href="$AGPL_SOURCE_URL" rel="noopener noreferrer">Source Code</a>
                </footer>
              </div>
            </body>
            </html>
        """.trimIndent()
    }
}
