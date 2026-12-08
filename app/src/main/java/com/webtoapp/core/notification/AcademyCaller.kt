package com.webtoapp.core.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Academy caller-ID: the proven Office Caller ID logic, ported into the WebToApp shell runtime.
 *  - AcademyCallReceiver : phone-state receiver (declared in shell/src/main/AndroidManifest.xml)
 *  - AcadCard            : on-screen card (name + term + sessions left + debt), tap opens the student
 *  - AcadStudents        : student list pushed by the page (NativeBridge.setStudentList)
 *  - AcadMissed          : missed-call follow-up list (Call back / Done)
 *  - AcadFixer           : writes names into Samsung Recents
 *  - AcadStatus          : diagnostics for the page
 * Independent of CallMonitor (kept untouched so existing references still compile).
 */

object AcadLog {
    @Synchronized
    fun add(context: Context, msg: String) {
        try {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val prefs = context.applicationContext.getSharedPreferences("acad_calllog", Context.MODE_PRIVATE)
            val old = (prefs.getString("log", "") ?: "")
                .split("\n").filter { it.isNotBlank() }.take(99)
            prefs.edit().putString("log", (listOf("$time | $msg") + old).joinToString("\n")).apply()
        } catch (e: Throwable) {
        }
    }

    fun tail(context: Context, n: Int): String = try {
        (context.applicationContext.getSharedPreferences("acad_calllog", Context.MODE_PRIVATE)
            .getString("log", "") ?: "")
            .split("\n").filter { it.isNotBlank() }.take(n).joinToString("\n")
    } catch (e: Throwable) {
        ""
    }
}

object AcadPhone {

    private val FORWARD = Regex("^(\\d{2})(98)?(9\\d{9})$")

    data class Result(val key: String, val kind: String, val notes: String, val via: String = "")

    fun normalize(raw: String): Result {
        // فقط رقم‌ها (ارقام فارسی و عربی هم پشتیبانی می‌شود)
        val sb = StringBuilder()
        for (ch in raw) {
            val v = Character.digit(ch, 10)
            if (v >= 0) sb.append(v)
        }
        var d = sb.toString()

        if (d.startsWith("00")) d = d.substring(2)
        if (d.startsWith("98") && d.length >= 12) {
            d = d.substring(2)
        } else if (d.startsWith("0")) {
            d = d.substring(1)
        }

        // الگوی دایورت دفتر: 21 + شماره‌ی موبایل ده‌رقمی
        // هر دایورت: کد شهر (دو رقم) + اختیاریِ 98 + موبایل ده‌رقمی (مثلاً 21 9038112389 یا 21 98 9038112389)
        var notes = ""
        var via = ""
        val fw = FORWARD.find(d)
        if (fw != null) {
            notes = "21"
            via = fw.groupValues[1] + fw.groupValues[2]
            d = fw.groupValues[3]
        }

        val kind = when {
            d.length == 10 && d[0] == '9' -> "MOBILE"
            d.length >= 8 -> "OTHER"
            else -> "SHORT"
        }
        return Result(d, kind, notes, via)
    }
}


object AcadContacts {

    // status: FOUND, AMBIGUOUS, NONE, ERROR
    data class Match(val status: String, val name: String?, val detail: String)

    fun match(context: Context, n: AcadPhone.Result): Match {
        if (n.key.length < 8) return Match("NONE", null, "")
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) return Match("ERROR", null, "NOPERM")

        return try {
            val found = LinkedHashMap<Long, String>()
            val c = context.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER),
                null, null, null
            )
            c?.use {
                while (it.moveToNext()) {
                    val num = it.getString(2) ?: continue
                    if (AcadPhone.normalize(num).key == n.key) {
                        found[it.getLong(0)] = it.getString(1) ?: "?"
                    }
                }
            }
            when {
                found.isEmpty() -> Match("NONE", null, "")
                found.size == 1 -> Match("FOUND", found.values.first(), "")
                else -> Match("AMBIGUOUS", null, found.values.take(3).joinToString("، "))
            }
        } catch (e: Throwable) {
            Match("ERROR", null, e.javaClass.simpleName)
        }
    }
}


object AcadFixer {

    private fun has(context: Context, perm: String): Boolean =
        context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    @Volatile var lastNeed = 0
    @Volatile var lastUpdated = 0

    private class Row(
        val id: Long,
        val name: String,
        val nn: String?,
        val mn: String?,
        val lu: String?,
        val type: Int,
        val num: String?,
        val fmt: String?
    )

    // نتیجه: "updated X of Y" ، NOPERM یا ERROR:<نوع خطا>
    @Synchronized
    fun fix(context: Context, maxRows: Int = 300): String {
        val app = context.applicationContext
        if (!has(app, Manifest.permission.READ_CONTACTS) ||
            !has(app, Manifest.permission.READ_CALL_LOG) ||
            !has(app, Manifest.permission.WRITE_CALL_LOG)
        ) return "NOPERM"

        return try {
            val index = HashMap<String, MutableMap<Long, String>>()
            val numbers = HashMap<String, String>()
            val lookups = HashMap<String, String>()
            val types = HashMap<String, Int>()
            val cc = app.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(
                    Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER,
                    Phone.LOOKUP_KEY, Phone.TYPE
                ),
                null, null, null
            )
            cc?.use { c ->
                while (c.moveToNext()) {
                    val num = c.getString(2) ?: continue
                    val key = AcadPhone.normalize(num).key
                    if (key.length < 8) continue
                    val m = index.getOrPut(key) { HashMap() }
                    m[c.getLong(0)] = c.getString(1) ?: "?"
                    if (!numbers.containsKey(key)) {
                        numbers[key] = num
                        val lk = c.getString(3)
                        if (lk != null) {
                            try {
                                lookups[key] = ContactsContract.Contacts
                                    .getLookupUri(c.getLong(0), lk).toString()
                            } catch (e: Throwable) {
                            }
                        }
                        types[key] = c.getInt(4)
                    }
                }
            }

            val args = Bundle()
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "date DESC")
            args.putInt(ContentResolver.QUERY_ARG_LIMIT, maxRows)
            // همه‌ی ستون‌ها را می‌خوانیم و ستون‌های اضافه را با نام پیدا می‌کنیم
            val lc = app.contentResolver.query(CallLog.Calls.CONTENT_URI, null, args, null)

