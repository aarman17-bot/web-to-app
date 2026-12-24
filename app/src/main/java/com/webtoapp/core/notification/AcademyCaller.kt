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
                .split("\n").filter { it.isNotBlank() }.take(299)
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

    // Readable form: 0903 811 2389 (mobile) / 021 4475 3604 (landline). Anything else stays as typed.
    fun pretty(key: String, raw: String): String {
        if (key.length == 10 && key[0] == '9') {
            return "0" + key.substring(0, 3) + " " + key.substring(3, 6) + " " + key.substring(6)
        }
        if (key.length == 10) {
            return "0" + key.substring(0, 2) + " " + key.substring(2, 6) + " " + key.substring(6)
        }
        return raw
    }
}

// Settings kept by the app: numbers of the office itself (no card, no missed-call alert for them).
object AcadSettings {
    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_settings", Context.MODE_PRIVATE)

    @Synchronized
    fun ignored(c: Context): Set<String> {
        val s = prefs(c).getString("ignore", "") ?: ""
        return s.split("\n").map { it.trim() }.filter { it.length >= 7 }.toSet()
    }

    fun isIgnored(c: Context, key: String): Boolean = key.length >= 7 && ignored(c).contains(key)

    @Synchronized
    fun setIgnored(c: Context, keys: Collection<String>) {
        val clean = keys.filter { it.length >= 7 }.toSortedSet()
        prefs(c).edit().putString("ignore", clean.joinToString("\n")).apply()
    }

    @Synchronized
    fun addIgnored(c: Context, key: String) {
        if (key.length < 7) return
        val cur = ignored(c).toMutableSet()
        cur.add(key)
        setIgnored(c, cur)
    }

    // One number per line (or separated by , ; ،). Returns how many numbers were saved.
    fun setFromText(c: Context, text: String): Int {
        val keys = ArrayList<String>()
        for (tok in text.split(Regex("[\\n,;،]+"))) {
            if (tok.isBlank()) continue
            val key = AcadPhone.normalize(tok).key
            if (key.length >= 7) keys.add(key)
        }
        setIgnored(c, keys)
        return keys.toSet().size
    }

    fun displayText(c: Context): String =
        ignored(c).joinToString("\n") { AcadPhone.pretty(it, it) }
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

    private const val TAG_OFFICE = "\uD83C\uDFEB"
    private const val TAG_PERSONAL = "\uD83D\uDC64"
    private const val MAX_IDS = 800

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
        if (!has(app, Manifest.permission.READ_CALL_LOG) ||
            !has(app, Manifest.permission.WRITE_CALL_LOG)
        ) return "NOPERM"
        val canContacts = has(app, Manifest.permission.READ_CONTACTS)

