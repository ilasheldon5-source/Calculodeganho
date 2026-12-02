package com.calculadorganhos.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.Executors

class OfertaAccessibilityService : AccessibilityService() {

    companion object {
        const val PREFS_NAME = "calculador_ganhos_prefs"
        const val KEY_MIN_KM = "min_km"
        const val KEY_MIN_HORA = "min_hora"
        const val KEY_MIN_MINUTO = "min_minuto"

        private const val DEFAULT_MIN_KM = 1.50
        private const val DEFAULT_MIN_HORA = 26.00
        private const val DEFAULT_MIN_MINUTO = 0.40
        private const val CICLO_ATIVO_MS = 1200L
        private const val LARGURA_MAX_OCR = 720
        private const val PAUSA_FALHA_OCR_MS = 3500L
        private const val COOLDOWN_ACEITE_MS = 2200L
        private const val VELOCIDADE_ESTIMADA_KMH = 25.0

        private val PACOTES_99FOOD_EXATOS = setOf(
            "com.nine9.food",
            "com.didi.food.driver",
            "com.taxis99",
            "com.taxis99.driver"
        )

        @Volatile
        var ultimaLeitura: String = "Aguardando oferta na tela do 99Food..."

        private fun lerMinimo(context: Context, chave: String, padrao: Double): Double {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val bruto = prefs.getString(chave, null) ?: return padrao
            return bruto.trim().replace(",", ".").toDoubleOrNull() ?: padrao
        }

        fun getMinKm(context: Context): Double = lerMinimo(context, KEY_MIN_KM, DEFAULT_MIN_KM)
        fun getMinHora(context: Context): Double = lerMinimo(context, KEY_MIN_HORA, DEFAULT_MIN_HORA)
        fun getMinMinuto(context: Context): Double = lerMinimo(context, KEY_MIN_MINUTO, DEFAULT_MIN_MINUTO)
    }