            val rows = ArrayList<Row>()
            var checked = 0
            var matched = 0
            var sample = "-"
            lc?.use { c ->
                val iId = c.getColumnIndex(CallLog.Calls._ID)
                val iNum = c.getColumnIndex(CallLog.Calls.NUMBER)
                val iName = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val iNn = c.getColumnIndex("normalized_number")
                val iMn = c.getColumnIndex("matched_number")
                val iLu = c.getColumnIndex("lookup_uri")
                val iTy = c.getColumnIndex("numbertype")
                val iFn = c.getColumnIndex("formatted_number")
                while (c.moveToNext() && checked < maxRows) {
                    checked++
                    val num = c.getString(iNum) ?: continue
                    val norm = AcadPhone.normalize(num)
                    val key = norm.key
                    val m = index[key] ?: continue
                    // اگر چند مخاطب هستند ولی همه اسم یکسان دارند، یکی حساب می‌شوند
                    val names = m.values.toSet()
                    if (names.size != 1) continue
                    matched++
                    val name = names.first()
                    val curNn = if (iNn >= 0) c.getString(iNn) else null
                    val curMn = if (iMn >= 0) c.getString(iMn) else null
                    val curLu = if (iLu >= 0) c.getString(iLu) else null
                    val curTy = if (iTy >= 0) c.getInt(iTy) else 0
                    val wantNn = if (key.length == 10 && key[0] == '9') "+98$key" else null
                    val wantMn = numbers[key]
                    val wantLu = lookups[key]
                    val wantTy = types[key] ?: 0
                    if (matched == 1) {
                        sample = "id=" + c.getLong(iId) + " idx=" + iNn + "/" + iMn +
                            " name=" + c.getString(iName) + " nn=" + curNn + " mn=" + curMn +
                            " wantNn=" + wantNn + " lu=" + (if (curLu.isNullOrEmpty()) "EMPTY" else "OK") +
                            " ty=" + curTy
                    }
                    // lookup_uri و numbertype فقط وقتی خالی‌اند پر می‌شوند (تا حلقه‌ی بی‌پایان نشود)
                    val needLu = iLu >= 0 && wantLu != null && curLu.isNullOrEmpty()
                    val needTy = iTy >= 0 && curTy == 0 && wantTy != 0
                    // تماس دفتر (21 + موبایل): شماره‌ی رکورد را به موبایل واقعی تبدیل می‌کنیم
                    // تا دیالر سامسونگ بتواند مخاطب را پیدا کند و «تماس مجدد» هم به موبایل برود
                    val fixNum = norm.notes == "21" && norm.kind == "MOBILE"
                    val wantNum = if (fixNum) "+98$key" else null
                    val wantFmt = if (fixNum) "+98 " + key.substring(0, 3) + " " +
                        key.substring(3, 6) + " " + key.substring(6) else null
                    val curFmt = if (iFn >= 0) c.getString(iFn) else null
                    val needNum = wantNum != null && num != wantNum
                    val needFmt = wantNum != null && iFn >= 0 && curFmt != wantFmt
                    val needs = needNum || needFmt || c.getString(iName) != name ||
                        (iNn >= 0 && wantNn != null && curNn != wantNn) ||
                        (iMn >= 0 && wantMn != null && curMn != wantMn) ||
                        needLu || needTy
                    if (needs) {
                        rows.add(
                            Row(
                                c.getLong(iId), name, wantNn, wantMn,
                                if (needLu) wantLu else null,
                                if (needTy) wantTy else 0,
                                if (needNum) wantNum else null,
                                if (needNum || needFmt) wantFmt else null
                            )
                        )
                    }
                }
            }

            var updated = 0
            for (r in rows) {
                val where = "_id=?"
                val wargs = arrayOf(r.id.toString())
                var n = 0
                try {
                    // تلاش اول: همه‌ی ستون‌ها
                    val v = ContentValues()
                    v.put(CallLog.Calls.CACHED_NAME, r.name)
                    if (r.nn != null) v.put("normalized_number", r.nn)
                    if (r.mn != null) v.put("matched_number", r.mn)
                    if (r.lu != null) v.put("lookup_uri", r.lu)
                    if (r.type != 0) v.put("numbertype", r.type)
                    if (r.num != null) v.put(CallLog.Calls.NUMBER, r.num)
                    if (r.fmt != null) v.put("formatted_number", r.fmt)
                    n = app.contentResolver.update(CallLog.Calls.CONTENT_URI, v, where, wargs)
                } catch (e: Throwable) {
                    try {
                        // تلاش دوم: بدون lookup_uri و numbertype
                        val v2 = ContentValues()
                        v2.put(CallLog.Calls.CACHED_NAME, r.name)
                        if (r.nn != null) v2.put("normalized_number", r.nn)
                        if (r.mn != null) v2.put("matched_number", r.mn)
                        n = app.contentResolver.update(CallLog.Calls.CONTENT_URI, v2, where, wargs)
                    } catch (e2: Throwable) {
                        // تلاش آخر: فقط نام
                        val v3 = ContentValues()
                        v3.put(CallLog.Calls.CACHED_NAME, r.name)
                        n = app.contentResolver.update(CallLog.Calls.CONTENT_URI, v3, where, wargs)
                    }
                }
                if (n > 0) updated++
            }
            lastNeed = rows.size
            lastUpdated = updated
            "updated $updated of $checked (matched $matched, need ${rows.size}) [$sample]"
        } catch (e: Throwable) {
            "ERROR:" + e.javaClass.simpleName
        }
    }

    // برای عیب‌یابی: ستون‌های پر چند رکورد آخر Recents
    fun dump(context: Context, rows: Int = 3): String {
        val app = context.applicationContext
        if (!has(app, Manifest.permission.READ_CALL_LOG)) return "NOPERM"
        return try {
            val args = Bundle()
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "date DESC")
            args.putInt(ContentResolver.QUERY_ARG_LIMIT, rows)
            val sb = StringBuilder()
            val c = app.contentResolver.query(CallLog.Calls.CONTENT_URI, null, args, null)
            c?.use { cur ->
                var n = 0
                while (cur.moveToNext() && n < rows) {
                    n++
                    sb.append("DUMP row").append(n).append(": ")
                    for (i in 0 until cur.columnCount) {
                        val v = try { cur.getString(i) } catch (e: Exception) { null }
                        if (!v.isNullOrEmpty()) {
                            sb.append(cur.getColumnName(i)).append('=').append(v.take(40)).append("; ")
                        }
                    }
                    sb.append("\n")
                }
            }
            if (sb.isEmpty()) "EMPTY" else sb.toString()
        } catch (e: Throwable) {
            "ERROR:" + e.javaClass.simpleName
        }
    }
}


