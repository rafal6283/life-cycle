package pl.rafal.lifecycle.domain

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.rafal.lifecycle.LifeApp
import pl.rafal.lifecycle.data.Kind
import pl.rafal.lifecycle.data.Source
import pl.rafal.lifecycle.tracking.Notifications
import pl.rafal.lifecycle.tracking.Steps
import pl.rafal.lifecycle.util.Fmt
import pl.rafal.lifecycle.util.Prefs
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/** Wiersz podsumowania: etykieta, wartość, zmiana względem poprzedniego okresu (+ czy to dobrze). */
data class SumRow(val label: String, val value: String, val delta: String? = null, val good: Boolean? = null, val icon: String? = null, val color: Int? = null)

data class SumSection(val title: String, val icon: String, val color: Long, val rows: List<SumRow>, val notes: List<String> = emptyList())

data class PeriodSummary(val period: Period, val headline: String, val sections: List<SumSection>) {
    fun asText(): String = buildString {
        append("Doba — ").append(period.label()).append("\n").append(headline).append("\n")
        sections.forEach { s ->
            append("\n").append(s.title.uppercase(Fmt.PL)).append("\n")
            s.rows.forEach { r ->
                append("• ").append(r.label).append(": ").append(r.value)
                r.delta?.let { append(" (").append(it).append(")") }
                append("\n")
            }
            s.notes.forEach { append("– ").append(it).append("\n") }
        }
    }
}

object Summaries {
    private val dayNames = listOf("poniedziałek", "wtorek", "środa", "czwartek", "piątek", "sobota", "niedziela")

    private fun dMs(cur: Long, prev: Long?): String? {
        if (prev == null || prev <= 0) return null
        val d = cur - prev
        if (abs(d) < 60_000L) return "bez zmian"
        return (if (d > 0) "+" else "−") + Fmt.durationShort(abs(d))
    }

    private fun dNum(cur: Double, prev: Double?, decimals: Int, unit: String = ""): String? {
        if (prev == null || prev == 0.0) return null
        val d = cur - prev
        if (abs(d) < Math.pow(10.0, -decimals.toDouble()) / 2) return "bez zmian"
        return (if (d > 0) "+" else "−") + String.format(Fmt.PL, "%.${decimals}f", abs(d)) + unit
    }

