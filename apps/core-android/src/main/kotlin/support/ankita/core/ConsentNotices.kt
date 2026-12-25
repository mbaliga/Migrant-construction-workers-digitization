package support.ankita.core

import android.content.Context
import support.ankita.api.consent.ConsentNotice

/** The notice of apps/tools/consent_notice.py, the same words in both apps. */
fun consentNotice(context: Context): ConsentNotice = ConsentNotice.parse(context.resources.openRawResource(R.raw.consent_notice).reader().use { it.readText() })