        return try {
            val index = HashMap<String, MutableMap<Long, String>>()
            val numbers = HashMap<String, String>()
            val lookups = HashMap<String, String>()
            val types = HashMap<String, Int>()
            val cc = if (!canContacts) null else app.contentResolver.query(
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

            val sp = app.getSharedPreferences("acad_settings", Context.MODE_PRIVATE)
            val tagsOn = sp.getBoolean("recents_tags", true)
            if (!sp.contains("recents_tags_since")) {
                sp.edit().putLong("recents_tags_since", System.currentTimeMillis()).apply()
            }
            val tagsSince = sp.getLong("recents_tags_since", System.currentTimeMillis())
            val idsPrefs = app.getSharedPreferences("acad_recents_office", Context.MODE_PRIVATE)
            val officeIds = LinkedHashSet<String>(
                (idsPrefs.getString("ids", "") ?: "").split(",").filter { it.isNotBlank() }
            )
            var idsChanged = false

            val rows = ArrayList<Row>()
            var checked = 0
            var matched = 0
            var studOnly = 0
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
                val iDate = c.getColumnIndex(CallLog.Calls.DATE)
                while (c.moveToNext() && checked < maxRows) {
                    checked++
                    val num = c.getString(iNum) ?: continue
                    val norm = AcadPhone.normalize(num)
                    val key = norm.key
                    val m = index[key]
                    var baseName: String? = null
                    if (m != null) {
                        // چند مخاطب با اسم یکسان یکی حساب می‌شوند
                        val names = m.values.toSet()
                        if (names.size != 1) continue
                        baseName = names.first()
                    } else {
                        val sn = AcadStudents.find(app, key).map { it.name }.toSet()
                        if (sn.size > 1) continue
                        if (sn.size == 1) {
                            baseName = sn.first()
                            studOnly++
                        }
                    }
                    val rowId = c.getLong(iId)
                    val rowDate = if (iDate >= 0) c.getLong(iDate) else 0L
                    val curName0 = c.getString(iName) ?: ""
                    // تماس دفتر: اول 21 + موبایل؛ بعد از تبدیل شماره این نشانه گم می‌شود، پس شناسه‌ی ردیف هم نگه داشته می‌شود
                    val isOffice = norm.notes == "21" || curName0.startsWith(TAG_OFFICE) ||
                        officeIds.contains(rowId.toString())
                    if (isOffice && !officeIds.contains(rowId.toString())) {
                        officeIds.add(rowId.toString())
                        idsChanged = true
                    }
                    if (baseName == null && key.length < 5) continue
                    val shown = baseName ?: ("ناشناس " + AcadPhone.pretty(key, num))
                    val tagged: String? = when {
                        !tagsOn -> baseName
                        isOffice -> TAG_OFFICE + " " + shown
                        rowDate >= tagsSince -> TAG_PERSONAL + " " + shown
                        else -> baseName
                    }
                    if (tagged == null) continue
                    val name: String = tagged
                    matched++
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

            if (idsChanged) {
                while (officeIds.size > MAX_IDS) officeIds.remove(officeIds.first())
                idsPrefs.edit().putString("ids", officeIds.joinToString(",")).apply()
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
            "updated $updated of $checked (matched $matched, students-only $studOnly, need ${rows.size}) [$sample]"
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


// Optional: keeps phone contacts "<name> <instrument> شاگرد" (in the group "شاگردان آموزشگاه") for ACTIVE students,
// so the system dialer shows their names. Contacts it created are removed when the student has not renewed
// (the page marks them exp after a grace period) or was removed from the app. Contacts the user made are never touched.
object AcadContactSync {
    private const val GROUP = "شاگردان آموزشگاه"

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_csync", Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("on", false)
    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("on", on).apply()
    }

    private fun map(c: Context): JSONObject = try {
        JSONObject(prefs(c).getString("map", "{}"))
    } catch (e: Throwable) {
        JSONObject()
    }

    fun count(c: Context): Int = map(c).length()

    private fun groupId(app: Context): Long {
        app.contentResolver.query(
            ContactsContract.Groups.CONTENT_URI, arrayOf(ContactsContract.Groups._ID),
            ContactsContract.Groups.TITLE + "=? AND " + ContactsContract.Groups.DELETED + "=0", arrayOf(GROUP), null
        )?.use { if (it.moveToFirst()) return it.getLong(0) }
        val v = ContentValues()
        v.put(ContactsContract.Groups.TITLE, GROUP)
        v.put(ContactsContract.Groups.ACCOUNT_TYPE, null as String?)
        v.put(ContactsContract.Groups.ACCOUNT_NAME, null as String?)
        val u = app.contentResolver.insert(ContactsContract.Groups.CONTENT_URI, v)
        return try { android.content.ContentUris.parseId(u!!) } catch (e: Throwable) { 0L }
    }

    private fun deleteRaw(app: Context, rawId: Long) {
        try {
            app.contentResolver.delete(
                ContactsContract.RawContacts.CONTENT_URI, ContactsContract.RawContacts._ID + "=?", arrayOf(rawId.toString())
            )
        } catch (e: Throwable) {
        }
    }

    @Synchronized
    fun deleteAll(c: Context): String {
        val app = c.applicationContext
        if (app.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "NOPERM"
        val m = map(app)
        var n = 0
        val it = m.keys()
        while (it.hasNext()) {
            val e = mval(m, it.next()) ?: continue
            deleteRaw(app, e.optLong("id"))
            n++
        }
        prefs(app).edit().putString("map", "{}").apply()
        return "OK:$n"
    }

    private fun mval(m: JSONObject, k: String): JSONObject? {
        val v = m.opt(k)
        return when (v) {
            is JSONObject -> v
            is Number -> JSONObject().put("id", v.toLong()).put("n", "").put("b", "")
            else -> null
        }
    }

    private fun rename(app: Context, rawId: Long, name: String) {
        try {
            val v = ContentValues()
            v.put(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
            app.contentResolver.update(
                ContactsContract.Data.CONTENT_URI, v,
                ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
                arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
            )
        } catch (e: Throwable) {
        }
    }

    // Result: OK:<created>:<renamed>, NOPERM or ERROR:<kind>.  Nothing is ever deleted here.
    @Synchronized
    fun sync(c: Context): String {
        val app = c.applicationContext
        if (app.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
            app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
        ) return "NOPERM"
        return try {
            val students = AcadStudents.all(app)
            if (students.isEmpty()) return "OK:0:0"
            val m = map(app)
            val have = HashSet<String>()
            app.contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.NUMBER), null, null, null)?.use { cur ->
                while (cur.moveToNext()) {
                    val k = AcadPhone.normalize(cur.getString(0) ?: "").key
                    if (k.length >= 8) have.add(k)
                }
            }
            fun baseOf(list: List<AcadStudents.Student>): String {
                val st = list[0]
                val ins = st.instrument.trim()
                return (st.name.trim() + (if (ins.isNotEmpty()) " $ins" else "") + " شاگرد").trim()
            }
            fun fullName(base: String, list: List<AcadStudents.Student>?): String {
                if (list == null) return "$base سابق (حذف‌شده از اپ)"
                if (!list.all { s -> s.exp }) return base
                val ago = AcadStudents.inactiveText(list[0]) ?: "غیرفعال"
                return "$base سابق ($ago)"
            }
            var created = 0
            var renamed = 0
            // 1) existing app-made contacts: keep the name up to date (active / "سابق (۶ ماه پیش)")
            val it = m.keys()
            val keys = ArrayList<String>()
            while (it.hasNext()) keys.add(it.next())
            for (k in keys) {
                val e = mval(m, k) ?: continue
                val list = students[k]
                if (list == null && students.size < 5) continue
                val base = if (list != null) baseOf(list) else (e.optString("b").ifEmpty { continue })
                val want = fullName(base, list)
                if (e.optString("n") != want) {
                    rename(app, e.optLong("id"), want)
                    e.put("n", want); e.put("b", base)
                    m.put(k, e)
                    renamed++
                }
            }
            // 2) create contacts for students that are not in the phone yet (inactive ones too, so a call is recognised)
            var gid = -1L
            for ((key, list) in students) {
                if (key.length != 10 || key[0] != '9' || have.contains(key) || m.has(key)) continue
                if (gid < 0) gid = groupId(app)
                val base = baseOf(list)
                val display = fullName(base, list)
                val ops = ArrayList<android.content.ContentProviderOperation>()
                ops.add(
                    android.content.ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build()
                )
                ops.add(
                    android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, display).build()
                )
                ops.add(
                    android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                        .withValue(Phone.NUMBER, "+98$key")
                        .withValue(Phone.TYPE, Phone.TYPE_MOBILE).build()
                )
                if (gid > 0) {
                    ops.add(
                        android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID, gid).build()
                    )
                }
                val res = app.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                val rawId = android.content.ContentUris.parseId(res[0].uri!!)
                m.put(key, JSONObject().put("id", rawId).put("n", display).put("b", base))
                created++
            }
            prefs(app).edit().putString("map", m.toString()).apply()
            if (created > 0 || renamed > 0) {
                val fx = AcadFixer.fix(app)
                AcadLog.add(app, "CONTACT SYNC created=$created renamed=$renamed | $fx")
            }
            "OK:$created:$renamed"
        } catch (e: Throwable) {
            AcadLog.add(app, "CONTACT SYNC ERROR " + e.javaClass.simpleName)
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
        val teacher: String = "",
        val exp: Boolean = false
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
                left, o.optString("end"), o.optLong("owed", 0L), o.optString("tn"), o.optInt("exp", 0) == 1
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
            if (AcadContactSync.enabled(c)) {
                Thread {
                    try {
                        AcadContactSync.sync(c)
                    } catch (e: Throwable) {
                    }
                }.start()
            }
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

    fun all(c: Context): Map<String, List<Student>> = load(c)

    private fun fa(n: Long): String = n.toString().map { if (it in '0'..'9') ('۰' + (it - '0')) else it }.joinToString("")

    // "تازه تمام شده" / "۳ ماه پیش" / "۱ سال پیش"; null when the student is active
    fun inactiveText(s: Student): String? {
        if (!s.exp) return null
        return try {
            val d = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(s.end.take(10)) ?: return "غیرفعال"
            val days = (System.currentTimeMillis() - d.time) / 86400000L
            when {
                days < 0 -> "غیرفعال"
                days < 30 -> "ترم تمام شده (" + fa(days) + " روز پیش)"
                days < 365 -> fa(days / 30) + " ماه پیش"
                else -> fa(days / 365) + " سال پیش"
            }
        } catch (e: Throwable) {
            "غیرفعال"
        }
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
        var key = ""
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optLong("at") == at) {
                o.put("done", true)
                key = o.optString("key")
            }
        }
        prefs(c).edit().putString("list", arr.toString()).apply()
        AcadNotify.missedHandled(c, key)
    }

    @Synchronized
    fun doneByKey(c: Context, key: String) {
        val arr = load(c)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("key") == key) o.put("done", true)
        }
        prefs(c).edit().putString("list", arr.toString()).apply()
        AcadNotify.missedHandled(c, key)
    }

