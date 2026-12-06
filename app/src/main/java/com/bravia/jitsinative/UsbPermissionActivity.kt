package com.bravia.jitsinative

import android.app.Activity
import android.os.Bundle

/**
 * Silent transparent receiver for USB_DEVICE_ATTACHED.
 * Declaring this filter unlocks Android's persistent "Always open / allow" USB permission
 * across TV reboots without hijacking the TV screen when the TV boots up.
 */
class UsbPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
