package com.posrouter.usb

import android.app.Activity
import android.os.Bundle
import com.posrouter.core.usb.UsbLink

/**
 * Launched by Android when a matching USB device / accessory is attached. Being the declared handler is
 * what lets the system grant USB permission permanently ("always open"), so the link reconnects after a
 * replug or reboot without a dialog. It only nudges [UsbLink] to rescan and finishes immediately.
 * Disabled unless [com.posrouter.POSRouterConfig.usbLink] is on (see UsbLink.configureComponents).
 */
class UsbHostAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsbLink.onAttachIntent()
        finish()
    }
}

class UsbAccessoryAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsbLink.onAttachIntent()
        finish()
    }
}
