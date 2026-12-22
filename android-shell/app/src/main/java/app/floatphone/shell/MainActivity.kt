package app.floatphone.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import java.util.Locale

/**
 * Float 小手机安卓壳：全屏 WebView 直接加载线上站点。
 * 网页每次部署即时生效，本壳只负责原生能力（推送长连接、文件上下行、外链）。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        val SITE_URL: String = BuildConfig.SITE_URL
        const val VERSION = "1.0.0"
        /** 来电接听等场景的站内深链（必须以 SITE_URL 开头，否则忽略） */
        const val EXTRA_OPEN_URL = "open_url"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var tts: TextToSpeech? = null
    private var ttsBridge: TtsBridge? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val data = result.data?.data
        callback.onReceiveValue(if (data != null) arrayOf(data) else emptyArray())
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) PushService.start(this)
    }

    // 网页侧 getUserMedia（通话按住说话、语音条录音、视频通话摄像头）触发的
    // WebView 权限请求：先要系统运行时权限，拿到后再转授给页面。
    // 不实现 onPermissionRequest 时 WebView 会静默拒绝，页面永远拿不到麦克风。
    private var pendingWebPermissionRequest: android.webkit.PermissionRequest? = null

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val request = pendingWebPermissionRequest ?: return@registerForActivityResult
        pendingWebPermissionRequest = null
        val granted = request.resources.filter { resource ->
            webResourcePermissions(resource).all {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        }
        if (granted.isEmpty()) request.deny() else request.grant(granted.toTypedArray())
    }

    private fun webResourcePermissions(resource: String): List<String> = when (resource) {
        android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE -> listOf(Manifest.permission.RECORD_AUDIO)
        android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE -> listOf(Manifest.permission.CAMERA)
        else -> emptyList()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        // 音量键默认调媒体流：WebView 里的语音条/TTS 都走媒体流播放，
        // 不设的话短音频没在播时按键调的是铃声，用户感觉"音量键无效、声音巨大"
        volumeControlStream = AudioManager.STREAM_MUSIC

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            userAgentString = "$userAgentString FloatShell/$VERSION"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)

        webView.addJavascriptInterface(ShellBridge(), "AndroidShell")

        // 原生 TTS 桥：WebView 内 speechSynthesis.getVoices() 在 Android 上常返回空
        // （Chromium 的 TTS 管线默认不桥接系统 TTS 引擎）。这里直接把系统
        // TextToSpeech 暴露给 JS，单词/朗读类 App 就能拿到用户装好的语音包。
        ttsBridge = TtsBridge()
        webView.addJavascriptInterface(ttsBridge, "FloatTts")
        initTts()

        webView.webViewClient = object : WebViewClient() {
            /**
             * 每次主文档加载完成后，往 speechSynthesis 的 voices 池补一个 en-US voice。
             *
             * 背景：Android WebView 里 Chromium 的 speechSynthesis 默认不桥接系统 TTS 引擎，
             * getVoices() 返回空，导致"设备语音"类 App（如单词/朗读）永远"检测不到语音包"。
             * 系统 TTS 本身是好的（用户已装英语包、Chrome 里 speak 有声），只是 WebView 的
             * voices 池没被填充。这里注入一个真实的 SpeechSynthesisVoice 进池子，App 的
             * "重新检测"就能读到，选中后 speak() 走系统 TTS 出声。
             *
             * 注意：这只补 voices 列表，speak() 能否出声取决于 Chromium 在 WebView 里是否
             * 真的桥接了 TTS 引擎（部分 ROM 不桥接，此时仍哑）——polyfill 不能凭空变声。
             */
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                /**
                 * speechSynthesis polyfill（双兜底）：
                 * 1) 补 voices 池：WebView 里 getVoices() 常为空，塞一个 en-US voice，
                 *    让"设备语音"类 App 的"重新检测"能读到英语包。
                 * 2) speak() 兜底：若 Chromium 的 speak() 在 WebView 里不出声（部分 ROM
                 *    不桥接系统 TTS），转手走原生 FloatTts.speak()（系统 TextToSpeech）。
                 *    通过给 utterance 标记 __floatFallback，speak 时检测 voices 池里是否
                 *    只有我们塞的 fake voice——是的话直接走原生，避免 Chromium 哑声。
                 */
                val polyfill = """
                (function(){
                  try {
                    var synth = window.speechSynthesis;
                    if (!synth || typeof synth.getVoices !== "function") return;

                    // ── 1. 补 voices 池 ──
                    var real = synth.getVoices() || [];
                    var hasRealEn = real.some(function(v){
                      return v && v.lang && v.lang.toLowerCase().indexOf("en") === 0;
                    });
                    if (!hasRealEn) {
                      var fake = new SpeechSynthesisVoice("System EN", "en-US", true);
                      fake.__floatFake = true;
                      var origGet = synth.getVoices.bind(synth);
                      synth.getVoices = function(){
                        var v = origGet() || [];
                        var has = v.some(function(x){ return x && x.lang === "en-US"; });
                        return has ? v : v.concat([fake]);
                      };
                      try { synth.dispatchEvent(new Event("voiceschanged")); } catch(e){}
                    }

                    // ── 2. speak() 兜底：英语文本一律转手原生 FloatTts ──
                    // 关键：不再依赖 utterance.voice。App 音色选"跟随系统默认"时
                    // utterance.voice 是 undefined，旧逻辑判 isEnglish 失败就漏兜底。
                    // 改用正则判文本是否以拉丁字母为主（英语/单词场景），命中即走原生。
                    var origSpeak = synth.speak.bind(synth);
                    synth.speak = function(utterance){
                      try {
                        var text = utterance && utterance.text;
                        var voice = utterance && utterance.voice;
                        var lang = (voice && voice.lang) || (utterance && utterance.lang) || "";
                        var isEnglishLang = lang.toLowerCase().indexOf("en") === 0;
                        // 文本以拉丁字母为主（>=70% 非空白字符是 a-z）判定为英语内容
                        var isEnglishText = false;
                        if (text) {
                          var m = text.match(/[a-zA-Z]/g);
                          var nb = text.replace(/\s/g, "");
                          if (nb.length >= 2 && m && m.length / nb.length >= 0.7) isEnglishText = true;
                        }
                        // 英语（按 voice.lang 或按文本内容）+ 原生桥可用 → 兜底
                        if ((isEnglishLang || isEnglishText) && text && window.FloatTts && typeof window.FloatTts.speak === "function") {
                          var r = window.FloatTts.speak(text, "en-US", voice ? (voice.name || "") : "");
                          try {
                            var parsed = JSON.parse(r);
                            if (parsed.ok) {
                              // 原生接管了朗读。按字符数粗估时长（约 12 字/秒 + 0.4s 起播），
                              // 到点触发 onend 让 App 的状态机复位；估不准不影响播放本身。
                              var estMs = Math.max(400, Math.min(8000, Math.round(text.length * 80)));
                              setTimeout(function(){
                                try { if (utterance.onend) utterance.onend({ type:"end" }); } catch(e){}
                              }, estMs);
                              return;
                            }
                          } catch(e){}
                        }
                      } catch(e){ /* 兜底失败就回落 Chromium */ }
                      return origSpeak(utterance);
                    };
                  } catch(e) { /* 静默失败，不影响页面 */ }
                })();
                """.trimIndent()
                runCatching { view.evaluateJavascript(polyfill) { _ -> } }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val scheme = url.scheme ?: return false
                // 站内导航留在壳里；http(s) 外链和自定义协议（shortcuts:// 等）交给系统
                if (scheme == "http" || scheme == "https") {
                    if (url.host == Uri.parse(SITE_URL).host) return false
                    return runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, url)); true
                    }.getOrDefault(true)
                }
                return runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, url)); true
                }.getOrDefault(true)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                val supported = request.resources.filter { webResourcePermissions(it).isNotEmpty() }
                if (supported.isEmpty()) { request.deny(); return }
                val missing = supported.flatMap { webResourcePermissions(it) }
                    .distinct()
                    .filter { ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) { request.grant(supported.toTypedArray()); return }
                if (pendingWebPermissionRequest != null) { request.deny(); return }
                pendingWebPermissionRequest = request
                webPermissionLauncher.launch(missing.toTypedArray())
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                filePathCallback?.onReceiveValue(emptyArray())
                filePathCallback = callback
                return runCatching {
                    fileChooserLauncher.launch(params.createIntent()); true
                }.getOrElse {
                    filePathCallback = null; false
                }
            }
        }

        // 备份导出等下载：交给系统下载管理器，落到公共下载目录
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            runCatching {
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    // blob/data 由页面内 JS 触发的 a[download] 处理；提示用户等待
                    Toast.makeText(this, "正在导出…", Toast.LENGTH_SHORT).show()
                    return@DownloadListener
                }
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    addRequestHeader("User-Agent", userAgent)
                    addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS,
                        android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType),
                    )
                }
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                Toast.makeText(this, "已开始下载到「下载」目录", Toast.LENGTH_SHORT).show()
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })

        // 冷启动带深链（如来电接听）直接加载目标；否则加载首页
        webView.loadUrl(consumeOpenUrl(intent) ?: SITE_URL)
        ensurePushService()
    }

    /** singleTask：App 已在运行时（如全屏来电页接听）通过 onNewIntent 送达深链 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = consumeOpenUrl(intent) ?: return
        // SPA 已加载：loadUrl 到同页 hash 只触发 hashchange，不会整页重载
        webView.loadUrl(target)
    }

    private fun consumeOpenUrl(intent: Intent?): String? {
        val target = intent?.getStringExtra(EXTRA_OPEN_URL) ?: return null
        intent.removeExtra(EXTRA_OPEN_URL)
        return target.takeIf { it.startsWith(SITE_URL) }
    }

    private fun ensurePushService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            PushService.start(this)
        }
    }

    /**
     * 懒加载系统 TextToSpeech。构造器是异步的（引擎 ready 需要几百毫秒到几秒），
     * 但 JS 桥调用是同步返回的——所以不阻塞等待：引擎没 ready 时 voices()/speak()
     * 会返回 { ok:true, initializing:true }，由 JS 侧 setTimeout 500ms 重试。
     * 首次 speak/voices 触发时再构造；onDestroy 里 shutdown。
     */
    private fun initTts() {
        if (tts != null) return
        runCatching {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.setLanguage(Locale.getDefault())
                }
            }
        }
        // 构造失败也不致命：voices()/speak() 会拿到 null 并返回 initializing=true，
        // JS 侧重试几次后最终看到 tts_engine_unavailable，UI 自行降级。
    }

    /**
     * 非阻塞取 TTS 引擎。@JavascriptInterface 方法运行在 WebView 的 JS 桥线程，
     * 不能在这里 await 3s 把桥卡死——引擎还没 ready 时直接返回 null，由 JS 侧
     * 拿到 { ok:true, initializing:true } 后自己 setTimeout 重试（通常 <500ms 就 ready）。
     */
    private fun takeTts(): TextToSpeech? = tts

    override fun onDestroy() {
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        ttsBridge = null
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }

    /** 暴露给网页的原生桥（网页侧可用 window.AndroidShell 特性检测壳环境）。 */
    inner class ShellBridge {
        @JavascriptInterface
        fun getVersion(): String = VERSION

        /** 打开本应用的系统设置页（引导用户关电池限制、开自启动）。 */
        @JavascriptInterface
        fun openAppSettings() {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        /** 请求忽略电池优化（保活关键一步）。 */
        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestIgnoreBatteryOptimization() {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    /**
     * 暴露给网页的系统 TTS 桥（window.FloatTts）。
     *
     * WebView 内的 speechSynthesis.getVoices() 在 Android 上常返回空
     * （Chromium 的 TTS 管线不桥接系统 TTS 引擎），朗读/单词类 App 因此
     * "永远检测不到语音包"。这里直接把系统 TextToSpeech 的能力给 JS：
     *   - voices()  返回 JSON，含 available / engine / defaultLang / langs / count
     *   - speak(text, lang, voice)  走系统 TTS 引擎朗读
     *   - stop()    停止当前朗读
     * 返回字符串统一是 JSON：{ ok: true|false, reason?: string, ... }
     * JS 侧用 JSON.parse(window.FloatTts.voices()) 消费。
     */
    inner class TtsBridge {
        /** 极简 JSON 序列化：只处理 string/number/bool/null/List<String> 这几种，够用即可。 */
        private fun json(map: Map<String, Any?>): String {
            val sb = StringBuilder("{")
            var first = true
            for ((k, v) in map) {
                if (!first) sb.append(", ")
                first = false
                sb.append("\"").append(k).append("\":")
                when (v) {
                    null -> sb.append("null")
                    is String -> sb.append("\"").append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
                    is List<*> -> {
                        sb.append("[")
                        v.forEachIndexed { i, item ->
                            if (i > 0) sb.append(", ")
                            sb.append("\"").append((item ?: "").toString().replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
                        }
                        sb.append("]")
                    }
                    else -> sb.append(v.toString())
                }
            }
            sb.append("}")
            return sb.toString()
        }

        @JavascriptInterface
        fun voices(): String {
            val engine = takeTts()
            if (engine == null) {
                // 引擎还在初始化（TextToSpeech 构造回调未到）。JS 侧看到
                // initializing=true 后应 setTimeout 500ms 再调一次，通常第二次就 ready。
                return json(mapOf("ok" to true, "available" to true, "initializing" to true,
                    "voices" to listOf<String>(), "langs" to listOf<String>(), "count" to 0))
            }
            return try {
                val voicesList = engine.voices // List<Voice>：系统里装的全部语音包
                val voiceItems = voicesList.map { v ->
                    mapOf(
                        "name" to v.name,
                        "lang" to (v.locale?.toString() ?: ""),
                        "quality" to v.quality,
                    )
                }
                val langs = (engine.getInstalledLanguageEngines() ?: emptyList()).map { it.toString() }
                json(mapOf(
                    "ok" to true,
                    "available" to true,
                    "initializing" to false,
                    "defaultLang" to (engine.defaultLanguage?.toString() ?: ""),
                    "langs" to langs,
                    "voices" to voiceItems,
                    "count" to voicesList.size,
                ))
            } catch (e: Throwable) {
                json(mapOf("ok" to false, "reason" to "query_failed: ${e.message}"))
            }
        }

        @JavascriptInterface
        fun speak(text: String?, lang: String?, voiceName: String?): String {
            val engine = takeTts()
            if (text.isNullOrBlank()) {
                return json(mapOf("ok" to false, "reason" to "empty_text"))
            }
            if (engine == null) {
                return json(mapOf("ok" to true, "available" to true, "initializing" to true,
                    "reason" to "tts_engine_initializing"))
            }
            return try {
                val locale = if (lang.isNullOrBlank()) Locale.getDefault()
                    else Locale.forLanguageTag(lang)
                engine.setLanguage(locale)
                // 注：voiceName 参数保留是为了 JS 侧调用签名稳定（App 可能传入
                // 检测到的 voice name），但标准 TextToSpeech API 不支持按名字
                // 选具体 voice——voice 由系统 TTS 引擎的"首选 voice"决定，
                // 用户在系统「设置 → 辅助功能 → 文字转语音」里切换。
                // 这里不消费 voiceName，仅记录以备后续引擎私有 API 扩展。
                @Suppress("UNUSED_VARIABLE") val _ = voiceName
                val utteranceId = "float_" + System.currentTimeMillis()
                val res = engine.speak(text, TextToSpeech.QUEUE_FLUSH, HashMap<String, Any>(), utteranceId)
                if (res == TextToSpeech.SUCCESS) {
                    json(mapOf("ok" to true, "utteranceId" to utteranceId))
                } else {
                    json(mapOf("ok" to false, "reason" to "speak_failed($res)"))
                }
            } catch (e: Throwable) {
                json(mapOf("ok" to false, "reason" to "exception: ${e.message}"))
            }
        }

        @JavascriptInterface
        fun stop(): String {
            val engine = takeTts() ?: return json(mapOf("ok" to false, "reason" to "no_engine"))
            return try {
                engine.stop()
                json(mapOf("ok" to true))
            } catch (e: Throwable) {
                json(mapOf("ok" to false, "reason" to "exception: ${e.message}"))
            }
        }
    }
}