// Student list pushed by the page. Stored privately inside the app.
object AcadStudents {

    data class Student(
        val key: String,
        val name: String,
        val instrument: String,
        val status: String,
        val left: Int,
        val end: String,
        val owed: Long,
        val hist: String = ""
    )

    @Volatile private var cache: Map<String, List<Student>>? = null

    private fun file(c: Context) = File(c.applicationContext.filesDir, "acad_students.json")

    private fun parse(text: String): Map<String, List<Student>> {
        val map = LinkedHashMap<String, MutableList<Student>>()
        val arr = JSONObject(text).optJSONArray("students") ?: return map
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = AcadPhone.normalize(o.optString("p")).key
            if (key.length < 8) continue
            val left = if (o.isNull("left")) -1 else o.optInt("left", -1)
            val s = Student(
                key, o.optString("n"), o.optString("ins"), o.optString("st"),
                left, o.optString("end"), o.optLong("owed", 0L), o.optString("h")
            )
            map.getOrPut(key) { ArrayList() }.add(s)
        }
        return map
    }

    // Result: OK:<count> or ERROR:<kind>
    @Synchronized
    fun save(c: Context, json: String): String {
        return try {
            val parsed = parse(json)
            if (parsed.isEmpty()) return "ERROR:NO_STUDENTS"
            file(c).writeText(json, Charsets.UTF_8)
            cache = parsed
            var n = 0
            for (v in parsed.values) n += v.size
            "OK:$n"
        } catch (e: Throwable) {
            "ERROR:" + e.javaClass.simpleName
        }
    }

    private fun load(c: Context): Map<String, List<Student>> {
        val cur = cache
        if (cur != null) return cur
        val loaded: Map<String, List<Student>> = try {
            val f = file(c)
            if (f.exists()) parse(f.readText(Charsets.UTF_8)) else emptyMap()
        } catch (e: Throwable) {
            emptyMap()
        }
        cache = loaded
        return loaded
    }

    fun find(c: Context, key: String): List<Student> = load(c)[key] ?: emptyList()

    fun count(c: Context): Int {
        var n = 0
        for (v in load(c).values) n += v.size
        return n
    }
}

// Missed-call follow-up list. A ringing call is "pending"; answered -> dropped,
// back to IDLE unanswered -> added to the list.
object AcadMissed {

    class Pending(val raw: String, val key: String, val name: String, val at: Long)

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_missed", Context.MODE_PRIVATE)

    private fun load(c: Context): JSONArray = try {
        JSONArray(prefs(c).getString("list", "[]"))
    } catch (e: Throwable) {
        JSONArray()
    }

    @Synchronized
    fun ring(c: Context, raw: String, key: String, name: String) {
        val o = JSONObject()
        o.put("raw", raw)
        o.put("key", key)
        o.put("name", name)
        o.put("at", System.currentTimeMillis())
        prefs(c).edit().putString("pending", o.toString()).apply()
    }

    @Synchronized
    fun answered(c: Context) {
        prefs(c).edit().remove("pending").apply()
    }

    // Returns the call that was just added to the list (or null when it was answered / nothing pending).
    @Synchronized
    fun finish(c: Context): Pending? {
        val p = prefs(c).getString("pending", null) ?: return null
        prefs(c).edit().remove("pending").apply()
        return try {
            val o = JSONObject(p)
            val item = Pending(o.optString("raw"), o.optString("key"), o.optString("name"), o.optLong("at"))
            add(c, item)
            item
        } catch (e: Throwable) {
            null
        }
    }

    private fun add(c: Context, p: Pending) {
        val arr = load(c)
        var found = -1
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("key") == p.key && !o.optBoolean("done")) {
                found = i
                break
            }
        }
        val out = JSONArray()
        if (found >= 0) {
            val o = arr.getJSONObject(found)
            o.put("count", o.optInt("count", 1) + 1)
            o.put("at", p.at)
            out.put(o)
        } else {
            val o = JSONObject()
            o.put("raw", p.raw)
            o.put("key", p.key)
            o.put("name", p.name)
            o.put("at", p.at)
            o.put("count", 1)
            o.put("done", false)
            out.put(o)
        }
        for (i in 0 until arr.length()) {
            if (i != found && out.length() < 100) out.put(arr.getJSONObject(i))
        }
        prefs(c).edit().putString("list", out.toString()).apply()
    }

    fun dialNumber(key: String, raw: String): String =
        if (key.length == 10 && key[0] == '9') "0$key" else raw

    // JSON array for the page: [{at,key,raw,name,count,done,dial}]
    @Synchronized
    fun listJson(c: Context): String {
        val arr = load(c)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            o.put("dial", dialNumber(o.optString("key"), o.optString("raw")))
            out.put(o)
        }
        return out.toString()
    }

    @Synchronized
    fun openCount(c: Context): Int {
        val arr = load(c)
        var n = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.optBoolean("done")) n++
        }
        return n
    }

    @Synchronized
    fun setDone(c: Context, at: Long) {
        val arr = load(c)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optLong("at") == at) o.put("done", true)
        }
        prefs(c).edit().putString("list", arr.toString()).apply()
    }

    @Synchronized
    fun clearDone(c: Context) {
        val arr = load(c)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (!o.optBoolean("done")) out.put(o)
        }
        prefs(c).edit().putString("list", out.toString()).apply()
    }
}


// On-screen card shown while the phone rings. Tap = open the student in the app, X = close.
object AcadCard {

    class Line(val text: String, val color: Int)

    val GREEN = 0xFF43A047.toInt()
    val AMBER = 0xFFFFB300.toInt()
    val RED = 0xFFFF5252.toInt()
    val BLUE = 0xFF42A5F5.toInt()
    val GRAY = 0xFF9E9E9E.toInt()
    val TEXT = 0xFFE6E8EE.toInt()
    val MUTED = 0xFFB0B3BC.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var wm: WindowManager? = null
    private val hideRunnable = Runnable { dismiss() }