    // How many missed calls (not done) this number has.
    @Synchronized
    fun countFor(c: Context, key: String): Int {
        val arr = load(c)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("key") == key && !o.optBoolean("done")) return o.optInt("count", 1)
        }
        return 0
    }

    // Open (not done) items for the notification summary: count + up to [max] lines.
    @Synchronized
    fun openLines(c: Context, max: Int): Pair<Int, List<String>> {
        val arr = load(c)
        val lines = ArrayList<String>()
        var n = 0
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optBoolean("done")) continue
            n++
            if (lines.size < max) {
                val name = o.optString("name")
                val who = if (name.isNotBlank()) name else AcadPhone.pretty(o.optString("key"), o.optString("raw"))
                val cnt = o.optInt("count", 1)
                lines.add(if (cnt > 1) who + " ×" + cnt else who)
            }
        }
        return Pair(n, lines)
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
    private val hideRunnable = Runnable { removeNow() }

    // Result: POSTED, NOPERM or ERROR:<kind>:<message>  (the real outcome of drawing the card)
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
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showInternal(app, title, tag, lines, stripe, openPhone, timeoutMs, actions)
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val box = arrayOfNulls<String>(1)
        handler.post {
            box[0] = showInternal(app, title, tag, lines, stripe, openPhone, timeoutMs, actions)
            latch.countDown()
        }
        try {
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
        }
        return box[0] ?: "ERROR:Timeout:main thread did not draw the card"
    }

    fun hide() {
        handler.post { removeNow() }
    }

    fun hideIn(ms: Long) {
        handler.post {
            handler.removeCallbacks(hideRunnable)
            if (view != null) handler.postDelayed(hideRunnable, ms)
        }
    }

    // While the call is active the card stays; IDLE (or the close button) removes it.
    fun keep() {
        handler.post {
            handler.removeCallbacks(hideRunnable)
            // the answered-call screen opens after this event, so raise the card once more
            handler.postDelayed({ raise() }, 900L)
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

    private var params: WindowManager.LayoutParams? = null

    // Puts the same card on top again (the call screen may have been drawn over it).
    // Does nothing if the user closed the card.
    private fun raise() {
        val v = view ?: return
        val m = wm ?: return
        val p = params ?: return
        try {
            m.removeViewImmediate(v)
            m.addView(v, p)
        } catch (e: Throwable) {
            view = null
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
    ): String {
        try {
            removeNow()
            val dm = app.resources.displayMetrics
            fun dp(v: Int): Int = (v * dm.density + 0.5f).toInt()
            val prefs = app.getSharedPreferences("acad_card_ui", Context.MODE_PRIVATE)
            val match = ViewGroup.LayoutParams.MATCH_PARENT
            val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

            fun shape(color: Int, radius: Int): GradientDrawable {
                val g = GradientDrawable()
                g.setColor(color)
                g.cornerRadius = dp(radius).toFloat()
                return g
            }

            fun tv(text: String, sp: Float, color: Int, bold: Boolean): TextView {
                val t = TextView(app)
                // phone numbers stay left-to-right inside Persian text
                t.text = text.replace(Regex("\\+?[0-9][0-9 ]{6,}[0-9]")) { "\u2066" + it.value + "\u2069" }
                t.setTextColor(color)
                t.textSize = sp
                if (bold) t.typeface = Typeface.DEFAULT_BOLD
                t.gravity = Gravity.START
                t.textDirection = View.TEXT_DIRECTION_RTL
                return t
            }

            fun row(): LinearLayout {
                val r = LinearLayout(app)
                r.orientation = LinearLayout.HORIZONTAL
                r.layoutDirection = View.LAYOUT_DIRECTION_RTL
                r.gravity = Gravity.CENTER_VERTICAL
                return r
            }

            fun column(): LinearLayout {
                val c = LinearLayout(app)
                c.orientation = LinearLayout.VERTICAL
                c.layoutDirection = View.LAYOUT_DIRECTION_RTL
                return c
            }

            val root = column()
            val bg = shape(0xF51B1D24.toInt(), 22)
            bg.setStroke(dp(2), stripe)
            root.background = bg
            root.setPadding(dp(14), dp(10), dp(14), dp(14))

            // header: line type, drag area, minimize, close
            val header = row()
            val chip = tv(if (tag.isNullOrBlank()) "تماس" else tag, 12f, 0xFFFFD54F.toInt(), true)
            chip.background = shape(0xFF2E3340.toInt(), 10)
            chip.setPadding(dp(10), dp(3), dp(10), dp(3))
            header.addView(chip, LinearLayout.LayoutParams(wrap, wrap))
            header.addView(View(app), LinearLayout.LayoutParams(0, dp(36), 1f))
            fun headerButton(label: String): TextView {
                val b = tv(label, 18f, MUTED, true)
                b.gravity = Gravity.CENTER
                header.addView(b, LinearLayout.LayoutParams(dp(44), dp(36)))
                return b
            }
            val mini = headerButton("—")
            headerButton("✕").setOnClickListener { removeNow() }
            root.addView(header)

            // identity: initial in a colored circle + name
            val id = row()
            val avatar = tv(title.firstOrNull { it.isLetter() }?.toString() ?: "#", 20f, Color.WHITE, true)
            avatar.gravity = Gravity.CENTER
            avatar.background = shape(stripe, 23)
            id.addView(avatar, LinearLayout.LayoutParams(dp(46), dp(46)))
            val name = tv(title, 21f, Color.WHITE, true)
            val nameLp = LinearLayout.LayoutParams(0, wrap, 1f)
            nameLp.marginStart = dp(12)
            id.addView(name, nameLp)
            root.addView(id)
            id.setOnClickListener {
                if (!openPhone.isNullOrBlank()) {
                    removeNow()
                    openApp(app, openPhone)
                }
            }

            val details = column()
            root.addView(details, LinearLayout.LayoutParams(match, wrap))

            // information box; earlier calls are folded until asked for
            val cut = lines.indexOfFirst { it.text.startsWith("🕘") }
            val main = if (cut < 0) lines else lines.subList(0, cut)
            fun box(list: List<Line>): LinearLayout {
                val b = column()
                b.background = shape(0xFF242833.toInt(), 14)
                b.setPadding(dp(12), dp(8), dp(12), dp(8))
                for (l in list) b.addView(tv(l.text, 14f, l.color, false), LinearLayout.LayoutParams(match, wrap))
                return b
            }
            fun spaced(): LinearLayout.LayoutParams {
                val p = LinearLayout.LayoutParams(match, wrap)
                p.topMargin = dp(8)
                return p
            }
            if (main.isNotEmpty()) details.addView(box(main), spaced())
            if (cut >= 0) {
                val history = box(lines.subList(cut + 1, lines.size))
                history.visibility = View.GONE
                val toggle = tv("🕘 تماس‌های قبلی ▾", 13f, MUTED, false)
                toggle.setPadding(dp(4), dp(8), dp(4), dp(2))
                toggle.setOnClickListener {
                    history.visibility = if (history.visibility == View.GONE) View.VISIBLE else View.GONE
                }
                details.addView(toggle)
                details.addView(history, spaced())
            }

            // quick actions: equal tiles, three per row
            if (actions.isNotEmpty() && !openPhone.isNullOrBlank()) {
                for (chunk in actions.chunked(3)) {
                    val r = row()
                    for ((label, code) in chunk) {
                        val b = tv(label.replaceFirst(" ", "\n"), 12f, Color.WHITE, false)
                        b.gravity = Gravity.CENTER
                        b.background = shape(0xFF2E3340.toInt(), 14)
                        b.setPadding(dp(4), dp(8), dp(4), dp(8))
                        b.setOnClickListener {
                            removeNow()
                            openApp(app, openPhone, code)
                        }
                        val p = LinearLayout.LayoutParams(0, match, 1f)
                        p.setMargins(dp(3), 0, dp(3), 0)
                        r.addView(b, p)
                    }
                    for (i in chunk.size until 3) {
                        val p = LinearLayout.LayoutParams(0, 1, 1f)
                        p.setMargins(dp(3), 0, dp(3), 0)
                        r.addView(View(app), p)
                    }
                    details.addView(r, spaced())
                }
            }

            mini.setOnClickListener {
                val closed = details.visibility == View.GONE
                details.visibility = if (closed) View.VISIBLE else View.GONE
                mini.text = if (closed) "—" else "▢"
            }

            val locked = app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
            val svc = if (locked) WhatsAppAutoService.instance else null
            @Suppress("DEPRECATION")
            val type = if (svc != null) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            @Suppress("DEPRECATION")
            val lp = WindowManager.LayoutParams(
                dm.widthPixels - dp(24),
                wrap,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.y = prefs.getInt("y", (dm.heightPixels * 0.18f).toInt())
                .coerceIn(0, (dm.heightPixels * 0.6f).toInt())

            val manager = (svc ?: app).getSystemService(WindowManager::class.java)

            // drag the header up or down; the position is remembered
            var startY = 0
            var touchY = 0f
            header.setOnTouchListener { _, e ->
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startY = lp.y
                        touchY = e.rawY
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        lp.y = (startY + (e.rawY - touchY).toInt()).coerceIn(0, (dm.heightPixels * 0.6f).toInt())
                        try {
                            manager.updateViewLayout(root, lp)
                        } catch (t: Throwable) {
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> prefs.edit().putInt("y", lp.y).apply()
                }
                true
            }

            manager.addView(root, lp)
            wm = manager
            view = root
            params = lp
            handler.postDelayed(hideRunnable, timeoutMs)
            handler.postDelayed({ if (view === root) raise() }, 1200L)
            // this line tells why a card was not visible
            AcadLog.add(app, "CARD DRAWN locked=" + locked + " acc=" + (WhatsAppAutoService.instance != null))
            if (locked && svc == null) return "LOCKED"
            return "POSTED"
        } catch (e: Throwable) {
            val msg = "ERROR:" + e.javaClass.simpleName + ":" + (e.message ?: "").replace("\n", " ").take(80)
            AcadLog.add(app, "OVERLAY " + msg)
            return msg
        }
    }

    // Test card (no real call needed). Result: POSTED or NOPERM
    fun test(context: Context): String = show(
        context,
        "کارت آزمایشی",
        "تماس دفتر آموزشگاه",
        listOf(
            Line("پیانو · استاد آرمان", TEXT),
            Line("ترم فعال", MUTED),
            Line("مانده 2 جلسه", AMBER),
            Line("بدهی 1,500,000", RED)
        ),
        AMBER,
        null,
        8000L
    )
}

// Notifications, kept tidy: one channel per kind, missed calls grouped under one summary,
// quick actions (call back / done / ignore), and automatic clean-up when handled.
object AcadNotify {
    private const val CH_INCOMING = "acad_incoming"
    private const val CH_MISSED = "acad_missed"
    private const val CH_NOTES = "acad_notes"
    private const val OLD_CH = "acad_caller"
    private const val G_MISSED = "acad_missed_group"
    private const val ID_INCOMING = 7790
    private const val ID_SUMMARY = 7799
    private const val ID_NOTE = 20001

    private fun ensure(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CH_MISSED) != null) return
        val inc = NotificationChannel(CH_INCOMING, "تماس ورودی (وقتی کارت روی صفحه مجاز نیست)", NotificationManager.IMPORTANCE_HIGH)
        inc.setSound(null, null)
        inc.enableVibration(false)
        val mis = NotificationChannel(CH_MISSED, "تماس‌های بی‌پاسخ", NotificationManager.IMPORTANCE_DEFAULT)
        mis.setSound(null, null)
        val notes = NotificationChannel(CH_NOTES, "یادداشت بعد از تماس", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(inc)
        nm.createNotificationChannel(mis)
        nm.createNotificationChannel(notes)
        try {
            nm.deleteNotificationChannel(OLD_CH)
        } catch (e: Throwable) {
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

    private fun actionIntent(c: Context, action: String, req: Int, key: String): PendingIntent {
        val i = Intent(c, AcademyNoteReceiver::class.java)
        i.action = action
        i.putExtra("key", key)
        return PendingIntent.getBroadcast(
            c, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun missedId(key: String): Int = 7800 + (key.hashCode() and 0xFFF)

    // Used only when the on-screen card is not allowed.
    fun incoming(c: Context, title: String, tag: String?, text: String, phone: String) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val b = NotificationCompat.Builder(c, CH_INCOMING)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle(title)
                .setContentText(if (text.isNotBlank()) text else (tag ?: ""))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(60000L)
                .setVisibility(1) // readable on the lock screen
            if (!tag.isNullOrBlank()) b.setSubText(tag)
            val pi = openIntent(c, phone, 1)
            if (pi != null) b.setContentIntent(pi)
            NotificationManagerCompat.from(c).notify(ID_INCOMING, b.build())
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTIF ERROR " + e.javaClass.simpleName)
        }
    }

    // "A call came but no card was shown" + the reason.
    fun cardMissing(c: Context, number: String, reason: String) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val who = if (number.isBlank()) "یک تماس" else "تماس از " + number
            val b = NotificationCompat.Builder(c, CH_MISSED)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("⚠️ $who کارت نگرفت")
                .setContentText(reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                .setAutoCancel(true)
            val pi = openIntent(c, null, 7777)
            if (pi != null) b.setContentIntent(pi)
            NotificationManagerCompat.from(c).notify(7777, b.build())
            AcadLog.add(c, "NOCARD " + number + " | " + reason)
        } catch (e: Throwable) {
        }
    }

    fun cancelIncoming(c: Context) {
        try {
            NotificationManagerCompat.from(c).cancel(ID_INCOMING)
        } catch (e: Throwable) {
        }
    }

    // Missed call: one notification per number (repeat calls update it) + one group summary.
    fun missed(c: Context, p: AcadMissed.Pending) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val dial = AcadMissed.dialNumber(p.key, p.raw)
            val pretty = AcadPhone.pretty(p.key, p.raw)
            val who = if (p.name.isNotBlank()) p.name else pretty
            val cnt = AcadMissed.countFor(c, p.key)
            val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(p.at))
            val id = missedId(p.key)
            val text = "تماس بی‌پاسخ · " + time + (if (cnt > 1) " · ×$cnt" else "")
            val b = NotificationCompat.Builder(c, CH_MISSED)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle(who)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setGroup(G_MISSED)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .addAction(0, "تماس مجدد", dialIntent(c, dial, id + 10000))
                .addAction(0, "انجام شد", actionIntent(c, AcademyNoteReceiver.ACTION_DONE, id + 20000, p.key))
                .addAction(0, "نادیده بگیر", actionIntent(c, AcademyNoteReceiver.ACTION_IGNORE, id + 30000, p.key))
            if (p.name.isNotBlank()) b.setSubText(pretty)
            val pi = openIntent(c, if (p.name.isNotBlank()) dial else null, id)
            if (pi != null) b.setContentIntent(pi)
            NotificationManagerCompat.from(c).notify(id, b.build())
            missedSummary(c)
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTIF ERROR " + e.javaClass.simpleName)
        }
    }

    // One collapsed card for all open missed calls ("3 تماس بی‌پاسخ").
    fun missedSummary(c: Context) {
        try {
            val res = AcadMissed.openLines(c, 6)
            val n = res.first
            val lines = res.second
            val mgr = NotificationManagerCompat.from(c)
            if (n <= 0) {
                mgr.cancel(ID_SUMMARY)
                return
            }
            if (!allowed(c)) return
            ensure(c)
            val style = NotificationCompat.InboxStyle()
            for (l in lines) style.addLine(l)
            style.setSummaryText("تماس بی‌پاسخ")
            val b = NotificationCompat.Builder(c, CH_MISSED)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("$n تماس بی‌پاسخ")
                .setContentText(lines.joinToString("، "))
                .setStyle(style)
                .setGroup(G_MISSED)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setAutoCancel(true)
            val pi = openIntent(c, null, ID_SUMMARY)
            if (pi != null) b.setContentIntent(pi)
            mgr.notify(ID_SUMMARY, b.build())
        } catch (e: Throwable) {
        }
    }

    // A missed call was handled (in the app or from the notification): remove its notification.
    fun missedHandled(c: Context, key: String) {
        try {
            if (key.isNotEmpty()) NotificationManagerCompat.from(c).cancel(missedId(key))
            missedSummary(c)
        } catch (e: Throwable) {
        }
    }

    // "Add a note for this call" with an inline reply box. Only one at a time (the newest call).
    fun noteReply(c: Context, o: JSONObject) {
        try {
            if (!allowed(c)) return
            ensure(c)
            val id = o.optLong("id")
            val name = o.optString("name")
            val who = if (name.isNotBlank()) name else AcadPhone.pretty(o.optString("key"), o.optString("key"))
            val ri = androidx.core.app.RemoteInput.Builder(AcademyNoteReceiver.KEY)
                .setLabel("یادداشت تماس")
                .build()
            val i = Intent(c, AcademyNoteReceiver::class.java)
            i.action = AcademyNoteReceiver.ACTION
            i.putExtra("id", id)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(c, ID_NOTE, i, flags)
            val action = NotificationCompat.Action.Builder(0, "ثبت یادداشت", pi)
                .addRemoteInput(ri)
                .build()
            val b = NotificationCompat.Builder(c, CH_NOTES)
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("یادداشت تماس با $who")
                .setContentText("برای ثبت یادداشت، دکمه را بزنید")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setTimeoutAfter(1800000L)
                .addAction(action)
            NotificationManagerCompat.from(c).notify(ID_NOTE, b.build())
            c.applicationContext.getSharedPreferences("acad_notif", Context.MODE_PRIVATE)
                .edit().putLong("noteCall", id).apply()
        } catch (e: Throwable) {
            AcadLog.add(c, "NOTE NOTIF ERROR " + e.javaClass.simpleName)
        }
    }

    // The note was written (here or inside the app): remove the prompt if it belongs to that call.
    fun cancelNote(c: Context, id: Long) {
        try {
            val p = c.applicationContext.getSharedPreferences("acad_notif", Context.MODE_PRIVATE)
            if (p.getLong("noteCall", -1L) == id) {
                NotificationManagerCompat.from(c).cancel(ID_NOTE)
                p.edit().remove("noteCall").apply()
            }
        } catch (e: Throwable) {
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
    private const val MAX = 1500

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
        val ignored = AcadSettings.ignored(app)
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
                if (ignored.contains(n.key)) continue
                val students = AcadStudents.find(app, n.key)
                val o = JSONObject()
                o.put("id", id)
                o.put("raw", raw)
                o.put("ofc", n.notes == "21")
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

    // Last [max] calls of this number from the system call log, as short readable lines (for the incoming-call card).
    fun previousLines(c: Context, key: String, max: Int): List<String> {
        val app = c.applicationContext
        val out = ArrayList<String>()
        if (key.length < 7 || !hasPerm(app)) return out
        try {
            val fmt: java.text.Format = try {
                android.icu.text.SimpleDateFormat("yyyy/MM/dd  HH:mm", android.icu.util.ULocale("fa_IR@calendar=persian"))
            } catch (e: Throwable) {
                SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.US)
            }
            app.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                CallLog.Calls.NUMBER + " LIKE ?", arrayOf("%" + key),
                CallLog.Calls.DATE + " DESC"
            )?.use { cur ->
                while (cur.moveToNext() && out.size < max) {
                    val dir = when (dirOf(cur.getInt(1))) {
                        "in" -> "📥 ورودی"
                        "out" -> "📤 خروجی"
                        "missed" -> "📵 بی‌پاسخ"
                        "rejected" -> "🚫 ردشده"
                        else -> "📞 تماس"
                    }
                    val dur = cur.getInt(3)
                    val d = if (dur > 0) " · " + (dur / 60) + ":" + String.format(Locale.US, "%02d", dur % 60) else ""
                    out.add(dir + d + "  —  " + fmt.format(Date(cur.getLong(2))))
                }
            }
        } catch (e: Throwable) {
            AcadLog.add(app, "PREV ERROR " + e.javaClass.simpleName)
        }
        return out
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
        if (ok) {
            prefs(c).edit().putString("list", arr.toString()).apply()
            AcadNotify.cancelNote(c, id)
        }
        return ok
    }
}

