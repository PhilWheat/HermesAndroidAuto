package com.wheat.hermesauto.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import com.wheat.hermesauto.hermes.MessageRole

/**
 * Old-receiver conversation view (plain API-1 templates): shows the recent
 * transcript. Voice replies on these receivers flow through the car's
 * Messages app (the notification companion), not this screen.
 */
class ConversationDetailScreen(
    carContext: CarContext,
    private val row: SessionRow,
) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        val body = if (row.messages.isEmpty()) {
            "No messages yet. Reply by voice from the car's Messages app."
        } else {
            row.messages.takeLast(3).joinToString("\n\n") { message ->
                val who = if (message.role == MessageRole.USER) "You: " else "Hermes: "
                who + message.body
            }
        }
        return MessageTemplate.Builder(body)
            .setTitle(row.summary.title)
            .setHeaderAction(Action.BACK)
            .build()
    }
}