    // Watchdog: while a call is in progress the card must stay. If the system (or anything else)
    // takes the window away, it is put back every 2 seconds until the call ends or the user closes it.
    private class Args(
        val app: Context,
        val title: String,
        val tag: String?,
        val lines: List<Line>,
        val stripe: Int,
        val openPhone: String?,
        val timeoutMs: Long,
        val actions: List<Pair<String, String>>
    )

    private var last: Args? = null
    private var wanted = false
    private val watchdog = object : Runnable {
        override fun run() {
            val a = last
            if (!wanted || a == null) return
            val v = view
            if (v == null || !v.isAttachedToWindow) {
                showInternal(a.app, a.title, a.tag, a.lines, a.stripe, a.openPhone, a.timeoutMs, a.actions)
            }
            handler.postDelayed(this, 2000L)
        }
    }

    // Closes the card for good (user tapped it, call ended, or the safety timeout passed).
    private fun dismiss() {
        wanted = false
        handler.removeCallbacks(watchdog)
        removeNow()
    }

    // Result: POSTED or NOPERM
    fun show(
        context: Context,
        title: String,
        tag: String?,
        lines: List<Line>,
        stripe: Int,
        openPhone: String?,
        timeoutMs: Long = 60000L,
        actions: List<Pair<String, String>> = emptyList()
    ): String {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return "NOPERM"
        handler.post {
            last = Args(app, title, tag, lines, stripe, openPhone, timeoutMs, actions)
            wanted = true
            showInternal(app, title, tag, lines, stripe, openPhone, timeoutMs, actions)
            handler.removeCallbacks(watchdog)
            handler.postDelayed(watchdog, 2000L)
        }
        return "POSTED"
    }

    fun hide() {
        handler.post { dismiss() }
    }

    fun hideIn(ms: Long) {
        handler.post {
            handler.removeCallbacks(hideRunnable)
            if (view != null) handler.postDelayed(hideRunnable, ms)
        }
    }

    private fun removeNow() {
        handler.removeCallbacks(hideRunnable)
        try {
            val v = view
            if (v != null) wm?.removeView(v)
        } catch (e: Throwable) {
        }
        view = null
    }

    fun openApp(app: Context, phone: String, send: String? = null) {
        try {
            val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
            launch.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            launch.putExtra("wta_open_phone", phone)
            if (!send.isNullOrBlank()) launch.putExtra("wta_send", send)
            app.startActivity(launch)
        } catch (e: Throwable) {
            AcadLog.add(app, "OPEN ERROR " + e.javaClass.simpleName)
        }
    }