// Buttons of our notifications: inline note reply, "done" and "ignore" for missed calls.
class AcademyNoteReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.webtoapp.ACAD_CALL_NOTE"
        const val ACTION_DONE = "com.webtoapp.ACAD_MISSED_DONE"
        const val ACTION_IGNORE = "com.webtoapp.ACAD_MISSED_IGNORE"
        const val KEY = "acad_note_text"
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            val app = context.applicationContext
            when (intent.action) {
                ACTION -> {
                    val id = intent.getLongExtra("id", 0L)
                    val text = androidx.core.app.RemoteInput.getResultsFromIntent(intent)
                        ?.getCharSequence(KEY)?.toString() ?: ""
                    if (id != 0L && text.isNotBlank()) AcadHistory.setNote(app, id, text)
                    AcadNotify.cancelNote(app, id)
                }
                ACTION_DONE -> AcadMissed.doneByKey(app, intent.getStringExtra("key") ?: "")
                ACTION_IGNORE -> {
                    val key = intent.getStringExtra("key") ?: ""
                    AcadSettings.addIgnored(app, key)
                    AcadMissed.doneByKey(app, key)
                }
            }
        } catch (e: Throwable) {
        }
    }
}

// Diagnostics for the page (NativeBridge.callerIdStatus).
object AcadStatus {
    const val BUILD = "acad-2026-12-09.7"