    suspend fun build(ctx: Context, p: Period): PeriodSummary = withContext(Dispatchers.Default) {
        val app = ctx.applicationContext as LifeApp
        val db = app.db
        val now = System.currentTimeMillis()
        val prev = p.prev()
        val from = Fmt.dayStart(prev.start)
        val to = Fmt.dayStart(p.end)
        val curFrom = Fmt.dayStart(p.start)
        val entries = app.repo.getRange(from, to)
        val cats = db.categories().getAll().associateBy { it.id }
        val places = db.places().getAll().associateBy { it.id }
        val stats = Stats.compute(entries, p, now)
        val sections = mutableListOf<SumSection>()
        val catOf = { kind: String -> cats.values.firstOrNull { it.kind == kind } }

        // --- Czas
        val days = stats.days
        val top = stats.totals.toList().filter { cats[it.first]?.kind != Kind.UNKNOWN }.sortedByDescending { it.second }.take(6)
        if (top.isNotEmpty()) {
            val tracked = stats.totals.values.sum()
            sections += SumSection(
                "Czas · średnio dziennie", "donut", 0xFF007AFF,
                listOf(SumRow("Śledzono", Fmt.durationShort(tracked / days), null, null)) + top.map { (id, v) ->
                    val c = cats[id]
                    SumRow(c?.name ?: "—", Fmt.durationShort(v / days), dMs(v / days, (stats.prevTotals[id] ?: 0L) / stats.prevDays), null, c?.icon, c?.color)
                },
                listOf("Dni z danymi: $days"),
            )
        }

        // --- Sen
        val sleep = catOf(Kind.SLEEP)
        if (sleep != null) {
            val nights = Trends.nights(entries, sleep.id, p.start, p.end, now)
            val prevNights = Trends.nights(entries, sleep.id, prev.start, prev.end, now)
            if (nights.isNotEmpty()) {
                val avg = nights.sumOf { it.end - it.start } / nights.size
                val prevAvg = if (prevNights.isEmpty()) null else prevNights.sumOf { it.end - it.start } / prevNights.size
                fun clock(list: List<Long>, shift: Boolean): String {
                    val m = list.map {
                        val t = java.time.Instant.ofEpochMilli(it).atZone(Fmt.zone).toLocalTime()
                        val mm = t.hour * 60 + t.minute
                        if (shift && mm < 12 * 60) mm + 1440 else mm
                    }.average().toInt() % 1440
                    return "%02d:%02d".format(m / 60, m % 60)
                }
                val longest = nights.maxBy { it.end - it.start }
                val shortest = nights.minBy { it.end - it.start }
                val f = DateTimeFormatter.ofPattern("d MMM", Fmt.PL)
                sections += SumSection(
                    "Sen", "moon", sleep.color.toLong() and 0xFFFFFFFFL,
                    listOf(
                        SumRow("Średnio", Fmt.durationShort(avg), dMs(avg, prevAvg), prevAvg?.let { avg >= it }),
                        SumRow("Zasypianie", clock(nights.map { it.start }, true)),
                        SumRow("Pobudka", clock(nights.map { it.end }, false)),
                        SumRow("Najdłużej", "${Fmt.durationShort(longest.end - longest.start)} · ${longest.day.format(f)}"),
                        SumRow("Najkrócej", "${Fmt.durationShort(shortest.end - shortest.start)} · ${shortest.day.format(f)}"),
                    ),
                )
            }
        }

        // --- Ruch
        val stepDays = Steps.perDay(db.steps().getRange(from, to))
        val curSteps = stepDays.filterKeys { it >= p.start && it < p.end }
        val prevSteps = stepDays.filterKeys { it >= prev.start && it < prev.end }
        val moveRows = mutableListOf<SumRow>()
        if (curSteps.isNotEmpty()) {
            val avg = curSteps.values.sum() / curSteps.size
            val prevAvg = if (prevSteps.isEmpty()) null else prevSteps.values.sum() / prevSteps.size
            val goal = Prefs(ctx).stepGoal
            val best = curSteps.maxBy { it.value }
            moveRows += SumRow("Kroki dziennie", Fmt.steps(avg), prevAvg?.let { dNum(avg.toDouble(), it.toDouble(), 0) }, prevAvg?.let { avg >= it }, "walk")
            moveRows += SumRow("Kroki razem", Fmt.steps(curSteps.values.sum()))
            moveRows += SumRow("Najwięcej", "${Fmt.steps(best.value)} · ${Fmt.dayTitle(best.key).lowercase()}")
            if (goal > 0) moveRows += SumRow("Dni z celem ${Fmt.steps(goal.toLong())}", "${curSteps.count { it.value >= goal }} z ${curSteps.size}")
        }
        val activeKinds = setOf(Kind.WALK, Kind.RUN, Kind.BIKE, Kind.WORKOUT)
        val active = stats.totals.filterKeys { cats[it]?.kind in activeKinds }.values.sum()
        val prevActive = stats.prevTotals.filterKeys { cats[it]?.kind in activeKinds }.values.sum()
        if (active > 0) moveRows += SumRow("Ruch dziennie", Fmt.durationShort(active / days), dMs(active / days, prevActive / stats.prevDays), active / days >= prevActive / stats.prevDays, "run")
        val workouts = entries.filter { it.source == Source.WORKOUT_HC && it.startAt >= curFrom }
        if (workouts.isNotEmpty()) {
            moveRows += SumRow("Treningi", "${workouts.size} · ${Fmt.durationShort(workouts.sumOf { (it.endAt ?: now) - it.startAt })}", null, null, "gym")
        }
        val dist = entries.filter { it.startAt >= curFrom }.mapNotNull { it.distanceM }.sum()
        if (dist > 0) moveRows += SumRow("Przebyty dystans", Fmt.distance(dist), null, null, "car")
        if (moveRows.isNotEmpty()) sections += SumSection("Ruch", "run", 0xFF34C759, moveRows)

        // --- Miejsca i dojazdy
        val stays = entries.filter { it.source == Source.AUTO_STAY && it.startAt >= curFrom && it.placeId != null }
        if (stays.isNotEmpty()) {
            val home = catOf(Kind.HOME)?.id
            val byPlace = stays.groupBy { it.placeId!! }.mapValues { (_, l) -> l.sumOf { (minOf(it.endAt ?: now, to)) - it.startAt } }
            val topPlaces = byPlace.filterKeys { places[it]?.categoryId != home }.toList().sortedByDescending { it.second }.take(3)
            val rows = mutableListOf(SumRow("Odwiedzone miejsca", "${byPlace.size}"))
            topPlaces.forEach { (id, ms) ->
                val pl = places[id]
                val c = pl?.let { cats[it.categoryId] }
                rows += SumRow(pl?.name ?: "—", Fmt.durationShort(ms), null, null, c?.icon, c?.color)
            }
            val newPlaces = places.values.count { it.createdAt >= curFrom }
            if (newPlaces > 0) rows += SumRow("Nowe miejsca", "$newPlaces")
            Commutes.stats(entries.filter { it.startAt >= curFrom }, cats)?.let { c ->
                c.toWorkAvg?.let { rows += SumRow("Dojazd do pracy", "${Fmt.durationShort(it)} · ${c.toWorkN}×", null, null, "commute") }
                c.toHomeAvg?.let { rows += SumRow("Powrót do domu", "${Fmt.durationShort(it)} · ${c.toHomeN}×", null, null, "commute") }
            }
            sections += SumSection("Miejsca", "place", 0xFFFF9F0A, rows)
        }

        // --- Zdrowie
        val samples = db.health().getRange(from, to)
        val trends = HealthTrends.metricTrends(samples, p)
        if (trends.isNotEmpty()) {
            sections += SumSection(
                "Zdrowie", "heart", 0xFFFF3B30,
                trends.map { t ->
                    val m = t.m
                    val sum = m.agg == DayAgg.SUM
                    val value = if (m == Metric.BP) "${m.format(t.avg)}/${m.format(t.v2 ?: 0.0)} ${m.unit}"
                    else m.format(t.avg) + (if (m.unit.isNotEmpty()) " ${m.unit}" else "") + if (sum) " / dzień" else ""
                    val hb = HealthTrends.higherIsBetter(m)
                    val good = if (hb == null || t.prevAvg == null) null else (t.avg >= t.prevAvg) == hb
                    SumRow(m.label, value, dNum(t.avg, t.prevAvg, m.decimals), good, m.icon, m.color.toInt())
                },
            )
        }

        // --- Z innych aplikacji
        val ext = ExtVisibility.filter(db.ext().all().filter { it.start in from until to })
        val extRows = mutableListOf<SumRow>()
        ext.map { it.source to it.label }.distinct().forEach { (src, label) ->
            val counts = ExchangeImport.dailyCounts(ext, src, label)
            val cur = counts.filterKeys { it >= p.start && it < p.end }
            val pr = counts.filterKeys { it >= prev.start && it < prev.end }
            if (cur.isEmpty()) return@forEach
            val name = when (src) {
                ExchangeImport.SRC_NIGHT -> "FF w nocy"
                ExchangeImport.SRC_ECG -> "Epizody AF"
                ExchangeImport.SRC_RHYTHM -> "Nieregularny rytm w nocy"
                else -> "Licznik $label"
            }
            val avg = cur.values.sum().toDouble() / cur.size
            val pAvg = if (pr.isEmpty()) null else pr.values.sum().toDouble() / pr.size
            extRows += SumRow(name, "${cur.values.sum()} · śr. ${String.format(Fmt.PL, "%.1f", avg)} / ${if (src == ExchangeImport.SRC_NIGHT || src == ExchangeImport.SRC_RHYTHM) "noc" else "dzień"}", dNum(avg, pAvg, 1), null)
        }
        if (extRows.isNotEmpty()) sections += SumSection("Z innych aplikacji", "air", 0xFF8E44AD, extRows)

        // --- Praca w terenie
        if (Prefs(ctx).fieldWork || cats.values.any { it.kind == Kind.FIELD && stats.totals.containsKey(it.id) }) {
            val fieldCat = cats.values.firstOrNull { it.kind == Kind.FIELD }
            if (fieldCat != null && (stats.totals[fieldCat.id] ?: 0L) > 0) {
                val rows = mutableListOf<SumRow>()
                var visits = 0
                var kmSum = 0.0
                var workDays = 0
                var span = 0L
                var d = p.start
                val today = LocalDate.now()
                while (d < p.end && d <= today) {
                    val r = FieldWork.report(ctx, d)
                    if (r.visits.isNotEmpty()) {
                        workDays++
                        visits += r.visits.size
                        kmSum += r.km
                        span += r.spanMs
                    }
                    d = d.plusDays(1)
                }
                rows += SumRow("Wizyty u klientów", "$visits w $workDays dni", null, null, "handyman", fieldCat.color)
                rows += SumRow("Czas u klientów", Fmt.durationShort(stats.totals[fieldCat.id] ?: 0L))
                if (workDays > 0) rows += SumRow("Dzień pracy średnio", Fmt.durationShort(span / workDays))
                rows += SumRow("Kilometry służbowe", String.format(Fmt.PL, "%.1f km", kmSum), null, null, "car")
                sections += SumSection("Praca w terenie", "handyman", 0xFF0A84FF, rows)
            }
        }

        // --- Szkoła / przedszkole
        run {
            val (runs, _) = SchoolRuns.detect(entries, cats)
            val cur = runs.filter { it.start >= curFrom }
            if (cur.isNotEmpty()) {
                val schoolCat = cats.values.firstOrNull { it.kind == Kind.SCHOOL }
                val rows = mutableListOf(
                    SumRow("Zawiezienia", "${cur.count { it.dropOff }}", null, null, schoolCat?.icon, schoolCat?.color),
                    SumRow("Odbiory", "${cur.count { !it.dropOff }}"),
                    SumRow("Czas razem", Fmt.durationShort(cur.sumOf { it.end - it.start })),
                    SumRow("Średnio kurs", Fmt.durationShort(cur.sumOf { it.end - it.start } / cur.size)),
                )
                cur.mapNotNull { it.distanceM }.takeIf { it.isNotEmpty() }?.let {
                    rows += SumRow("Kilometry", String.format(Fmt.PL, "%.1f km", it.sum() / 1000))
                }
                sections += SumSection("Szkoła / przedszkole", schoolCat?.icon ?: "school", 0xFFFFB300, rows)
            }
        }

        // --- Telefon (czas przed ekranem)
        val screens = db.screen().range(prev.start.toEpochDay(), p.end.toEpochDay())
        val sCur = screens.filter { it.day >= p.start.toEpochDay() }
        if (sCur.isNotEmpty()) {
            val sPrev = screens.filter { it.day < p.start.toEpochDay() }
            val avg = sCur.sumOf { it.screenMs } / sCur.size
            val pAvg = if (sPrev.isEmpty()) null else sPrev.sumOf { it.screenMs } / sPrev.size
            val rows = mutableListOf(
                SumRow("Dziennie", Fmt.durationShort(avg), dMs(avg, pAvg), pAvg?.let { avg <= it }, "phone_android", 0xFF5856D6.toInt()),
                SumRow("Odblokowania dziennie", "${sCur.sumOf { it.unlocks } / sCur.size}"),
                SumRow("Powiadomienia dziennie", "${sCur.sumOf { it.notifs } / sCur.size}"),
            )
            val longest = sCur.maxBy { it.screenMs }
            rows += SumRow("Najwięcej", "${Fmt.durationShort(longest.screenMs)} · ${Fmt.dayTitle(LocalDate.ofEpochDay(longest.day)).lowercase()}")
            sCur.flatMap { it.appList() }.groupBy { it.first }.mapValues { (_, l) -> l.sumOf { it.second } }
                .toList().sortedByDescending { it.second }.take(3).forEach { (pkg, ms) ->
                    rows += SumRow(pl.rafal.lifecycle.tracking.ScreenTime.appLabel(ctx, pkg), Fmt.durationShort(ms / sCur.size) + " / dzień")
                }
            sections += SumSection("Telefon", "phone_android", 0xFF5856D6, rows)
        }

        // --- Z moich aplikacji (Rytm Snu, Polar EKG, Dziennik talerza, Forma, Teczka, Portfel)
        run {
            val f = AppFactors.load(ctx)
            fun daysIn(src: String, a: LocalDate, b: LocalDate) =
                f[src].orEmpty().filterKeys { !it.isBefore(a) && it.isBefore(b) }.values
            fun avg(src: String, key: String, a: LocalDate, b: LocalDate): Double? =
                daysIn(src, a, b).mapNotNull { it[key] }.takeIf { it.isNotEmpty() }?.average()
            val rows = mutableListOf<SumRow>()
            avg("rytm-snu", "sleep_min", p.start, p.end)?.let { cur ->
                val pr = avg("rytm-snu", "sleep_min", prev.start, prev.end)
                rows += SumRow("Sen (Rytm Snu)", Fmt.durationShort((cur * 60_000).toLong()) + " / noc",
                    pr?.let { dMs((cur * 60_000).toLong(), (it * 60_000).toLong()) }, pr?.let { cur >= it }, "bed", 0xFF5E5CE6.toInt())
            }
            avg("rytm-snu", "score", p.start, p.end)?.let { cur ->
                val pr = avg("rytm-snu", "score", prev.start, prev.end)
                rows += SumRow("Ocena snu", "${cur.toInt()}", dNum(cur, pr, 0), pr?.let { cur >= it })
            }
            avg("rytm-snu", "apnea_idx", p.start, p.end)?.takeIf { it >= 1 }?.let { cur ->
                rows += SumRow("Przerwy w oddechu", String.format(Fmt.PL, "%.1f / h", cur), dNum(cur, avg("rytm-snu", "apnea_idx", prev.start, prev.end), 1), null)
            }
            // napady AF z Polar EKG (zdarzenia w bazie Doby)
            val af = ext.filter { it.source == ExchangeImport.SRC_ECG && it.type == "af" }
            val afCur = af.filter { it.start >= curFrom && it.start < to }
            val afPrev = af.filter { it.start < curFrom }
            // nieregularny rytm z opaski w nocy (Rytm Snu)
            val rh = ext.filter { it.source == ExchangeImport.SRC_RHYTHM && it.type == "af" }
            if (rh.isNotEmpty() && ExtVisibility.visible(ExchangeImport.SRC_RHYTHM, "")) {
                val cur = rh.filter { it.start >= curFrom && it.start < to }
                val prv = rh.filter { it.start < curFrom }
                val min = cur.sumOf { ((it.end ?: it.start) - it.start) / 60_000L }
                rows += SumRow("Nieregularny rytm w nocy (Rytm Snu)", if (cur.isEmpty()) "brak" else "${cur.size} · ${Fmt.durationShort(min * 60_000)}",
                    if (prv.isEmpty() && cur.isEmpty()) null else "${prv.size} tydzień wcześniej".takeIf { p.type == PeriodType.WEEK },
                    cur.size <= prv.size, "heart", 0xFFFF6482.toInt())
            }
            if (af.isNotEmpty()) {
                val min = afCur.sumOf { ((it.end ?: it.start) - it.start) / 60_000L }
                rows += SumRow("Napady AF (Polar EKG)", if (afCur.isEmpty()) "brak" else "${afCur.size} · ${Fmt.durationShort(min * 60_000)}",
                    if (afPrev.isEmpty() && afCur.isEmpty()) null else "${afPrev.size} tydzień wcześniej".takeIf { p.type == PeriodType.WEEK },
                    afCur.size <= afPrev.size, "heart", 0xFFFF2D55.toInt())
            }
            // ostrzeżenia o rytmie serca w treningach (Forma)
            val fr = ext.filter { it.source == ExchangeImport.SRC_FORMA_RHYTHM && it.type == "af" && it.start >= curFrom && it.start < to }
            if (fr.isNotEmpty()) {
                rows += SumRow("Ostrzeżenia rytmu w treningu (Forma)", "${fr.size}", null, false, "heart", 0xFFFF9500.toInt())
            }
            avg("polar-ekg", "hrv", p.start, p.end)?.let { cur ->
                val pr = avg("polar-ekg", "hrv", prev.start, prev.end)
                rows += SumRow("HRV rano", "${cur.toInt()} ms", dNum(cur, pr, 0, " ms"), pr?.let { cur >= it })
            }
            val meals = daysIn("dziennik-talerza", p.start, p.end)
            if (meals.isNotEmpty()) {
                val kcal = meals.mapNotNull { it["kcal"] }.average()
                val alc = meals.count { (it["alcohol"] ?: 0.0) > 0 }
                rows += SumRow("Kalorie (Dziennik talerza)", "${kcal.toInt()} kcal / dzień" + if (alc > 0) " · alkohol $alc ${if (alc == 1) "dzień" else "dni"}" else "",
                    dNum(kcal, avg("dziennik-talerza", "kcal", prev.start, prev.end), 0, " kcal"), null, "food", 0xFFFF6B22.toInt())
            }
            val train = daysIn("forma", p.start, p.end).filter { (it["train_min"] ?: 0.0) > 0 }
            if (train.isNotEmpty()) {
                val min = train.sumOf { it["train_min"] ?: 0.0 }
                val prevMin = daysIn("forma", prev.start, prev.end).sumOf { it["train_min"] ?: 0.0 }
                rows += SumRow("Treningi (Forma)", "${train.size} ${if (train.size == 1) "dzień" else "dni"} · ${Fmt.durationShort((min * 60_000).toLong())}",
                    dMs((min * 60_000).toLong(), (prevMin * 60_000).toLong()), min >= prevMin)
            }
            val meds = daysIn("teczka", p.start, p.end)
            if (meds.isNotEmpty()) {
                val doses = meds.sumOf { it["doses"] ?: 0.0 }
                val taken = meds.sumOf { it["taken"] ?: 0.0 }
                if (doses > 0) rows += SumRow("Leki (Teczka)", "${(taken * 100 / doses).toInt()}% dawek", "pominięte ${(doses - taken).toInt()}".takeIf { doses > taken }, taken >= doses * 0.95)
            }
            val pf = f["portfel"].orEmpty()
            val vNow = pf.filterKeys { it.isBefore(p.end) }.maxByOrNull { it.key }?.value?.get("value")
            val vBefore = pf.filterKeys { it.isBefore(p.start) }.maxByOrNull { it.key }?.value?.get("value")
            if (vNow != null && vBefore != null) {
                val d = vNow - vBefore
                rows += SumRow("Portfel", String.format(Fmt.PL, "%,.0f zł", vNow), (if (d >= 0) "+" else "−") + String.format(Fmt.PL, "%,.0f zł", kotlin.math.abs(d)), d >= 0)
            }
            if (rows.isNotEmpty()) sections += SumSection("Z moich aplikacji", "heart", 0xFFFF2D55, rows)
        }

        // --- Zależności
        val farts = ExchangeImport.dailyCounts(ext, ExchangeImport.SRC_NIGHT, "")
        val insights = if (p.type == PeriodType.WEEK) emptyList() else HealthTrends.correlations(
            entries, cats, stepDays, samples, farts, p.start, p.end, now,
        )
        if (insights.isNotEmpty()) sections += SumSection("Zależności", "bulb", 0xFFFFCC00, emptyList(), insights)

        // --- Nagłówek
        val headline = buildString {
            val work = catOf(Kind.WORK)?.let { stats.totals[it.id] } ?: 0L
            if (work > 0) append("Praca: ${Fmt.durationShort(work)}. ")
            if (curSteps.isNotEmpty()) append("Kroki: ${Fmt.steps(curSteps.values.sum())}. ")
            val w = catOf(Kind.WORK)
            if (w != null && p.type == PeriodType.WEEK) {
                val best = stats.buckets.withIndex().maxByOrNull { it.value[w.id] ?: 0L }
                if (best != null && (best.value[w.id] ?: 0L) > 0) append("Najdłuższy dzień pracy: ${dayNames[best.index]}.")
            }
        }.trim().ifEmpty { "Za mało danych w tym okresie." }
        PeriodSummary(p, headline, sections)
    }

