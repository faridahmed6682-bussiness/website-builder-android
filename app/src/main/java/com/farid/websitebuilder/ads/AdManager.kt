package com.farid.websitebuilder.ads

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import com.farid.websitebuilder.BuildConfig
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform

/**
 * AdMob banner + interstitial.
 *
 * IDs come from BuildConfig (env ADMOB_APP_ID / ADMOB_BANNER_UNIT_ID /
 * ADMOB_INTERSTITIAL_UNIT_ID at build time). Until the owner creates the
 * app + ad units in AdMob, Google's official TEST ids are used, so no
 * real ads / revenue yet and no invalid-traffic risk from self-clicks.
 * Publisher: pub-9495063386887262 (see public/app-ads.txt).
 */
object AdManager {
    private var initialized = false
    private var banner: AdView? = null
    private var interstitial: InterstitialAd? = null
    private var lastInterstitialMs = 0L
    private var tabSwitches = 0

    fun init(activity: Activity, container: FrameLayout) {
        if (initialized) { attachBanner(activity, container); return }
        val params = ConsentRequestParameters.Builder().build()
        val consent = UserMessagingPlatform.getConsentInformation(activity)
        consent.requestConsentInfoUpdate(activity, params, {
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) {
                if (consent.canRequestAds()) start(activity, container)
            }
        }, {
            // Consent lookup failed (offline etc.): only start if a
            // previous session already granted consent.
            if (consent.canRequestAds()) start(activity, container)
        })
        if (consent.canRequestAds()) start(activity, container)
    }

    private fun start(activity: Activity, container: FrameLayout) {
        if (initialized) { attachBanner(activity, container); return }
        initialized = true
        MobileAds.initialize(activity) {
            attachBanner(activity, container)
            loadInterstitial(activity)
        }
    }

    private fun attachBanner(activity: Activity, container: FrameLayout) {
        if (banner?.parent === container) return
        val adView = banner ?: AdView(activity).apply {
            adUnitId = BuildConfig.ADMOB_BANNER_UNIT_ID
            setAdSize(AdSize.BANNER)
            adListener = object : AdListener() {
                override fun onAdLoaded() { container.visibility = View.VISIBLE }
                override fun onAdFailedToLoad(error: LoadAdError) {
                    container.visibility = View.INVISIBLE
                }
            }
        }
        banner = adView
        (adView.parent as? android.view.ViewGroup)?.removeView(adView)
        container.removeAllViews()
        container.addView(adView)
        adView.loadAd(AdRequest.Builder().build())
    }

    private fun loadInterstitial(activity: Activity) {
        InterstitialAd.load(
            activity, BuildConfig.ADMOB_INTERSTITIAL_UNIT_ID,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) { interstitial = ad }
                override fun onAdFailedToLoad(error: LoadAdError) { interstitial = null }
            },
        )
    }

    /** Natural break only: every 6th tab switch, max once per 5 minutes. */
    fun onTabSwitch(activity: Activity) {
        tabSwitches++
        val now = System.currentTimeMillis()
        val ad = interstitial ?: return
        if (tabSwitches % 6 != 0 || now - lastInterstitialMs < 5 * 60_000L) return
        lastInterstitialMs = now
        interstitial = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() = loadInterstitial(activity)
            override fun onAdFailedToShowFullScreenContent(error: AdError) =
                loadInterstitial(activity)
        }
        ad.show(activity)
    }

    fun pause() = banner?.pause()
    fun resume() = banner?.resume()
    fun destroy() { banner?.destroy(); banner = null }
}