    private fun showInternal(
        app: Context,
        title: String,
        tag: String?,
        lines: List<Line>,
        stripe: Int,
        openPhone: String?,
        timeoutMs: Long,
        actions: List<Pair<String, String>>
    ) {
        try {
            removeNow()
            val dm = app.resources.displayMetrics
            fun dp(v: Int): Int = (v * dm.density + 0.5f).toInt()

            val root = LinearLayout(app)
            root.orientation = LinearLayout.HORIZONTAL
            root.layoutDirection = View.LAYOUT_DIRECTION_RTL
            val bg = GradientDrawable()
            bg.setColor(0xF01B1D24.toInt())
            bg.cornerRadius = dp(18).toFloat()
            root.background = bg

            val bar = View(app)
            val barBg = GradientDrawable()
            barBg.setColor(stripe)
            barBg.cornerRadius = dp(3).toFloat()
            bar.background = barBg
            val barLp = LinearLayout.LayoutParams(dp(6), ViewGroup.LayoutParams.MATCH_PARENT)
            barLp.setMargins(0, dp(12), 0, dp(12))
            barLp.marginStart = dp(10)
            root.addView(bar, barLp)

            val body = LinearLayout(app)
            body.orientation = LinearLayout.VERTICAL
            body.setPadding(dp(12), dp(10), dp(8), dp(12))
            root.addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            fun tv(text: String, sp: Float, color: Int, bold: Boolean): TextView {
                val t = TextView(app)
                t.text = text
                t.setTextColor(color)
                t.textSize = sp
                if (bold) t.typeface = Typeface.DEFAULT_BOLD
                t.gravity = Gravity.START
                t.textDirection = View.TEXT_DIRECTION_RTL
                return t
            }

            if (!tag.isNullOrBlank()) {
                // A clear coloured badge: amber for the academy line, grey for personal calls.
                val academy = tag.startsWith("🏫")
                val badge = tv(tag, 14f, if (academy) 0xFFFFD54F.toInt() else 0xFFB0B8C6.toInt(), true)
                val badgeBg = GradientDrawable()
                badgeBg.setColor(if (academy) 0x33FFD54F else 0x33B0B8C6)
                badgeBg.cornerRadius = dp(10).toFloat()
                badge.background = badgeBg
                badge.setPadding(dp(10), dp(3), dp(10), dp(3))
                val badgeLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                badgeLp.bottomMargin = dp(4)
                body.addView(badge, badgeLp)
            }
            body.addView(tv(title, 24f, Color.WHITE, true))
            for (l in lines) body.addView(tv(l.text, 14f, l.color, false))

            // دکمه‌های ارسال سریع (لینک پنل / ثبت‌نام اینترنتی / کارت و شبا) -> باز شدن برگهٔ ارسال در اپ
            if (actions.isNotEmpty() && !openPhone.isNullOrBlank()) {
                val row = LinearLayout(app)
                row.orientation = LinearLayout.HORIZONTAL
                row.layoutDirection = View.LAYOUT_DIRECTION_RTL
                for ((label, code) in actions) {
                    val b = TextView(app)
                    b.text = label
                    b.textSize = 13f
                    b.setTextColor(Color.WHITE)
                    b.gravity = Gravity.CENTER
                    b.minHeight = dp(40)
                    b.setPadding(dp(10), dp(7), dp(10), dp(7))
                    val bb = GradientDrawable()
                    bb.setColor(0xFF2E3340.toInt())
                    bb.cornerRadius = dp(14).toFloat()
                    b.background = bb
                    b.setOnClickListener {
                        dismiss()
                        openApp(app, openPhone, code)
                    }
                    val blp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    blp.setMargins(dp(3), dp(8), dp(3), 0)
                    row.addView(b, blp)
                }
                body.addView(row)
            }

            val close = TextView(app)
            close.text = "✕"
            close.textSize = 20f
            close.setTextColor(MUTED)
            close.setPadding(dp(14), dp(8), dp(14), dp(8))
            close.setOnClickListener { dismiss() }
            root.addView(
                close,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            root.setOnClickListener {
                dismiss()
                if (!openPhone.isNullOrBlank()) openApp(app, openPhone)
            }

            @Suppress("DEPRECATION")
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val lp = WindowManager.LayoutParams(
                dm.widthPixels - dp(24),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.y = (dm.heightPixels * 0.22f).toInt()

            val manager = app.getSystemService(WindowManager::class.java)
            manager.addView(root, lp)
            wm = manager
            view = root
            handler.postDelayed(hideRunnable, timeoutMs)
        } catch (e: Throwable) {
            AcadLog.add(app, "OVERLAY ERROR " + e.javaClass.simpleName)
        }
    }

    // Test card (no real call needed). Result: POSTED or NOPERM
    fun test(context: Context): String = show(
        context,
        "کارت آزمایشی",
        "تماس دفتر آموزشگاه",
        listOf(
            Line("پیانو · ترم فعال", TEXT),
            Line("مانده 2 جلسه", AMBER),
            Line("بدهی 1,500,000", RED)
        ),
        AMBER,
        null,
        8000L
    )
}

// Notifications: fallback for the incoming card (when "display over other apps" is off) and missed-call alerts.
object AcadNotify {
    private const val CH = "acad_caller"
    private const val ID_INCOMING = 7790
    private const val ID_MISSED = 7799
    // Quiet channel (no pop-up, no sound) for the "add a note for this call" prompts.
    private const val CH_NOTE = "acad_call_notes"

    private fun ensure(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "تماس‌های ورودی و بی‌پاسخ", NotificationManager.IMPORTANCE_HIGH)
            ch.setSound(null, null)
            ch.enableVibration(false)
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CH_NOTE) == null) {
            val ch2 = NotificationChannel(CH_NOTE, "یادداشت تماس", NotificationManager.IMPORTANCE_LOW)
            ch2.setSound(null, null)
            ch2.enableVibration(false)
            ch2.setShowBadge(false)
            nm.createNotificationChannel(ch2)
        }
    }

    fun allowed(c: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openIntent(c: Context, phone: String?, req: Int): PendingIntent? {
        val launch = c.packageManager.getLaunchIntentForPackage(c.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (!phone.isNullOrBlank()) launch.putExtra("wta_open_phone", phone)
        return PendingIntent.getActivity(
            c, req, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun dialIntent(c: Context, number: String, req: Int): PendingIntent {
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            c, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun incoming(c: Context, title: String, tag: String?, text: String, phone: String) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val b = NotificationCompat.Builder(c, CH)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle(title)
                .setContentText(if (text.isNotBlank()) text else (tag ?: ""))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(60000L)
            if (!tag.isNullOrBlank()) b.setSubText(tag)
            val pi = openIntent(c, phone, 1)
            if (pi != null) b.setContentIntent(pi)
            NotificationManagerCompat.from(c).notify(ID_INCOMING, b.build())
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTIF ERROR " + e.javaClass.simpleName)
        }
    }

    // "Add a note for this call" notification with an inline reply box.
    fun noteReply(c: Context, o: JSONObject) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val id = o.optLong("id")
            val name = o.optString("name")
            val who = if (name.isNotBlank()) name else o.optString("key")
            val nid = AcademyNoteReceiver.notifId(id)
            val ri = androidx.core.app.RemoteInput.Builder(AcademyNoteReceiver.KEY)
                .setLabel("یادداشت تماس")
                .build()
            val i = Intent(c, AcademyNoteReceiver::class.java)
            i.action = AcademyNoteReceiver.ACTION
            i.putExtra("id", id)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(c, nid, i, flags)
            val action = NotificationCompat.Action.Builder(0, "ثبت یادداشت", pi)
                .addRemoteInput(ri)
                .build()
            val b = NotificationCompat.Builder(c, CH_NOTE)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("یادداشت تماس با $who")
                .setContentText("برای ثبت یادداشت، دکمه را بزنید")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setTimeoutAfter(1800000L)
                .addAction(action)
            NotificationManagerCompat.from(c).notify(nid, b.build())
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTE NOTIF ERROR " + e.javaClass.simpleName)
        }
    }

    fun cancelIncoming(c: Context) {
        try {
            NotificationManagerCompat.from(c).cancel(ID_INCOMING)
        } catch (e: Throwable) {
        }
    }

    // One summary notification for all unhandled missed calls (updated in place).
    fun missed(c: Context, p: AcadMissed.Pending) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val dial = AcadMissed.dialNumber(p.key, p.raw)
            val arr = JSONArray(AcadMissed.listJson(c))
            val open = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!o.optBoolean("done")) open.add(o)
            }
            val n = if (open.isEmpty()) 1 else open.size
            val style = NotificationCompat.InboxStyle()
            for (o in open.take(6)) {
                val nm = o.optString("name")
                val who = if (nm.isNotBlank()) nm else o.optString("dial")
                val cnt = o.optInt("count", 1)
                style.addLine(if (cnt > 1) who + " ×" + cnt else who)
            }
            if (open.size > 6) style.setSummaryText("و " + (open.size - 6) + " مورد دیگر")
            val last = if (p.name.isNotBlank()) p.name else dial
            val b = NotificationCompat.Builder(c, CH)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("📞 " + n + " تماس بی‌پاسخ")
                .setContentText(last)
                .setStyle(style)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .addAction(0, "تماس مجدد", dialIntent(c, dial, ID_MISSED))
            val pi = openIntent(c, null, ID_MISSED)
            if (pi != null) b.setContentIntent(pi)
            NotificationManagerCompat.from(c).notify(ID_MISSED, b.build())
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTIF ERROR " + e.javaClass.simpleName)
        }
    }
}

// All calls that reached this phone through the academy line's call-forwarding.
// Built from the phone's call log (nothing else is stored except the "handled" marks).
// A forwarded number looks like <area code>[98]<mobile>, e.g. +9821 9038112389 / +9821 98 9038112389.
object AcadForwards {

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_forwards", Context.MODE_PRIVATE)

