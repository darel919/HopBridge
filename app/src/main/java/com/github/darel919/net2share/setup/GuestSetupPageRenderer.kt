package com.github.darel919.net2share.setup

internal enum class GuestSetupPage {
    Setup,
    Help,
}

internal fun interface GuestSetupPageRenderer {
    fun render(model: GuestSetupPageModel, page: GuestSetupPage): ByteArray
}

internal object ExistingGuestSetupPageRenderer : GuestSetupPageRenderer {
    override fun render(model: GuestSetupPageModel, page: GuestSetupPage): ByteArray {
        val copy = GuestSetupCopy.forLanguage(model.language)
        val html = buildString {
            append("<!doctype html><html lang=\"").append(model.language.htmlLanguage).append("\">")
            append("<head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<meta name=\"color-scheme\" content=\"light dark\"><title>").append(escape(copy.title)).append("</title>")
            append(STYLES)
            append("</head><body><main><header><p class=\"brand\">net2share</p><h1>").append(escape(copy.title)).append("</h1>")
            append("<p class=\"lead\">").append(escape(copy.introduction)).append("</p></header>")
            if (page == GuestSetupPage.Help) {
                append("<aside class=\"notice\"><strong>").append(escape(copy.helpTitle)).append("</strong><p>")
                    .append(escape(copy.helpText)).append("</p></aside>")
            }
            if (!model.proxyReady) {
                append("<aside class=\"notice\">").append(escape(copy.proxyNotReady)).append("</aside>")
            }
            append("<section class=\"card\"><h2>").append(escape(copy.deviceTitle)).append("</h2><p>")
                .append(escape(copy.deviceHint)).append("</p><fieldset><legend>").append(escape(copy.deviceLegend)).append("</legend>")
            GuestPlatform.entries.forEach { platform ->
                append("<input class=\"choice-input\" type=\"radio\" name=\"platform\" id=\"choice-")
                    .append(platform.id).append("\"")
                if (model.suggestedPlatform == platform) append(" checked")
                append("><label class=\"choice\" for=\"choice-").append(platform.id).append("\">")
                    .append(escape(copy.platformNames.getValue(platform))).append("</label>")
            }
            append("<div class=\"guides\">")
            GuestPlatform.entries.forEach { platform -> append(platformGuide(platform, copy)) }
            append("</div></fieldset></section>")
            append(automaticSetup(model, copy))
            append(manualSetup(model, copy))
            append("<section class=\"card\" id=\"check\"><h2>").append(escape(copy.checkTitle)).append("</h2><p>")
                .append(escape(copy.checkText)).append("</p><p class=\"notice\">").append(escape(copy.browserCheckNote)).append("</p></section>")
            append("<section class=\"card\" id=\"undo\"><h2>").append(escape(copy.undoTitle)).append("</h2><p>")
                .append(escape(copy.undoWarning)).append("</p><div class=\"guides\">")
            GuestPlatform.entries.forEach { platform ->
                append("<div class=\"undo-guide\" id=\"undo-").append(platform.id).append("\"><strong>")
                    .append(escape(copy.platformNames.getValue(platform))).append("</strong><p>")
                    .append(escape(copy.guides.getValue(platform).restore)).append("</p></div>")
            }
            append("</div></section><footer><p>").append(escape(copy.footer)).append("</p><a href=\"")
                .append(escape(model.sourceUrl)).append("\">").append(escape(copy.sourceLabel)).append("</a></footer></main></body></html>")
        }
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun automaticSetup(model: GuestSetupPageModel, copy: GuestSetupCopy): String = buildString {
        append("<section class=\"card accent\"><h2>").append(escape(copy.automaticTitle)).append("</h2>")
        val pacUrl = model.pacUrl
        if (!model.pacEnabled || pacUrl == null) {
            append("<p>").append(escape(copy.automaticDisabled)).append("</p>")
        } else {
            append("<label for=\"pac-url\">").append(escape(copy.pacLabel)).append("</label>")
            append("<input id=\"pac-url\" class=\"selectable\" type=\"text\" value=\"")
                .append(escape(pacUrl)).append("\" readonly aria-describedby=\"select-hint\">")
            append("<p id=\"select-hint\" class=\"muted\">").append(escape(copy.selectHint)).append("</p>")
            if (model.proxyReady) append("<p class=\"ready\">").append(escape(copy.pacReady)).append("</p>")
        }
        val accessBody = if (model.requireGuestApproval) copy.approvalRequiredBody else copy.approvalOffBody
        append("<p>").append(escape(copy.accessTitle)).append(" ").append(escape(accessBody)).append("</p>")
        append("</section>")
    }

    private fun manualSetup(model: GuestSetupPageModel, copy: GuestSetupCopy): String = buildString {
        append("<section class=\"card\" id=\"manual\"><h2>").append(escape(copy.manualTitle)).append("</h2>")
        append("<div class=\"fields\"><div><label for=\"proxy-host\">").append(escape(copy.hostLabel)).append("</label>")
        append("<input id=\"proxy-host\" class=\"selectable\" type=\"text\" value=\"")
            .append(escape(model.proxyHost)).append("\" readonly></div><div><label for=\"proxy-port\">")
            .append(escape(copy.portLabel)).append("</label><input id=\"proxy-port\" class=\"selectable\" type=\"text\" value=\"")
            .append(model.proxyPort).append("\" readonly></div></div>")
        append("<p>").append(escape(copy.manualText)).append("</p><p class=\"notice\">")
            .append(escape(copy.saveWarning)).append("</p><nav><a href=\"#check\">").append(escape(copy.checkLink))
            .append("</a><a href=\"#undo\">").append(escape(copy.undoLink)).append("</a></nav></section>")
    }

    private fun platformGuide(platform: GuestPlatform, copy: GuestSetupCopy): String {
        val guide = copy.guides.getValue(platform)
        return buildString {
            append("<section class=\"guide\" id=\"guide-").append(platform.id).append("\"><h3>")
                .append(escape(copy.platformNames.getValue(platform))).append("</h3><ol>")
            guide.setup.forEach { append("<li>").append(escape(it)).append("</li>") }
            append("</ol><h4>").append(escape(copy.restoreTitle)).append("</h4><p>")
                .append(escape(guide.restore)).append("</p></section>")
        }
    }

    private fun escape(value: String): String = buildString(value.length) {
        value.forEach { character ->
            append(
                when (character) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '"' -> "&quot;"
                    '\'' -> "&#39;"
                    else -> character.toString()
                },
            )
        }
    }

