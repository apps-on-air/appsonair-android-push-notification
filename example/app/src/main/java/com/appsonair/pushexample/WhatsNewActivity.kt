package com.appsonair.pushexample

import android.app.Activity
import android.os.Bundle
import com.appsonair.pushexample.databinding.ActivityWhatsNewBinding

/**
 * Opened by a `DEEP_LINK` action of an in-app message: `appsonairdemo://whats-new?build=212`.
 * The SDK needs no extra code, only the intent filter in the manifest.
 */
class WhatsNewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityWhatsNewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val link = intent.data
        binding.tvHeading.text = getString(R.string.whats_new_heading, link?.getQueryParameter("build").orEmpty())
        binding.tvLink.text = getString(R.string.whats_new_link, link.toString())
        binding.btnBack.setOnClickListener { finish() }
    }
}