    private fun doneMap(c: Context): JSONObject = try {
        JSONObject(prefs(c).getString("done", "{}"))
    } catch (e: Throwable) {
        JSONObject()
    }

    @Synchronized
    fun setDone(c: Context, key: String, upTo: Long) {
        val m = doneMap(c)
        m.put(key, upTo)
        prefs(c).edit().putString("done", m.toString()).apply()
    }

    private class Agg(val key: String) {
        val via = LinkedHashSet<String>()
        var count = 0
        var missed = 0
        var answered = 0
        var first = Long.MAX_VALUE
        var last = 0L
        var lastDir = ""
        var lastDur = 0
    }

    // {"lines":[{"via":"21","n":14}],"items":[{key,dial,name,kind,count,missed,answered,first,last,dir,dur,via,done}]}
    fun listJson(c: Context, days: Int): String {
        val app = c.applicationContext
        val out = JSONObject()
        val items = JSONArray()
        val lines = JSONArray()
        out.put("items", items).put("lines", lines)
        if (app.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return out.put("error", "NOPERM").toString()
        }
        try {
            val cutoff = System.currentTimeMillis() - days.toLong() * 86400000L
            val map = LinkedHashMap<String, Agg>()
            val viaCount = LinkedHashMap<String, Int>()
            app.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                CallLog.Calls.DATE + " > ?", arrayOf(cutoff.toString()), CallLog.Calls.DATE + " DESC"
            )?.use { cur ->
                var rows = 0
                while (cur.moveToNext() && rows < 3000) {
                    rows++
                    val raw = cur.getString(0) ?: continue
                    val n = AcadPhone.normalize(raw)
                    if (n.notes != "21" || n.kind != "MOBILE") continue
                    val type = cur.getInt(1)
                    if (type == CallLog.Calls.OUTGOING_TYPE) continue
                    val at = cur.getLong(2)
                    val dur = cur.getInt(3)
                    val a = map.getOrPut(n.key) { Agg(n.key) }
                    a.via.add(n.via)
                    viaCount[n.via] = (viaCount[n.via] ?: 0) + 1
                    a.count++
                    if (type == CallLog.Calls.MISSED_TYPE || type == CallLog.Calls.REJECTED_TYPE) a.missed++
                    else if (type == CallLog.Calls.INCOMING_TYPE) a.answered++
                    if (at < a.first) a.first = at
                    if (at > a.last) {
                        a.last = at
                        a.lastDir = when (type) {
                            CallLog.Calls.INCOMING_TYPE -> "in"
                            CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> "missed"
                            else -> "other"
                        }
                        a.lastDur = dur
                    }
                }
            }
            // contact names: one pass over the address book
            val names = HashMap<String, String>()
            if (map.isNotEmpty() &&
                app.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            ) {
                app.contentResolver.query(
                    Phone.CONTENT_URI, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null
                )?.use { cur ->
                    while (cur.moveToNext()) {
                        val k = AcadPhone.normalize(cur.getString(1) ?: continue).key
                        if (map.containsKey(k) && !names.containsKey(k)) names[k] = cur.getString(0) ?: ""
                    }
                }
            }
            val done = doneMap(app)
            for (a in map.values.sortedByDescending { it.last }) {
                val st = AcadStudents.find(app, a.key)
                val name: String
                val kind: String
                if (st.isNotEmpty()) {
                    name = st.joinToString(" / ") { it.name }; kind = "student"
                } else if (!names[a.key].isNullOrBlank()) {
                    name = names[a.key]!!; kind = "contact"
                } else {
                    name = ""; kind = "new"
                }
                items.put(
                    JSONObject().put("key", a.key).put("dial", "0" + a.key).put("name", name).put("kind", kind)
                        .put("count", a.count).put("missed", a.missed).put("answered", a.answered)
                        .put("first", a.first).put("last", a.last).put("dir", a.lastDir).put("dur", a.lastDur)
                        .put("via", a.via.joinToString(","))
                        .put("done", done.optLong(a.key, 0L) >= a.last)
                )
            }
            for ((v, n) in viaCount) lines.put(JSONObject().put("via", v).put("n", n))
        } catch (e: Throwable) {
            out.put("error", e.javaClass.simpleName)
        }
        return out.toString()
    }
}

// Call history of students, read from the phone's call log, plus one note per call.
// Only calls of students (or the office-forwarded number) are stored; other calls are ignored.
object AcadHistory {
    private const val MAX = 600

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_history", Context.MODE_PRIVATE)

    private fun load(c: Context): JSONArray = try {
        JSONArray(prefs(c).getString("list", "[]"))
    } catch (e: Throwable) {
        JSONArray()
    }

    private fun dirOf(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "in"
        CallLog.Calls.OUTGOING_TYPE -> "out"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        else -> "other"
    }

