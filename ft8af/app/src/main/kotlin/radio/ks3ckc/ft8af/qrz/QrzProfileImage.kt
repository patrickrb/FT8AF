package radio.ks3ckc.ft8af.qrz

import com.k1af.ft8af.GeneralVariables

/**
 * Where a callsign's profile photo comes from.
 *
 * 1. A photo already found on the profile page this run: no request at all.
 * 2. The QRZ XML API, when the operator has entered a QRZ login. It is the
 *    interface QRZ offers to programs, and the only one still open to them.
 * 3. The public profile page, which needs no login. QRZ now answers it with a
 *    bot check; [QrzWebClient] backs off when refused, so this costs nothing
 *    while that lasts and starts working again by itself if QRZ lifts it.
 *
 * The page used to be asked first, because it worked for everyone. With it
 * refused, that order sent a doomed request to qrz.com for every avatar before
 * the XML lookup that actually had the photo.
 */

/** Whether a QRZ XML login is configured. */
internal fun qrzXmlConfigured(
    username: String? = GeneralVariables.qrzXmlUsername,
    password: String? = GeneralVariables.qrzXmlPassword,
): Boolean = !username.isNullOrEmpty() && !password.isNullOrEmpty()

/**
 * The profile photo URL for [callsign], or null when neither source has one
 * (the caller shows the callsign's initials).
 *
 * @param xmlConfigured whether to ask the XML API at all; without a login it
 *                      can only fail
 * @param xmlLookup     photo URL from the QRZ XML API
 * @param webLookup     photo URL from the public profile page
 * @param webCached     photo URL the profile page already gave, with no
 *                      request. Checked first: the XML API caches no misses, so
 *                      a login that cannot return photos (no XML subscription,
 *                      a wrong password) would otherwise cost a request every
 *                      time a known photo is shown again
 */
internal suspend fun resolveQrzProfileImage(
    callsign: String,
    xmlConfigured: Boolean = qrzXmlConfigured(),
    xmlLookup: suspend (String) -> String? = { QrzXmlClient.lookup(it)?.imageUrl },
    webLookup: suspend (String) -> String? = { QrzWebClient.fetchProfileImage(it) },
    webCached: (String) -> String? = { QrzWebClient.cachedProfileImage(it) },
): String? {
    webCached(callsign)?.takeIf { it.isNotEmpty() }?.let { return it }
    if (xmlConfigured) {
        val fromXml = xmlLookup(callsign)
        if (!fromXml.isNullOrEmpty()) return fromXml
    }
    return webLookup(callsign)?.takeIf { it.isNotEmpty() }
}