    @Suppress("DEPRECATION")
    private fun receiverDeclared(app: Context, simpleName: String): Boolean = try {
        val pi = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_RECEIVERS)
        pi.receivers?.any { it.name.endsWith(simpleName) } == true
    } catch (e: Throwable) {
        false
    }

    // Permissions the installed APK never asked for (the export step dropped them). Short names.
    @Suppress("DEPRECATION")
    private fun missingDeclared(app: Context): JSONArray {
        val out = JSONArray()
        try {
            val pi = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            val have = (pi.requestedPermissions ?: emptyArray<String>()).toSet()
            val want = arrayOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.WRITE_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.SYSTEM_ALERT_WINDOW,
                Manifest.permission.POST_NOTIFICATIONS
            )
            for (perm in want) {
                if (perm == Manifest.permission.POST_NOTIFICATIONS && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) continue
                if (!have.contains(perm)) out.put(perm.substringAfterLast('.'))
            }
        } catch (e: Throwable) {
        }
        return out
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
        o.put("contactsWrite", has(Manifest.permission.WRITE_CONTACTS))
        o.put("autoContacts", AcadContactSync.enabled(app))
        o.put("autoReply", app.getSharedPreferences("acad_autoreply", Context.MODE_PRIVATE).getBoolean("on", false))
        o.put("autoContactsCount", AcadContactSync.count(app))
        o.put("notif", AcadNotify.allowed(app))
        o.put("battery", batteryOk(app))
        o.put("declaredMissing", missingDeclared(app))
        o.put("students", AcadStudents.count(app))
        o.put("missed", AcadMissed.openCount(app))
        o.put("history", AcadHistory.count(app))
        o.put("notePrompt", AcadHistory.promptOn(app))
        val rcv = AcadLog.tail(app, 300).split("\n").filter { it.contains("RCV ") || it.contains("IGNORED") }.take(5)
        val logText = AcadLog.tail(app, 10) +
            (if (rcv.isNotEmpty()) "\n——— آخرین تماس‌های ورودی ———\n" + rcv.joinToString("\n") else "")
        o.put("log", logText)
        return o.toString()
    }
}