    private fun hasPerm(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    fun promptOn(c: Context): Boolean = prefs(c).getBoolean("prompt", true)

    fun setPrompt(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("prompt", on).apply()
    }

    @Synchronized
    fun count(c: Context): Int = load(c).length()

    // Reads call-log rows matching [selection], stores the ones that belong to students / the office number.
    private fun ingest(app: Context, selection: String?, args: Array<String>?): List<JSONObject> {
        val fresh = ArrayList<JSONObject>()
        val existing = load(app)
        val seen = HashSet<Long>()
        for (i in 0 until existing.length()) seen.add(existing.getJSONObject(i).optLong("id"))
        var maxId = prefs(app).getLong("lastId", 0L)
        val projection = arrayOf(
            CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION
        )
        app.contentResolver.query(
            CallLog.Calls.CONTENT_URI, projection, selection, args, CallLog.Calls._ID + " ASC"
        )?.use { cur ->
            val iId = cur.getColumnIndexOrThrow(CallLog.Calls._ID)
            val iNum = cur.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
            val iType = cur.getColumnIndexOrThrow(CallLog.Calls.TYPE)
            val iDate = cur.getColumnIndexOrThrow(CallLog.Calls.DATE)
            val iDur = cur.getColumnIndexOrThrow(CallLog.Calls.DURATION)
            while (cur.moveToNext()) {
                val id = cur.getLong(iId)
                if (id > maxId) maxId = id
                if (seen.contains(id)) continue
                val raw = cur.getString(iNum) ?: ""
                if (raw.isBlank()) continue
                val n = AcadPhone.normalize(raw)
                val students = AcadStudents.find(app, n.key)
                if (students.isEmpty() && n.notes != "21") continue
                val o = JSONObject()
                o.put("id", id)
                o.put("at", cur.getLong(iDate))
                o.put("key", n.key)
                o.put("name", students.joinToString(" / ") { it.name })
                o.put("dir", dirOf(cur.getInt(iType)))
                o.put("dur", cur.getInt(iDur))
                o.put("note", "")
                fresh.add(o)
            }
        }
        prefs(app).edit().putLong("lastId", maxId).apply()
        if (fresh.isNotEmpty()) {
            val all = ArrayList<JSONObject>(fresh)
            for (i in 0 until existing.length()) all.add(existing.getJSONObject(i))
            all.sortByDescending { it.optLong("at") }
            val out = JSONArray()
            for (o in all) {
                if (out.length() >= MAX) break
                out.put(o)
            }
            prefs(app).edit().putString("list", out.toString()).apply()
        }
        return fresh
    }

    // New call-log rows since the last sync. The very first run only sets the starting point.
    @Synchronized
    fun sync(c: Context): List<JSONObject> {
        val app = c.applicationContext
        if (!hasPerm(app)) return emptyList()
        return try {
            val p = prefs(app)
            if (!p.contains("lastId")) {
                var top = 0L
                app.contentResolver.query(
                    CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls._ID), null, null, CallLog.Calls._ID + " DESC"
                )?.use { cur ->
                    if (cur.moveToFirst()) top = cur.getLong(0)
                }
                p.edit().putLong("lastId", top).apply()
                emptyList()
            } else {
                ingest(app, CallLog.Calls._ID + " > ?", arrayOf(p.getLong("lastId", 0L).toString()))
            }
        } catch (e: Throwable) {
            AcadLog.add(app, "HISTORY ERROR " + e.javaClass.simpleName)
            emptyList()
        }
    }

    // Imports older calls (last [days] days) once, e.g. when the feature is first switched on.
    @Synchronized
    fun backfill(c: Context, days: Int): List<JSONObject> {
        val app = c.applicationContext
        if (!hasPerm(app)) return emptyList()
        return try {
            val cutoff = System.currentTimeMillis() - days.toLong() * 86400000L
            ingest(app, CallLog.Calls.DATE + " > ?", arrayOf(cutoff.toString()))
        } catch (e: Throwable) {
            AcadLog.add(app, "HISTORY ERROR " + e.javaClass.simpleName)
            emptyList()
        }
    }

    // JSON array, newest first. [phone] empty = all calls.
    @Synchronized
    fun listJson(c: Context, phone: String, limit: Int): String {
        val key = if (phone.isBlank()) "" else AcadPhone.normalize(phone).key
        val arr = load(c)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (key.isNotEmpty() && o.optString("key") != key) continue
            out.put(o)
            if (out.length() >= limit) break
        }
        return out.toString()
    }

    @Synchronized
    fun setNote(c: Context, id: Long, note: String): Boolean {
        val arr = load(c)
        var ok = false
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optLong("id") == id) {
                o.put("note", note.trim())
                o.put("noteAt", System.currentTimeMillis())
                ok = true
                break
            }
        }
        if (ok) prefs(c).edit().putString("list", arr.toString()).apply()
        return ok
    }
}

// Receives the text typed into the "call note" notification (inline reply) and stores it.
class AcademyNoteReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.webtoapp.ACAD_CALL_NOTE"
        const val KEY = "acad_note_text"

        fun notifId(callId: Long): Int = 20000 + (callId % 10000L).toInt()
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (intent.action != ACTION) return
            val app = context.applicationContext
            val id = intent.getLongExtra("id", 0L)
            val text = androidx.core.app.RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY)?.toString() ?: ""
            if (id != 0L && text.isNotBlank()) AcadHistory.setNote(app, id, text)
            NotificationManagerCompat.from(app).cancel(notifId(id))
        } catch (e: Throwable) {
        }
    }
}

// Diagnostics for the page (NativeBridge.callerIdStatus).
object AcadStatus {
    const val BUILD = "acad-2026-12-04.2"

    @Suppress("DEPRECATION")
    private fun receiverDeclared(app: Context, simpleName: String): Boolean = try {
        val pi = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_RECEIVERS)
        pi.receivers?.any { it.name.endsWith(simpleName) } == true
    } catch (e: Throwable) {
        false
    }

    private fun batteryOk(app: Context): Boolean = try {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(app.packageName)
    } catch (e: Throwable) {
        false
    }

    fun json(c: Context): String {
        val app = c.applicationContext
        fun has(p: String) = app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val o = JSONObject()
        o.put("build", BUILD)
        o.put("receiver", receiverDeclared(app, "AcademyCallReceiver"))
        o.put("noteReceiver", receiverDeclared(app, "AcademyNoteReceiver"))
        o.put("overlay", Settings.canDrawOverlays(app))
        o.put("phoneState", has(Manifest.permission.READ_PHONE_STATE))
        o.put("callLogRead", has(Manifest.permission.READ_CALL_LOG))
        o.put("callLogWrite", has(Manifest.permission.WRITE_CALL_LOG))
        o.put("contacts", has(Manifest.permission.READ_CONTACTS))
        o.put("notif", AcadNotify.allowed(app))
        o.put("battery", batteryOk(app))
        o.put("students", AcadStudents.count(app))
        o.put("missed", AcadMissed.openCount(app))
        o.put("history", AcadHistory.count(app))
        o.put("notePrompt", AcadHistory.promptOn(app))
        o.put("log", AcadLog.tail(app, 10))
        return o.toString()
    }
}

// Phone-state receiver. Only listens: it never blocks, rejects or silences a call.
class AcademyCallReceiver : BroadcastReceiver() {

