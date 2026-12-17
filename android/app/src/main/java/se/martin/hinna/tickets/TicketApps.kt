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
// SL is listed before UL because their boxes overlap north of Stockholm.
private val regions = listOf(
    Region(58.70, 17.20, 59.85, 19.60, SL),         // Stockholms län (south of the Uppsala border)
    Region(59.30, 16.70, 60.80, 18.90, UL),         // Uppsala län
    Region(57.10, 11.00, 59.30, 14.50, VASTTRAFIK), // Västra Götaland
    Region(55.30, 12.40, 56.55, 14.60, SKANE),      // Skåne
    Region(59.50, 10.00, 60.40, 11.40, RUTER),      // Oslo + Akershus
)

/** The seller for a place, or null if we don't know the region (Sweden outside the big counties). */
fun ticketSellerAt(lat: Double, lon: Double, country: String?): TicketSeller? =
    regions.firstOrNull { it.contains(lat, lon) }?.seller ?: if (country == "NO") ENTUR else null

/** Sellers needed for a trip: every region its legs touch (both ends of each leg, in travel
 *  order, so SL → UL shows two buttons), plus SJ when a leg needs SJ's own ticket. */
fun ticketSellersFor(trip: se.martin.hinna.model.Trip): List<TicketSeller> {
    val out = mutableListOf<TicketSeller>()
    for (leg in trip.legs) {
        if (leg.mode == "WALK") continue
        if (leg.ownTicket) {
            if ((leg.operator ?: "").startsWith("SJ")) out += SJ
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