    private var ocrEmAndamento: Boolean = false
    private var bloquearOcrAteMs: Long = 0L
    private var ultimoCliqueAceiteMs: Long = 0L
    private var toqueDetectadoNo99Food: Boolean = false
    private var ultimoResumoProcessado: String = ""
    private var ultimoPacoteAtivo: String = ""
    private var servicoAtivo: Boolean = false
    private var windowManager: WindowManager? = null
    private var bolinhaView: TextView? = null
    private var cardExpandidoView: LinearLayout? = null
    private var txtCardTitulo: TextView? = null
    private var txtCardDetalhes: TextView? = null
    private var txtCardMetas: TextView? = null
    private var expandido = false
    private var ultimoTextoResumo = "Nenhuma oferta calculada ainda.\nAguardando oferta / radar no 99Food..."
    private var ultimaAprovada: Boolean? = null
    private var ultimoPorKm: Double = 0.0
    private var recognizer: TextRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private fun obterRecognizer(): TextRecognizer {
        return recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            recognizer = it
        }
    }

    private fun reiniciarRecognizer() {
        try {
            recognizer?.close()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun prepararBitmapParaOcr(origem: Bitmap): Bitmap {
        if (origem.width <= LARGURA_MAX_OCR) return origem
        val altura = ((origem.height.toFloat() / origem.width.toFloat()) * LARGURA_MAX_OCR)
            .toInt()
            .coerceAtLeast(1)
        val redimensionado = Bitmap.createScaledBitmap(origem, LARGURA_MAX_OCR, altura, true)
        if (redimensionado != origem) {
            origem.recycle()
        }
        return redimensionado
    }

    private val cicloMonitoramento = object : Runnable {
        override fun run() {
            if (!servicoAtivo) return
            try {
                garantirBolinhaNaTela()
                if (isPacote99Food(ultimoPacoteAtivo)) {
                    executarCicloLeitura(permitirAceiteAutomatico = toqueDetectadoNo99Food)
                }
            } catch (_: Exception) {
            } finally {
                handler.postDelayed(this, CICLO_ATIVO_MS)
            }
        }
    }

    private fun isPacote99Food(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == packageName) return false
        val lower = pkg.lowercase(Locale.ROOT)
        if (lower.contains("uber") || lower.contains("ifood") || lower.contains("rappi")) return false
        if (PACOTES_99FOOD_EXATOS.contains(lower)) return true
        return lower.contains("99food") || lower.contains("didi.food") || lower.contains("nine9") || lower.contains("99")
    }

    private fun coletarTextos(node: AccessibilityNodeInfo?, destino: MutableList<String>) {
        if (node == null) return
        try {
            val texto = node.text?.toString()?.trim()
            if (!texto.isNullOrEmpty()) destino.add(texto)
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc != texto) destino.add(desc)
            for (i in 0 until node.childCount) {
                coletarTextos(node.getChild(i), destino)
            }
        } catch (_: Exception) {
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        servicoAtivo = true
        garantirBolinhaNaTela()
        handler.removeCallbacks(cicloMonitoramento)
        handler.post(cicloMonitoramento)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        if (pkg.isNotBlank() && pkg != packageName) {
            ultimoPacoteAtivo = pkg
        }
        garantirBolinhaNaTela()

        if (!isPacote99Food(ultimoPacoteAtivo)) {
            toqueDetectadoNo99Food = false
            return
        }

        val eventoDeToque = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END

        if (eventoDeToque) {
            toqueDetectadoNo99Food = true
            executarCicloLeitura(permitirAceiteAutomatico = true)
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            executarCicloLeitura(permitirAceiteAutomatico = toqueDetectadoNo99Food)
        }
    }

    private fun executarCicloLeitura(permitirAceiteAutomatico: Boolean) {
        val textos = mutableListOf<String>()
        var pkgDetectado = ultimoPacoteAtivo

        try {
            rootInActiveWindow?.let { root ->
                val p = root.packageName?.toString() ?: ""
                if (p.isNotBlank() && p != packageName) pkgDetectado = p
                coletarTextos(root, textos)
            }
        } catch (_: Exception) {
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                windows?.forEach { win ->
                    try {
                        win.root?.let { rootWin ->
                            val p = rootWin.packageName?.toString() ?: ""
                            if (p.isNotBlank() && p != packageName && isPacote99Food(p)) {
                                pkgDetectado = p
                            }
                            coletarTextos(rootWin, textos)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (!isPacote99Food(pkgDetectado)) {
            toqueDetectadoNo99Food = false
            return
        }

        val textoTela = textos.distinct().joinToString(" | ")
        val resultado = avaliarOferta(textoTela)

        if (resultado != null) {
            processarResultado(pkgDetectado, resultado)
            if (resultado.aprovada && permitirAceiteAutomatico) {
                tentarAceitarOferta99Food()
                toqueDetectadoNo99Food = false
            }
        } else {
            tentarLerPorScreenshot(pkgDetectado, permitirAceiteAutomatico)
        }
    }

    private fun tentarAceitarOferta99Food() {
        val agora = System.currentTimeMillis()
        if (agora - ultimoCliqueAceiteMs < COOLDOWN_ACEITE_MS) return

        val palavrasAceite = listOf(
            "aceitar este pedido",
            "aceitar",
            "pegar",
            "aceitar entrega",
            "aceitar corrida",
            "confirmar",
            "ir para"
        )

        var clicouNo = false
        try {
            val roots = mutableListOf<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { roots.add(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                windows?.forEach { win -> win.root?.let { roots.add(it) } }
            }

            for (root in roots) {
                if (procurarEclicarBotaoAceite(root, palavrasAceite)) {
                    clicouNo = true
                    break
                }
            }
        } catch (_: Exception) {
        }

        if (clicouNo) {
            ultimoCliqueAceiteMs = agora
            ultimaLeitura = "$ultimaLeitura · Aceite disparado"
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val metrics = resources.displayMetrics
            val x = (metrics.widthPixels * 0.50f).coerceIn(50f, metrics.widthPixels - 50f)
            val y = (metrics.heightPixels * 0.86f).coerceIn(50f, metrics.heightPixels - 50f)

            val path = Path().apply {
                moveTo(x, y)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
                .build()

            val disparou = dispatchGesture(gesture, null, null)
            if (disparou) {
                ultimoCliqueAceiteMs = agora
                ultimaLeitura = "$ultimaLeitura · Toque de aceite enviado"
            }
        }
    }

    private fun procurarEclicarBotaoAceite(
        node: AccessibilityNodeInfo?,
        palavrasAceite: List<String>
    ): Boolean {
        if (node == null) return false
        try {
            val texto = (node.text?.toString() ?: "").trim().lowercase(Locale.ROOT)
            val desc = (node.contentDescription?.toString() ?: "").trim().lowercase(Locale.ROOT)
            val combinado = "$texto $desc"

            val bloqueado = combinado.contains("recusar") ||
                combinado.contains("ignorar") ||
                combinado.contains("rejeitar") ||
                combinado.contains("fechar")

            val corresponde = palavrasAceite.any { palavra ->
                combinado == palavra || combinado.contains(palavra)
            }

            if (corresponde && !bloqueado) {
                var alvo: AccessibilityNodeInfo? = node
                while (alvo != null && !alvo.isClickable) {
                    alvo = alvo.parent
                }
                if (alvo != null && alvo.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val path = Path().apply {
                        moveTo(rect.exactCenterX(), rect.exactCenterY())
                    }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
                        .build()
                    if (dispatchGesture(gesture, null, null)) {
                        return true
                    }
                }
            }

            for (i in 0 until node.childCount) {
                if (procurarEclicarBotaoAceite(node.getChild(i), palavrasAceite)) {
                    return true
                }
            }
        } catch (_: Exception) {
        }
        return false
    }

    private fun tentarLerPorScreenshot(pkg: String, permitirAceiteAutomatico: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ultimaLeitura = "[$pkg] OCR exige Android 11+"
            return
        }
        val agora = System.currentTimeMillis()
        if (agora < bloquearOcrAteMs) return
        if (ocrEmAndamento) return
        ocrEmAndamento = true

        try {
            takeScreenshot(
                0,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var bitmap: Bitmap? = null
                        try {
                            val copiaBase = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )?.copy(Bitmap.Config.ARGB_8888, false)
                            screenshot.hardwareBuffer.close()

                            if (copiaBase == null) {
                                ultimaLeitura = "[$pkg] Falha ao gerar imagem OCR"
                                ocrEmAndamento = false
                                return
                            }

                            bitmap = prepararBitmapParaOcr(copiaBase)
                            val image = InputImage.fromBitmap(bitmap, 0)
                            obterRecognizer().process(image)
                                .addOnSuccessListener { visionText ->
                                    val textoOcr = visionText.text.replace("\n", " | ").trim()
                                    val resultadoOcr = avaliarOferta(textoOcr)
                                    if (resultadoOcr != null) {
                                        processarResultado(pkg, resultadoOcr)
                                        if (resultadoOcr.aprovada && permitirAceiteAutomatico) {
                                            tentarAceitarOferta99Food()
                                            toqueDetectadoNo99Food = false
                                        }
                                    } else {
                                        val amostra = textoOcr.take(150).ifBlank { "(tela sem texto lido)" }
                                        ultimaLeitura = "[$pkg] OCR ativo: $amostra"
                                    }
                                    ocrEmAndamento = false
                                }
                                .addOnFailureListener { e ->
                                    reiniciarRecognizer()
                                    bloquearOcrAteMs = System.currentTimeMillis() + PAUSA_FALHA_OCR_MS
                                    if (ultimaAprovada == null) {
                                        ultimaLeitura = "[$pkg] OCR indisponivel (${e.message?.take(60)})"
                                    }
                                    ocrEmAndamento = false
                                }
                        } catch (e: Exception) {
                            reiniciarRecognizer()
                            bloquearOcrAteMs = System.currentTimeMillis() + PAUSA_FALHA_OCR_MS
                            if (ultimaAprovada == null) {
                                ultimaLeitura = "[$pkg] Erro captura: ${e.message?.take(60)}"
                            }
                            ocrEmAndamento = false
                        } finally {
                            bitmap?.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        bloquearOcrAteMs = System.currentTimeMillis() + PAUSA_FALHA_OCR_MS
                        if (ultimaAprovada == null) {
                            ultimaLeitura = "[$pkg] Screenshot bloqueado (cod $errorCode)"
                        }
                        ocrEmAndamento = false
                    }
                }
            )
        } catch (e: Exception) {
            bloquearOcrAteMs = System.currentTimeMillis() + PAUSA_FALHA_OCR_MS
            if (ultimaAprovada == null) {
                ultimaLeitura = "[$pkg] Excecao screenshot: ${e.message?.take(60)}"
            }
            ocrEmAndamento = false
        }
    }

    private fun processarResultado(pkg: String, resultado: Avaliacao) {
        ultimaLeitura = "[$pkg] ${resultado.resumo}"
        if (resultado.resumo != ultimoResumoProcessado) {
            ultimoResumoProcessado = resultado.resumo
            ultimoTextoResumo = resultado.resumo
            ultimaAprovada = resultado.aprovada
            ultimoPorKm = resultado.porKm
            atualizarVisualBolinha()
        }
    }

    private data class Avaliacao(
        val resumo: String,
        val aprovada: Boolean,
        val porKm: Double
    )

    private fun avaliarOferta(textoBruto: String): Avaliacao? {
        if (textoBruto.isBlank()) return null

        val texto = textoBruto
            .replace("R $", "R$")
            .replace("R$", "R$ ")
            .replace(Regex("""\bRS\b""", RegexOption.IGNORE_CASE), "R$")

        val valor = Regex("""R\$\s*(\d+(?:[.,]\d{1,2})?)""", RegexOption.IGNORE_CASE)
            .findAll(texto)
            .mapNotNull { it.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() }
            .filter { it in 2.0..999.0 }
            .firstOrNull() ?: return null

        var totalKm = 0.0
        var achouDistancia = false

        val distanciaTotalMatch = Regex(
            """dist[âa]ncia\s+total\s+(\d+(?:[.,]\d{1,2})?)\s*km\b""",
            RegexOption.IGNORE_CASE
        ).find(texto)

        if (distanciaTotalMatch != null) {
            val v = distanciaTotalMatch.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
            if (v > 0.0 && v < 300.0) {
                totalKm = v
                achouDistancia = true
            }
        } else {
            Regex("""(\d+(?:[.,]\d{1,2})?)\s*km\b""", RegexOption.IGNORE_CASE)
                .findAll(texto)
                .forEach { m ->
                    val v = m.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                    if (v > 0.0 && v < 300.0) {
                        totalKm += v
                        achouDistancia = true
                    }
                }

            Regex("""(\d+(?:[.,]\d{1,2})?)\s*m\b""", RegexOption.IGNORE_CASE)
                .findAll(texto)
                .forEach { m ->
                    val v = m.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                    if (v >= 50.0 && v < 10000.0) {
                        totalKm += (v / 1000.0)
                        achouDistancia = true
                    }
                }
        }

        if (!achouDistancia || totalKm <= 0.05) return null

        var totalMin = 0.0
        var achouTempo = false

        val textoSemHm = Regex("""(\d+)\s*h\s*(\d+)\s*m(?:in)?\b""", RegexOption.IGNORE_CASE)
            .replace(texto) { m ->
                val h = m.groupValues.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                val min = m.groupValues.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                val soma = (h * 60.0) + min
                if (soma > 0.0) {
                    totalMin += soma
                    achouTempo = true
                }
                " "
            }

        val textoSemHoras = Regex("""(\d+(?:[.,]\d{1,2})?)\s*h\b""", RegexOption.IGNORE_CASE)
            .replace(textoSemHm) { m ->
                val h = m.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                if (h > 0.0 && h < 24.0) {
                    totalMin += (h * 60.0)
                    achouTempo = true
                }
                " "
            }

        Regex("""(\d+(?:[.,]\d{1,2})?)\s*(?:min|mins|minutos?)\b""", RegexOption.IGNORE_CASE)
            .findAll(textoSemHoras)
            .forEach { m ->
                val v = m.groupValues.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                if (v > 0.0 && v < 600.0) {
                    totalMin += v
                    achouTempo = true
                }
            }

        if (!achouTempo || totalMin <= 0.5) {
            totalMin = ((totalKm / VELOCIDADE_ESTIMADA_KMH) * 60.0).coerceAtLeast(5.0)
        }

        val ctx: Context = this@OfertaAccessibilityService
        val minKm = getMinKm(ctx)
        val minHora = getMinHora(ctx)
        val minMinuto = getMinMinuto(ctx)

        val porKm = valor / totalKm
        val porMin = valor / totalMin
        val porHora = porMin * 60.0

        val aprovada = porKm >= minKm && porHora >= minHora && porMin >= minMinuto
        val status = if (aprovada) "OFERTA BOA" else "ABAIXO DO MINIMO"

        val resumo = String.format(
            Locale.US,
            "[%s] R$ %.2f | %.1f km | %.0f min\nR$ %.2f/km · R$ %.2f/h · R$ %.2f/min",
            status, valor, totalKm, totalMin, porKm, porHora, porMin
        )
        return Avaliacao(resumo, aprovada, porKm)
    }

    private fun criarFundoBolinha(corHex: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(corHex)
            setStroke(5, Color.WHITE)
        }
    }

    private fun criarFundoCard(corHex: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28f
            setColor(corHex)
            setStroke(3, Color.parseColor("#66FFFFFF"))
        }
    }

    private fun resetarLeituraBolinha() {
        ultimoResumoProcessado = ""
        ultimoTextoResumo = "Nenhuma oferta calculada ainda.\nAguardando oferta / radar no 99Food..."
        ultimaAprovada = null
        ultimoPorKm = 0.0
        ultimaLeitura = "Aguardando oferta na tela do 99Food..."
        atualizarVisualBolinha()
    }

    private fun atualizarVisualBolinha() {
        handler.post {
            try {
                val cor = when (ultimaAprovada) {
                    true -> Color.parseColor("#F21B5E20")
                    false -> Color.parseColor("#F2B71C1C")
                    null -> Color.parseColor("#F2263238")
                }
                bolinhaView?.background = criarFundoBolinha(cor)
                bolinhaView?.text = if (ultimaAprovada == null) {
                    "CG"
                } else {
                    String.format(Locale.US, "%.2f", ultimoPorKm)
                }

                if (expandido) {
                    mostrarCardExpandido()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun garantirBolinhaNaTela() {
        val ctx: Context = this@OfertaAccessibilityService
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) return

        handler.post {
            try {
                if (windowManager == null) {
                    windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                }
                if (bolinhaView == null) {
                    val tamanho = 144
                    val bolinha = TextView(ctx).apply {
                        text = "CG"
                        textSize = 15f
                        setTextColor(Color.WHITE)
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        background = criarFundoBolinha(Color.parseColor("#F2263238"))
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            elevation = 12f
                        }
                    }

                    val tipoJanela = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }

                    val params = WindowManager.LayoutParams(
                        tamanho,
                        tamanho,
                        tipoJanela,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 24
                        y = 260
                    }

                    var initialX = 0
                    var initialY = 0
                    var touchX = 0f
                    var touchY = 0f
                    var moveu = false

                    bolinha.setOnTouchListener { _, event ->
                        when (event.action) {
                            MotionEvent.ACTION_DOWN -> {
                                initialX = params.x
                                initialY = params.y
                                touchX = event.rawX
                                touchY = event.rawY
                                moveu = false
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                val dx = (event.rawX - touchX).toInt()
                                val dy = (event.rawY - touchY).toInt()
                                if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                                    moveu = true
                                }
                                params.x = Math.max(0, initialX + dx)
                                params.y = Math.max(0, initialY + dy)
                                windowManager?.updateViewLayout(bolinha, params)
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                if (!moveu) {
                                    alternarCardExpandido()
                                }
                                true
                            }
                            else -> false
                        }
                    }

                    windowManager?.addView(bolinha, params)
                    bolinhaView = bolinha
                }
                atualizarVisualBolinha()
            } catch (_: Exception) {
            }
        }
    }

    private fun alternarCardExpandido() {
        if (expandido) {
            removerCardExpandido()
        } else {
            mostrarCardExpandido()
        }
    }

    private fun mostrarCardExpandido() {
        val ctx: Context = this@OfertaAccessibilityService
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) return

        try {
            if (windowManager == null) {
                windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            }
            if (cardExpandidoView == null) {
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(36, 28, 36, 28)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        elevation = 16f
                    }
                }

                val topoRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val titulo = TextView(ctx).apply {
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val btnFechar = TextView(ctx).apply {
                    text = "✕"
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(24, 6, 12, 6)
                    setOnClickListener { removerCardExpandido() }
                }

                topoRow.addView(titulo)
                topoRow.addView(btnFechar)

                val detalhes = TextView(ctx).apply {
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setPadding(0, 12, 0, 10)
                }

                val metas = TextView(ctx).apply {
                    textSize = 13f
                    setTextColor(Color.parseColor("#E0E0E0"))
                    setPadding(0, 0, 0, 16)
                }

                val acoesRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                }

                val btnReset = Button(ctx).apply {
                    text = "RESETAR CG"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#37474F"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(0, 0, 12, 0)
                    }
                    setOnClickListener { resetarLeituraBolinha() }
                }

                val btnOcultar = Button(ctx).apply {
                    text = "FECHAR"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#212121"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(12, 0, 0, 0)
                    }
                    setOnClickListener { removerCardExpandido() }
                }

                acoesRow.addView(btnReset)
                acoesRow.addView(btnOcultar)

                container.addView(topoRow)
                container.addView(detalhes)
                container.addView(metas)
                container.addView(acoesRow)

                val tipoJanela = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    tipoJanela,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    x = 24
                    y = 430
                    width = WindowManager.LayoutParams.MATCH_PARENT
                }

                container.setOnClickListener { removerCardExpandido() }
                windowManager?.addView(container, params)
                cardExpandidoView = container
                txtCardTitulo = titulo
                txtCardDetalhes = detalhes
                txtCardMetas = metas
            }

            val corFundo = when (ultimaAprovada) {
                true -> Color.parseColor("#F21B5E20")
                false -> Color.parseColor("#F2B71C1C")
                null -> Color.parseColor("#F2263238")
            }
            cardExpandidoView?.background = criarFundoCard(corFundo)

            val linhas = ultimoTextoResumo.split("\n")
            txtCardTitulo?.text = linhas.getOrElse(0) { "Calculador de Ganhos" }
            txtCardDetalhes?.text = linhas.getOrElse(1) { ultimoTextoResumo }
            txtCardMetas?.text = String.format(
                Locale.US,
                "Mínimos ativos: R$ %.2f/km · R$ %.2f/h · R$ %.2f/min",
                getMinKm(ctx),
                getMinHora(ctx),
                getMinMinuto(ctx)
            )
            expandido = true
        } catch (_: Exception) {
        }
    }

    private fun removerCardExpandido() {
        try {
            cardExpandidoView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        } finally {
            cardExpandidoView = null
            txtCardTitulo = null
            txtCardDetalhes = null
            txtCardMetas = null
            expandido = false
        }
    }

    private fun removerTudo() {
        servicoAtivo = false
        toqueDetectadoNo99Food = false
        handler.removeCallbacks(cicloMonitoramento)
        removerCardExpandido()
        try {
            bolinhaView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        } finally {
            bolinhaView = null
        }
    }

    override fun onDestroy() {
        removerTudo()
        reiniciarRecognizer()
        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    override fun onInterrupt() {
        removerTudo()
    }
}
