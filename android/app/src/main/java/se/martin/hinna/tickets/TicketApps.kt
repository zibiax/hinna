package se.martin.hinna.tickets

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Where to buy a ticket: the regional operator's app (if installed) or its ticket web page.
 * [ticketLink] opens the app's ticket section where the app has such a link: SL registers
 * sl://ticket, Västtrafik vttogo://s. UL's ulapp://buyticket is only a payment-return address,
 * so UL opens at start.
 */
data class TicketSeller(val name: String, val packageName: String?, val webUrl: String, val ticketLink: String? = null) {
    fun isInstalled(ctx: Context) = packageName != null &&
        ctx.packageManager.getLaunchIntentForPackage(packageName) != null

    fun open(ctx: Context) {
        val tries = buildList {
            if (packageName != null && ticketLink != null) add(
                Intent(Intent.ACTION_VIEW, Uri.parse(ticketLink)).setPackage(packageName).addCategory(Intent.CATEGORY_BROWSABLE)
            )
            packageName?.let { ctx.packageManager.getLaunchIntentForPackage(it) }?.let { add(it) }
            add(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
        }
        for (i in tries) {
            if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
    }
}

private data class Region(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double, val seller: TicketSeller) {
    fun contains(lat: Double, lon: Double) = lat in minLat..maxLat && lon in minLon..maxLon
}

private val SL = TicketSeller("SL", "com.sl.SLBiljetter", "https://sl.se/biljetter", ticketLink = "sl://ticket")
private val UL = TicketSeller("UL", "se.ul.app", "https://www.ul.se/biljetter-och-priser/")
// "Västtrafik To Go". vttogo://s opens its ticket purchase screen (zone + price); found in the app
// itself, not documented by Västtrafik. (vttogo://q is trip search.)
private val VASTTRAFIK = TicketSeller("Västtrafik", "com.vaesttrafik.vaesttrafik",
    "https://www.vasttrafik.se/resa-med-oss/fore-resan/kopa-biljett/", ticketLink = "vttogo://s")
private val SKANE = TicketSeller("Skånetrafiken", "se.skanetrafiken.washington", "https://www.skanetrafiken.se/biljetter-och-priser/")
private val RUTER = TicketSeller("Ruter", "no.ruter.reise", "https://ruter.no/billetter/")
private val ENTUR = TicketSeller("Entur", null, "https://entur.no/")
val SJ = TicketSeller("SJ", "se.sj.android", "https://www.sj.se/")

// Rough county areas; the first match wins, so smaller regions come first.
// The Stockholm and Uppsala boxes overlap, so the parts of Uppsala län that reach south
// (Uppsala's southern districts, Knivsta, Håbo/Bålsta) come before SL.
private val regions = listOf(
    Region(59.68, 17.20, 60.00, 18.10, UL),         // Uppsala, Knivsta (Märsta and Sigtuna are further south)
    Region(59.50, 17.20, 59.68, 17.58, UL),         // Håbo (Bålsta), west of Upplands-Bro
    Region(58.70, 17.20, 59.85, 19.60, SL),         // Stockholms län
    Region(59.30, 16.70, 60.80, 18.90, UL),         // Uppsala län
    Region(57.10, 11.00, 59.30, 14.50, VASTTRAFIK), // Västra Götaland
    Region(55.30, 12.40, 56.55, 14.60, SKANE),      // Skåne
    Region(59.50, 10.00, 60.40, 11.40, RUTER),      // Oslo + Akershus
)

/** The seller for a place, or null if we don't know the region (Sweden outside the big counties). */
fun ticketSellerAt(lat: Double, lon: Double, country: String?): TicketSeller? =
    regions.firstOrNull { it.contains(lat, lon) }?.seller ?: if (country == "NO") ENTUR else null

// ResRobot's operator names for the county operators. The operator decides which ticket is
// valid (a UL bus in southern Uppsala takes UL tickets, an SL pendeltåg to Uppsala SL tickets),
// so it beats the map boxes.
private val operatorSellers = listOf(
    "upplands lokaltrafik" to UL, "storstockholms lokaltrafik" to SL,
    "västtrafik" to VASTTRAFIK, "skånetrafiken" to SKANE, "ruter" to RUTER,
)

private fun sellerForOperator(operator: String?): TicketSeller? {
    val op = operator?.trim()?.lowercase() ?: return null
    if (op == "ul") return UL
    if (op == "sl") return SL
    return operatorSellers.firstOrNull { op.contains(it.first) }?.second
}

/** Sellers needed for a trip, in travel order: each leg's operator, or for an unknown operator
 *  the regions at both ends of the leg (so SL → UL shows two buttons), plus SJ when a leg needs
 *  SJ's own ticket. */
fun ticketSellersFor(trip: se.martin.hinna.model.Trip): List<TicketSeller> {
    val out = mutableListOf<TicketSeller>()
    for (leg in trip.legs) {
        if (leg.mode == "WALK") continue
        if (leg.ownTicket) {
            if ((leg.operator ?: "").startsWith("SJ")) out += SJ
            continue
        }
        val byOperator = sellerForOperator(leg.operator)
        if (byOperator != null) {
            out += byOperator
            continue
        }
        for (p in listOf(leg.from, leg.to)) {
            val lat = p.lat ?: continue
            val lon = p.lon ?: continue
            ticketSellerAt(lat, lon, leg.country)?.let { out += it }
        }
    }
    return out.distinct()
}
