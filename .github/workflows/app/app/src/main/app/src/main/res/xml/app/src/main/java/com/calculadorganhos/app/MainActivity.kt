package com.calculadorganhos.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var edtMinKm: EditText
    private lateinit var edtMinHora: EditText
    private lateinit var edtMinMinuto: EditText
    private lateinit var txtStatus: TextView
    private lateinit var txtUltimaLeitura: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val atualizadorStatus = object : Runnable {
        override fun run() {
            atualizarTelaStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = android.widget.ScrollView(this).apply {
            setPadding(40, 48, 40, 48)
        }

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }

        val titulo = TextView(this).apply {
            text = "Calculador de Ganhos — 99Food"
            textSize = 22f
            setPadding(0, 0, 0, 24)
        }

        txtStatus = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }

        txtUltimaLeitura = TextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, 24)
        }

        edtMinKm = criarCampo("Mínimo por KM (ex: 1.50)", OfertaAccessibilityService.getMinKm(this))
        edtMinHora = criarCampo("Mínimo por HORA (ex: 26.00)", OfertaAccessibilityService.getMinHora(this))
        edtMinMinuto = criarCampo("Mínimo por MINUTO (ex: 0.40)", OfertaAccessibilityService.getMinMinuto(this))

        val btnSalvar = Button(this).apply {
            text = "Salvar Mínimos"
            setOnClickListener { salvarMinimos() }
        }

        val btnAcessibilidade = Button(this).apply {
            text = "Abrir Acessibilidade"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnSobreposicao = Button(this).apply {
            text = "Permitir Bolinha (Sobreposição)"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
            }
        }

        layout.addView(titulo)
        layout.addView(txtStatus)
        layout.addView(txtUltimaLeitura)
        layout.addView(edtMinKm)
        layout.addView(edtMinHora)
        layout.addView(edtMinMinuto)
        layout.addView(btnSalvar)
        layout.addView(btnAcessibilidade)
        layout.addView(btnSobreposicao)

        scroll.addView(layout)
        setContentView(scroll)
    }

    private fun criarCampo(dica: String, valorAtual: Double): EditText {
        return EditText(this).apply {
            hint = dica
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.2f", valorAtual))
            setPadding(0, 18, 0, 18)
        }
    }

    private fun salvarMinimos() {
        val km = edtMinKm.text.toString().trim().replace(",", ".").toDoubleOrNull()
        val hora = edtMinHora.text.toString().trim().replace(",", ".").toDoubleOrNull()
        val minuto = edtMinMinuto.text.toString().trim().replace(",", ".").toDoubleOrNull()

        if (km == null || hora == null || minuto == null || km <= 0.0 || hora <= 0.0 || minuto <= 0.0) {
            Toast.makeText(this, "Preencha valores válidos maiores que zero.", Toast.LENGTH_SHORT).show()
            return
        }

        getSharedPreferences(OfertaAccessibilityService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(OfertaAccessibilityService.KEY_MIN_KM, km.toString())
            .putString(OfertaAccessibilityService.KEY_MIN_HORA, hora.toString())
            .putString(OfertaAccessibilityService.KEY_MIN_MINUTO, minuto.toString())
            .apply()

        Toast.makeText(this, "Mínimos salvos com sucesso!", Toast.LENGTH_SHORT).show()
        atualizarTelaStatus()
    }

    private fun atualizarTelaStatus() {
        val sobreposicaoOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
        val acessibilidadeOk = isAcessibilidadeAtiva()

        txtStatus.text = "Acessibilidade: ${if (acessibilidadeOk) "ATIVADA" else "DESATIVADA"} | " +
            "Sobreposição: ${if (sobreposicaoOk) "ATIVADA" else "DESATIVADA"}\n" +
            String.format(
                Locale.US,
                "Ativos: R$ %.2f/km · R$ %.2f/h · R$ %.2f/min",
                OfertaAccessibilityService.getMinKm(this),
                OfertaAccessibilityService.getMinHora(this),
                OfertaAccessibilityService.getMinMinuto(this)
            )
        txtUltimaLeitura.text = "Última leitura: ${OfertaAccessibilityService.ultimaLeitura}"
    }

    private fun isAcessibilidadeAtiva(): Boolean {
        val servicos = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return servicos.contains("$packageName/${OfertaAccessibilityService::class.java.name}", ignoreCase = true) ||
            servicos.contains("OfertaAccessibilityService", ignoreCase = true)
    }

    override fun onResume() {
        super.onResume()
        atualizarTelaStatus()
        handler.removeCallbacks(atualizadorStatus)
        handler.post(atualizadorStatus)
    }

    override fun onPause() {
        handler.removeCallbacks(atualizadorStatus)
        super.onPause()
    }
}
