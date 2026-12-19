package pe.nick.alertabloqueo

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Rachas con cada contacto, como en TikTok: suben un día cuando los dos
 * se mandan al menos una alerta ese mismo día. Si pasa un día completo
 * sin que eso ocurra, la racha vuelve a 0.
 *
 * Por contacto se guarda (clave = código):
 *   env = último día en que le enviaste, rec = último día en que te envió,
 *   n   = días de racha,                  ult = último día que contó.
 */
object Rachas {

    private const val CANAL = "rachas"
    private const val HORA_RECORDATORIO = 20   // 8 p. m.
    val HITOS = setOf(3, 7, 30, 100, 365)

    private fun p(c: Context) = c.getSharedPreferences("rachas", Context.MODE_PRIVATE)
    private fun hoy() = LocalDate.now().toString()
    private fun ayer() = LocalDate.now().minusDays(1).toString()

    private fun todas(c: Context): JSONObject = try {
        JSONObject(p(c).getString("datos", "{}")!!)
    } catch (e: Exception) { JSONObject() }

    private fun guardar(c: Context, o: JSONObject) = p(c).edit().putString("datos", o.toString()).apply()

    /** Días de racha que siguen vivos hoy (0 si ya se cortó). */
    private fun vivos(r: JSONObject): Int {
        val ult = r.optString("ult")
        return if (ult == hoy() || ult == ayer()) r.optInt("n") else 0
    }

    /** Registra un envío o una recepción y, si los dos ya cumplieron hoy, suma un día. Devuelve la racha. */
    @Synchronized
    private fun registrar(c: Context, codigo: String, campo: String): Int {
        val clave = Config.normalizar(codigo)
        if (clave.length < 6 || clave == Config.normalizar(Config.codigo(c))) return 0
        val todo = todas(c)
        val r = todo.optJSONObject(clave) ?: JSONObject()
        r.put(campo, hoy())
        if (r.optString("env") == hoy() && r.optString("rec") == hoy() && r.optString("ult") != hoy()) {
            r.put("n", if (r.optString("ult") == ayer()) r.optInt("n") + 1 else 1)
            r.put("ult", hoy())
        }
        todo.put(clave, r)
        guardar(c, todo)
        return vivos(r)
    }

    fun registrarEnvio(c: Context, codigo: String) = registrar(c, codigo, "env")
    fun registrarRecibido(c: Context, codigo: String) = registrar(c, codigo, "rec")

    fun racha(c: Context, codigo: String): Int =
        todas(c).optJSONObject(Config.normalizar(codigo))?.let { vivos(it) } ?: 0

    /** Estado para el panel: { código: { n, enviaste, recibiste, listo } }. */
    fun estado(c: Context): JSONObject {
        val salida = JSONObject()
        val todo = todas(c)
        for (clave in todo.keys()) {
            val r = todo.getJSONObject(clave)
            salida.put(clave, JSONObject()
                .put("n", vivos(r))
                .put("enviaste", r.optString("env") == hoy())
                .put("recibiste", r.optString("rec") == hoy())
                .put("listo", r.optString("ult") == hoy()))
        }
        return salida
    }

    /** Contactos guardados cuya racha sigue viva pero hoy todavía no se completó. */
    private fun enPeligro(c: Context): List<Pair<String, Int>> {
        val todo = todas(c)
        val lista = Config.contactos(c)
        val res = mutableListOf<Pair<String, Int>>()
        for (i in 0 until lista.length()) {
            val ct = lista.getJSONObject(i)
            val r = todo.optJSONObject(ct.optString("codigo")) ?: continue
            if (vivos(r) > 0 && r.optString("ult") == ayer()) res.add(ct.optString("nombre") to vivos(r))
        }
        return res
    }

    // --- Recordatorio de la noche ---

    private fun pi(c: Context) = PendingIntent.getBroadcast(
        c, 30, Intent(c, RachaReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Programa el próximo aviso a las 8 p. m. (no necesita alarma exacta). */
    fun programarRecordatorio(c: Context) {
        var cuando = LocalDate.now().atTime(HORA_RECORDATORIO, 0)
        if (!cuando.isAfter(LocalDateTime.now())) cuando = cuando.plusDays(1)
        val ms = cuando.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi(c))
    }

    fun avisarSiHayPeligro(c: Context) {
        val peligro = enPeligro(c)
        if (peligro.isEmpty()) return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, "Rachas", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Te avisa en la noche si una racha está por terminar"
        })
        val (nombre, n) = peligro.maxBy { it.second }
        val texto = if (peligro.size == 1) "Tu racha de $n ${if (n == 1) "día" else "días"} con $nombre termina hoy. Mándale una alerta."
        else "Tus rachas con ${peligro.joinToString(", ") { it.first }} terminan hoy. ¡No las pierdas!"
        val abrir = PendingIntent.getActivity(c, 31, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(3001, NotificationCompat.Builder(c, CANAL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("🔥 ¡Tu racha está en peligro!")
                .setContentText(texto)
                .setStyle(NotificationCompat.BigTextStyle().bigText(texto))
                .setContentIntent(abrir)
                .setAutoCancel(true)
                .build())
        } catch (e: SecurityException) { /* sin permiso de notificaciones */ }
    }
}

/** Llega a las 8 p. m.: avisa si alguna racha está por cortarse y programa el de mañana. */
class RachaReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Rachas.avisarSiHayPeligro(c)
        Rachas.programarRecordatorio(c)
    }
}