    private const val STYLES = """
        <style>
        :root {
            color-scheme: light dark;
            font: 16px/1.55 system-ui, -apple-system, "Segoe UI", sans-serif;
            background: #f3f7f4;
            color: #172521;
        }
        * { box-sizing: border-box; }
        body { margin: 0; padding: clamp(16px, 4vw, 40px); }
        main { max-width: 960px; margin: 0 auto; }
        h1 { margin: .25rem 0 .75rem; color: #005f55; font-size: clamp(2rem, 6vw, 3.2rem); line-height: 1.12; }
        h2 { margin: 0 0 .65rem; font-size: 1.35rem; }
        h3 { margin: .2rem 0; font-size: 1.15rem; }
        .brand { color: #005f55; font-weight: 750; letter-spacing: .05em; }
        .lead { max-width: 70ch; font-size: 1.15rem; }
        .card { margin: 18px 0; padding: clamp(18px, 3vw, 28px); border: 1px solid #c7d5ce; border-radius: 20px; background: #fff; box-shadow: 0 4px 20px #14241c0c; }
        .accent { border-top: 6px solid #ffb568; }
        .notice { padding: 12px 14px; border-left: 5px solid #ad5000; border-radius: 10px; background: #fff2df; }
        .ready { color: #005f55; font-weight: 700; }
        .muted, footer { color: #465751; }
        .choice-input { position: absolute; width: 1px; height: 1px; opacity: 0; }
        .choice { display: inline-flex; min-height: 48px; align-items: center; margin: 4px 4px 4px 0; padding: 8px 14px; border: 1px solid #72857d; border-radius: 999px; cursor: pointer; }
        .choice-input:checked + .choice { border-color: #005f55; background: #005f55; color: #fff; }
        .choice-input:focus-visible + .choice { outline: 3px solid #ad5000; outline-offset: 3px; }
        fieldset { margin: 0; padding: 0; border: 0; }
        legend { margin-bottom: 6px; font-weight: 650; }
        .guide { display: none; margin-top: 18px; padding-top: 14px; border-top: 1px solid #c7d5ce; }
        #choice-android:checked ~ .guides #guide-android,
        #choice-apple:checked ~ .guides #guide-apple,
        #choice-windows:checked ~ .guides #guide-windows,
        #choice-macos:checked ~ .guides #guide-macos,
        #choice-chromeos:checked ~ .guides #guide-chromeos,
        #choice-other:checked ~ .guides #guide-other { display: block; }
        ol { padding-left: 1.4rem; }
        li { padding: .2rem 0; }
        label { display: block; margin: .6rem 0 .25rem; font-weight: 650; }
        .fields { display: grid; grid-template-columns: minmax(0, 3fr) minmax(7rem, 1fr); gap: 12px; }
        input[type=text] { width: 100%; min-height: 48px; padding: 10px 12px; border: 1px solid #72857d; border-radius: 10px; background: #f7faf8; color: #172521; font: inherit; }
        .selectable { user-select: all; -webkit-user-select: all; }
        input[type=text]:focus-visible, a:focus-visible { outline: 3px solid #ad5000; outline-offset: 3px; }
        nav { display: flex; flex-wrap: wrap; gap: 16px; margin-top: 14px; }
        a { color: #005f55; font-weight: 650; text-underline-offset: 3px; }
        footer { padding: 8px 4px 24px; font-size: .95rem; }
        @media (prefers-color-scheme: dark) {
            :root { background: #101815; color: #edf5f0; }
            .card { border-color: #3d5148; background: #18221e; box-shadow: none; }
            .brand, h1, a, .ready { color: #73d9c2; }
            .choice { border-color: #91a89c; }
            .choice-input:checked + .choice { border-color: #73d9c2; background: #73d9c2; color: #07231d; }
            .guide { border-color: #3d5148; }
            .notice { border-color: #ffb568; background: #382719; color: #fff1df; }
            .muted, footer { color: #becbc3; }
            input[type=text] { border-color: #91a89c; background: #101815; color: #edf5f0; }
        }
        @media (max-width: 520px) {
            .fields { grid-template-columns: 1fr; }
            .choice { margin-right: 2px; padding-inline: 11px; }
        }
        </style>
    """
}