    companion object {
        @Volatile private var lastNumber: String? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val app = context.applicationContext
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            AcadLog.add(app, "STATE " + state)

            if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                @Suppress("DEPRECATION")
                val raw = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                if (raw.isNullOrEmpty()) {
                    AcadLog.add(app, "RINGING (no number yet)")
                    return
                }
                if (raw == lastNumber) return
                lastNumber = raw
                val pending = goAsync()
                Thread {
                    try {
                        handleIncoming(app, raw)
                    } catch (e: Throwable) {
                        AcadLog.add(app, "ERROR " + e.javaClass.simpleName)
                    } finally {
                        pending.finish()
                    }
                }.start()
            } else if (state == TelephonyManager.EXTRA_STATE_OFFHOOK) {
                lastNumber = null
                AcadMissed.answered(app)
                AcadNotify.cancelIncoming(app)
                // The card stays until the call ends (IDLE hides it); 1 hour is only a safety net.
                AcadCard.hideIn(3_600_000L)
            } else if (state == TelephonyManager.EXTRA_STATE_IDLE) {
                lastNumber = null
                AcadCard.hide()
                AcadNotify.cancelIncoming(app)
                val missed = AcadMissed.finish(app)
                if (missed != null) AcadNotify.missed(app, missed)
                // Direct and immediate Recents fix (JobScheduler is unreliable on Samsung).
                val pendingIdle = goAsync()
                Thread {
                    try {
                        for (w in longArrayOf(1000L, 2000L, 3000L)) {
                            Thread.sleep(w)
                            val r = AcadFixer.fix(app)
                            AcadLog.add(app, "IDLE fix: $r")
                            val fresh = AcadHistory.sync(app)
                            for (o in fresh) {
                                val endAt = o.optLong("at") + o.optInt("dur") * 1000L
                                val recent = System.currentTimeMillis() - endAt < 300000L
                                if (AcadHistory.promptOn(app) && recent && o.optInt("dur") > 0 &&
                                    o.optString("name").isNotBlank()
                                ) {
                                    AcadNotify.noteReply(app, o)
                                }
                            }
                        }
                    } catch (e: Throwable) {
                    } finally {
                        pendingIdle.finish()
                    }
                }.start()
            }
        } catch (e: Throwable) {
        }
    }

    // Shows the card; if "display over other apps" is off, falls back to a heads-up notification.
    private fun deliver(
        app: Context,
        title: String,
        tag: String?,
        lines: List<AcadCard.Line>,
        stripe: Int,
        mobile: String,
        isStudent: Boolean = false
    ): String {
        val acts = if (mobile.startsWith("09")) {
            if (isStudent) {
                listOf("🔗 پنل" to "panel", "📝 ثبت‌نام" to "reg", "💳 کارت/شبا" to "acct")
            } else {
                listOf("📝 ثبت‌نام" to "reg", "💳 کارت/شبا" to "acct")
            }
        } else {
            emptyList()
        }
        val r = AcadCard.show(app, title, tag, lines, stripe, mobile, 3_600_000L, acts)
        if (r == "NOPERM") {
            AcadNotify.incoming(app, title, tag, lines.joinToString("\n") { it.text }, mobile)
            return "NOTIF"
        }
        return r
    }

    private fun handleIncoming(app: Context, raw: String) {
        val n = AcadPhone.normalize(raw)
        val m = AcadContacts.match(app, n)

        val has21 = n.notes == "21"
        // Make it obvious at the moment of the call: forwarded academy line vs. the personal number.
        val label = if (has21) "🏫 تماس از طرف آموزشگاه · کاری" else "👤 تماس شخصی"
        val mobile = if (n.kind == "MOBILE") "0" + n.key else raw

        var overlay = "-"
        var shownName: String? = null
        val students = AcadStudents.find(app, n.key)

        if (students.isNotEmpty()) {
            val title = students.joinToString(" / ") { it.name }
            val lines = ArrayList<AcadCard.Line>()
            var stripe = AcadCard.GRAY
            if (students.size == 1) {
                val s = students[0]
                val a = listOf(s.instrument, s.status).filter { it.isNotBlank() }.joinToString(" · ")
                if (a.isNotEmpty()) lines.add(AcadCard.Line(a, AcadCard.TEXT))
                if (s.left >= 0) {
                    lines.add(
                        AcadCard.Line("مانده " + s.left + " جلسه", if (s.left <= 2) AcadCard.AMBER else AcadCard.TEXT)
                    )
                }
                if (s.owed > 0) {
                    lines.add(AcadCard.Line("بدهی " + String.format(Locale.US, "%,d", s.owed), AcadCard.RED))
                }
                if (s.end.isNotBlank()) lines.add(AcadCard.Line("پایان ترم: " + s.end, AcadCard.MUTED))
                if (s.hist.isNotBlank()) lines.add(AcadCard.Line("سوابق: " + s.hist, AcadCard.MUTED))
                stripe = if (s.owed > 0) AcadCard.RED else if (s.left in 0..2) AcadCard.AMBER else AcadCard.GREEN
            } else {
                lines.add(AcadCard.Line("چند هنرجو با این شماره", AcadCard.TEXT))
            }
            overlay = deliver(app, title, label, lines, stripe, mobile, true)
            shownName = title
        } else if (m.status == "FOUND" && m.name != null) {
            shownName = m.name
            overlay = deliver(app, m.name, label, emptyList(), AcadCard.GRAY, mobile)
        } else if (m.status == "AMBIGUOUS" && has21) {
            overlay = deliver(
                app, "چند مخاطب مشابه", label,
                listOf(AcadCard.Line(m.detail, AcadCard.TEXT)), AcadCard.GRAY, mobile
            )
        } else if (m.status == "NONE" && has21 && n.kind == "MOBILE") {
            overlay = deliver(
                app, "شماره‌ی جدید؟", label,
                listOf(AcadCard.Line("0" + n.key, AcadCard.TEXT)), AcadCard.BLUE, mobile
            )
        } else if (m.status == "NONE" && n.kind == "MOBILE") {
            // Unknown number calling the personal line directly: show the card too, so the
            // "personal" badge and the quick-send buttons are available during this call.
            overlay = deliver(
                app, "شماره‌ی ناشناس", label,
                listOf(AcadCard.Line("0" + n.key, AcadCard.TEXT)), AcadCard.GRAY, mobile
            )
        }

        AcadMissed.ring(app, raw, n.key, shownName ?: "")

        val matchText = when (m.status) {
            "FOUND" -> "FOUND:" + m.name
            "AMBIGUOUS" -> "AMBIGUOUS:" + m.detail
            "ERROR" -> "ERROR:" + m.detail
            else -> m.status
        }
        AcadLog.add(
            app,
            "RCV RAW=$raw | KEY=${n.key} | KIND=${n.kind} | OFFICE=$has21 | STUDENT=${students.size} | MATCH=$matchText | CARD=$overlay"
        )
    }
}