    /** Powiadomienia: tydzień (niedziela 19:00), miesiąc i rok (pierwszego dnia kolejnego, od 9:00). */
    suspend fun maybeNotify(ctx: Context) {
        val prefs = Prefs(ctx)
        val now = LocalDateTime.now()
        val sp = ctx.getSharedPreferences("summaries", Context.MODE_PRIVATE)
        suspend fun send(key: String, p: Period, title: String, id: Int) {
            if (sp.getLong(key, -1L) == p.start.toEpochDay()) return
            val s = build(ctx, p)
            if (s.sections.isEmpty()) return
            sp.edit().putLong(key, p.start.toEpochDay()).apply()
            Notifications.simple(
                ctx, id, Notifications.CH_SUMMARY, title, s.headline,
                "summary:${p.type.name}:${p.start.toEpochDay()}",
            )
        }
        if (prefs.weeklySummary && now.dayOfWeek == DayOfWeek.SUNDAY && now.hour >= 19) {
            send("week", Period.current(PeriodType.WEEK), "Twój tydzień w Dobie", 4000)
        }
        if (prefs.monthlySummary && now.hour >= 9) {
            val last = Period.current(PeriodType.MONTH).prev()
            if (now.toLocalDate() < last.end.plusDays(7)) send("month", last, "Podsumowanie: ${last.label()}", 4001)
        }
        if (prefs.yearlySummary && now.hour >= 9) {
            val last = Period.current(PeriodType.YEAR).prev()
            if (now.toLocalDate() < last.end.plusDays(14)) send("year", last, "Twój rok ${last.label()} w Dobie", 4002)
        }
    }

    fun parseKey(key: String): Period? = try {
        val parts = key.split(":")
        Period(PeriodType.valueOf(parts[1]), LocalDate.ofEpochDay(parts[2].toLong()))
    } catch (e: Exception) {
        null
    }
}