// Optional automatic SMS to the caller after a missed call. Off by default. One SMS per number every 6 hours,
// only between 08:00 and 21:30, only to mobile numbers.
object AcadAutoReply {
    private const val DEF = "سلام {name} عزیز، تماس شما را دیدم. در اولین فرصت تماس می‌گیرم 🌷"

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("acad_autoreply", Context.MODE_PRIVATE)

    fun set(c: Context, on: Boolean, text: String) {
        prefs(c).edit().putBoolean("on", on).putString("text", if (text.isBlank()) DEF else text.trim()).apply()
    }

    fun json(c: Context): String {
        val o = JSONObject()
        o.put("on", prefs(c).getBoolean("on", false))
        o.put("text", prefs(c).getString("text", DEF))
        o.put("smsPerm", c.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED)
        return o.toString()
    }

    fun maybeSend(c: Context, key: String, name: String) {
        val app = c.applicationContext
        val p = prefs(app)
        if (!p.getBoolean("on", false)) return
        if (key.length != 10 || key[0] != '9') return
        if (app.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return
        val cal = java.util.Calendar.getInstance()
        val mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        if (mins < 8 * 60 || mins > 21 * 60 + 30) return
        val sent = try { JSONObject(p.getString("sent", "{}")) } catch (e: Throwable) { JSONObject() }
        val now = System.currentTimeMillis()
        if (now - sent.optLong(key, 0L) < 6 * 3600000L) return
        if (AcadSettings.isIgnored(app, key)) return
        val nm = if (name.isNotBlank()) name else ""
        val body = (p.getString("text", DEF) ?: DEF).replace("{name}", nm).replace("  ", " ").replace(" ،", "،").trim()
        val r = SmsSender.sendTagged(app, "0$key", body, "autoreply-$key-$now")
        sent.put(key, now)
        p.edit().putString("sent", sent.toString()).apply()
        AcadLog.add(app, "AUTOREPLY $key -> $r")
    }
}

// Raises a notification when a real call came in but no card was produced (and says why).
object AcadWatch {
    fun check(app: Context) {
        try {
            val p = app.getSharedPreferences("acad_ring", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val lastRing = p.getLong("lastRingAt", 0L)
            val noNum = p.getLong("noNumAt", 0L)
            val hasLog = app.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
            var number = ""
            var rowAt = 0L
            var rowId = 0L
            if (hasLog) {
                app.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                    CallLog.Calls.DATE + " > ? AND " + CallLog.Calls.TYPE + " IN (1,3,5)",
                    arrayOf((now - 150000L).toString()), CallLog.Calls.DATE + " DESC"
                )?.use { cur ->
                    if (cur.moveToFirst()) {
                        rowId = cur.getLong(0); number = cur.getString(1) ?: ""; rowAt = cur.getLong(2)
                    }
                }
                if (rowId == 0L) return
                if (lastRing >= rowAt - 15000L) return          // card flow ran for this call
                if (p.getLong("alertedId", 0L) == rowId) return
                p.edit().putLong("alertedId", rowId).apply()
                AcadNotify.cardMissing(app, number, "برنامه زنگ خوردنِ این تماس را دریافت نکرد (محدودیتِ باتری/اجرای پس‌زمینه، یا مجوز «وضعیت تلفن»).")
            } else {
                if (noNum < now - 150000L || lastRing >= noNum - 15000L) return
                if (p.getLong("alertedNoNum", 0L) == noNum) return
                p.edit().putLong("alertedNoNum", noNum).apply()
                AcadNotify.cardMissing(app, "", "شمارهٔ تماس‌گیرنده به برنامه نرسید؛ مجوز «خواندن لاگ تماس» را بدهید.")
            }
        } catch (e: Throwable) {
            AcadLog.add(app, "WATCH ERROR " + e.javaClass.simpleName)
        }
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
                    app.getSharedPreferences("acad_ring", Context.MODE_PRIVATE).edit()
                        .putLong("noNumAt", System.currentTimeMillis()).apply()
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
                app.getSharedPreferences("acad_post", Context.MODE_PRIVATE).edit()
                    .putLong("ans", System.currentTimeMillis()).apply()
                AcadNotify.cancelIncoming(app)
                AcadCard.keep()
            } else if (state == TelephonyManager.EXTRA_STATE_IDLE) {
                lastNumber = null
                AcadCard.hide()
                AcadNotify.cancelIncoming(app)
                try {
                    val pp = app.getSharedPreferences("acad_post", Context.MODE_PRIVATE)
                    val pAt = pp.getLong("at", 0L)
                    val pAns = pp.getLong("ans", 0L)
                    val pTitle = pp.getString("title", "") ?: ""
                    val pTag = pp.getString("tag", "") ?: ""
                    val pMob = pp.getString("mob", "") ?: ""
                    pp.edit().clear().apply()
                    val cardOn = app.getSharedPreferences("acad_settings", Context.MODE_PRIVATE)
                        .getBoolean("post_card", true)
                    val nowMs = System.currentTimeMillis()
                    if (cardOn && pAt > 0L && nowMs - pAt < 3600000L && pTitle.isNotBlank()) {
                        val answeredCall = pAns >= pAt
                        val sec = if (answeredCall) ((nowMs - pAns) / 1000L).toInt() else 0
                        val line = if (answeredCall) {
                            "✅ پایان تماس · مدت " + (sec / 60) + ":" + String.format(Locale.US, "%02d", sec % 60)
                        } else {
                            "📵 تماس بی‌پاسخ"
                        }
                        Thread {
                            try {
                                Thread.sleep(500L)
                                AcadCard.show(
                                    app, pTitle, if (pTag.isBlank()) null else pTag,
                                    listOf(AcadCard.Line(line, if (answeredCall) AcadCard.TEXT else AcadCard.AMBER)),
                                    if (answeredCall) AcadCard.GREEN else AcadCard.RED,
                                    pMob, 15000L, emptyList()
                                )
                            } catch (e: Throwable) {
                            }
                        }.start()
                    }
                } catch (e: Throwable) {
                }
                val missed = AcadMissed.finish(app)
                if (missed != null) {
                    AcadNotify.missed(app, missed)
                    try {
                        AcadAutoReply.maybeSend(app, missed.key, missed.name)
                    } catch (e: Throwable) {
                    }
                }
                // Direct and immediate Recents fix (JobScheduler is unreliable on Samsung).
                val pendingIdle = goAsync()
                Thread {
                    try {
                        try {
                            Thread.sleep(1500L)
                            AcadWatch.check(app)
                        } catch (e: Throwable) {
                        }
                        for (w in longArrayOf(1000L, 2000L, 3000L)) {
                            Thread.sleep(w)
                            val r = AcadFixer.fix(app)
                            AcadLog.add(app, "IDLE fix: $r")
                            val fresh = AcadHistory.sync(app)
                            for (o in fresh) {
                                val endAt = o.optLong("at") + o.optInt("dur") * 1000L
                                val recent = System.currentTimeMillis() - endAt < 300000L
                                if (AcadHistory.promptOn(app) && recent && o.optInt("dur") >= 20 &&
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
        isStudent: Boolean = false,
        extra: List<Pair<String, String>> = emptyList()
    ): String {
        val acts = if (mobile.startsWith("09")) {
            if (isStudent) {
                extra + listOf("📝 یادداشت" to "note", "⏰ بعداً" to "later", "🔗 پنل" to "panel", "💳 کارت/شبا" to "acct")
            } else {
                listOf("📝 یادداشت" to "note", "⏰ بعداً" to "later", "🎯 سرنخ" to "lead", "📝 ثبت‌نام" to "reg", "💳 کارت/شبا" to "acct")
            }
        } else {
            emptyList()
        }
        val r = AcadCard.show(app, title, tag, lines, stripe, mobile, 3 * 3600000L, acts)
        if (r == "LOCKED") {
            // Accessibility service is off: the card waits under the lock screen, so also notify.
            AcadNotify.incoming(app, title, tag, lines.joinToString("\n") { it.text }, mobile)
        }
        if (r == "NOPERM" || r.startsWith("ERROR")) {
            AcadNotify.incoming(app, title, tag, lines.joinToString("\n") { it.text }, mobile)
            return if (r == "NOPERM") "NOTIF" else "NOTIF(" + r + ")"
        }
        return r
    }

    private fun handleIncoming(app: Context, raw: String): String {
        app.getSharedPreferences("acad_ring", Context.MODE_PRIVATE).edit()
            .putLong("lastRingAt", System.currentTimeMillis()).apply()
        val n = AcadPhone.normalize(raw)
        if (AcadSettings.isIgnored(app, n.key)) {
            AcadLog.add(app, "IGNORED " + n.key)
            return "IGNORED"
        }
        val m = AcadContacts.match(app, n)

        val has21 = n.notes == "21"
        val label = if (has21) "تماس دفتر آموزشگاه" else "خط شخصی"
        val prev = AcadHistory.previousLines(app, n.key, 3)
        fun withPrev(l: List<AcadCard.Line>): List<AcadCard.Line> {
            if (prev.isEmpty()) return l
            val all = ArrayList<AcadCard.Line>(l)
            all.add(AcadCard.Line("🕘 تماس‌های قبلی", AcadCard.MUTED))
            for (t in prev) all.add(AcadCard.Line(t, AcadCard.MUTED))
            return all
        }
        val mobile = if (n.kind == "MOBILE") "0" + n.key else raw

        var overlay = "-"
        var shownName: String? = null
        val students = AcadStudents.find(app, n.key)

        if (students.isNotEmpty()) {
            val title = students.joinToString(" / ") { it.name } + (if (students.all { it.exp }) " (سابق)" else "")
            val lines = ArrayList<AcadCard.Line>()
            var stripe = AcadCard.GRAY
            val inactiveAll = students.all { it.exp }
            val extra = ArrayList<Pair<String, String>>()
            if (students.size == 1) {
                val s = students[0]
                if (s.exp || s.left in 0..2) extra.add("🔁 تمدید" to "renew")
                if (s.owed > 0) extra.add("💳 ثبت پرداخت" to "pay")
                val ina = AcadStudents.inactiveText(s)
                if (ina != null) lines.add(AcadCard.Line("⛔ شاگرد سابق — غیرفعال ($ina)", AcadCard.AMBER))
                val tn = s.teacher.trim()
                val teachText = if (tn.isEmpty()) "" else if (tn.startsWith("استاد")) tn else "استاد $tn"
                val a = listOf(s.instrument, teachText).filter { it.isNotBlank() }.joinToString(" · ")
                if (a.isNotEmpty()) lines.add(AcadCard.Line(a, AcadCard.TEXT))
                if (s.status.isNotBlank()) lines.add(AcadCard.Line(s.status, AcadCard.MUTED))
                if (s.left >= 0) {
                    lines.add(
                        AcadCard.Line("مانده " + s.left + " جلسه", if (s.left <= 2) AcadCard.AMBER else AcadCard.TEXT)
                    )
                }
                if (s.owed > 0) {
                    lines.add(AcadCard.Line("بدهی " + String.format(Locale.US, "%,d", s.owed), AcadCard.RED))
                }
                if (s.end.isNotBlank()) lines.add(AcadCard.Line("پایان ترم: " + s.end, AcadCard.MUTED))
                stripe = if (ina != null) AcadCard.GRAY else if (s.owed > 0) AcadCard.RED else if (s.left in 0..2) AcadCard.AMBER else AcadCard.GREEN
            } else {
                lines.add(AcadCard.Line("چند هنرجو با این شماره", AcadCard.TEXT))
            }
            overlay = deliver(app, title, label, withPrev(lines), stripe, mobile, true, extra)
            shownName = title
        } else if (m.status == "FOUND" && m.name != null) {
            shownName = m.name
            overlay = deliver(app, m.name, label, withPrev(emptyList()), AcadCard.GRAY, mobile)
        } else if (m.status == "AMBIGUOUS" && has21) {
            overlay = deliver(
                app, "چند مخاطب مشابه", label,
                withPrev(listOf(AcadCard.Line(m.detail, AcadCard.TEXT))), AcadCard.GRAY, mobile
            )
        } else if ((m.status == "NONE" || m.status == "ERROR") && has21 && n.kind == "MOBILE") {
            overlay = deliver(
                app, "شماره‌ی جدید؟", label,
                withPrev(listOf(AcadCard.Line(AcadPhone.pretty(n.key, raw), AcadCard.TEXT))), AcadCard.BLUE, mobile
            )
        }

        // Every other call (unknown number, personal line, landline...) also gets a card.
        if (overlay == "-") {
            overlay = deliver(
                app, if (has21) "تماس از خط آموزشگاه" else "تماس شخصی", label,
                withPrev(listOf(AcadCard.Line(AcadPhone.pretty(n.key, raw), AcadCard.TEXT))),
                if (has21) AcadCard.BLUE else AcadCard.GRAY, mobile
            )
        }

        AcadMissed.ring(app, raw, n.key, shownName ?: "")
        app.getSharedPreferences("acad_post", Context.MODE_PRIVATE).edit().clear()
            .putLong("at", System.currentTimeMillis())
            .putString("title", (if (has21) "\uD83C\uDFEB " else "\uD83D\uDC64 ") + (shownName ?: AcadPhone.pretty(n.key, raw)))
            .putString("tag", label)
            .putString("mob", mobile)
            .apply()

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
        return overlay
    }

    // Same path as a real ringing call, used by the in-app test. Nothing stays pending afterwards.
    fun simulate(context: Context, raw: String): String {
        val app = context.applicationContext
        AcadLog.add(app, "SIMULATE " + raw)
        val r = handleIncoming(app, raw)
        app.getSharedPreferences("acad_post", Context.MODE_PRIVATE).edit().clear().apply()
        AcadMissed.answered(app)
        AcadCard.hideIn(8000L)
        return r
    }
}
