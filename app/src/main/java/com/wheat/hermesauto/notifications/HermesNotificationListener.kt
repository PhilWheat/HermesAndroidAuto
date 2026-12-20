package com.wheat.hermesauto.notifications

import android.service.notification.NotificationListenerService

/**
 * Declared (not implemented) so Android Auto 13+ lists the MESSAGING-category
 * app in its launcher once the user grants notification access on the phone.
 */
class HermesNotificationListener : NotificationListenerService()
